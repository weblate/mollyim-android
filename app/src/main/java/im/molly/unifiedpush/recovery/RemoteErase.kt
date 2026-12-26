/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.KeyValuePersistenceException
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.RemoteEraseOfferJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.KeyCachingService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Remote lock and erase from the owner's computer.
 *
 * It uses a push registration of its own. Unlinking Signal, turning off push for messages or pairing them again
 * therefore leaves it working. [RemoteEraseRecord] is kept outside the encrypted database so a locked phone can
 * validate fresh commands, while [RemoteEraseReceipt] retains staged cryptographic verification evidence for
 * startup retries across process restarts.
 */
object RemoteErase {
  private val TAG = Log.tag(RemoteErase::class.java)

  /** The connector and the push distributor can see this name, so it does not say what it is for. */
  const val INSTANCE = "aux-1"
  private val RESEND_OFFER_MS = TimeUnit.HOURS.toMillis(12)

  /** Taken before [UnifiedPushLifecycle.monitor], never inside it: a remote command locks the app, which takes that one. */
  private val lock = Any()

  @Volatile
  internal var needsReconciliation: Boolean = false
    private set

  internal fun <T> withLock(block: () -> T): T = synchronized(lock) { block() }

  internal sealed interface RetryResult {
    data object NoPending : RetryResult
    data object Erased : RetryResult
    data object EraseFailed : RetryResult
    data object ExpiredCleared : RetryResult
    data class Unresolved(val reason: String) : RetryResult
    data object PersistenceFailed : RetryResult
  }

  /** Everything outside this feature that it touches. Tests replace it. */
  internal interface Host {
    fun now(): Long = System.currentTimeMillis() / 1000L

    /** False while the encrypted database cannot be read. */
    fun isUnlocked(): Boolean = !KeyCachingService.isLocked() && SignalStore.isInitialized
    fun accountId(): String? = SignalStore.account.aci?.toString()
    var pairing: RemoteErasePairing?
    fun rawPairing(): String? = pairing?.serialize()
    fun savePairing(value: RemoteErasePairing?): Boolean {
      pairing = value
      return true
    }
    fun isPassphraseReady(context: Context): Boolean = RemoteRecoveryHandler.isPassphraseLockReady(context)
    fun register(context: Context): Boolean
    fun unregister(context: Context)
    fun sendOffer() {
      if (AppDependencies.isInitialized) RemoteEraseOfferJob.enqueue()
    }
    fun lockApp(context: Context) = RemoteRecoveryHandler.triggerAppLock(context)
    fun eraseApp(context: Context): Boolean = RemoteRecoveryHandler.clearApplicationUserData(context)
    fun removeOldVersion(context: Context): Boolean
  }

  private object App : Host {
    override var pairing: RemoteErasePairing?
      get() = RemoteErasePairing.parse(SignalStore.unifiedpush.remoteErasePairing)
      set(value) {
        SignalStore.unifiedpush.remoteErasePairing = value?.serialize()
      }

    override fun rawPairing(): String? = SignalStore.unifiedpush.remoteErasePairing

    override fun savePairing(value: RemoteErasePairing?): Boolean = try {
      SignalStore.unifiedpush.remoteErasePairing = value?.serialize()
      true
    } catch (e: KeyValuePersistenceException) {
      Log.w(TAG, "Remote erase pairing could not be persisted in encrypted store.", e)
      false
    } catch (e: RuntimeException) {
      Log.w(TAG, "Remote erase pairing write failed.", e)
      false
    }

    /** Repeating a registration is harmless. The distributor answers with the current address. */
    override fun register(context: Context): Boolean {
      if (UnifiedPush.getSavedDistributor(context) == null) return false
      val values = SignalStore.unifiedpush
      return runCatching {
        UnifiedPush.registerApp(context, INSTANCE, null, values.pairingEndpointBinding?.vapidPublicKey ?: values.vapidPublicKey)
      }.onFailure { Log.w(TAG, "Push registration failed.", it) }.isSuccess
    }

    override fun unregister(context: Context) {
      runCatching { UnifiedPush.unregisterApp(context, INSTANCE) }
    }

    override fun removeOldVersion(context: Context): Boolean {
      val ok = RemoteRecoveryStore.removeAfterReplacement(context)
      if (!ok) Log.w(TAG, "The earlier pairing is still active. Trying again at the next unlock.")
      return ok
    }
  }

  @VisibleForTesting
  internal var host: Host = App

  @VisibleForTesting
  internal var sealer: RemoteEraseRecord.Sealer = RemoteEraseRecord.KeyStoreSealer

  @VisibleForTesting
  internal fun resetStateForTest() {
    synchronized(lock) {
      needsReconciliation = false
    }
  }

  fun ownsInstance(instance: String): Boolean = instance == INSTANCE

  // Settings. All of these need the unlocked database.

  enum class PairResult { PAIRED, INVALID_KEY, NO_ACCOUNT, NO_PUSH, NOT_SAVED }

  internal fun readPairingLocked(): RemoteErasePairing.ParseResult {
    check(Thread.holdsLock(lock))
    return try {
      RemoteErasePairing.parseResult(host.rawPairing())
    } catch (e: Exception) {
      Log.w(TAG, "Remote erase pairing could not be read from encrypted store.", e)
      RemoteErasePairing.ParseResult.Malformed
    }
  }

  fun pairing(): RemoteErasePairing? = synchronized(lock) {
    if (!host.isUnlocked()) return@synchronized null
    when (val parsed = readPairingLocked()) {
      is RemoteErasePairing.ParseResult.Loaded -> parsed.pairing.takeUnless { it.removed }
      else -> null
    }
  }

  fun pair(context: Context, controllerPublicKey: String): PairResult = synchronized(lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      if (!host.isUnlocked() || InstallationRecovery.isEraseInFlight() || UnifiedPushLifecycle.isTransitionInProgressLocked()) return PairResult.NOT_SAVED
      val account = host.accountId() ?: return PairResult.NO_ACCOUNT
      val created = RemoteErasePairing.create(account, Build.MODEL.orEmpty(), controllerPublicKey) ?: return PairResult.INVALID_KEY

      val allowed = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.PAIR) { tx ->
        if (!tx.legacyPairingAllowed || !InstallationRecovery.canReplaceV1Locked(context) ||
          tx.currentRevision(InstallationRecovery.Source.V1)?.status == InstallationRecovery.RecoveryStatus.PENDING ||
          tx.currentRevision(InstallationRecovery.Source.V2)?.status == InstallationRecovery.RecoveryStatus.PENDING ||
          RemoteEraseRecord.stagingFile(context).exists()
        ) return@transact false
        when (val existingRecord = RemoteEraseRecord.readResult(context, sealer)) {
          is RemoteEraseRecord.ReadResult.Unreadable -> {
            needsReconciliation = true
            return@transact false
          }
          is RemoteEraseRecord.ReadResult.Loaded -> {
            if (existingRecord.record.pendingEraseId != null) return@transact false
          }
          is RemoteEraseRecord.ReadResult.Missing -> Unit
        }
        if (RemoteEraseReceipt.exists(context)) {
          needsReconciliation = true
          return@transact false
        }
        if (RemoteEraseRecord.resetResult(context, sealer) != RemoteEraseRecord.ResetResult.REPLACED) {
          needsReconciliation = true
          return@transact false
        }
        if (!host.savePairing(created)) {
          needsReconciliation = true
          RemoteEraseRecord.resetResult(context, sealer)
          return@transact false
        }
        val writtenHash = (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)
          ?.let { RemoteEraseRecord.contentHashHex(it.record) }
        val revOk = tx.publishRecovery(
          InstallationRecovery.ProtectedRevision(
            source = InstallationRecovery.Source.V2,
            id = revisionIdFor(created),
            status = InstallationRecovery.RecoveryStatus.PAIRED,
            recordDigestHex = writtenHash,
          ),
        )
        if (!revOk) {
          needsReconciliation = true
          return@transact false
        }
        needsReconciliation = false
        true
      }
      if (!allowed) return PairResult.NOT_SAVED

