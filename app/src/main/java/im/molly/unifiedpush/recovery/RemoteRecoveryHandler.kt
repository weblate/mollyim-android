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
  private val deferredStartupPending = java.util.concurrent.atomic.AtomicBoolean(false)
  private val deferredReconnectPending = java.util.concurrent.atomic.AtomicBoolean(false)

  @VisibleForTesting
  internal fun resetStateForTest() {
    InstallationRecovery.releaseEraseExecution()
    deferredStartupPending.set(false)
    deferredReconnectPending.set(false)
  }

  @VisibleForTesting
  internal fun hasDeferredStartupReconcile(): Boolean = deferredStartupPending.get()

  @VisibleForTesting
  internal fun hasDeferredReconnectReconcile(): Boolean = deferredReconnectPending.get()

  /**
   * Reconciles any startup pending-erase check that was deferred before `SignalStore` and
   * `UnifiedPushAccountTransition` finished initializing.
   */
  internal fun reconcileDeferredStartup(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    if (deferredStartupPending.compareAndSet(true, false)) {
      resumePendingEraseIfAuthorized(context)
    }
  }

  /** Reconciles any reconnect check deferred before `SignalStore` initialized. */
  internal fun reconcileDeferredReconnect(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    if (deferredReconnectPending.compareAndSet(true, false)) {
      checkPendingReconnectAsync(context)
    }
  }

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
    scopeValidator: ((RemoteRecoveryStore.State, RemoteRecoveryIdentity) -> Boolean)? = null,
    transportFactory: ((RemoteRecoveryIdentity, String, Long) -> RemoteRecoveryTransport)? = null,
    executeErase: () -> Boolean = { clearApplicationUserData(context) },
    onEraseAttemptFailed: () -> Unit = { triggerAppLock(context) },
  ): ReconnectCheckOutcome {
    if (isDirectBootLocked(context)) return ReconnectCheckOutcome.NotEligible("direct_boot_locked")

    val (identity, installationId, generation) = synchronized(UnifiedPushLifecycle.monitor) {
      if (RemoteRecoveryStore.isPersistenceUncertain()) return@synchronized null
      val state = (RemoteRecoveryStore.snapshotLocked(context, sealer) as? RemoteRecoveryStore.Snapshot.Loaded)?.state
        ?: return@synchronized null
      if (!state.eraseEnabled || !state.eraseAfterUnlinkConsented || state.eraseFailedLocked) {
        return@synchronized null
      }
      if (state.controllerPublicKey == null || state.product != expectedProduct) {
        return@synchronized null
      }
      val id = RemoteRecoveryStore.restoreDeviceIdentity(state) ?: return@synchronized null
      val scopeOk = scopeValidator?.invoke(state, id) ?: isReconnectScopeAllowedLocked(state, id)
      if (!scopeOk) {
        if (scopeValidator == null && !SignalStore.isInitialized && !state.unlinkedEraseOnly) {
          deferredReconnectPending.set(true)
        }
        return@synchronized null
      }
      Triple(id, state.installationId, state.enrollmentGeneration)
    } ?: return ReconnectCheckOutcome.NotEligible("consent_or_scope_missing")

    val transport = transportFactory?.invoke(identity, installationId, generation)
      ?: identity.transport(installationId, generation)

    // Perform blocking HTTPS check strictly outside the lifecycle monitor.
    val envelopeBytes = try {
      transport.checkPending()
    } catch (t: Throwable) {
      return ReconnectCheckOutcome.Failed(t.message ?: "network_error")
    }

    if (envelopeBytes == null) {
      // Revalidate generation, identity, consent, and installation scope before reporting armed.
      val stillValid = synchronized(UnifiedPushLifecycle.monitor) {
        if (RemoteRecoveryStore.isPersistenceUncertain()) return@synchronized false
        val state = (RemoteRecoveryStore.snapshotLocked(context, sealer) as? RemoteRecoveryStore.Snapshot.Loaded)?.state
          ?: return@synchronized false
        val currentId = RemoteRecoveryStore.restoreDeviceIdentity(state) ?: return@synchronized false
        val scopeOk = scopeValidator?.invoke(state, currentId) ?: isReconnectScopeAllowedLocked(state, currentId)
        scopeOk &&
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

    // Verify, require matching captured installation/generation/identity + scope, UNTIL_RECONNECT + ERASE + consent,
    // and commit durable pendingErase.
    val committedCommandId: String = synchronized(UnifiedPushLifecycle.monitor) {
      if (RemoteRecoveryStore.isPersistenceUncertain()) return@synchronized null
      val state = (RemoteRecoveryStore.snapshotLocked(context, sealer) as? RemoteRecoveryStore.Snapshot.Loaded)?.state
        ?: return@synchronized null
      val currentId = RemoteRecoveryStore.restoreDeviceIdentity(state) ?: return@synchronized null
      val scopeOk = scopeValidator?.invoke(state, currentId) ?: isReconnectScopeAllowedLocked(state, currentId)
      if (!scopeOk ||
        !state.eraseEnabled ||
        !state.eraseAfterUnlinkConsented ||
        state.eraseFailedLocked ||
        state.installationId != installationId ||
        state.enrollmentGeneration != generation ||
        currentId.fingerprint != identity.fingerprint
      ) {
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

    val cleared = executePendingEraseUnheld(
      context = context,
      now = nowProvider(),
      expectedProduct = expectedProduct,
      sealer = sealer,
      expectedCommandId = committedCommandId,
      attemptScopeValidator = { st ->
        val curId = RemoteRecoveryStore.restoreDeviceIdentity(st) ?: return@executePendingEraseUnheld false
        val ok = scopeValidator?.invoke(st, curId) ?: isReconnectScopeAllowedLocked(st, curId)
        ok && st.installationId == installationId && st.enrollmentGeneration == generation && curId.fingerprint == identity.fingerprint
      },
      executeErase = executeErase,
      onEraseAttemptFailed = onEraseAttemptFailed,
    )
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
  ): Boolean {
    if (isDirectBootLocked(context)) return false

    val authorized = synchronized(UnifiedPushLifecycle.monitor) {
      val snap = RemoteRecoveryStore.snapshotLocked(context, sealer)
      val state = (snap as? RemoteRecoveryStore.Snapshot.Loaded)?.state ?: return@synchronized false
      if (state.pendingErase == null) return@synchronized false

      val scopeOk = if (scopeValidator != null) {
        scopeValidator.invoke(state)
      } else {
        isStartupScopeAllowedLocked(state)
      }
      if (!scopeOk) {
        if (scopeValidator == null && !SignalStore.isInitialized) {
          deferredStartupPending.set(true)
          Log.i(TAG, "Deferred pending remote erase until installation scope is initialized.")
        } else {
          Log.w(TAG, "Aborted pending remote erase on startup: account scope mismatch.")
        }
        return@synchronized false
      }
      true
    }
    if (!authorized) return false

    return executePendingEraseUnheld(
      context = context,
      now = nowProvider(),
      expectedProduct = expectedProduct,
      sealer = sealer,
      expectedCommandId = null,
      importOnStartup = true,
      attemptScopeValidator = { st -> scopeValidator?.invoke(st) ?: isStartupScopeAllowedLocked(st) },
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
  ): RemoteRecoveryStore.CommandDecision {
    if (isDirectBootLocked(context)) {
      Log.w(TAG, "Rejected remote-control/v1 command during Direct Boot before user unlock.")
      return RemoteRecoveryStore.CommandDecision.Rejected("direct_boot_locked")
    }

    var shouldHintUntilReconnect = false
    val decision = synchronized(UnifiedPushLifecycle.monitor) {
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
            shouldHintUntilReconnect = true
            return@synchronized RemoteRecoveryStore.CommandDecision.Rejected("until_reconnect_hint_only")
          }
        }
      }

      RemoteRecoveryStore.evaluateAndCommitCommandLocked(
        context = context,
        payloadBytes = payloadBytes,
        now = nowProvider(),
        passphraseReady = passphraseReady,
        expectedProduct = expectedProduct,
        sealer = sealer,
      )
    }

    if (shouldHintUntilReconnect) {
      onUntilReconnectHint()
      return decision
    }

    when (decision) {
      is RemoteRecoveryStore.CommandDecision.Rejected -> {
        Log.w(TAG, "Rejected remote-control/v1 command: ${decision.reason}")
      }
      is RemoteRecoveryStore.CommandDecision.ExecuteLock -> {
        Log.i(TAG, "Executing authorized remote lock.")
        executeLock()
      }
      is RemoteRecoveryStore.CommandDecision.ExecuteErase -> {
        executePendingEraseUnheld(
          context = context,
          now = nowProvider(),
          expectedProduct = expectedProduct,
          sealer = sealer,
          expectedCommandId = decision.command.commandId,
          attemptScopeValidator = { st -> scopeValidator?.invoke(st, instance) ?: isDeliveryScopeAllowedLocked(context, st, instance) },
          executeErase = executeErase,
          onEraseAttemptFailed = onEraseAttemptFailed,
        )
      }
    }
    return decision
  }

  /**
   * Commits pending-erase attempt state and claims the installation-wide single-flight execution
   * lock inside [UnifiedPushLifecycle.monitor] + [InstallationRecovery.admission], then releases
   * all locks before invoking Android's platform clear API.
   */
  private fun executePendingEraseUnheld(
    context: Context,
    now: Long,
    expectedProduct: String,
    sealer: RemoteRecoveryStore.Sealer,
    expectedCommandId: String?,
    importOnStartup: Boolean = false,
    attemptScopeValidator: (RemoteRecoveryStore.State) -> Boolean,
    executeErase: () -> Boolean,
    onEraseAttemptFailed: () -> Unit,
  ): Boolean {
    var claimed = false
    var lockFailClosed = false
    val attempt = synchronized(UnifiedPushLifecycle.monitor) {
      InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RETRY_PENDING) { tx ->
        val currentState = (RemoteRecoveryStore.snapshotLocked(context, sealer) as? RemoteRecoveryStore.Snapshot.Loaded)?.state
        if (currentState == null || !attemptScopeValidator(currentState)) {
          return@transact null
        }

        val reval = RemoteRecoveryStore.revalidatePendingEraseResultLocked(
          context = context,
          now = now,
          expectedProduct = expectedProduct,
          sealer = sealer,
          tx = tx,
          importOnStartup = importOnStartup,
        )
        val validated = (reval as? RemoteRecoveryStore.RevalidationResult.Valid)?.pending
        if (validated == null || (expectedCommandId != null && validated.commandId != expectedCommandId)) {
          Log.w(TAG, "Aborted remote erase: pending-erase revalidation failed ($reval).")
          if (reval is RemoteRecoveryStore.RevalidationResult.Exhausted ||
            reval is RemoteRecoveryStore.RevalidationResult.PersistenceFailed
          ) {
            lockFailClosed = true
          }
          return@transact null
        }

        if (!InstallationRecovery.tryClaimEraseExecution()) {
          Log.w(TAG, "Remote erase attempt already in flight; skipping duplicate execution.")
          return@transact null
        }
        claimed = true

        val started = RemoteRecoveryStore.beginEraseAttemptLocked(
          context = context,
          now = now,
          maxAttempts = MAX_ERASE_ATTEMPTS,
          expectedProduct = expectedProduct,
          sealer = sealer,
          tx = tx,
        )
        if (started == null) {
          InstallationRecovery.releaseEraseExecution()
          claimed = false
          Log.w(TAG, "Remote erase blocked: maximum attempts reached or persistence failed; locking fail-closed.")
          lockFailClosed = true
        }
        started
      }
    }

    if (attempt == null) {
      if (lockFailClosed) onEraseAttemptFailed()
      return false
    }

    return try {
      Log.w(TAG, "Executing authorized remote erase (attempt ${attempt.attempts}/$MAX_ERASE_ATTEMPTS).")
      val cleared = try {
        executeErase()
      } catch (t: Throwable) {
        Log.e(TAG, "OS app-data clear failed with exception during remote erase.", t)
        false
      }

      if (!cleared) {
        val failureOutcome = synchronized(UnifiedPushLifecycle.monitor) {
          RemoteRecoveryStore.markEraseFailedAfterAttemptLocked(
            context = context,
            failedPending = attempt,
            maxAttempts = MAX_ERASE_ATTEMPTS,
            sealer = sealer,
          )
        }
        when (failureOutcome) {
          RemoteRecoveryStore.AttemptFailureResult.LOCKED_OUT ->
            Log.w(TAG, "OS app-data clear failed on final attempt; remote recovery locked fail-closed.")
          RemoteRecoveryStore.AttemptFailureResult.RETRY_REMAINING ->
            Log.w(TAG, "OS app-data clear failed; retaining pending erase and locking app.")
          RemoteRecoveryStore.AttemptFailureResult.PERSISTENCE_FAILED ->
            Log.e(TAG, "OS app-data clear failed and final failure state could not be persisted; keeping app locked.")
        }
        onEraseAttemptFailed()
      }
      cleared
    } finally {
      if (claimed) {
        InstallationRecovery.releaseEraseExecution()
      }
    }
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
      return false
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

    if (!SignalStore.account.isRegistered || SignalStore.account.isUnauthorizedReceived || values.hasIncompleteAccountTransition) {
      return false
    }
    if (!UnifiedPushLifecycle.isReadyLocked()) {
      return false
    }
    val accountContext = UnifiedPushAccountTransition.captureContextLocked() ?: return false
    if (accountContext.instance != instance) {
      return false
    }
    val receiver = ReceiverControlState.parse(values.v4ReceiverState)
    if (state.deviceIdentity != null) {
      val identity = RemoteRecoveryStore.restoreDeviceIdentity(state) ?: return false
      if (accountContext.accountId != identity.accountId) {
        return false
      }
      if (receiver == null || !receiver.confirmed || receiver.instance != instance ||
        receiver.accountId != identity.accountId || receiver.receiverId != identity.receiverId
      ) {
        return false
      }
    } else if (receiver != null) {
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
      return false
    }
    val values = SignalStore.unifiedpush
    if (values.hasIncompleteAccountTransition) return false
    if (state.unlinkedEraseOnly) {
      return !SignalStore.account.isRegistered || SignalStore.account.isUnauthorizedReceived
    }
    if (!SignalStore.account.isRegistered || SignalStore.account.isUnauthorizedReceived) {
      return false
    }
    if (!UnifiedPushLifecycle.isReadyLocked()) {
      return false
    }
    val accountContext = UnifiedPushAccountTransition.captureContextLocked() ?: return false
    if (state.deviceIdentity != null) {
      val identity = RemoteRecoveryStore.restoreDeviceIdentity(state) ?: return false
      if (accountContext.accountId != identity.accountId) return false
      val receiver = ReceiverControlState.parse(values.v4ReceiverState) ?: return false
      if (!receiver.confirmed || receiver.accountId != identity.accountId || receiver.receiverId != identity.receiverId) {
        return false
      }
    }
    return true
  }

  private fun isReconnectScopeAllowedLocked(
    state: RemoteRecoveryStore.State,
    identity: RemoteRecoveryIdentity,
  ): Boolean {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    if (!SignalStore.isInitialized) {
      // Preserve explicit consented post-unlink reconnect when unlinked/locked before SignalStore init.
      return state.unlinkedEraseOnly && state.eraseAfterUnlinkConsented
    }
    val values = SignalStore.unifiedpush
    if (values.hasIncompleteAccountTransition) return false
    if (state.unlinkedEraseOnly) {
      return !SignalStore.account.isRegistered || SignalStore.account.isUnauthorizedReceived
    }
    if (!SignalStore.account.isRegistered || SignalStore.account.isUnauthorizedReceived) return false
    if (!UnifiedPushLifecycle.isReadyLocked()) return false
    val accountContext = UnifiedPushAccountTransition.captureContextLocked() ?: return false
    if (accountContext.accountId != identity.accountId) return false
    val receiver = ReceiverControlState.parse(values.v4ReceiverState) ?: return false
    return receiver.confirmed && receiver.accountId == identity.accountId && receiver.receiverId == identity.receiverId
  }

  internal fun clearApplicationUserData(context: Context): Boolean {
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
