/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import im.molly.unifiedpush.control.ReceiverControlState
import im.molly.unifiedpush.enrollment.PairingRegistrationGate
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.receiver.LockedPushState
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.crypto.MasterSecretUtil
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceNotificationBridge
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.KeyCachingService
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Runtime entry point for `remote-control/v1` push commands and startup pending-erase recovery.
 *
 * All evaluation, final revalidation, and execution run in a single critical section under
 * [UnifiedPushLifecycle.monitor] and fail closed when [CollieFlags.remoteRecovery] is disabled,
 * during Android Direct Boot before first user unlock, on scope mismatches, or on OS clear failure.
 */
object RemoteRecoveryHandler {

  private val TAG = Log.tag(RemoteRecoveryHandler::class.java)
  const val MAX_ERASE_ATTEMPTS = RemoteRecoveryStore.MAX_ERASE_ATTEMPTS

  fun isDirectBootLocked(context: Context): Boolean {
    val userManager = context.getSystemService(UserManager::class.java) ?: return false
    return !userManager.isUserUnlocked
  }

  fun isPassphraseLockReady(context: Context): Boolean =
    MasterSecretUtil.isPassphraseInitialized(context) && PlainTextKeyValueStore.passphraseLockEnabled

  /**
   * Intercepts `remote-control/v1` payloads before the locked-state drop gate.
   * Returns `true` if the payload was consumed by remote-control handling (accepted or rejected
   * fail-closed) so it never falls through to wake/plaintext processing.
   */
  fun handleIncomingMessage(
    context: Context,
    message: PushMessage,
    instance: String = "default",
  ): Boolean {
    if (!CollieFlags.remoteRecovery) return false
    if (!RemoteRecoveryProtocol.isRemoteControlPayload(message.content)) return false

    if (!message.decrypted) {
      Log.w(TAG, "Rejected unencrypted remote-control/v1 payload.")
      return true
    }
    if (isDirectBootLocked(context)) {
      Log.w(TAG, "Rejected remote-control/v1 command during Direct Boot before user unlock.")
      return true
    }

    handleDecryptedPayload(
      context = context,
      payloadBytes = message.content,
      nowProvider = { System.currentTimeMillis() / 1000L },
      instance = instance,
      passphraseReady = isPassphraseLockReady(context),
      expectedProduct = RemoteRecoveryProtocol.expectedProduct(),
      sealer = RemoteRecoveryStore.KeyStoreSealer,
      executeLock = { triggerAppLock(context) },
      executeErase = { clearApplicationUserData(context) },
      onEraseAttemptFailed = { triggerAppLock(context) },
    )
    return true
  }

