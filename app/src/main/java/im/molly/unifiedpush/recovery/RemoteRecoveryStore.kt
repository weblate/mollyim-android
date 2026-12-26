/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import org.signal.core.util.crypto.KeyStoreHelper
import org.signal.core.util.logging.Log
import java.util.Base64

/**
 * Minimal, Keystore-protected, backup-excluded store (`collie_remote_recovery.xml`) for
 * `remote-control/v1` recovery grants, replay protection, monotonic clock high-water mark, and
 * revalidatable pending-erase records.
 *
 * Completely independent of the chat database and ordinary encrypted-push wake replay state.
 */
object RemoteRecoveryStore {

  private val TAG = Log.tag(RemoteRecoveryStore::class.java)
  const val PREFS_NAME = "collie_remote_recovery"
  const val MAX_REPLAY_RECORDS = 512
  const val MAX_ERASE_ATTEMPTS = 3
  const val CLOCK_TOLERANCE_SECONDS = 60L
  private const val REPLAY_GRACE_SECONDS = 60L
  private const val KEY_SEALED_STATE = "sealed_state"

  private val mapper = ObjectMapper(JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))

  @Volatile
  private var persistenceUncertain: Boolean = false

  internal fun isPersistenceUncertain(): Boolean = persistenceUncertain

  @VisibleForTesting
  internal fun resetStateForTest() {
    synchronized(UnifiedPushLifecycle.monitor) {
      persistenceUncertain = false
    }
  }

  internal sealed interface HookOutcome {
    data object NoChange : HookOutcome
    data object Updated : HookOutcome
    data object Cleared : HookOutcome
    data class Failed(val reason: String) : HookOutcome
  }

  internal sealed interface RevalidationResult {
    data class Valid(val pending: PendingErase) : RevalidationResult
    data object Absent : RevalidationResult
    data class Invalid(val reason: String) : RevalidationResult
    data object Exhausted : RevalidationResult
    data object PersistenceFailed : RevalidationResult
  }

  internal enum class AttemptFailureResult {
    RETRY_REMAINING,
    LOCKED_OUT,
    PERSISTENCE_FAILED,
  }

  interface Sealer {
    fun seal(plaintext: ByteArray): String
    fun unseal(serialized: String): ByteArray
  }

  object KeyStoreSealer : Sealer {
    override fun seal(plaintext: ByteArray): String = KeyStoreHelper.seal(plaintext).serialize()
    override fun unseal(serialized: String): ByteArray =
      KeyStoreHelper.unseal(KeyStoreHelper.SealedData.fromString(serialized))
  }

  data class ReplayEntry(
    val commandId: String,
    val expiresAt: Long,
  )

  data class PendingErase(
    val envelopeJson: String,
    val commandId: String,
    val installationId: String,
    val enrollmentGeneration: Long,
    val expiresAt: Long,
    val attempts: Int = 0,
    // Legacy sealed envelopes predate the separate revision store. New saves always need
    // publication, even if the first revision write fails and the process restarts.
    val requiresRevision: Boolean = true,
  )

  data class State(
    val lockEnabled: Boolean,
    val eraseEnabled: Boolean,
    val product: String,
    val installationId: String,
    val enrollmentGeneration: Long,
    val controllerPublicKey: String?,
    val controllerLabel: String?,
    val replayIds: List<ReplayEntry>,
    val clockHighWater: Long,
    val pendingErase: PendingErase?,
    val everEnrolled: Boolean = false,
    val eraseAfterUnlinkConsented: Boolean = false,
    val unlinkedEraseOnly: Boolean = false,
    val eraseFailedLocked: Boolean = false,
    val deviceIdentity: com.fasterxml.jackson.databind.JsonNode? = null,
  ) {
    val enabled: Boolean get() = lockEnabled || eraseEnabled

    fun controllerFingerprint(): String? {
      val key = controllerPublicKey ?: return null
      val raw = RemoteRecoveryProtocol.decodeCanonicalBase64Url(key) ?: return null
      if (raw.size != 32) return null
      return RemoteRecoveryProtocol.publicKeyFingerprint(raw)
    }
  }

  sealed interface Snapshot {
    data object Uninitialized : Snapshot
    data class Loaded(val state: State) : Snapshot
    data object Corrupt : Snapshot
  }

  sealed interface MutationResult {
    data class Updated(val state: State) : MutationResult
    data class Failed(val reason: String) : MutationResult
  }

  sealed interface CommandDecision {
    data class ExecuteLock(val command: RemoteRecoveryProtocol.Command, val state: State) : CommandDecision
    data class ExecuteErase(val command: RemoteRecoveryProtocol.Command, val pendingErase: PendingErase, val state: State) : CommandDecision
    data class Rejected(val reason: String) : CommandDecision
  }

  fun hasSealedState(context: Context): Boolean =
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).contains(KEY_SEALED_STATE)

  fun snapshot(
    context: Context,
    sealer: Sealer = KeyStoreSealer,
  ): Snapshot = synchronized(UnifiedPushLifecycle.monitor) {
    readSnapshotLocked(context, sealer)
  }

  internal fun snapshotLocked(
    context: Context,
    sealer: Sealer = KeyStoreSealer,
  ): Snapshot = readSnapshotLocked(context, sealer)

  fun ensureInitialized(
    context: Context,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): Snapshot = synchronized(UnifiedPushLifecycle.monitor) {
    when (val current = readSnapshotLocked(context, sealer)) {
      is Snapshot.Loaded -> current
      is Snapshot.Corrupt -> Snapshot.Corrupt
      is Snapshot.Uninitialized -> {
        val initial = newInitialState(expectedProduct)
        if (writeStateLocked(context, initial, sealer)) Snapshot.Loaded(initial) else Snapshot.Corrupt
      }
    }
  }

  fun pairControllerKey(
    context: Context,
    publicKeyB64Url: String,
    label: String?,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): MutationResult {
    val trimmedKey = publicKeyB64Url.trim()
    val rawKey = RemoteRecoveryProtocol.parseCanonicalPublicKey(trimmedKey)
      ?: return MutationResult.Failed("invalid_controller_key")
    val canonicalKey = RemoteRecoveryProtocol.encodeCanonicalBase64Url(rawKey)
    val sanitizedLabel = sanitizeLabel(label)

    return synchronized(UnifiedPushLifecycle.monitor) {
      InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.PAIR) { tx ->
        if (UnifiedPushLifecycle.isTransitionInProgressLocked() || !tx.legacyPairingAllowed) {
          return@transact MutationResult.Failed("legacy_pairing_disallowed")
        }
        if (InstallationRecovery.isEraseInFlight()) {
          return@transact MutationResult.Failed("erase_in_flight")
        }
        if (persistenceUncertain) {
          return@transact MutationResult.Failed("persistence_uncertain")
        }
        val current = when (val snap = readSnapshotLocked(context, sealer)) {
          is Snapshot.Loaded -> snap.state
          is Snapshot.Uninitialized -> newInitialState(expectedProduct)
          is Snapshot.Corrupt -> return@transact MutationResult.Failed("corrupt_state")
        }
        if (current.eraseFailedLocked) {
          return@transact MutationResult.Failed("erase_failed_locked")
        }
        if (current.pendingErase != null) {
          return@transact MutationResult.Failed("pending_erase_active")
        }
        val bumpGeneration = current.controllerPublicKey != null || current.everEnrolled || current.enabled
        val nextGeneration = if (bumpGeneration) nextGeneration(current.enrollmentGeneration) else current.enrollmentGeneration
        val updated = current.copy(
          product = expectedProduct,
          enrollmentGeneration = nextGeneration,
          controllerPublicKey = canonicalKey,
          controllerLabel = sanitizedLabel,
          unlinkedEraseOnly = false,
          everEnrolled = true,
          deviceIdentity = if (current.controllerPublicKey != canonicalKey) null else current.deviceIdentity,
        )
        if (!writeStateLocked(context, updated, sealer)) {
          MutationResult.Failed("persistence_failed")
        } else if (!publishV1Revision(tx, updated)) {
          persistenceUncertain = true
          MutationResult.Failed("persistence_failed")
        } else {
          if (current.controllerPublicKey != canonicalKey) {
            RemoteRecoveryReconnectJob.cancel(context)
          }
          MutationResult.Updated(updated)
        }
      }
    }
  }

  fun setLockEnabled(
    context: Context,
    enabled: Boolean,
    passphraseReady: Boolean,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): MutationResult = synchronized(UnifiedPushLifecycle.monitor) {
    InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.CHANGE_PERMISSIONS) { tx ->
      if (enabled && !tx.legacyPairingAllowed) {
        return@transact MutationResult.Failed("legacy_pairing_disallowed")
      }
      if (InstallationRecovery.isEraseInFlight()) {
        return@transact MutationResult.Failed("erase_in_flight")
      }
      if (persistenceUncertain) {
        return@transact MutationResult.Failed("persistence_uncertain")
      }
      val current = when (val snap = readSnapshotLocked(context, sealer)) {
        is Snapshot.Loaded -> snap.state
        is Snapshot.Uninitialized -> newInitialState(expectedProduct)
        is Snapshot.Corrupt -> return@transact MutationResult.Failed("corrupt_state")
      }
      if (current.eraseFailedLocked) {
        return@transact MutationResult.Failed("erase_failed_locked")
      }
      if (current.pendingErase != null) {
        return@transact MutationResult.Failed("pending_erase_active")
      }
      if (enabled && current.unlinkedEraseOnly) {
        return@transact MutationResult.Failed("unlinked_erase_only")
      }
      if (enabled && current.controllerPublicKey == null) {
        return@transact MutationResult.Failed("controller_key_required")
      }
      if (enabled && !passphraseReady) {
        return@transact MutationResult.Failed("passphrase_required")
      }
      if (current.lockEnabled == enabled) {
        return@transact MutationResult.Updated(current)
      }
      val updated = current.copy(
        lockEnabled = enabled,
        enrollmentGeneration = nextGeneration(current.enrollmentGeneration),
        everEnrolled = true,
      )
      if (!writeStateLocked(context, updated, sealer)) {
        MutationResult.Failed("persistence_failed")
      } else if (!publishV1Revision(tx, updated)) {
        persistenceUncertain = true
        MutationResult.Failed("persistence_failed")
      } else {
        MutationResult.Updated(updated)
      }
    }
  }

  fun setEraseEnabled(
    context: Context,
    enabled: Boolean,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): MutationResult = synchronized(UnifiedPushLifecycle.monitor) {
    InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.CHANGE_PERMISSIONS) { tx ->
      if (enabled && !tx.legacyPairingAllowed) {
        return@transact MutationResult.Failed("legacy_pairing_disallowed")
      }
      if (InstallationRecovery.isEraseInFlight()) {
        return@transact MutationResult.Failed("erase_in_flight")
      }
      if (persistenceUncertain) {
        return@transact MutationResult.Failed("persistence_uncertain")
      }
      val current = when (val snap = readSnapshotLocked(context, sealer)) {
        is Snapshot.Loaded -> snap.state
        is Snapshot.Uninitialized -> newInitialState(expectedProduct)
        is Snapshot.Corrupt -> return@transact MutationResult.Failed("corrupt_state")
      }
      if (current.eraseFailedLocked) {
        return@transact MutationResult.Failed("erase_failed_locked")
      }
      if (current.pendingErase != null) {
        return@transact MutationResult.Failed("pending_erase_active")
      }
      if (enabled && current.controllerPublicKey == null) {
        return@transact MutationResult.Failed("controller_key_required")
      }
      if (current.eraseEnabled == enabled) {
        return@transact MutationResult.Updated(current)
      }
      val updated = current.copy(
        eraseEnabled = enabled,
        eraseAfterUnlinkConsented = if (!enabled) false else current.eraseAfterUnlinkConsented,
        unlinkedEraseOnly = if (!enabled) false else current.unlinkedEraseOnly,
        enrollmentGeneration = nextGeneration(current.enrollmentGeneration),
        everEnrolled = true,
      )
      if (!writeStateLocked(context, updated, sealer)) {
        MutationResult.Failed("persistence_failed")
      } else if (!publishV1Revision(tx, updated)) {
        persistenceUncertain = true
        MutationResult.Failed("persistence_failed")
      } else {
        if (!enabled) {
          RemoteRecoveryReconnectJob.cancel(context)
        }
        MutationResult.Updated(updated)
      }
    }
  }

  fun setEraseAfterUnlinkConsented(
    context: Context,
    consented: Boolean,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): MutationResult = synchronized(UnifiedPushLifecycle.monitor) {
    InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.CHANGE_PERMISSIONS) { tx ->
      if (consented && !tx.legacyPairingAllowed) {
        return@transact MutationResult.Failed("legacy_pairing_disallowed")
      }
      if (InstallationRecovery.isEraseInFlight()) {
        return@transact MutationResult.Failed("erase_in_flight")
      }
      if (persistenceUncertain) {
        return@transact MutationResult.Failed("persistence_uncertain")
      }
      val current = when (val snap = readSnapshotLocked(context, sealer)) {
        is Snapshot.Loaded -> snap.state
        is Snapshot.Uninitialized -> newInitialState(expectedProduct)
        is Snapshot.Corrupt -> return@transact MutationResult.Failed("corrupt_state")
      }
      if (current.eraseFailedLocked) {
        return@transact MutationResult.Failed("erase_failed_locked")
      }
      if (current.pendingErase != null) {
        return@transact MutationResult.Failed("pending_erase_active")
      }
      if (consented && current.controllerPublicKey == null) {
        return@transact MutationResult.Failed("controller_key_required")
      }
      if (consented && !current.eraseEnabled) {
        return@transact MutationResult.Failed("erase_required")
      }
      if (current.eraseAfterUnlinkConsented == consented) {
        return@transact MutationResult.Updated(current)
      }
      val revokingUnlinked = !consented && current.unlinkedEraseOnly
      val updated = current.copy(
        eraseAfterUnlinkConsented = consented,
        eraseEnabled = if (revokingUnlinked) false else current.eraseEnabled,
        unlinkedEraseOnly = if (!consented) false else current.unlinkedEraseOnly,
        enrollmentGeneration = nextGeneration(current.enrollmentGeneration),
        everEnrolled = true,
      )
      if (!writeStateLocked(context, updated, sealer)) {
        MutationResult.Failed("persistence_failed")
      } else if (!publishV1Revision(tx, updated)) {
        persistenceUncertain = true
        MutationResult.Failed("persistence_failed")
      } else {
        if (!consented) {
          RemoteRecoveryReconnectJob.cancel(context)
        } else if (updated.deviceIdentity != null && updated.eraseEnabled) {
          RemoteRecoveryReconnectJob.ensurePeriodicScheduled(context)
        }
        MutationResult.Updated(updated)
      }
    }
  }

  fun revokeGrants(
    context: Context,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): MutationResult = synchronized(UnifiedPushLifecycle.monitor) {
    revokeGrantsLocked(context, allowClearingPending = false, expectedProduct = expectedProduct, sealer = sealer)
  }

  /**
   * Explicit authenticated resolution that clears fenced pending-erase, corrupt, or failure-lock
   * state after the user authenticates locally on the device.
   */
  internal fun resolveFencedRecovery(
    context: Context,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): MutationResult = synchronized(UnifiedPushLifecycle.monitor) {
    if (InstallationRecovery.isEraseInFlight()) {
      return@synchronized MutationResult.Failed("erase_in_flight")
    }
    when (readSnapshotLocked(context, sealer)) {
      is Snapshot.Corrupt -> resetCorruptStateLocked(context, expectedProduct, sealer)
      else -> revokeGrantsLocked(context, allowClearingPending = true, expectedProduct = expectedProduct, sealer = sealer)
    }
  }

  private fun revokeGrantsLocked(
    context: Context,
    allowClearingPending: Boolean,
    expectedProduct: String,
    sealer: Sealer,
  ): MutationResult {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    val operation = if (allowClearingPending) InstallationRecovery.Operation.RESOLVE_FENCED else InstallationRecovery.Operation.REVOKE
    return InstallationRecovery.admission.transact(context, operation) { tx ->
      val authorized = if (allowClearingPending) tx.canResolveFencedRecovery else !tx.requiresRepair(InstallationRecovery.Source.V1)
      if (!authorized) {
        return@transact MutationResult.Failed("recovery_unavailable")
      }
      if (InstallationRecovery.isEraseInFlight()) {
        return@transact MutationResult.Failed("erase_in_flight")
      }
      val current = when (val snap = readSnapshotLocked(context, sealer)) {
        is Snapshot.Loaded -> snap.state
        is Snapshot.Uninitialized -> newInitialState(expectedProduct)
        is Snapshot.Corrupt -> return@transact MutationResult.Failed("corrupt_state")
      }
      if (!allowClearingPending && current.pendingErase != null) {
        return@transact MutationResult.Failed("pending_erase_active")
      }
      val updated = current.copy(
        lockEnabled = false,
        eraseEnabled = false,
        eraseAfterUnlinkConsented = false,
        unlinkedEraseOnly = false,
        eraseFailedLocked = false,
        enrollmentGeneration = nextGeneration(current.enrollmentGeneration),
        controllerPublicKey = null,
        controllerLabel = null,
        pendingErase = if (allowClearingPending) null else current.pendingErase,
        everEnrolled = true,
        deviceIdentity = null,
      )
      if (allowClearingPending && !tx.publishRecovery(InstallationRecovery.removalFence(InstallationRecovery.Source.V1))) {
        return@transact MutationResult.Failed("persistence_failed")
      }
      if (!writeStateLocked(context, updated, sealer)) {
        MutationResult.Failed("persistence_failed")
      } else if (!publishV1Revision(tx, updated)) {
        persistenceUncertain = true
        MutationResult.Failed("persistence_failed")
      } else {
        RemoteRecoveryReconnectJob.cancel(context)
        MutationResult.Updated(updated)
      }
    }
  }

  /** All settings and startup callers use this hook. Update both protocols in lock order. */
  @JvmStatic
  fun onPassphraseLockDisabled(context: Context): Boolean = InstallationRecovery.onPassphraseLockDisabled(context)

  internal fun onPassphraseLockDisabled(
    context: Context,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    onPassphraseLockDisabledOutcomeLocked(context, expectedProduct, sealer) == HookOutcome.Updated
  }

  internal fun onPassphraseLockDisabledOutcomeLocked(
    context: Context,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): HookOutcome {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.CHANGE_PERMISSIONS) { tx ->
      if (persistenceUncertain) return@transact HookOutcome.Failed("persistence_uncertain")
      val current = when (val snap = readSnapshotLocked(context, sealer)) {
        is Snapshot.Uninitialized -> return@transact HookOutcome.NoChange
        is Snapshot.Corrupt -> return@transact HookOutcome.Failed("corrupt_state")
        is Snapshot.Loaded -> snap.state
      }
      if (!current.lockEnabled) return@transact HookOutcome.NoChange
      // Never bump enrollmentGeneration while an accepted erase is pending (that would invalidate it).
      if (current.pendingErase != null) return@transact HookOutcome.Failed("pending_erase_active")
      val updated = current.copy(
        lockEnabled = false,
        product = current.product.ifEmpty { expectedProduct },
        enrollmentGeneration = nextGeneration(current.enrollmentGeneration),
      )
      if (!writeStateLocked(context, updated, sealer)) {
        HookOutcome.Failed("persistence_failed")
      } else if (!publishV1Revision(tx, updated)) {
        persistenceUncertain = true
        HookOutcome.Failed("persistence_failed")
      } else {
        HookOutcome.Updated
      }
    }
  }

  @JvmStatic
  fun onAccountUnlinked(context: Context) {
    onAccountUnlinked(context, System.currentTimeMillis() / 1000L, RemoteRecoveryProtocol.expectedProduct(), KeyStoreSealer)
  }

  internal fun onAccountUnlinked(
    context: Context,
    now: Long,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    onAccountUnlinkedOutcomeLocked(context, now, expectedProduct, sealer) == HookOutcome.Updated
  }

  internal fun onAccountUnlinkedOutcomeLocked(
    context: Context,
    now: Long,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): HookOutcome {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.REVOKE) { tx ->
      if (persistenceUncertain) return@transact HookOutcome.Failed("persistence_uncertain")
      val current = when (val snap = readSnapshotLocked(context, sealer)) {
        is Snapshot.Uninitialized -> return@transact HookOutcome.NoChange
        is Snapshot.Corrupt -> return@transact HookOutcome.Failed("corrupt_state")
        is Snapshot.Loaded -> snap.state
      }
      if (current.eraseEnabled && current.eraseAfterUnlinkConsented && current.controllerPublicKey != null && !current.eraseFailedLocked) {
        if (current.pendingErase != null) {
          val existingRev = tx.currentRevision(InstallationRecovery.Source.V1)
          if (existingRev == null ||
            existingRev.status != InstallationRecovery.RecoveryStatus.PENDING ||
            existingRev.pendingRef != current.pendingErase.commandId ||
            existingRev.id != revisionId(current)
          ) {
            return@transact HookOutcome.Failed("unpublished_pending_erase")
          }
        }
        val retainedReplay = current.replayIds.filter { it.expiresAt == 0L || it.expiresAt + REPLAY_GRACE_SECONDS > now || it.commandId == current.pendingErase?.commandId }
        val nextClockHighWater = if (now > 0L) maxOf(current.clockHighWater, now) else current.clockHighWater
        val updated = current.copy(
          lockEnabled = false,
          eraseEnabled = true,
          eraseAfterUnlinkConsented = true,
          unlinkedEraseOnly = true,
          product = current.product.ifEmpty { expectedProduct },
          replayIds = retainedReplay,
          clockHighWater = nextClockHighWater,
          pendingErase = current.pendingErase,
        )
        return@transact if (writeStateLocked(context, updated, sealer) && publishV1Revision(tx, updated)) {
          HookOutcome.Updated
        } else {
          persistenceUncertain = true
          HookOutcome.Failed("persistence_failed")
        }
      }
      if (current.pendingErase != null) {
        return@transact HookOutcome.Failed("pending_erase_active")
      }
      revokeAllOutcomeLocked(context, current, expectedProduct, sealer, tx)
    }
  }

  /**
   * Generates a new installation-local [RemoteRecoveryIdentity] bound to the exact
   * `(accountId, receiverId, origin)` and stores its private state strictly inside the
   * Keystore-sealed prefs JSON. Replaces any prior identity and bumps `enrollmentGeneration`.
   */
  fun enrollDeviceIdentity(
    context: Context,
    accountId: String,
    receiverId: String,
    origin: String,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): Pair<RemoteRecoveryIdentity, State>? {
    val identity = try {
      RemoteRecoveryIdentity.generate(accountId.trim(), receiverId.trim(), origin.trim())
    } catch (_: Throwable) {
      return null
    }
    return synchronized(UnifiedPushLifecycle.monitor) {
      InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.PAIR) { tx ->
        if (UnifiedPushLifecycle.isTransitionInProgressLocked() || !tx.legacyPairingAllowed || persistenceUncertain || InstallationRecovery.isEraseInFlight()) {
          return@transact null
        }
        val current = when (val snap = readSnapshotLocked(context, sealer)) {
          is Snapshot.Loaded -> snap.state
          is Snapshot.Uninitialized -> newInitialState(expectedProduct)
          is Snapshot.Corrupt -> return@transact null
        }
        if (current.eraseFailedLocked || current.controllerPublicKey == null || current.pendingErase != null) {
          return@transact null
        }
        val updated = current.copy(
          deviceIdentity = identity.toSealedState(),
          enrollmentGeneration = if (current.deviceIdentity != null) nextGeneration(current.enrollmentGeneration) else current.enrollmentGeneration,
          everEnrolled = true,
        )
        if (!writeStateLocked(context, updated, sealer) || !publishV1Revision(tx, updated)) {
          persistenceUncertain = true
          null
        } else {
          if (updated.eraseEnabled && updated.eraseAfterUnlinkConsented) {
            RemoteRecoveryReconnectJob.schedule(context)
          }
          identity to updated
        }
      }
    }
  }

  fun restoreDeviceIdentity(state: State): RemoteRecoveryIdentity? {
    val node = state.deviceIdentity ?: return null
    return try {
      RemoteRecoveryIdentity.restore(node)
    } catch (_: Throwable) {
      null
    }
  }

  /**
   * Exports the public-only signed `remote-control/v1` receipt JSON for out-of-band
   * fingerprint verification and import into Collie Pack. Never exports private key material.
   */
  fun exportSignedReceipt(
    context: Context,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): String? = synchronized(UnifiedPushLifecycle.monitor) {
    val state = (readSnapshotLocked(context, sealer) as? Snapshot.Loaded)?.state ?: return@synchronized null
    if (state.product != expectedProduct || state.eraseFailedLocked) return@synchronized null
    val controllerKey = state.controllerPublicKey ?: return@synchronized null
    if (!state.lockEnabled && !state.eraseEnabled) return@synchronized null
    val identity = restoreDeviceIdentity(state) ?: return@synchronized null
    try {
      identity.receipt(
        product = state.product,
        installationId = state.installationId,
        generation = state.enrollmentGeneration,
        controllerPublicKey = controllerKey,
        eraseAllowed = state.eraseEnabled,
        eraseAfterUnlinkConsented = state.eraseAfterUnlinkConsented,
      )
    } catch (_: Throwable) {
      null
    }
  }

  @JvmStatic
  fun onUnauthorizedChanging(previous: Boolean, unauthorized: Boolean) {
    if (!org.thoughtcrime.securesms.flags.CollieFlags.remoteRecovery || !org.thoughtcrime.securesms.dependencies.AppDependencies.isInitialized) {
      return
    }
    val context = org.thoughtcrime.securesms.dependencies.AppDependencies.application
    when {
      !previous && unauthorized -> onAccountUnlinked(context)
      previous && !unauthorized -> onAccountOrReceiverReset(context)
    }
  }

  fun isPaired(context: Context): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    if (persistenceUncertain) return@synchronized true
    when (val snap = readSnapshotLocked(context, KeyStoreSealer)) {
      is Snapshot.Loaded -> snap.state.controllerPublicKey != null || snap.state.pendingErase != null || snap.state.eraseFailedLocked
      is Snapshot.Corrupt -> true
      is Snapshot.Uninitialized -> false
    }
  }

  /**
   * The phone is paired the newer way, so the old enrollment must not accept anything any more.
   * Never silently deletes corrupt or uncertain state (which could conceal a pending command);
   * returns false so explicit authenticated resolution is required.
   */
  fun removeAfterReplacement(context: Context, sealer: Sealer = KeyStoreSealer): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    if (persistenceUncertain || InstallationRecovery.isEraseInFlight()) return@synchronized false
    when (val snap = readSnapshotLocked(context, sealer)) {
      is Snapshot.Uninitialized -> true
      is Snapshot.Loaded -> {
        if (snap.state.pendingErase != null || snap.state.eraseFailedLocked) return@synchronized false
        snap.state.controllerPublicKey == null || revokeGrantsLocked(context, allowClearingPending = false, expectedProduct = snap.state.product, sealer = sealer) is MutationResult.Updated
      }
      is Snapshot.Corrupt -> false
    }
  }

  @JvmStatic
  fun onIdentityChanging() {
    if (!org.thoughtcrime.securesms.flags.CollieFlags.remoteRecovery || !org.thoughtcrime.securesms.dependencies.AppDependencies.isInitialized) {
      return
    }
    onAccountOrReceiverReset(org.thoughtcrime.securesms.dependencies.AppDependencies.application)
  }

  @JvmStatic
  fun onRegistrationChanging(previous: Boolean, registered: Boolean, isAciChanged: Boolean) {
    if (!org.thoughtcrime.securesms.flags.CollieFlags.remoteRecovery || !org.thoughtcrime.securesms.dependencies.AppDependencies.isInitialized) {
      return
    }
    val context = org.thoughtcrime.securesms.dependencies.AppDependencies.application
    when {
      isAciChanged || (registered && !previous) -> onAccountOrReceiverReset(context)
      previous && !registered -> onAccountUnlinked(context)
    }
  }

  @JvmStatic
  fun onAccountOrReceiverReset(context: Context) {
    onAccountOrReceiverReset(context, RemoteRecoveryProtocol.expectedProduct(), KeyStoreSealer)
  }

  private fun clearSealedStateFailClosedLocked(context: Context): Boolean {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    val removed = try {
      context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .remove(KEY_SEALED_STATE)
        .commit()
    } catch (t: Throwable) {
      Log.w(TAG, "Unable to remove sealed recovery key via SharedPreferences.", t)
      false
    }
    val cleared = (removed && !hasSealedState(context)) || try {
      context.deleteSharedPreferences(PREFS_NAME) && !hasSealedState(context)
    } catch (t: Throwable) {
      Log.w(TAG, "Unable to delete dedicated recovery SharedPreferences file.", t)
      false
    }
    if (!cleared) {
      persistenceUncertain = true
      Log.e(TAG, "Failed to invalidate dedicated recovery preferences file; failing closed.")
      RemoteRecoveryReconnectJob.cancel(context)
      throw IllegalStateException("Unable to clear remote recovery authority during account reset.")
    }
    persistenceUncertain = false
    RemoteRecoveryReconnectJob.cancel(context)
    return true
  }

  internal fun onAccountOrReceiverReset(
    context: Context,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    onAccountOrReceiverResetOutcomeLocked(context, expectedProduct, sealer) == HookOutcome.Updated
  }

  internal fun onAccountOrReceiverResetOutcomeLocked(
    context: Context,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): HookOutcome {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.REVOKE) { tx ->
      if (InstallationRecovery.isEraseInFlight()) {
        return@transact HookOutcome.Failed("erase_in_flight")
      }
      if (persistenceUncertain) {
        // Prior persistence failed: do not silently delete potentially pending authority.
        return@transact HookOutcome.Failed("persistence_uncertain")
      }
      val snap = readSnapshotLocked(context, sealer)
      val current = when (snap) {
        is Snapshot.Loaded -> snap.state
        is Snapshot.Uninitialized -> {
          RemoteRecoveryReconnectJob.cancel(context)
          return@transact HookOutcome.NoChange
        }
        is Snapshot.Corrupt -> {
          // A transient Keystore failure could conceal an accepted pending erase.
          // Fail closed without silent deletion; require explicit authenticated resolution.
          return@transact HookOutcome.Failed("corrupt_state")
        }
      }
      if (current.pendingErase != null) {
        return@transact HookOutcome.Failed("pending_erase_active")
      }
      revokeAllOutcomeLocked(context, current, expectedProduct, sealer, tx)
    }
  }

  private fun revokeAllOutcomeLocked(
    context: Context,
    current: State,
    expectedProduct: String,
    sealer: Sealer,
    tx: InstallationRecovery.Transaction,
  ): HookOutcome {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    if (!persistenceUncertain && !current.enabled && current.controllerPublicKey == null && current.pendingErase == null &&
      !current.unlinkedEraseOnly && !current.eraseAfterUnlinkConsented && !current.eraseFailedLocked
    ) {
      return HookOutcome.NoChange
    }
    val updated = current.copy(
      lockEnabled = false,
      eraseEnabled = false,
      eraseAfterUnlinkConsented = false,
      unlinkedEraseOnly = false,
      eraseFailedLocked = false,
      product = expectedProduct,
      enrollmentGeneration = nextGeneration(current.enrollmentGeneration),
      controllerPublicKey = null,
      controllerLabel = null,
      everEnrolled = true,
      deviceIdentity = null,
    )
    val ok = writeStateLocked(context, updated, sealer)
    if (!ok) {
      return try {
        clearSealedStateFailClosedLocked(context)
        if (!publishClearedV1Revision(tx)) {
          persistenceUncertain = true
          HookOutcome.Failed("persistence_failed")
        } else {
          HookOutcome.Cleared
        }
      } catch (_: IllegalStateException) {
        HookOutcome.Failed("clear_failed")
      }
    }
    if (!publishV1Revision(tx, updated)) {
      persistenceUncertain = true
      return HookOutcome.Failed("persistence_failed")
    }
    RemoteRecoveryReconnectJob.cancel(context)
    return HookOutcome.Updated
  }

  private fun resetCorruptStateLocked(
    context: Context,
    expectedProduct: String,
    sealer: Sealer,
  ): MutationResult {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RESOLVE_FENCED) { tx ->
      if (!tx.canResolveFencedRecovery) {
        return@transact MutationResult.Failed("recovery_unavailable")
      }
      if (InstallationRecovery.isEraseInFlight()) {
        return@transact MutationResult.Failed("erase_in_flight")
      }
      val fresh = newInitialState(expectedProduct)
      if (!tx.publishRecovery(InstallationRecovery.removalFence(InstallationRecovery.Source.V1)) ||
        !writeStateLocked(context, fresh, sealer) || !publishV1Revision(tx, fresh)
      ) {
        persistenceUncertain = true
        MutationResult.Failed("persistence_failed")
      } else {
        RemoteRecoveryReconnectJob.cancel(context)
        MutationResult.Updated(fresh)
      }
    }
  }

  /**
   * Validates, checks clock high-water and replay protection, and commits durable state BEFORE
   * returning an authorized [CommandDecision].
   */
  fun evaluateAndCommitCommand(
    context: Context,
    payloadBytes: ByteArray,
    now: Long,
    passphraseReady: Boolean,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): CommandDecision = synchronized(UnifiedPushLifecycle.monitor) {
    evaluateAndCommitCommandLocked(
      context = context,
      payloadBytes = payloadBytes,
      now = now,
      passphraseReady = passphraseReady,
      expectedProduct = expectedProduct,
      sealer = sealer,
    )
  }

  internal fun evaluateAndCommitCommandLocked(
    context: Context,
    payloadBytes: ByteArray,
    now: Long,
    passphraseReady: Boolean,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): CommandDecision {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.ACCEPT_COMMAND) { tx ->
      if (persistenceUncertain) {
        return@transact CommandDecision.Rejected("persistence_uncertain")
      }
      val state = when (val snap = readSnapshotLocked(context, sealer)) {
        is Snapshot.Loaded -> snap.state
        is Snapshot.Uninitialized -> return@transact CommandDecision.Rejected("not_enrolled")
        is Snapshot.Corrupt -> return@transact CommandDecision.Rejected("corrupt_state")
      }

      if (state.eraseFailedLocked) {
        return@transact CommandDecision.Rejected("erase_failed_locked")
      }
      if (state.product != expectedProduct) {
        return@transact CommandDecision.Rejected("product_mismatch")
      }
      val pubKeyB64 = state.controllerPublicKey ?: return@transact CommandDecision.Rejected("not_enrolled")
      val pubKeyBytes = RemoteRecoveryProtocol.parseCanonicalPublicKey(pubKeyB64)
        ?: return@transact CommandDecision.Rejected("invalid_controller_key")

      val verified = when (
        val res = RemoteRecoveryProtocol.parseAndVerify(
          payloadBytes = payloadBytes,
          publicKeyBytes = pubKeyBytes,
          expectedProduct = state.product,
          expectedInstallationId = state.installationId,
          expectedGeneration = state.enrollmentGeneration,
          now = now,
        )
      ) {
        is RemoteRecoveryProtocol.VerifyResult.Verified -> res
        is RemoteRecoveryProtocol.VerifyResult.Rejected -> return@transact CommandDecision.Rejected(res.errorCode)
      }

      val cmd = verified.command
      if (!tx.authorizesCommand(InstallationRecovery.Source.V1, v1Revision(state))) {
        return@transact CommandDecision.Rejected("recovery_unavailable")
      }
      when (cmd.action) {
        RemoteRecoveryProtocol.Action.LOCK -> {
          if (state.unlinkedEraseOnly) {
            return@transact CommandDecision.Rejected("unlinked_erase_only")
          }
          if (!passphraseReady) {
            // Never bump enrollmentGeneration while an accepted erase is pending.
            if (state.lockEnabled && state.pendingErase == null) {
              val revoked = state.copy(
                lockEnabled = false,
                enrollmentGeneration = nextGeneration(state.enrollmentGeneration),
              )
              if (!writeStateLocked(context, revoked, sealer) || !publishV1Revision(tx, revoked)) {
                persistenceUncertain = true
                return@transact CommandDecision.Rejected("persistence_failed")
              }
            }
            return@transact CommandDecision.Rejected("passphrase_lock_disabled")
          }
          if (!state.lockEnabled) {
            return@transact CommandDecision.Rejected("lock_not_enabled")
          }
        }
        RemoteRecoveryProtocol.Action.ERASE -> {
          if (InstallationRecovery.isEraseInFlight()) {
            return@transact CommandDecision.Rejected("erase_in_flight")
          }
          if (state.pendingErase != null) {
            return@transact CommandDecision.Rejected("pending_erase_active")
          }
          if (!state.eraseEnabled) {
            return@transact CommandDecision.Rejected("erase_not_enabled")
          }
          if (cmd.deliveryMode == RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT && !state.eraseAfterUnlinkConsented) {
            return@transact CommandDecision.Rejected("until_reconnect_requires_consent")
          }
        }
      }

      if (state.clockHighWater > now + CLOCK_TOLERANCE_SECONDS) {
        return@transact CommandDecision.Rejected("clock_rollback")
      }

      val retained = state.replayIds.filter {
        it.expiresAt == 0L || it.expiresAt + REPLAY_GRACE_SECONDS > now || it.commandId == state.pendingErase?.commandId
      }
      if (retained.any { it.commandId == cmd.commandId }) {
        return@transact CommandDecision.Rejected("replay")
      }
      if (retained.size >= MAX_REPLAY_RECORDS) {
        return@transact CommandDecision.Rejected("replay_capacity")
      }

      val nextClockHighWater = maxOf(state.clockHighWater, now)
      val updatedReplay = retained + ReplayEntry(cmd.commandId, cmd.expiresAt)

      when (cmd.action) {
        RemoteRecoveryProtocol.Action.LOCK -> {
          val nextState = state.copy(
            replayIds = updatedReplay,
            clockHighWater = nextClockHighWater,
          )
          if (!writeStateLocked(context, nextState, sealer)) {
            CommandDecision.Rejected("persistence_failed")
          } else {
            CommandDecision.ExecuteLock(cmd, nextState)
          }
        }
        RemoteRecoveryProtocol.Action.ERASE -> {
          // Re-verify immediately before persisting pendingErase.
          val recheck = RemoteRecoveryProtocol.parseAndVerify(
            payloadBytes = verified.unpaddedWrapperJson.toByteArray(Charsets.UTF_8),
            publicKeyBytes = pubKeyBytes,
            expectedProduct = state.product,
            expectedInstallationId = state.installationId,
            expectedGeneration = state.enrollmentGeneration,
            now = now,
          )
          if (recheck !is RemoteRecoveryProtocol.VerifyResult.Verified ||
            recheck.command.action != RemoteRecoveryProtocol.Action.ERASE ||
            recheck.command.commandId != cmd.commandId ||
            recheck.command.deliveryMode != cmd.deliveryMode
          ) {
            return@transact CommandDecision.Rejected("recheck_failed")
          }
          val pending = PendingErase(
            envelopeJson = verified.unpaddedWrapperJson,
            commandId = cmd.commandId,
            installationId = state.installationId,
            enrollmentGeneration = state.enrollmentGeneration,
            expiresAt = cmd.expiresAt,
            attempts = 0,
          )
          val nextState = state.copy(
            replayIds = updatedReplay,
            clockHighWater = nextClockHighWater,
            pendingErase = pending,
          )
          if (!writeStateLocked(context, nextState, sealer) || !publishV1Revision(tx, nextState)) {
            persistenceUncertain = true
            CommandDecision.Rejected("persistence_failed")
          } else {
            CommandDecision.ExecuteErase(cmd, pending, nextState)
          }
        }
      }
    }
  }

  /**
   * Revalidates a persisted [PendingErase] against the stored installation, generation, opt-in,
   * clock high-water mark, replay log membership, expiry, and cryptographic Ed25519 signature.
   * Never authorizes erasure from a bare boolean flag; invalid or expired commands remain fenced
   * pending explicit authenticated resolution rather than being silently cancelled.
   */
  fun revalidatePendingErase(
    context: Context,
    now: Long,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): PendingErase? = synchronized(UnifiedPushLifecycle.monitor) {
    (revalidatePendingEraseResultLocked(context, now, expectedProduct, sealer) as? RevalidationResult.Valid)?.pending
  }

  internal fun revalidatePendingEraseLocked(
    context: Context,
    now: Long,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
  ): PendingErase? =
    (revalidatePendingEraseResultLocked(context, now, expectedProduct, sealer) as? RevalidationResult.Valid)?.pending

  internal fun revalidatePendingEraseResultLocked(
    context: Context,
    now: Long,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
    tx: InstallationRecovery.Transaction? = null,
    importOnStartup: Boolean = false,
  ): RevalidationResult {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    if (tx == null) {
      return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RETRY_PENDING) {
        revalidatePendingEraseResultLocked(context, now, expectedProduct, sealer, it)
      }
    }
    if (persistenceUncertain) return RevalidationResult.PersistenceFailed
    val state = when (val snap = readSnapshotLocked(context, sealer)) {
      is Snapshot.Uninitialized -> return RevalidationResult.Absent
      is Snapshot.Corrupt -> return RevalidationResult.Invalid("corrupt_state")
      is Snapshot.Loaded -> snap.state
    }
    val pending = state.pendingErase ?: return RevalidationResult.Absent

    val publishedRev = tx.currentRevision(InstallationRecovery.Source.V1)
    val importLegacy = importOnStartup && !pending.requiresRevision && publishedRev == null && tx.canImportLegacyV1
    val expected = v1Revision(state)
    if (!importLegacy && (publishedRev != expected || !tx.authorizesCommand(InstallationRecovery.Source.V1, expected))) {
      return RevalidationResult.Invalid("revision_not_published")
    }

    if (state.eraseFailedLocked) return RevalidationResult.Invalid("erase_failed_locked")
    if (pending.attempts >= MAX_ERASE_ATTEMPTS) {
      return if (writeStateLocked(context, state.copy(pendingErase = null, eraseFailedLocked = true), sealer)) {
        RevalidationResult.Exhausted
      } else {
        RevalidationResult.PersistenceFailed
      }
    }
    if (!state.eraseEnabled) return RevalidationResult.Invalid("erase_not_enabled")
    if (state.product != expectedProduct) return RevalidationResult.Invalid("product_mismatch")
    val pubKeyB64 = state.controllerPublicKey ?: return RevalidationResult.Invalid("not_enrolled")
    val pubKeyBytes = RemoteRecoveryProtocol.parseCanonicalPublicKey(pubKeyB64) ?: return RevalidationResult.Invalid("invalid_controller_key")
    if (pending.installationId != state.installationId) return RevalidationResult.Invalid("installation_mismatch")
    if (pending.enrollmentGeneration != state.enrollmentGeneration) return RevalidationResult.Invalid("generation_mismatch")
    if (pending.expiresAt != 0L && now >= pending.expiresAt) return RevalidationResult.Invalid("expired")
    if (state.clockHighWater > now + CLOCK_TOLERANCE_SECONDS) return RevalidationResult.Invalid("clock_rollback")
    if (state.replayIds.none { it.commandId == pending.commandId }) return RevalidationResult.Invalid("missing_replay_membership")

    val verified = RemoteRecoveryProtocol.parseAndVerify(
      payloadBytes = pending.envelopeJson.toByteArray(Charsets.UTF_8),
      publicKeyBytes = pubKeyBytes,
      expectedProduct = state.product,
      expectedInstallationId = state.installationId,
      expectedGeneration = state.enrollmentGeneration,
      now = now,
    )
    if (verified !is RemoteRecoveryProtocol.VerifyResult.Verified) {
      return RevalidationResult.Invalid((verified as RemoteRecoveryProtocol.VerifyResult.Rejected).errorCode)
    }
    val cmd = verified.command
    if (cmd.action != RemoteRecoveryProtocol.Action.ERASE ||
      (cmd.deliveryMode == RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT && !state.eraseAfterUnlinkConsented) ||
      cmd.commandId != pending.commandId ||
      cmd.installationId != pending.installationId ||
      cmd.enrollmentGeneration != pending.enrollmentGeneration ||
      cmd.expiresAt != pending.expiresAt ||
      (pending.expiresAt == 0L && cmd.deliveryMode != RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT) ||
      (pending.expiresAt != 0L && cmd.deliveryMode != RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL)
    ) {
      return RevalidationResult.Invalid("envelope_mismatch")
    }
    if (importLegacy) {
      // Only startup can get here, after the live receiver and account scope check. Do
      // not synthesize a revision from a preference until its signed envelope is verified.
      if (!tx.publishRecovery(expected) || tx.currentRevision(InstallationRecovery.Source.V1) != expected ||
        !tx.authorizesCommand(InstallationRecovery.Source.V1, expected)
      ) return RevalidationResult.PersistenceFailed
      val imported = pending.copy(requiresRevision = true)
      if (!writeStateLocked(context, state.copy(pendingErase = imported), sealer)) return RevalidationResult.PersistenceFailed
      return RevalidationResult.Valid(imported)
    }
    return RevalidationResult.Valid(pending)
  }

  internal fun beginEraseAttemptLocked(
    context: Context,
    now: Long,
    maxAttempts: Int = MAX_ERASE_ATTEMPTS,
    expectedProduct: String = RemoteRecoveryProtocol.expectedProduct(),
    sealer: Sealer = KeyStoreSealer,
    tx: InstallationRecovery.Transaction? = null,
  ): PendingErase? {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    val validated = (revalidatePendingEraseResultLocked(context, now, expectedProduct, sealer, tx) as? RevalidationResult.Valid)?.pending
      ?: return null
    val state = (readSnapshotLocked(context, sealer) as? Snapshot.Loaded)?.state ?: return null
    if (validated.attempts >= maxAttempts) {
      writeStateLocked(context, state.copy(pendingErase = null, eraseFailedLocked = true), sealer)
      return null
    }
    val updatedPending = validated.copy(attempts = validated.attempts + 1)
    if (!writeStateLocked(context, state.copy(pendingErase = updatedPending), sealer)) {
      return null
    }
    return updatedPending
  }

  internal fun markEraseFailedAfterAttemptLocked(
    context: Context,
    failedPending: PendingErase,
    maxAttempts: Int = MAX_ERASE_ATTEMPTS,
    sealer: Sealer = KeyStoreSealer,
  ): AttemptFailureResult {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    val state = (readSnapshotLocked(context, sealer) as? Snapshot.Loaded)?.state
      ?: return AttemptFailureResult.PERSISTENCE_FAILED
    val currentPending = state.pendingErase
    if (currentPending == null ||
      currentPending.commandId != failedPending.commandId ||
      currentPending.attempts != failedPending.attempts
    ) {
      return AttemptFailureResult.PERSISTENCE_FAILED
    }
    if (failedPending.attempts < maxAttempts) return AttemptFailureResult.RETRY_REMAINING
    val saved = writeStateLocked(
      context,
      state.copy(
        pendingErase = null,
        eraseFailedLocked = true,
      ),
      sealer,
    )
    return if (saved) AttemptFailureResult.LOCKED_OUT else AttemptFailureResult.PERSISTENCE_FAILED
  }

  @VisibleForTesting
  internal fun overwriteStateForTest(
    context: Context,
    state: State,
    sealer: Sealer = KeyStoreSealer,
  ): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    val ok = writeStateLocked(context, state, sealer)
    if (ok) {
      InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
        publishV1Revision(tx, state)
      }
    }
    ok
  }

  @VisibleForTesting
  internal fun overwriteRawSealedJsonForTest(
    context: Context,
    rawJson: String,
    sealer: Sealer = KeyStoreSealer,
  ): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    val sealed = sealer.seal(rawJson.toByteArray(Charsets.UTF_8))
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString(KEY_SEALED_STATE, sealed)
      .commit()
  }

  private fun newInitialState(expectedProduct: String): State = State(
    lockEnabled = false,
    eraseEnabled = false,
    product = expectedProduct,
    installationId = RemoteRecoveryProtocol.newUuidV4(),
    enrollmentGeneration = 1L,
    controllerPublicKey = null,
    controllerLabel = null,
    replayIds = emptyList(),
    clockHighWater = 0L,
    pendingErase = null,
    everEnrolled = false,
  )

  private fun nextGeneration(current: Long): Long {
    check(current in 1L until Long.MAX_VALUE) { "Enrollment generation exhausted" }
    return current + 1L
  }

  private fun sanitizeLabel(label: String?): String? {
    val trimmed = label?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val ascii = trimmed.map { if (it in ' '..'~') it else '-' }.joinToString("").take(64).trim()
    return ascii.ifEmpty { null }
  }

  private fun revisionId(state: State): String =
    "v1:${state.installationId}:${state.enrollmentGeneration}:${state.pendingErase?.commandId ?: "none"}"

  private fun v1Revision(state: State): InstallationRecovery.ProtectedRevision =
    InstallationRecovery.ProtectedRevision(
      source = InstallationRecovery.Source.V1,
      id = revisionId(state),
      status = statusForState(state),
      pendingRef = state.pendingErase?.commandId,
    )

  private fun publishV1Revision(tx: InstallationRecovery.Transaction, state: State): Boolean =
    tx.publishRecovery(v1Revision(state))

  private fun publishClearedV1Revision(tx: InstallationRecovery.Transaction): Boolean =
    tx.publishRecovery(
      InstallationRecovery.ProtectedRevision(
        source = InstallationRecovery.Source.V1,
        id = "v1:cleared:${System.currentTimeMillis() / 1000L}",
        status = InstallationRecovery.RecoveryStatus.CLEAR,
      ),
    )

  private fun statusForState(state: State): InstallationRecovery.RecoveryStatus = when {
    state.eraseFailedLocked -> InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED
    state.pendingErase != null -> InstallationRecovery.RecoveryStatus.PENDING
    state.controllerPublicKey != null || state.enabled || state.eraseAfterUnlinkConsented ||
      state.unlinkedEraseOnly || state.deviceIdentity != null -> InstallationRecovery.RecoveryStatus.PAIRED
    else -> InstallationRecovery.RecoveryStatus.CLEAR
  }

  private fun readSnapshotLocked(context: Context, sealer: Sealer): Snapshot {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    return try {
      val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      if (!prefs.contains(KEY_SEALED_STATE)) return Snapshot.Uninitialized
      val sealed = prefs.getString(KEY_SEALED_STATE, null) ?: return Snapshot.Corrupt
      val plaintext = sealer.unseal(sealed)
      val state = parseStateJson(String(plaintext, Charsets.UTF_8)) ?: return Snapshot.Corrupt
      Snapshot.Loaded(state)
    } catch (e: Throwable) {
      Log.w(TAG, "Unable to read sealed remote recovery state; failing closed.", e)
      Snapshot.Corrupt
    }
  }

  private fun writeStateLocked(context: Context, state: State, sealer: Sealer): Boolean {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    return try {
      val json = serializeStateJson(state)
      val sealed = sealer.seal(json.toByteArray(Charsets.UTF_8))
      val committed = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_SEALED_STATE, sealed)
        .commit()
      persistenceUncertain = !committed
      committed
    } catch (e: Throwable) {
      persistenceUncertain = true
      Log.w(TAG, "Unable to persist sealed remote recovery state.", e)
      false
    }
  }

  private fun serializeStateJson(state: State): String {
    val root = mapper.createObjectNode()
    root.put("version", 1)
    root.put("enabled", state.enabled)
    root.put("lock_enabled", state.lockEnabled)
    root.put("erase_enabled", state.eraseEnabled)
    root.put("product", state.product)
    root.put("installation_id", state.installationId)
    root.put("enrollment_generation", state.enrollmentGeneration)
    if (state.controllerPublicKey != null) root.put("controller_public_key", state.controllerPublicKey) else root.putNull("controller_public_key")
    if (state.controllerLabel != null) root.put("controller_label", state.controllerLabel) else root.putNull("controller_label")
    root.put("clock_high_water", state.clockHighWater)
    root.put("ever_enrolled", state.everEnrolled)
    root.put("erase_after_unlink_consented", state.eraseAfterUnlinkConsented)
    root.put("unlinked_erase_only", state.unlinkedEraseOnly)
    root.put("erase_failed_locked", state.eraseFailedLocked)
    if (state.deviceIdentity != null) root.set<JsonNode>("device_identity", state.deviceIdentity) else root.putNull("device_identity")

    val replayArray = mapper.createArrayNode()
    for (entry in state.replayIds) {
      val item = mapper.createArrayNode()
      item.add(entry.commandId)
      item.add(entry.expiresAt)
      replayArray.add(item)
    }
    root.set<JsonNode>("replay_ids", replayArray)

    if (state.pendingErase != null) {
      val pe = mapper.createObjectNode()
      pe.put("envelope_json", state.pendingErase.envelopeJson)
      pe.put("command_id", state.pendingErase.commandId)
      pe.put("installation_id", state.pendingErase.installationId)
      pe.put("enrollment_generation", state.pendingErase.enrollmentGeneration)
      pe.put("expires_at", state.pendingErase.expiresAt)
      pe.put("attempts", state.pendingErase.attempts)
      if (state.pendingErase.requiresRevision) pe.put("requires_revision", true)
      root.set<JsonNode>("pending_erase", pe)
    } else {
      root.putNull("pending_erase")
    }
    return mapper.writeValueAsString(root)
  }

  private fun parseStateJson(text: String): State? {
    return try {
      mapper.factory.createParser(text).use { parser ->
        val root = mapper.readTree<JsonNode>(parser) ?: return null
        if (parser.nextToken() != null || !root.isObject) return null
        val versionNode = root["version"] ?: return null
        if (!versionNode.isIntegralNumber || !versionNode.canConvertToInt() || versionNode.asInt() != 1) return null

        val lockEnabled = root["lock_enabled"]?.takeIf { it.isBoolean }?.asBoolean() ?: return null
        val eraseEnabled = root["erase_enabled"]?.takeIf { it.isBoolean }?.asBoolean() ?: return null
        val product = root["product"]?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() } ?: return null
        val installationId = root["installation_id"]?.takeIf { it.isTextual }?.asText()
          ?.takeIf { RemoteRecoveryProtocol.isValidUuidV4(it) } ?: return null
        val genNode = root["enrollment_generation"] ?: return null
        if (!genNode.isIntegralNumber || !genNode.canConvertToLong()) return null
        val generation = genNode.asLong().takeIf { it >= 1L } ?: return null

        val keyNode = root["controller_public_key"] ?: return null
        val controllerPublicKey = when {
          keyNode.isNull -> null
          keyNode.isTextual -> {
            val k = keyNode.asText()
            val raw = RemoteRecoveryProtocol.decodeCanonicalBase64Url(k) ?: return null
            if (raw.size != 32 || raw.all { it == 0.toByte() }) return null
            k
          }
          else -> return null
        }

        val controllerLabelNode = root["controller_label"] ?: return null
        val controllerLabel = when {
          controllerLabelNode.isNull -> null
          controllerLabelNode.isTextual -> controllerLabelNode.asText()
          else -> return null
        }

        val hwNode = root["clock_high_water"] ?: return null
        if (!hwNode.isIntegralNumber || !hwNode.canConvertToLong()) return null
        val clockHighWater = hwNode.asLong().takeIf { it >= 0L } ?: return null

        val everEnrolled = root["ever_enrolled"]?.takeIf { it.isBoolean }?.asBoolean() ?: false
        val eraseAfterUnlinkConsented = root["erase_after_unlink_consented"]?.let {
          if (!it.isBoolean) return null
          it.asBoolean()
        } ?: false
        val unlinkedEraseOnly = root["unlinked_erase_only"]?.let {
          if (!it.isBoolean) return null
          it.asBoolean()
        } ?: false
        val eraseFailedLocked = root["erase_failed_locked"]?.let {
          if (!it.isBoolean) return null
          it.asBoolean()
        } ?: false
        val deviceIdentityNode = root["device_identity"]?.takeUnless { it.isNull }
        if (deviceIdentityNode != null && !deviceIdentityNode.isObject) return null

        val replayArray = root["replay_ids"] ?: return null
        if (!replayArray.isArray || replayArray.size() > MAX_REPLAY_RECORDS) return null
        val replayIds = ArrayList<ReplayEntry>(replayArray.size())
        val seenIds = HashSet<String>(replayArray.size())
        for (item in replayArray) {
          if (!item.isArray || item.size() != 2) return null
          val id = item[0]?.takeIf { it.isTextual }?.asText()
            ?.takeIf { RemoteRecoveryProtocol.isValidUuidV4(it) } ?: return null
          if (!seenIds.add(id)) return null
          val expNode = item[1] ?: return null
          if (!expNode.isIntegralNumber || !expNode.canConvertToLong()) return null
          val exp = expNode.asLong().takeIf { it >= 0L } ?: return null
          replayIds += ReplayEntry(id, exp)
        }

        val peNode = root["pending_erase"] ?: return null
        val pendingErase = when {
          peNode.isNull -> null
          peNode.isObject -> {
            val env = peNode["envelope_json"]?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() } ?: return null
            val cmdId = peNode["command_id"]?.takeIf { it.isTextual }?.asText()
              ?.takeIf { RemoteRecoveryProtocol.isValidUuidV4(it) } ?: return null
            val instId = peNode["installation_id"]?.takeIf { it.isTextual }?.asText()
              ?.takeIf { RemoteRecoveryProtocol.isValidUuidV4(it) } ?: return null
            val peGenNode = peNode["enrollment_generation"] ?: return null
            if (!peGenNode.isIntegralNumber || !peGenNode.canConvertToLong()) return null
            val peGen = peGenNode.asLong().takeIf { it >= 1L } ?: return null
            val peExpNode = peNode["expires_at"] ?: return null
            if (!peExpNode.isIntegralNumber || !peExpNode.canConvertToLong()) return null
            val peExp = peExpNode.asLong().takeIf { it >= 0L } ?: return null
            val attempts = peNode["attempts"]?.let { node ->
              if (!node.isIntegralNumber || !node.canConvertToInt()) return null
              node.asInt().takeIf { it >= 0 } ?: return null
            } ?: 0
            val requiresRevision = peNode["requires_revision"]?.let { node ->
              if (!node.isBoolean || !node.booleanValue()) return null
              true
            } ?: false
            PendingErase(env, cmdId, instId, peGen, peExp, attempts, requiresRevision)
          }
          else -> return null
        }

        // Reject incoherent states such as active lock/erase without a paired controller key,
        // or unlinkedEraseOnly with lockEnabled or missing erase consent.
        if ((lockEnabled || eraseEnabled) && controllerPublicKey == null) return null
        if (unlinkedEraseOnly && (lockEnabled || !eraseEnabled || !eraseAfterUnlinkConsented || controllerPublicKey == null)) {
          return null
        }

        State(
          lockEnabled = lockEnabled,
          eraseEnabled = eraseEnabled,
          product = product,
          installationId = installationId,
          enrollmentGeneration = generation,
          controllerPublicKey = controllerPublicKey,
          controllerLabel = controllerLabel,
          replayIds = replayIds,
          clockHighWater = clockHighWater,
          pendingErase = pendingErase,
          everEnrolled = everEnrolled,
          eraseAfterUnlinkConsented = eraseAfterUnlinkConsented,
          unlinkedEraseOnly = unlinkedEraseOnly,
          eraseFailedLocked = eraseFailedLocked,
          deviceIdentity = deviceIdentityNode,
        )
      }
    } catch (_: Exception) {
      null
    }
  }
}