      if (!host.register(context)) {
        if (!host.savePairing(null)) {
          needsReconciliation = true
        } else {
          publishUnusedRecordLocked(context)
        }
        return PairResult.NO_PUSH
      }
      PairResult.PAIRED
    }
  }

  /** Null leaves that permission as it is. False if the change was not saved or Collie has no passphrase to lock with. */
  fun setAllowed(context: Context, lock: Boolean? = null, erase: Boolean? = null): Boolean = synchronized(this.lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      val updated = setAllowedLocked(context, lock, erase) ?: return@synchronized false
      offerIfNeeded(context, updated)
      true
    }
  }

  private fun setAllowedLocked(
    context: Context,
    lock: Boolean? = null,
    erase: Boolean? = null,
  ): RemoteErasePairing? {
    check(Thread.holdsLock(this.lock))
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    if (!host.isUnlocked() || InstallationRecovery.isEraseInFlight()) return null
    val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing?.takeUnless { it.removed } ?: return null
    @Suppress("NAME_SHADOWING")
    val lock = lock ?: current.lockAllowed

    @Suppress("NAME_SHADOWING")
    val erase = erase ?: current.eraseAllowed
    if (lock && !current.lockAllowed && !host.isPassphraseReady(context)) return null

    return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.CHANGE_PERMISSIONS) { tx ->
      if (!tx.legacyPairingAllowed) return@transact null

      // Fence permission/commitment mutations while an accepted pending erase or unreadable authority exists.
      if (hasPendingOrUnreadableAuthorityLocked(context)) {
        return@transact null
      }

      if (lock == current.lockAllowed && erase == current.eraseAllowed) {
        return@transact verifyOrRepairConsistencyLocked(context, current, tx)
      }

      val updated = current.withPermissions(lock, erase)
      val revokingPermission = (!lock && current.lockAllowed) || (!erase && current.eraseAllowed)
      if (revokingPermission) {
        // Revoke the locked-phone record FIRST so a crash between writes never leaves a revoked
        // permission executable before unlock reconciliation.
        val writtenHash = writeRecordFor(context, updated)
        if (writtenHash == null) {
          needsReconciliation = true
          return@transact null
        }
        val revOk = tx.publishRecovery(
          InstallationRecovery.ProtectedRevision(
            source = InstallationRecovery.Source.V2,
            id = revisionIdFor(updated),
            status = InstallationRecovery.RecoveryStatus.PAIRED,
            recordDigestHex = writtenHash,
          ),
        )
        if (!revOk) {
          needsReconciliation = true
          return@transact null
        }
        if (!host.savePairing(updated)) {
          needsReconciliation = true
          return@transact null
        }
      } else {
        if (!host.savePairing(updated)) {
          needsReconciliation = true
          return@transact null
        }
        val writtenHash = writeRecordFor(context, updated)
        if (writtenHash == null) {
          needsReconciliation = true
          return@transact null
        }
        val revOk = tx.publishRecovery(
          InstallationRecovery.ProtectedRevision(
            source = InstallationRecovery.Source.V2,
            id = revisionIdFor(updated),
            status = InstallationRecovery.RecoveryStatus.PAIRED,
            recordDigestHex = writtenHash,
          ),
        )
        if (!revOk) {
          needsReconciliation = true
          return@transact null
        }
      }
      needsReconciliation = false
      updated
    }
  }

  /** Stops accepting commands at once, then tells the computer when that is still possible. */
  fun remove(context: Context): Boolean = synchronized(lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      if (!host.isUnlocked() || InstallationRecovery.isEraseInFlight()) return false
      val nextPairing: Pair<Boolean, RemoteErasePairing?> =
        InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RESOLVE_FENCED) { tx ->
          if (!tx.canResolveFencedRecovery) return@transact false to null
          val current = when (val parsed = readPairingLocked()) {
            is RemoteErasePairing.ParseResult.Loaded -> parsed.pairing
            is RemoteErasePairing.ParseResult.Absent -> null
            is RemoteErasePairing.ParseResult.Malformed -> {
              needsReconciliation = true
              return@transact false to null
            }
          }
          // Fence both cold-start execution and automatic pairing repair before destroying
          // either artifact. Only another authenticated local removal may finish a failure.
          if (!tx.publishRecovery(InstallationRecovery.removalFence(InstallationRecovery.Source.V2))) {
            return@transact false to null
          }
          val reset = RemoteEraseRecord.resetResult(context, sealer)
          if (reset == RemoteEraseRecord.ResetResult.FAILED) {
            needsReconciliation = true
            return@transact false to null
          }
          val farewell = current?.withPermissions(lock = false, erase = false)?.copy(removed = true)
          val storedPairing = farewell?.takeIf { it.isWorthSending }
          if (!host.savePairing(storedPairing)) {
            needsReconciliation = true
            return@transact false to null
          }
          val recordHash = if (reset == RemoteEraseRecord.ResetResult.REPLACED) {
            (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)
              ?.let { RemoteEraseRecord.contentHashHex(it.record) }
          } else {
            null
          }
          val revOk = tx.publishRecovery(
            InstallationRecovery.ProtectedRevision(
              source = InstallationRecovery.Source.V2,
              id = storedPairing?.let(::revisionIdFor) ?: "v2:cleared:${host.now()}",
              status = if (storedPairing != null) InstallationRecovery.RecoveryStatus.PAIRED else InstallationRecovery.RecoveryStatus.CLEAR,
              recordDigestHex = recordHash,
            ),
          )
          if (!revOk) {
            needsReconciliation = true
            return@transact false to null
          }
          needsReconciliation = false
          true to storedPairing
        }
      if (!nextPairing.first) return false
      if (nextPairing.second != null) host.sendOffer()
      host.unregister(context)
      true
    }
  }

  // App events.

  /**
   * Reconciles local v2 authority right after `SignalStore` initializes without invoking
   * `AppDependencies` (no push registration or offer job enqueue).
   */
  internal fun reconcileAuthorityOnly(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    synchronized(lock) {
      synchronized(UnifiedPushLifecycle.monitor) {
        reconcileUnlockedLocked(context, publishNetworkEffects = false)
      }
    }
  }

  /** The database has just become readable, or the app came to the foreground. */
  @JvmStatic
  fun onUnlocked(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    val shouldRemoveOld = synchronized(lock) {
      synchronized(UnifiedPushLifecycle.monitor) {
        reconcileUnlockedLocked(context, publishNetworkEffects = true)
      }
    }
    if (shouldRemoveOld) {
      // Repeated here in case the app stopped, or saving failed, right after the confirmation.
      host.removeOldVersion(context)
    }
  }

  private fun reconcileUnlockedLocked(context: Context, publishNetworkEffects: Boolean): Boolean {
    check(Thread.holdsLock(lock))
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    if (!host.isUnlocked()) return false
    val stagingOk = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.INSPECT) { tx ->
      if (tx.requiresRepair(InstallationRecovery.Source.V2) || !RemoteEraseRecord.reconcileStaged(context, sealer, tx)) return@transact false
      val committedRecord = (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)?.record
      RemoteEraseReceipt.reconcileStaging(context, sealer, committedRecord, tx)
    }
    if (!stagingOk) {
      needsReconciliation = true
      return false
    }
    when (val parsed = readPairingLocked()) {
      is RemoteErasePairing.ParseResult.Malformed -> {
        needsReconciliation = true
        Log.w(TAG, "Remote erase pairing in encrypted store is malformed; holding reconciliation.")
        return false
      }
      is RemoteErasePairing.ParseResult.Absent -> {
        val recordState = RemoteEraseRecord.readResult(context, sealer)
        val hasPendingOrUnreadable = recordState is RemoteEraseRecord.ReadResult.Unreadable ||
          (recordState as? RemoteEraseRecord.ReadResult.Loaded)?.record?.pendingEraseId != null ||
          RemoteEraseReceipt.exists(context)
        if (hasPendingOrUnreadable) {
          needsReconciliation = true
          return false
        }
        return publishUnusedRecordLocked(context).let { false }
      }
      is RemoteErasePairing.ParseResult.Loaded -> {
        val current = parsed.pairing
        if (current.removed) {
          val recordState = RemoteEraseRecord.readResult(context, sealer)
          if (recordState is RemoteEraseRecord.ReadResult.Unreadable || RemoteEraseReceipt.exists(context)) {
            needsReconciliation = true
            return false
          }
          if (recordState is RemoteEraseRecord.ReadResult.Loaded && recordMatchesAnyActiveDigest(current, recordState.record)) {
            if (RemoteEraseRecord.resetResult(context, sealer) == RemoteEraseRecord.ResetResult.FAILED) {
              needsReconciliation = true
              return false
            }
          }
          needsReconciliation = false
          if (publishNetworkEffects) host.sendOffer()
          return false
        }
        val account = host.accountId()
        if (account != null && account != current.accountId) {
          Log.w(TAG, "This phone now belongs to another account. Removing the pairing.")
          forgetLocked(context)
          return false
        }
        if (hasPendingEraseLocked(context)) {
          // Do not rotate permissions/commitments while an accepted erase is pending.
          return false
        }
        var working = current
        if (working.lockAllowed && !host.isPassphraseReady(context)) {
          working = setAllowedLocked(context, lock = false) ?: run {
            needsReconciliation = true
            return false
          }
        }
        val repaired = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
          verifyOrRepairConsistencyLocked(context, working, tx)
        } ?: run {
          needsReconciliation = true
          return false
        }
        needsReconciliation = false
        if (publishNetworkEffects) {
          // Finds out whether the push address changed while the phone was locked or the user switched distributors.
          host.register(context)
          offerIfNeeded(context, repaired)
        }
        return publishNetworkEffects && repaired.isConfirmed
      }
    }
  }

  private fun publishUnusedRecordLocked(context: Context): Boolean {
    val unused = RemoteEraseRecord.unused()
    return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
      val ok = RemoteEraseRecord.write(context, unused, sealer)
      if (!ok) {
        needsReconciliation = true
        return@transact false
      }
      val revOk = tx.publishRecovery(
        InstallationRecovery.ProtectedRevision(
          source = InstallationRecovery.Source.V2,
          id = "v2:cleared:${host.now()}",
          status = InstallationRecovery.RecoveryStatus.CLEAR,
          recordDigestHex = RemoteEraseRecord.contentHashHex(unused),
        ),
      )
      if (!revOk) {
        needsReconciliation = true
        return@transact false
      }
      needsReconciliation = false
      true
    }
  }

  /** Runs without the database. Retries an erase that Android refused or that was interrupted. */
  @JvmStatic
  fun resumePendingErase(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    if (!RemoteEraseRecord.exists(context) && !RemoteEraseReceipt.exists(context)) return
    SignalExecutors.BOUNDED_IO.execute {
      if (!RemoteRecoveryHandler.isDirectBootLocked(context)) retryPendingErase(context)
    }
  }

  @VisibleForTesting
  internal fun retryPendingErase(context: Context): RetryResult {
    val decision: RetryResult? = synchronized(lock) {
      synchronized(UnifiedPushLifecycle.monitor) {
        InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RETRY_PENDING) { tx ->
          if (tx.requiresRepair(InstallationRecovery.Source.V2)) return@transact RetryResult.Unresolved("recovery_unavailable")
          val currentRev = tx.currentRevision(InstallationRecovery.Source.V2)
          if (!RemoteEraseRecord.reconcileStaged(context, sealer, tx)) {
            needsReconciliation = true
            return@transact RetryResult.Unresolved("record_staging_failed")
          }
          val record = when (val read = RemoteEraseRecord.readResult(context, sealer)) {
            is RemoteEraseRecord.ReadResult.Missing -> {
              return@transact if (RemoteEraseReceipt.exists(context)) {
                needsReconciliation = true
                RetryResult.Unresolved("orphaned_receipt")
              } else {
                RetryResult.NoPending
              }
            }
            is RemoteEraseRecord.ReadResult.Unreadable -> {
              needsReconciliation = true
              return@transact RetryResult.Unresolved("record_unreadable")
            }
            is RemoteEraseRecord.ReadResult.Loaded -> read.record
          }
          if (!RemoteEraseReceipt.reconcileStaging(context, sealer, record, tx)) {
            needsReconciliation = true
            return@transact RetryResult.Unresolved("receipt_unreadable")
          }

          val pendingId = record.pendingEraseId ?: return@transact if (RemoteEraseReceipt.exists(context)) {
            needsReconciliation = true
            RetryResult.Unresolved("orphaned_receipt")
          } else {
            RetryResult.NoPending
          }

          val now = host.now()
          if (record.clockHighWater > now + RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS) {
            return@transact RetryResult.Unresolved("clock_rollback")
          }

          if (!tx.authorizesRecord(record, currentRev)) {
            return@transact RetryResult.Unresolved("recovery_unavailable")
          }

          if (record.handled.none { it.commandId == pendingId }) {
            needsReconciliation = true
            return@transact RetryResult.Unresolved("missing_replay_membership")
          }

          if (currentRev == null ||
            currentRev.status != InstallationRecovery.RecoveryStatus.PENDING ||
            currentRev.pendingRef != pendingId
          ) {
            needsReconciliation = true
            return@transact RetryResult.Unresolved("revision_not_pending")
          }

          val receipt = when (
            val receiptRead = RemoteEraseReceipt.readResult(
              context = context,
              sealer = sealer,
              expectedCommandId = pendingId,
              expectedUsableUntil = record.pendingEraseUntil,
              expectedRevisionId = currentRev.id,
            )
          ) {
            is RemoteEraseReceipt.ReadResult.Missing -> {
              needsReconciliation = true
              return@transact RetryResult.Unresolved("receipt_missing")
            }
            is RemoteEraseReceipt.ReadResult.Unreadable -> {
              needsReconciliation = true
              return@transact RetryResult.Unresolved("receipt_unreadable")
            }
            is RemoteEraseReceipt.ReadResult.Loaded -> receiptRead.receipt
          }

          val check = receipt.verifyForRetry(
            record = record,
            now = now,
            expectedProduct = RemoteRecoveryProtocol.expectedProduct(),
            expectedRevision = currentRev.id,
          )
          when (check) {
            RemoteEraseReceipt.Verification.Valid -> Unit
            RemoteEraseReceipt.Verification.Expired -> {
              // Keep the accepted record and receipt intact until the non-pending revision
              // is durable. A restart can then promote the exact stage and finish cleanup.
              val updated = record.copy(
                pendingEraseId = null,
                pendingEraseUntil = 0,
                handled = record.handled.filter { it.commandId != pendingId },
              )
              val expired = currentRev.copy(
                status = InstallationRecovery.RecoveryStatus.PAIRED,
                pendingRef = null,
                recordDigestHex = RemoteEraseRecord.contentHashHex(updated),
              )
              if (!RemoteEraseReceipt.ensurePublishedStagedPromoted(context, sealer, pendingId, record.pendingEraseUntil, currentRev) ||
                !RemoteEraseRecord.stage(context, updated, sealer) ||
                !tx.publishRecovery(expired) ||
                !RemoteEraseRecord.promoteStaged(context) ||
                !RemoteEraseReceipt.clear(context)
              ) {
                needsReconciliation = true
                return@transact RetryResult.PersistenceFailed
              }
              needsReconciliation = false
              Log.i(TAG, "Dropped an erase that is too old to try again.")
              return@transact RetryResult.ExpiredCleared
            }
            is RemoteEraseReceipt.Verification.Invalid -> {
              needsReconciliation = true
              Log.w(TAG, "Pending remote erase failed revalidation: ${check.reason}")
              return@transact RetryResult.Unresolved(check.reason)
            }
          }

          if (!InstallationRecovery.tryClaimEraseExecution()) {
            return@transact RetryResult.Unresolved("erase_in_flight")
          }
          needsReconciliation = false
          null
        }
      }
    }

    if (decision != null) return decision
    return try {
      when (eraseOrLock(context)) {
        "erased" -> RetryResult.Erased
        else -> RetryResult.EraseFailed
      }
    } finally {
      InstallationRecovery.releaseEraseExecution()
    }
  }

  /** Remote lock has no effect without an app passphrase, so it is turned off and the computer is told. */
  fun onPassphraseDisabled(context: Context): Boolean = synchronized(lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      onPassphraseDisabledLocked(context)
    }
  }

  internal fun onPassphraseDisabledLocked(context: Context): Boolean {
    check(Thread.holdsLock(lock))
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    if (!host.isUnlocked()) return true
    val current = when (val parsed = readPairingLocked()) {
      is RemoteErasePairing.ParseResult.Loaded -> parsed.pairing
      is RemoteErasePairing.ParseResult.Absent -> return true
      is RemoteErasePairing.ParseResult.Malformed -> {
        needsReconciliation = true
        return false
      }
    }
    if (current.removed || !current.lockAllowed) return true
    if (hasPendingOrUnreadableAuthorityLocked(context)) return false
    val updated = setAllowedLocked(context, lock = false) ?: return false
    offerIfNeeded(context, updated)
    return true
  }

  /** Relinking the same account keeps the pairing. A different account must pair again. */
  @JvmStatic
  fun onAccountChanging(newAccountId: String): Boolean {
    if (!CollieFlags.remoteRecovery || !AppDependencies.isInitialized) return true
    return synchronized(lock) {
      synchronized(UnifiedPushLifecycle.monitor) {
        onAccountChangingLocked(AppDependencies.application, newAccountId)
      }
    }
  }

  internal fun onAccountChangingLocked(context: Context, newAccountId: String): Boolean {
    check(Thread.holdsLock(lock))
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    if (!host.isUnlocked() || InstallationRecovery.isEraseInFlight()) return false
    return when (val parsed = readPairingLocked()) {
      is RemoteErasePairing.ParseResult.Loaded -> {
        if (parsed.pairing.accountId == newAccountId) true else forgetLocked(context)
      }
      is RemoteErasePairing.ParseResult.Malformed -> {
        needsReconciliation = true
        false
      }
      is RemoteErasePairing.ParseResult.Absent -> {
        when (val rr = RemoteEraseRecord.readResult(context, sealer)) {
          is RemoteEraseRecord.ReadResult.Missing -> !RemoteEraseReceipt.exists(context)
          is RemoteEraseRecord.ReadResult.Unreadable -> {
            needsReconciliation = true
            false
          }
          is RemoteEraseRecord.ReadResult.Loaded -> {
            if (rr.record.pendingEraseId != null || RemoteEraseReceipt.exists(context)) {
              needsReconciliation = true
              false
            } else {
              // Ensure any leftover commitment from a previous account is invalidated and recorded as cleared.
              val reset = RemoteEraseRecord.resetResult(context, sealer)
              if (reset == RemoteEraseRecord.ResetResult.FAILED) {
                needsReconciliation = true
                false
              } else if (reset == RemoteEraseRecord.ResetResult.REPLACED) {
                val loadedAfter = (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)?.record
                if (loadedAfter == null) {
                  needsReconciliation = true
                  false
                } else {
                  InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.REVOKE) { tx ->
                    tx.publishRecovery(
                      InstallationRecovery.ProtectedRevision(
                        source = InstallationRecovery.Source.V2,
                        id = "v2:cleared:${host.now()}",
                        status = InstallationRecovery.RecoveryStatus.CLEAR,
                        recordDigestHex = RemoteEraseRecord.contentHashHex(loadedAfter),
                      ),
                    )
                  }
                }
              } else {
                true
              }
            }
          }
        }
      }
    }
  }

  /** Runs [remove] with both locks held, unless the push distributor is still needed here. */
  fun ifDistributorUnneeded(remove: () -> Unit) = synchronized(lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      if (!needsDistributor()) remove()
    }
  }

  /** While true, the app must not drop the push distributor. A locked app cannot tell, so it keeps it. */
  @VisibleForTesting
  internal fun needsDistributor(): Boolean = CollieFlags.remoteRecovery && synchronized(lock) {
    !host.isUnlocked() || needsReconciliation || pairing() != null
  }

  // Push callbacks for [INSTANCE].

  fun onNewEndpoint(context: Context, endpoint: PushEndpoint) {
    if (endpoint.temporary) return
    val keys = endpoint.pubKeySet ?: return
    synchronized(lock) {
      synchronized(UnifiedPushLifecycle.monitor) {
        // A locked phone asks for the address again after unlocking.
        if (!host.isUnlocked() || needsReconciliation) return
        val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing?.takeUnless { it.removed } ?: return
        if (!isRecordReconciledForOfferLocked(context, current)) {
          needsReconciliation = true
          return
        }
        val updated = current.withAddress(endpoint.url, keys.pubKey, keys.auth)
        if (updated !== current) {
          val published = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
            val recordHash = (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)
              ?.let { RemoteEraseRecord.contentHashHex(it.record) }
              ?: return@transact false
            if (!host.savePairing(updated)) return@transact false
            tx.publishRecovery(
              InstallationRecovery.ProtectedRevision(
                source = InstallationRecovery.Source.V2,
                id = revisionIdFor(updated),
                status = InstallationRecovery.RecoveryStatus.PAIRED,
                recordDigestHex = recordHash,
              ),
            )
          }
          if (!published) {
            needsReconciliation = true
            return
          }
        }
        offerIfNeeded(context, updated)
      }
    }
  }

  fun onMessage(context: Context, message: PushMessage) {
    if (!CollieFlags.remoteRecovery) return
    if (!message.decrypted || RemoteRecoveryHandler.isDirectBootLocked(context)) {
      Log.w(TAG, "Ignored a push that was not encrypted or came before the first unlock.")
      return
    }
    val confirmation = RemoteEraseProtocol.parseConfirmation(message.content)
    if (confirmation != null) onConfirmed(context, confirmation) else onCommand(context, message.content)
  }

  private fun onConfirmed(context: Context, confirmation: RemoteEraseProtocol.Confirmation) {
    val replaced = synchronized(lock) {
      synchronized(UnifiedPushLifecycle.monitor) {
        if (!host.isUnlocked() || needsReconciliation) return
        val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing ?: return
        if (!current.removed && !isRecordReconciledForOfferLocked(context, current)) {
          needsReconciliation = true
          return
        }
        if (confirmation.pairingSecret != current.pairingSecret || confirmation.generation != current.generation ||
          confirmation.sequence != current.sequence
        ) {
          return
        }
        if (!host.savePairing(current.copy(confirmedSequence = confirmation.sequence))) {
          needsReconciliation = true
          return
        }
        true
      }
    }
    if (replaced) host.removeOldVersion(context)
  }

  private sealed interface DecideAction {
    data class Rejected(val reason: String) : DecideAction
    data object ExecutedLock : DecideAction
    data object ExecuteErase : DecideAction
  }

  @VisibleForTesting
  internal fun onCommand(context: Context, body: ByteArray): String {
    val action: DecideAction = synchronized(lock) {
      val decided = synchronized(UnifiedPushLifecycle.monitor) {
        decideLocked(context, body)
      }
      if (decided is DecideAction.ExecutedLock) {
        // Lock runs inside RemoteErase.lock (and outside UnifiedPushLifecycle.monitor) to preserve
        // lock ordering with ifDistributorUnneeded.
        host.lockApp(context)
      }
      decided
    }
    val outcome = when (action) {
      is DecideAction.Rejected -> action.reason
      is DecideAction.ExecutedLock -> "locked"
      is DecideAction.ExecuteErase -> try {
        eraseOrLock(context)
      } finally {
        InstallationRecovery.releaseEraseExecution()
      }
    }
    Log.i(TAG, "Remote command: $outcome")
    return outcome
  }

  private fun InstallationRecovery.Transaction.authorizesRecord(
    record: RemoteEraseRecord,
    current: InstallationRecovery.ProtectedRevision?,
  ): Boolean {
    val expected = current?.copy(
      status = if (record.pendingEraseId == null) InstallationRecovery.RecoveryStatus.PAIRED else InstallationRecovery.RecoveryStatus.PENDING,
      pendingRef = record.pendingEraseId,
      recordDigestHex = RemoteEraseRecord.contentHashHex(record),
    )
    return authorizesCommand(InstallationRecovery.Source.V2, expected)
  }

  /** A newly delivered command must not overwrite an unresolved command just because a file exists. */
  private fun hasPendingProof(
    context: Context,
    record: RemoteEraseRecord,
    revision: InstallationRecovery.ProtectedRevision?,
    now: Long,
  ): Boolean {
    val pending = record.pendingEraseId ?: return false
    if (revision?.status != InstallationRecovery.RecoveryStatus.PENDING || revision.pendingRef != pending) return false
    if (revision.recordDigestHex != null && revision.recordDigestHex != RemoteEraseRecord.contentHashHex(record)) return false
    val read = RemoteEraseReceipt.readResult(context, sealer, pending, record.pendingEraseUntil, revision.id)
    if (read !is RemoteEraseReceipt.ReadResult.Loaded) return false
    return when (read.receipt.verifyForRetry(record, now, RemoteRecoveryProtocol.expectedProduct(), revision.id)) {
      RemoteEraseReceipt.Verification.Valid, RemoteEraseReceipt.Verification.Expired -> true
      is RemoteEraseReceipt.Verification.Invalid -> false
    }
  }

  private fun decideLocked(context: Context, body: ByteArray): DecideAction {
    check(Thread.holdsLock(lock))
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))

    return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.ACCEPT_COMMAND) { tx ->
      if (tx.requiresRepair(InstallationRecovery.Source.V2)) return@transact DecideAction.Rejected("not_saved")
      val currentRev = tx.currentRevision(InstallationRecovery.Source.V2)
      if (!RemoteEraseRecord.reconcileStaged(context, sealer, tx)) {
        needsReconciliation = true
        return@transact DecideAction.Rejected("not_saved")
      }
      val record = when (val read = RemoteEraseRecord.readResult(context, sealer)) {
        is RemoteEraseRecord.ReadResult.Loaded -> read.record
        is RemoteEraseRecord.ReadResult.Missing,
        is RemoteEraseRecord.ReadResult.Unreadable,
        -> return@transact DecideAction.Rejected("record_unavailable")
      }
      if (!RemoteEraseReceipt.reconcileStaging(context, sealer, record, tx)) {
        needsReconciliation = true
        return@transact DecideAction.Rejected("not_saved")
      }
      val now = host.now()
      val accepted = when (val decision = RemoteEraseProtocol.verify(body, record::digest, now)) {
        is RemoteEraseProtocol.Decision.Accepted -> decision
        is RemoteEraseProtocol.Decision.Rejected -> return@transact DecideAction.Rejected(decision.reason)
      }
      val command = accepted.command
      if (command.product != RemoteRecoveryProtocol.expectedProduct()) return@transact DecideAction.Rejected("product_mismatch")
      if (!tx.authorizesRecord(record, currentRev)) return@transact DecideAction.Rejected("not_saved")
      val tolerance = RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS
      if (record.clockHighWater > now + tolerance) return@transact DecideAction.Rejected("clock_rollback")

      val isErase = command.action == RemoteRecoveryProtocol.Action.ERASE
      // Gate fresh commands when unreconciled, except allowing a freshly authenticated ERASE delivery
      // to resolve an existing readable pending record whose verification receipt was missing/unresolved.
      val samePendingErase = isErase && record.pendingEraseId == command.commandId
      // Classify and protect any published staged receipt before reading proof. A failed
      // unseal must end this attempt, even for a fresh delivery of the same command.
      if (isErase && !RemoteEraseReceipt.ensurePublishedStagedPromoted(context, sealer, record.pendingEraseId, record.pendingEraseUntil, currentRev)) {
        needsReconciliation = true
        return@transact DecideAction.Rejected("not_saved")
      }
      val pendingWithoutProof = record.pendingEraseId != null && !hasPendingProof(context, record, currentRev, now)
      if ((needsReconciliation || pendingWithoutProof) && !samePendingErase) {
        return@transact DecideAction.Rejected("reconciliation_required")
      }
      val forgetAfter = (if (command.expiresAt == 0L) now + 2 * RemoteEraseProtocol.FRESH_SECONDS else command.expiresAt) + 2 * tolerance

      // The computer repeats an erase until it is cancelled. That is a reason to try again, not a replay.
      if (samePendingErase) {
        if (InstallationRecovery.isEraseInFlight()) return@transact DecideAction.Rejected("erase_in_flight")
        // A pre-receipt installation cannot attest the earlier deadline.
        val until = if (pendingWithoutProof) accepted.usableUntil else maxOf(record.pendingEraseUntil, accepted.usableUntil)
        val refreshedHandled = refreshPendingHandled(record.handled, command.commandId, forgetAfter, now)
          ?: return@transact DecideAction.Rejected("replay_capacity")
        val nextRevisionId = "v2:pending:${command.commandId}:$until:${java.util.UUID.randomUUID()}"
        val receipt = buildReceipt(record, accepted, until, nextRevisionId)
        val updated = record.copy(
          clockHighWater = maxOf(record.clockHighWater, now),
          pendingEraseUntil = until,
          handled = refreshedHandled,
        )
        // Stage both receipt and record before publication so any crash or failure leaves the
        // previously committed record, receipt, and revision intact together.
        if (!RemoteEraseReceipt.stage(context, receipt, sealer)) {
          needsReconciliation = true
          return@transact DecideAction.Rejected("not_saved")
        }
        if (!RemoteEraseRecord.stage(context, updated, sealer)) {
          RemoteEraseReceipt.discardStaging(context)
          needsReconciliation = true
          return@transact DecideAction.Rejected("not_saved")
        }
        val revOk = tx.publishRecovery(
          InstallationRecovery.ProtectedRevision(
            source = InstallationRecovery.Source.V2,
            id = nextRevisionId,
            status = InstallationRecovery.RecoveryStatus.PENDING,
            pendingRef = command.commandId,
            recordDigestHex = RemoteEraseRecord.contentHashHex(updated),
          ),
        )
        if (!revOk) {
          // Preserve staged files on uncertain publication so subsequent reconciliation can either
          // promote them (if the revision write committed before failing verification) or discard them.
          needsReconciliation = true
          return@transact DecideAction.Rejected("not_saved")
        }
        val recordPromoted = RemoteEraseRecord.promoteStaged(context)
        val receiptPromoted = RemoteEraseReceipt.promoteStaged(context)
        if (!recordPromoted || !receiptPromoted) {
          needsReconciliation = true
          return@transact DecideAction.Rejected("not_saved")
        }
        if (!InstallationRecovery.tryClaimEraseExecution()) {
          return@transact DecideAction.Rejected("erase_in_flight")
        }
        needsReconciliation = false
        return@transact DecideAction.ExecuteErase
      }

      val known = record.handled.filter { it.forgetAfter > now || it.commandId == record.pendingEraseId }
      if (known.any { it.commandId == command.commandId }) return@transact DecideAction.Rejected("replay")
      if (!isErase && !host.isPassphraseReady(context)) return@transact DecideAction.Rejected("passphrase_lock_disabled")

      // A new erase replaces one that Android refused. That one never ran, so it may still count when it is sent again.
      val retained = if (isErase) known.filter { it.commandId != record.pendingEraseId } else known
      if (retained.size >= RemoteEraseRecord.MAX_HANDLED) {
        return@transact DecideAction.Rejected("replay_capacity")
      }
      val nextHandled = (retained + RemoteEraseRecord.Handled(command.commandId, forgetAfter))
        .sortedBy { it.forgetAfter }

      val updated = record.copy(
        clockHighWater = maxOf(record.clockHighWater, now),
        pendingEraseId = if (isErase) command.commandId else record.pendingEraseId,
        pendingEraseUntil = if (isErase) accepted.usableUntil else record.pendingEraseUntil,
        handled = nextHandled,
      )

      if (isErase) {
        if (InstallationRecovery.isEraseInFlight()) return@transact DecideAction.Rejected("erase_in_flight")
        val nextRevisionId = "v2:pending:${command.commandId}:${accepted.usableUntil}:${java.util.UUID.randomUUID()}"
        val receipt = buildReceipt(updated, accepted, accepted.usableUntil, nextRevisionId)
        // Stage both receipt and record before publication so any crash or failure leaves the
        // previously committed record, receipt, and revision intact together.
        if (!RemoteEraseReceipt.stage(context, receipt, sealer)) {
          needsReconciliation = true
          return@transact DecideAction.Rejected("not_saved")
        }
        val stagedRecord = RemoteEraseRecord.stage(context, updated, sealer)
        if (!stagedRecord) {
          RemoteEraseReceipt.discardStaging(context)
          needsReconciliation = true
          return@transact DecideAction.Rejected("not_saved")
        }
        val revOk = tx.publishRecovery(
          InstallationRecovery.ProtectedRevision(
            source = InstallationRecovery.Source.V2,
            id = nextRevisionId,
            status = InstallationRecovery.RecoveryStatus.PENDING,
            pendingRef = command.commandId,
            recordDigestHex = RemoteEraseRecord.contentHashHex(updated),
          ),
        )
        if (!revOk) {
          // Preserve staged files on uncertain publication so subsequent reconciliation can either
          // promote them (if the revision write committed before failing verification) or discard them.
          needsReconciliation = true
          return@transact DecideAction.Rejected("not_saved")
        }
        val recordPromoted = RemoteEraseRecord.promoteStaged(context)
        val receiptPromoted = RemoteEraseReceipt.promoteStaged(context)
        if (!recordPromoted || !receiptPromoted) {
          needsReconciliation = true
          return@transact DecideAction.Rejected("not_saved")
        }
        if (!InstallationRecovery.tryClaimEraseExecution()) {
          return@transact DecideAction.Rejected("erase_in_flight")
        }
        needsReconciliation = false
        return@transact DecideAction.ExecuteErase
      }

      // A lock advances the replay record too. Keep the published digest bound to those bytes
      // so the next command (or retry) can validate the record without opening the database.
      val saved = if (currentRev == null) {
        // A pre-revision single-installation pairing retains its existing replay protection.
        RemoteEraseRecord.write(context, updated, sealer)
      } else {
        RemoteEraseRecord.stage(context, updated, sealer) &&
          tx.publishRecovery(currentRev.copy(recordDigestHex = RemoteEraseRecord.contentHashHex(updated))) &&
          RemoteEraseRecord.promoteStaged(context)
      }
      if (!saved) {
        needsReconciliation = true
        return@transact DecideAction.Rejected("not_saved")
      }
      DecideAction.ExecutedLock
    }
  }

  private fun refreshPendingHandled(
    handled: List<RemoteEraseRecord.Handled>,
    commandId: String,
    forgetAfter: Long,
    now: Long,
  ): List<RemoteEraseRecord.Handled>? {
    val live = handled.filter { it.forgetAfter > now || it.commandId == commandId }
    val existing = live.firstOrNull { it.commandId == commandId }
    if (existing != null) {
      val updatedEntry = existing.copy(forgetAfter = maxOf(existing.forgetAfter, forgetAfter))
      return (live.filter { it.commandId != commandId } + updatedEntry).sortedBy { it.forgetAfter }
    }
    if (live.size >= RemoteEraseRecord.MAX_HANDLED) return null
    return (live + RemoteEraseRecord.Handled(commandId, forgetAfter)).sortedBy { it.forgetAfter }
  }

  private fun buildReceipt(
    record: RemoteEraseRecord,
    accepted: RemoteEraseProtocol.Decision.Accepted,
    usableUntil: Long,
    protectedRevision: String?,
  ): RemoteEraseReceipt = RemoteEraseReceipt(
    commitmentHex = RemoteEraseReceipt.encodeHex(record.digest(RemoteRecoveryProtocol.Action.ERASE)),
    product = accepted.command.product,
    installationId = accepted.command.installationId,
    enrollmentGeneration = accepted.command.enrollmentGeneration,
    commandId = accepted.command.commandId,
    action = accepted.command.action,
    deliveryMode = accepted.command.deliveryMode,
    controllerPublicKey = accepted.controllerPublicKey,
    commandFrame = accepted.commandFrame,
    usableUntil = usableUntil,
    protectedRevision = protectedRevision,
  )

  private fun eraseOrLock(context: Context): String {
    Log.w(TAG, "Erasing all app data on request of the owner.")
    val erased = runCatching { host.eraseApp(context) }.getOrDefault(false)
    if (erased) return "erased"
    host.lockApp(context)
    return "erase_failed"
  }

  private fun hasPendingEraseLocked(context: Context): Boolean {
    if (RemoteEraseReceipt.exists(context)) return true
    return when (val rr = RemoteEraseRecord.readResult(context, sealer)) {
      is RemoteEraseRecord.ReadResult.Loaded -> rr.record.pendingEraseId != null
      is RemoteEraseRecord.ReadResult.Unreadable,
      is RemoteEraseRecord.ReadResult.Missing,
      -> false
    }
  }

  /** Read both files without reconciling or discarding evidence from a damaged installation. */
  internal fun canDiscardRevisionsLocked(context: Context): Boolean {
    check(Thread.holdsLock(lock))
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    return host.isUnlocked() && readPairingLocked() !is RemoteErasePairing.ParseResult.Malformed &&
      !RemoteEraseRecord.stagingFile(context).exists() && !hasPendingOrUnreadableAuthorityLocked(context)
  }

  private fun hasPendingOrUnreadableAuthorityLocked(context: Context): Boolean {
    if (RemoteEraseReceipt.exists(context)) return true
    return when (val rr = RemoteEraseRecord.readResult(context, sealer)) {
      is RemoteEraseRecord.ReadResult.Loaded -> rr.record.pendingEraseId != null
      is RemoteEraseRecord.ReadResult.Unreadable -> true
      is RemoteEraseRecord.ReadResult.Missing -> false
    }
  }

  internal fun recordMatchesPairing(pairing: RemoteErasePairing, record: RemoteEraseRecord): Boolean =
    RemoteRecoveryProtocol.Action.entries.all { action ->
      val expected = pairing.digest(action)
      if (expected != null) MessageDigest.isEqual(expected, record.digest(action)) else true
    }

  internal fun recordMatchesAnyActiveDigest(pairing: RemoteErasePairing, record: RemoteEraseRecord): Boolean =
    RemoteRecoveryProtocol.Action.entries.any { action ->
      val expected = pairing.digest(action)
      expected != null && MessageDigest.isEqual(expected, record.digest(action))
    }

  private fun isRecordReconciledForOfferLocked(context: Context, pairing: RemoteErasePairing): Boolean {
    val record = (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)?.record ?: return false
    if (record.pendingEraseId != null || RemoteEraseReceipt.exists(context)) return false
    if (!pairing.lockAllowed && !pairing.eraseAllowed) {
      val rev = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.INSPECT) { tx ->
        tx.currentRevision(InstallationRecovery.Source.V2)
      }
      return rev != null &&
        rev.id == revisionIdFor(pairing) &&
        rev.recordDigestHex == RemoteEraseRecord.contentHashHex(record)
    }
    return recordMatchesPairing(pairing, record)
  }

  private fun writeRecordFor(context: Context, pairing: RemoteErasePairing): String? {
    val old = when (val read = RemoteEraseRecord.readResult(context, sealer)) {
      is RemoteEraseRecord.ReadResult.Loaded -> read.record
      is RemoteEraseRecord.ReadResult.Missing -> null
      is RemoteEraseRecord.ReadResult.Unreadable -> {
        if (RemoteEraseReceipt.exists(context)) return null
        null
      }
    }
    if (old?.pendingEraseId != null || RemoteEraseReceipt.exists(context)) return null
    val updated = RemoteEraseRecord(
      lockDigest = pairing.digest(RemoteRecoveryProtocol.Action.LOCK) ?: RemoteEraseRecord.randomDigest(),
      eraseDigest = pairing.digest(RemoteRecoveryProtocol.Action.ERASE) ?: RemoteEraseRecord.randomDigest(),
      clockHighWater = old?.clockHighWater ?: 0,
      handled = old?.handled ?: emptyList(),
    )
    if (RemoteEraseRecord.write(context, updated, sealer)) {
      return RemoteEraseRecord.contentHashHex(updated)
    }
    RemoteEraseRecord.resetResult(context, sealer)
    return null
  }

  private fun verifyOrRepairConsistencyLocked(
    context: Context,
    pairing: RemoteErasePairing,
    tx: InstallationRecovery.Transaction,
  ): RemoteErasePairing? {
    val repaired = repairRecordLocked(context, pairing, tx) ?: return null
    val currentHash = (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)
      ?.let { RemoteEraseRecord.contentHashHex(it.record) } ?: return null
    val revOk = tx.publishRecovery(
      InstallationRecovery.ProtectedRevision(
        source = InstallationRecovery.Source.V2,
        id = revisionIdFor(repaired),
        status = InstallationRecovery.RecoveryStatus.PAIRED,
        recordDigestHex = currentHash,
      ),
    )
    if (!revOk) return null
    needsReconciliation = false
    return repaired
  }

  private fun repairRecordLocked(
    context: Context,
    pairing: RemoteErasePairing,
    tx: InstallationRecovery.Transaction,
  ): RemoteErasePairing? {
    if (RemoteEraseReceipt.exists(context)) return null
    val recordRead = RemoteEraseRecord.readResult(context, sealer)
    if ((recordRead as? RemoteEraseRecord.ReadResult.Loaded)?.record?.pendingEraseId != null) return null

    if (!pairing.lockAllowed && !pairing.eraseAllowed) {
      // Only trust an existing record for a both-disabled pairing if the persisted V2 revision
      // proves this exact revision wrote that exact record; otherwise overwrite with fresh random digests.
      val existingRev = tx.currentRevision(InstallationRecovery.Source.V2)
      val existingRecord = (recordRead as? RemoteEraseRecord.ReadResult.Loaded)?.record
      if (existingRecord != null &&
        existingRev != null &&
        existingRev.id == revisionIdFor(pairing) &&
        existingRev.recordDigestHex == RemoteEraseRecord.contentHashHex(existingRecord)
      ) {
        return pairing
      }
      return if (writeRecordFor(context, pairing) != null) pairing else null
    }
    val record = (recordRead as? RemoteEraseRecord.ReadResult.Loaded)?.record
    // Every permission change also changes the secret, so comparing what is allowed also finds what is not any more.
    val matches = record != null && recordMatchesPairing(pairing, record)
    if (matches) return pairing
    // Never reactivate an old grant solely from cached pairing data: rotate secret/generation before writing.
    val renewed = pairing.withPermissions(pairing.lockAllowed, pairing.eraseAllowed)
    if (!host.savePairing(renewed)) {
      return null
    }
    if (writeRecordFor(context, renewed) == null) {
      return null
    }
    return renewed
  }

  private fun forgetLocked(context: Context): Boolean {
    check(Thread.holdsLock(lock))
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    if (hasPendingOrUnreadableAuthorityLocked(context)) {
      needsReconciliation = true
      return false
    }
    val reset = RemoteEraseRecord.resetResult(context, sealer)
    if (reset == RemoteEraseRecord.ResetResult.FAILED) {
      needsReconciliation = true
      return false
    }
    if (!host.savePairing(null)) {
      needsReconciliation = true
      return false
    }
    val recordHash = if (reset == RemoteEraseRecord.ResetResult.REPLACED) {
      (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)
        ?.let { RemoteEraseRecord.contentHashHex(it.record) }
    } else {
      null
    }
    val revOk = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.REVOKE) { tx ->
      tx.publishRecovery(
        InstallationRecovery.ProtectedRevision(
          source = InstallationRecovery.Source.V2,
          id = "v2:cleared:${host.now()}",
          status = InstallationRecovery.RecoveryStatus.CLEAR,
          recordDigestHex = recordHash,
        ),
      )
    }
    if (!revOk) {
      needsReconciliation = true
      return false
    }
    needsReconciliation = false
    host.unregister(context)
    return true
  }

  private fun offerIfNeeded(context: Context, pairing: RemoteErasePairing) {
    if (needsReconciliation || pairing.isConfirmed || !pairing.isWorthSending) return
    val waiting = pairing.sentSequence == pairing.sequence &&
      host.now() * 1000 - pairing.sentAt in 0 until RESEND_OFFER_MS
    if (!waiting) host.sendOffer()
  }

  private fun revisionIdFor(pairing: RemoteErasePairing): String =
    "v2:${pairing.installationId}:${pairing.generation}:${pairing.sequence}"

  // Used by settings and the job that sends the offer.

  internal fun reconciledPairingForCopy(context: Context): RemoteErasePairing? = synchronized(lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      if (!host.isUnlocked() || needsReconciliation) return@synchronized null
      val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing?.takeUnless { it.removed }
        ?: return@synchronized null
      if (!isRecordReconciledForOfferLocked(context, current)) {
        needsReconciliation = true
        return@synchronized null
      }
      current
    }
  }

  internal fun offerToSend(context: Context? = null): RemoteErasePairing? = synchronized(lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      if (!host.isUnlocked() || needsReconciliation) return@synchronized null
      val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing ?: return@synchronized null
      if (current.isConfirmed || !current.isWorthSending) return@synchronized null
      if (context != null && !current.removed && !isRecordReconciledForOfferLocked(context, current)) {
        needsReconciliation = true
        return@synchronized null
      }
      current
    }
  }

  /** Final revalidation immediately before network dispatch in [RemoteEraseOfferJob]. */
  internal fun isOfferStillCurrent(context: Context, prepared: RemoteErasePairing): Boolean = synchronized(lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      if (!host.isUnlocked() || needsReconciliation) return@synchronized false
      val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing ?: return@synchronized false
      if (current.installationId != prepared.installationId ||
        current.generation != prepared.generation ||
        current.sequence != prepared.sequence ||
        current.pairingSecret != prepared.pairingSecret ||
        current.removed != prepared.removed ||
        current.isConfirmed
      ) {
        return@synchronized false
      }
      if (!current.removed && !isRecordReconciledForOfferLocked(context, current)) {
        needsReconciliation = true
        return@synchronized false
      }
      true
    }
  }

  internal fun onOfferSent(sent: RemoteErasePairing) = synchronized(lock) {
    if (needsReconciliation) return
    val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing ?: return
    if (current.installationId != sent.installationId || current.sequence != sent.sequence) return
    val next = if (current.removed) null else current.copy(sentSequence = sent.sequence, sentAt = host.now() * 1000)
    if (!host.savePairing(next)) {
      needsReconciliation = true
    }
  }
}