  private val connectivityRegistered = java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * Registers a lifecycle-safe [android.net.ConnectivityManager.NetworkCallback] that
   * schedules a background reconnect check when network connectivity returns (including
   * after process restart or account unlink). Fails closed when revoked/relinked.
   */
  @JvmStatic
  fun registerConnectivityTrigger(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    if (!connectivityRegistered.compareAndSet(false, true)) return
    val appContext = context.applicationContext
    val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java) ?: return
    val callback = object : android.net.ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: android.net.Network) {
        checkPendingReconnectAsync(appContext)
      }
    }
    try {
      cm.registerDefaultNetworkCallback(callback)
    } catch (t: Throwable) {
      connectivityRegistered.set(false)
      Log.w(TAG, "Unable to register recovery connectivity trigger.", t)
    }
  }

  /** Result of an explicit or scheduled phone-authenticated reconnect check. */
  sealed interface ReconnectCheckOutcome {
    data object ArmedNoPending : ReconnectCheckOutcome
    data class ArmedPendingCommitted(val cleared: Boolean) : ReconnectCheckOutcome
    data object StateChanged : ReconnectCheckOutcome
    data class NotEligible(val reason: String) : ReconnectCheckOutcome
    data class Failed(val reason: String) : ReconnectCheckOutcome
  }

  /**
   * Schedules a non-blocking background reconnect check for pending `until_reconnect`
   * erase commands (even when unlinked). Never delays startup or opens the chat database.
   * On transient network failure, schedules the persisted [RemoteRecoveryReconnectJob].
   */
  @JvmStatic
  fun checkPendingReconnectAsync(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    val appContext = context.applicationContext
    org.signal.core.util.concurrent.SignalExecutors.BOUNDED_IO.execute {
      try {
        when (checkPendingReconnectDetailed(appContext)) {
          is ReconnectCheckOutcome.Failed -> RemoteRecoveryReconnectJob.schedule(appContext)
          is ReconnectCheckOutcome.NotEligible -> RemoteRecoveryReconnectJob.cancel(appContext)
          is ReconnectCheckOutcome.ArmedNoPending -> RemoteRecoveryReconnectJob.ensurePeriodicScheduled(appContext)
          is ReconnectCheckOutcome.StateChanged,
          is ReconnectCheckOutcome.ArmedPendingCommitted -> Unit
        }
      } catch (t: Throwable) {
        Log.w(TAG, "Background recovery reconnect check failed safely.", t)
        RemoteRecoveryReconnectJob.schedule(appContext)
      }
    }
  }

  /**
   * Runs a blocking HTTPS `check-pending` call **outside** [UnifiedPushLifecycle.monitor],
   * returning a detailed [ReconnectCheckOutcome] so settings UI and [RemoteRecoveryReconnectJob]
   * distinguish armed, not-yet-imported/unreachable, ineligible, and transient errors.
   */
  @VisibleForTesting
  internal fun checkPendingReconnectDetailed(
    context: Context,
    nowProvider: () -> Long = { System.currentTimeMillis() / 1000L },
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer,
    transportFactory: ((RemoteRecoveryIdentity, String, Long) -> RemoteRecoveryTransport)? = null,
    executeErase: () -> Boolean = { clearApplicationUserData(context) },
    onEraseAttemptFailed: () -> Unit = { triggerAppLock(context) },
  ): ReconnectCheckOutcome {
    if (isDirectBootLocked(context)) return ReconnectCheckOutcome.NotEligible("direct_boot_locked")
    if (!RemoteRecoveryStore.hasSealedState(context)) return ReconnectCheckOutcome.NotEligible("not_enrolled")

    val (identity, installationId, generation) = synchronized(UnifiedPushLifecycle.monitor) {
      val state = (RemoteRecoveryStore.snapshotLocked(context, sealer) as? RemoteRecoveryStore.Snapshot.Loaded)?.state
        ?: return@synchronized null
      if (!state.eraseEnabled || !state.eraseAfterUnlinkConsented || state.eraseFailedLocked) {
        return@synchronized null
      }
      if (state.controllerPublicKey == null || state.product != expectedProduct) {
        return@synchronized null
      }
      val id = RemoteRecoveryStore.restoreDeviceIdentity(state) ?: return@synchronized null
      Triple(id, state.installationId, state.enrollmentGeneration)
    } ?: return ReconnectCheckOutcome.NotEligible("consent_or_identity_missing")

    val transport = transportFactory?.invoke(identity, installationId, generation)
      ?: identity.transport(installationId, generation)

    // Perform blocking HTTPS check strictly outside the lifecycle monitor.
    val envelopeBytes = try {
      transport.checkPending()
    } catch (t: Throwable) {
      return ReconnectCheckOutcome.Failed(t.message ?: "network_error")
    }

    if (envelopeBytes == null) {
      // Revalidate generation, identity, and consent before reporting armed.
      val stillValid = synchronized(UnifiedPushLifecycle.monitor) {
        val state = (RemoteRecoveryStore.snapshotLocked(context, sealer) as? RemoteRecoveryStore.Snapshot.Loaded)?.state
          ?: return@synchronized false
        val currentId = RemoteRecoveryStore.restoreDeviceIdentity(state) ?: return@synchronized false
        state.eraseEnabled &&
          state.eraseAfterUnlinkConsented &&
          !state.eraseFailedLocked &&
          state.installationId == installationId &&
          state.enrollmentGeneration == generation &&
          currentId.fingerprint == identity.fingerprint
      }
      return if (stillValid) {
        RemoteRecoveryReconnectJob.ensurePeriodicScheduled(context)
        ReconnectCheckOutcome.ArmedNoPending
      } else {
        // Do not cancel here: a newer enrollment may have already scheduled its periodic job.
        ReconnectCheckOutcome.StateChanged
      }
    }

    // Verify, require UNTIL_RECONNECT + ERASE + fresh consent, and commit durable pendingErase.
    val committedCommandId: String = synchronized(UnifiedPushLifecycle.monitor) {
      val state = (RemoteRecoveryStore.snapshotLocked(context, sealer) as? RemoteRecoveryStore.Snapshot.Loaded)?.state
        ?: return@synchronized null
      if (!state.eraseEnabled || !state.eraseAfterUnlinkConsented || state.eraseFailedLocked) {
        return@synchronized null
      }
      val pubKeyB64 = state.controllerPublicKey ?: return@synchronized null
      val pubKeyBytes = RemoteRecoveryProtocol.parseCanonicalPublicKey(pubKeyB64) ?: return@synchronized null
      val verified = RemoteRecoveryProtocol.parseAndVerify(
        payloadBytes = envelopeBytes,
        publicKeyBytes = pubKeyBytes,
        expectedProduct = expectedProduct,
        expectedInstallationId = state.installationId,
        expectedGeneration = state.enrollmentGeneration,
        now = nowProvider(),
      )
      if (verified !is RemoteRecoveryProtocol.VerifyResult.Verified ||
        verified.command.action != RemoteRecoveryProtocol.Action.ERASE ||
        verified.command.deliveryMode != RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT
      ) {
        return@synchronized null
      }
      val decision = RemoteRecoveryStore.evaluateAndCommitCommandLocked(
        context = context,
        payloadBytes = envelopeBytes,
        now = nowProvider(),
        passphraseReady = false,
        expectedProduct = expectedProduct,
        sealer = sealer,
      )
      (decision as? RemoteRecoveryStore.CommandDecision.ExecuteErase)?.command?.commandId
    } ?: return ReconnectCheckOutcome.Failed("envelope_rejected")

    // Best-effort accepted ACK after durable local commit; never delay local OS clear on failure.
    try {
      transport.acknowledge(committedCommandId, "accepted")
    } catch (_: Throwable) {
      Log.w(TAG, "Best-effort accepted recovery ACK failed; proceeding with local erase.")
    }

    val cleared = synchronized(UnifiedPushLifecycle.monitor) {
      executePendingEraseLocked(
        context = context,
        now = nowProvider(),
        expectedProduct = expectedProduct,
        sealer = sealer,
        expectedCommandId = committedCommandId,
        executeErase = executeErase,
        onEraseAttemptFailed = onEraseAttemptFailed,
      )
    }
    return ReconnectCheckOutcome.ArmedPendingCommitted(cleared)
  }

  @VisibleForTesting
  internal fun checkPendingReconnect(
    context: Context,
    nowProvider: () -> Long = { System.currentTimeMillis() / 1000L },
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer,
    transportFactory: ((RemoteRecoveryIdentity, String, Long) -> RemoteRecoveryTransport)? = null,
    executeErase: () -> Boolean = { clearApplicationUserData(context) },
    onEraseAttemptFailed: () -> Unit = { triggerAppLock(context) },
  ): Boolean = checkPendingReconnectDetailed(
    context = context,
    nowProvider = nowProvider,
    expectedProduct = expectedProduct,
    sealer = sealer,
    transportFactory = transportFactory,
    executeErase = executeErase,
    onEraseAttemptFailed = onEraseAttemptFailed,
  ) is ReconnectCheckOutcome.ArmedPendingCommitted

  @JvmStatic
  fun resumePendingEraseIfAuthorized(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    resumePendingEraseIfAuthorized(
      context = context,
      nowProvider = { System.currentTimeMillis() / 1000L },
      expectedProduct = RemoteRecoveryProtocol.expectedProduct(),
      sealer = RemoteRecoveryStore.KeyStoreSealer,
      executeErase = { clearApplicationUserData(context) },
      onEraseAttemptFailed = { triggerAppLock(context) },
    )
  }

  @VisibleForTesting
  internal fun resumePendingEraseIfAuthorized(
    context: Context,
    nowProvider: () -> Long,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer,
    scopeValidator: ((RemoteRecoveryStore.State) -> Boolean)? = null,
    executeErase: () -> Boolean,
    onEraseAttemptFailed: () -> Unit = { triggerAppLock(context) },
  ): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    if (isDirectBootLocked(context)) return@synchronized false
    if (!RemoteRecoveryStore.hasSealedState(context)) return@synchronized false

    val snap = RemoteRecoveryStore.snapshotLocked(context, sealer)
    val state = (snap as? RemoteRecoveryStore.Snapshot.Loaded)?.state ?: return@synchronized false
    if (state.pendingErase == null) return@synchronized false

    val scopeOk = scopeValidator?.invoke(state) ?: isStartupScopeAllowedLocked(state)
    if (!scopeOk) {
      Log.w(TAG, "Aborted pending remote erase on startup: account scope mismatch.")
      return@synchronized false
    }

    executePendingEraseLocked(
      context = context,
      now = nowProvider(),
      expectedProduct = expectedProduct,
      sealer = sealer,
      expectedCommandId = null,
      executeErase = executeErase,
      onEraseAttemptFailed = onEraseAttemptFailed,
    )
  }

  @VisibleForTesting
  internal fun handleDecryptedPayload(
    context: Context,
    payloadBytes: ByteArray,
    nowProvider: () -> Long,
    instance: String = "default",
    passphraseReady: Boolean,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer,
    scopeValidator: ((RemoteRecoveryStore.State, String) -> Boolean)? = null,
    executeLock: () -> Unit,
    executeErase: () -> Boolean,
    onEraseAttemptFailed: () -> Unit = { triggerAppLock(context) },
    onUntilReconnectHint: () -> Unit = { checkPendingReconnectAsync(context) },
  ): RemoteRecoveryStore.CommandDecision = synchronized(UnifiedPushLifecycle.monitor) {
    if (isDirectBootLocked(context)) {
      Log.w(TAG, "Rejected remote-control/v1 command during Direct Boot before user unlock.")
      return@synchronized RemoteRecoveryStore.CommandDecision.Rejected("direct_boot_locked")
    }

    val snap = RemoteRecoveryStore.snapshotLocked(context, sealer)
    if (snap is RemoteRecoveryStore.Snapshot.Loaded) {
      val scopeOk = scopeValidator?.invoke(snap.state, instance)
        ?: isDeliveryScopeAllowedLocked(context, snap.state, instance)
      if (!scopeOk) {
        Log.w(TAG, "Rejected remote-control/v1 command: receiving instance or account scope mismatch.")
        return@synchronized RemoteRecoveryStore.CommandDecision.Rejected("scope_mismatch")
      }
      // Never commit or execute until_reconnect directly from a push delivery:
      // a delayed provider push could replay a cancelled command. Treat as a hint only
      // and require a fresh authenticated check-pending response on the same enrollment.
      val pubKeyBytes = snap.state.controllerPublicKey?.let { RemoteRecoveryProtocol.parseCanonicalPublicKey(it) }
      if (pubKeyBytes != null) {
        val verified = RemoteRecoveryProtocol.parseAndVerify(
          payloadBytes = payloadBytes,
          publicKeyBytes = pubKeyBytes,
          expectedProduct = expectedProduct,
          expectedInstallationId = snap.state.installationId,
          expectedGeneration = snap.state.enrollmentGeneration,
          now = nowProvider(),
        )
        if (verified is RemoteRecoveryProtocol.VerifyResult.Verified &&
          verified.command.deliveryMode == RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT
        ) {
          Log.i(TAG, "Received until_reconnect push hint; scheduling fresh check-pending.")
          onUntilReconnectHint()
          return@synchronized RemoteRecoveryStore.CommandDecision.Rejected("until_reconnect_hint_only")
        }
      }
    }

    val decision = RemoteRecoveryStore.evaluateAndCommitCommandLocked(
      context = context,
      payloadBytes = payloadBytes,
      now = nowProvider(),
      passphraseReady = passphraseReady,
      expectedProduct = expectedProduct,
      sealer = sealer,
    )

    when (decision) {
      is RemoteRecoveryStore.CommandDecision.Rejected -> {
        Log.w(TAG, "Rejected remote-control/v1 command: ${decision.reason}")
      }
      is RemoteRecoveryStore.CommandDecision.ExecuteLock -> {
        Log.i(TAG, "Executing authorized remote lock.")
        executeLock()
      }
      is RemoteRecoveryStore.CommandDecision.ExecuteErase -> {
        executePendingEraseLocked(
          context = context,
          now = nowProvider(),
          expectedProduct = expectedProduct,
          sealer = sealer,
          expectedCommandId = decision.command.commandId,
          executeErase = executeErase,
          onEraseAttemptFailed = onEraseAttemptFailed,
        )
      }
    }
    decision
  }

  private fun executePendingEraseLocked(
    context: Context,
    now: Long,
    expectedProduct: String,
    sealer: RemoteRecoveryStore.Sealer,
    expectedCommandId: String?,
    executeErase: () -> Boolean,
    onEraseAttemptFailed: () -> Unit,
  ): Boolean {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    val validated = RemoteRecoveryStore.revalidatePendingEraseLocked(
      context = context,
      now = now,
      expectedProduct = expectedProduct,
      sealer = sealer,
    )
    if (validated == null || (expectedCommandId != null && validated.commandId != expectedCommandId)) {
      Log.w(TAG, "Aborted remote erase: pending-erase revalidation failed.")
      return false
    }

    val attempt = RemoteRecoveryStore.beginEraseAttemptLocked(
      context = context,
      now = now,
      maxAttempts = MAX_ERASE_ATTEMPTS,
      expectedProduct = expectedProduct,
      sealer = sealer,
    )
    if (attempt == null) {
      Log.w(TAG, "Remote erase blocked: maximum attempts reached or revalidation failed; locking fail-closed.")
      onEraseAttemptFailed()
      return false
    }

    Log.w(TAG, "Executing authorized remote erase (attempt ${attempt.attempts}/$MAX_ERASE_ATTEMPTS).")
    val cleared = try {
      executeErase()
    } catch (t: Throwable) {
      Log.e(TAG, "OS app-data clear failed with exception during remote erase.", t)
      false
    }

    if (!cleared) {
      val lockedOut = RemoteRecoveryStore.markEraseFailedAfterAttemptLocked(
        context = context,
        failedPending = attempt,
        maxAttempts = MAX_ERASE_ATTEMPTS,
        sealer = sealer,
      )
      Log.w(
        TAG,
        if (lockedOut) {
          "OS app-data clear failed on final attempt; remote recovery locked fail-closed."
        } else {
          "OS app-data clear failed; locking app without automatic restart."
        },
      )
      onEraseAttemptFailed()
    }
    return cleared
  }

  private fun isDeliveryScopeAllowedLocked(
    context: Context,
    state: RemoteRecoveryStore.State,
    instance: String,
  ): Boolean {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    val protectedPairing = LockedPushState.protectedPairingInstance(context)
    if (protectedPairing != null && protectedPairing != instance) {
      return false
    }
    val pendingConfirmation = LockedPushState.peekPairingConfirmation(context)
    if (pendingConfirmation != null && pendingConfirmation.instance == instance && protectedPairing != instance) {
      return false
    }
    if (PairingRegistrationGate.current()?.binding?.instance == instance) {
      return false
    }
    if (protectedPairing == null && PairingRegistrationGate.isPairingInstance(instance)) {
      return false
    }

    if (!SignalStore.isInitialized) {
      return true
    }

    val values = SignalStore.unifiedpush
    if (state.unlinkedEraseOnly) {
      if ((SignalStore.account.isRegistered && !SignalStore.account.isUnauthorizedReceived) || values.hasIncompleteAccountTransition) {
        return false
      }
      if (values.endpoint != null && (values.endpointInstance ?: "default") != instance) {
        return false
      }
      return true
    }

    if (!UnifiedPushLifecycle.isReadyLocked()) {
      return false
    }
    val accountContext = UnifiedPushAccountTransition.captureContextLocked() ?: return false
    if (accountContext.instance != instance) {
      return false
    }
    val receiver = ReceiverControlState.parse(values.v4ReceiverState)
    if (receiver != null) {
      if (!receiver.confirmed || receiver.instance != instance || receiver.accountId != accountContext.accountId) {
        return false
      }
    } else {
      val pendingReceiver = ReceiverControlState.parse(values.v4PendingReceiverState)
      if (pendingReceiver?.instance == instance) {
        return false
      }
    }
    val pairing = values.pairingEndpointBinding
    if (pairing != null) {
      if (pairing.instance != instance || pairing.accountId != accountContext.accountId || pairing.deviceId != accountContext.localDeviceId) {
        return false
      }
    }
    return true
  }

  private fun isStartupScopeAllowedLocked(state: RemoteRecoveryStore.State): Boolean {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    if (!SignalStore.isInitialized) {
      return true
    }
    val values = SignalStore.unifiedpush
    if (state.unlinkedEraseOnly) {
      return !SignalStore.account.isRegistered && !values.hasIncompleteAccountTransition
    }
    if (!UnifiedPushLifecycle.isReadyLocked()) {
      return false
    }
    return UnifiedPushAccountTransition.captureContextLocked() != null
  }

  internal fun clearApplicationUserData(context: Context): Boolean {
    ConnectedDeviceNotificationBridge.onEraseAuthorized(context)
    val activityManager = ContextCompat.getSystemService(context, ActivityManager::class.java)
    return activityManager != null && activityManager.clearApplicationUserData()
  }

  internal fun triggerAppLock(context: Context) {
    if (KeyCachingService.isLocked()) {
      Log.d(TAG, "App is already locked; remote lock validated and recorded.")
      return
    }
    val intent = Intent(context, KeyCachingService::class.java).apply {
      action = KeyCachingService.CLEAR_KEY_ACTION
    }
    try {
      context.startService(intent)
    } catch (e: IllegalStateException) {
      Log.w(TAG, "Background startService blocked for remote lock; invoking direct key clear.", e)
      KeyCachingService.clearKeyForRemoteRecovery(context)
    }
  }
}
