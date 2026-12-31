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

  // A command write can be reconciled against the sealed files while locked. A failed
  // pairing change needs the encrypted database, even if a retry finds no pending erase.
  private enum class Repair { NONE, COMMAND, PAIRING }

  @Volatile
  private var repair = Repair.NONE
  internal val needsReconciliation: Boolean get() = repair != Repair.NONE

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
      repair = Repair.NONE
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
      if (readPairingLocked() is RemoteErasePairing.ParseResult.Malformed) return PairResult.NOT_SAVED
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
            repair = Repair.PAIRING
            return@transact false
          }
          is RemoteEraseRecord.ReadResult.Loaded -> {
            if (existingRecord.record.pendingEraseId != null) return@transact false
          }
          is RemoteEraseRecord.ReadResult.Missing -> Unit
        }
        if (RemoteEraseReceipt.exists(context)) {
          repair = Repair.PAIRING
          return@transact false
        }
        if (RemoteEraseRecord.resetResult(context, sealer) != RemoteEraseRecord.ResetResult.REPLACED) {
          repair = Repair.PAIRING
          return@transact false
        }
        if (!host.savePairing(created)) {
          repair = Repair.PAIRING
          RemoteEraseRecord.resetResult(context, sealer)
          return@transact false
        }
        if (!tx.publishPairing(created, recordHash(context))) {
          repair = Repair.PAIRING
          return@transact false
        }
        repair = Repair.NONE
        true
      }
      if (!allowed) return PairResult.NOT_SAVED

      if (!host.register(context)) {
        if (!host.savePairing(null)) {
          repair = Repair.PAIRING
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
      if (!tx.legacyPairingAllowed || tx.requiresRepair(InstallationRecovery.Source.V2)) return@transact null
      val existingRev = tx.currentRevision(InstallationRecovery.Source.V2)
      if (existingRev?.status == InstallationRecovery.RecoveryStatus.PENDING) return@transact null

      // Fence permission/commitment mutations while an accepted pending erase or unreadable authority exists.
      if (hasPendingOrUnreadableAuthorityLocked(context)) {
        return@transact null
      }

      if (lock == current.lockAllowed && erase == current.eraseAllowed) {
        return@transact verifyOrRepairConsistencyLocked(context, current, tx)
      }

      val record = (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)?.record
      if (!publishedRevisionAllowsPairing(current, existingRev, record)) {
        repair = Repair.PAIRING
        return@transact null
      }
      val updated = current.withPermissions(lock, erase)
      val revokingPermission = (!lock && current.lockAllowed) || (!erase && current.eraseAllowed)
      if (!revokingPermission && existingRev != null && existingRev.id.startsWith("v2:pending:")) {
        // Anchor the current pairing's generation before mutating either store so an interrupted
        // follow-up grant can still be reconciled against the published generation on unlock.
        if (!tx.publishPairing(current, RemoteEraseRecord.contentHashHex(checkNotNull(record)))) {
          repair = Repair.PAIRING
          return@transact null
        }
      }
      // Revoke on the locked phone first. Grant only after the encrypted pairing is durable.
      fun publishRecord() = tx.publishPairing(updated, writeRecordFor(context, updated))
      val saved = if (revokingPermission) {
        publishRecord() && host.savePairing(updated)
      } else {
        host.savePairing(updated) && publishRecord()
      }
      if (!saved) {
        repair = Repair.PAIRING
        return@transact null
      }
      repair = Repair.NONE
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
              repair = Repair.PAIRING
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
            repair = Repair.PAIRING
            return@transact false to null
          }
          val farewell = current?.withPermissions(lock = false, erase = false)?.copy(removed = true)
          val storedPairing = farewell?.takeIf { it.isWorthSending }
          if (!host.savePairing(storedPairing)) {
            repair = Repair.PAIRING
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
              // A queued farewell carries no authority, even while its delivery is pending.
              id = "v2:cleared:${host.now()}",
              status = InstallationRecovery.RecoveryStatus.CLEAR,
              recordDigestHex = recordHash,
            ),
          )
          if (!revOk) {
            repair = Repair.PAIRING
            return@transact false to null
          }
          repair = Repair.NONE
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
      val revision = tx.currentRevision(InstallationRecovery.Source.V2)
      if (revision?.status == InstallationRecovery.RecoveryStatus.PENDING && revision.pendingRef != committedRecord?.pendingEraseId) return@transact false
      RemoteEraseReceipt.reconcileStaging(context, sealer, committedRecord, tx)
    }
    if (!stagingOk) {
      repair = Repair.PAIRING
      return false
    }
    when (val parsed = readPairingLocked()) {
      is RemoteErasePairing.ParseResult.Malformed -> {
        repair = Repair.PAIRING
        Log.w(TAG, "Remote erase pairing in encrypted store is malformed; holding reconciliation.")
        return false
      }
      is RemoteErasePairing.ParseResult.Absent -> {
        val recordState = RemoteEraseRecord.readResult(context, sealer)
        val hasPendingOrUnreadable = recordState is RemoteEraseRecord.ReadResult.Unreadable ||
          (recordState as? RemoteEraseRecord.ReadResult.Loaded)?.record?.pendingEraseId != null ||
          RemoteEraseReceipt.exists(context)
        if (hasPendingOrUnreadable) {
          repair = Repair.PAIRING
          return false
        }
        return publishUnusedRecordLocked(context).let { false }
      }
      is RemoteErasePairing.ParseResult.Loaded -> {
        val current = parsed.pairing
        if (current.removed) {
          val recordState = RemoteEraseRecord.readResult(context, sealer)
          if (recordState is RemoteEraseRecord.ReadResult.Unreadable || RemoteEraseReceipt.exists(context)) {
            repair = Repair.PAIRING
            return false
          }
          if (recordState is RemoteEraseRecord.ReadResult.Loaded && recordMatchesAnyActiveDigest(current, recordState.record)) {
            if (RemoteEraseRecord.resetResult(context, sealer) == RemoteEraseRecord.ResetResult.FAILED) {
              repair = Repair.PAIRING
              return false
            }
          }
          repair = Repair.NONE
          if (publishNetworkEffects) host.sendOffer()
          return false
        }
        val account = host.accountId()
        if (account != null && account != current.accountId) {
          Log.w(TAG, "This phone now belongs to another account. Removing the pairing.")
          forgetLocked(context)
          return false
        }
        if (hasPendingOrUnreadableAuthorityLocked(context) && offerStateLocked(context, current) != OfferState.READY) {
          // Do not rotate permissions/commitments while an accepted erase is pending.
          return false
        }
        var working = current
        if (working.lockAllowed && !host.isPassphraseReady(context)) {
          working = setAllowedLocked(context, lock = false) ?: run {
            repair = Repair.PAIRING
            return false
          }
        }
        val repaired = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
          verifyOrRepairConsistencyLocked(context, working, tx)
        } ?: run {
          repair = Repair.PAIRING
          return false
        }
        repair = Repair.NONE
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
        repair = Repair.PAIRING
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
        repair = Repair.PAIRING
        return@transact false
      }
      repair = Repair.NONE
      true
    }
  }

  /** Only after verifying the signed request and its expiry. Never execute it from an offer callback. */
  private fun clearExpiredLocked(
    context: Context,
    tx: InstallationRecovery.Transaction,
    record: RemoteEraseRecord,
    revision: InstallationRecovery.ProtectedRevision,
  ): RetryResult {
    if (InstallationRecovery.isEraseInFlight()) return RetryResult.Unresolved("erase_in_flight")
    val pendingId = checkNotNull(record.pendingEraseId)
    val updated = record.copy(
      pendingEraseId = null,
      pendingEraseUntil = 0,
      handled = record.handled.filter { it.commandId != pendingId },
    )
    val expired = revision.copy(
      status = InstallationRecovery.RecoveryStatus.PAIRED,
      pendingRef = null,
      recordDigestHex = RemoteEraseRecord.contentHashHex(updated),
    )
    // Keep both accepted files intact until publication. A retry can finish an uncertain commit.
    if (!RemoteEraseReceipt.ensurePublishedStagedPromoted(context, sealer, pendingId, record.pendingEraseUntil, revision) ||
      !RemoteEraseRecord.stage(context, updated, sealer) ||
      !tx.publishRecovery(expired) ||
      !RemoteEraseRecord.promoteStaged(context) ||
      !RemoteEraseReceipt.clear(context)
    ) {
      if (!needsReconciliation) repair = Repair.COMMAND
      return RetryResult.PersistenceFailed
    }
    repair = Repair.NONE
    Log.i(TAG, "Dropped an erase that is too old to try again.")
    return RetryResult.ExpiredCleared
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
            if (repair != Repair.COMMAND) repair = Repair.PAIRING
            return@transact RetryResult.Unresolved("record_staging_failed")
          }
          val record = when (val read = RemoteEraseRecord.readResult(context, sealer)) {
            is RemoteEraseRecord.ReadResult.Missing -> {
              return@transact if (RemoteEraseReceipt.exists(context)) {
                repair = Repair.PAIRING
                RetryResult.Unresolved("orphaned_receipt")
              } else {
                RetryResult.NoPending
              }
            }
            is RemoteEraseRecord.ReadResult.Unreadable -> {
              if (repair != Repair.COMMAND) repair = Repair.PAIRING
              return@transact RetryResult.Unresolved("record_unreadable")
            }
            is RemoteEraseRecord.ReadResult.Loaded -> read.record
          }
          if (!RemoteEraseReceipt.reconcileStaging(context, sealer, record, tx)) {
            if (repair != Repair.COMMAND) repair = Repair.PAIRING
            return@transact RetryResult.Unresolved("receipt_unreadable")
          }

          val pendingId = record.pendingEraseId ?: return@transact when {
            RemoteEraseReceipt.exists(context) -> {
              repair = Repair.PAIRING
              RetryResult.Unresolved("orphaned_receipt")
            }
            repair == Repair.COMMAND && currentRev != null && !tx.authorizesRecord(record, currentRev) -> RetryResult.Unresolved("recovery_unavailable")
            else -> {
              if (repair == Repair.COMMAND) repair = Repair.NONE
              RetryResult.NoPending
            }
          }

          val now = host.now()
          if (record.clockHighWater > now + RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS) {
            return@transact RetryResult.Unresolved("clock_rollback")
          }

          if (record.handled.none { it.commandId == pendingId }) {
            repair = Repair.PAIRING
            return@transact RetryResult.Unresolved("missing_replay_membership")
          }

          if (currentRev == null ||
            currentRev.status != InstallationRecovery.RecoveryStatus.PENDING ||
            currentRev.pendingRef != pendingId
          ) {
            repair = Repair.PAIRING
            return@transact RetryResult.Unresolved("revision_not_pending")
          }

          if (!tx.authorizesRecord(record, currentRev)) {
            return@transact RetryResult.Unresolved("recovery_unavailable")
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
              repair = Repair.PAIRING
              return@transact RetryResult.Unresolved("receipt_missing")
            }
            is RemoteEraseReceipt.ReadResult.Unreadable -> {
              repair = Repair.PAIRING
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
              return@transact clearExpiredLocked(context, tx, record, currentRev)
            }
            is RemoteEraseReceipt.Verification.Invalid -> {
              repair = Repair.PAIRING
              Log.w(TAG, "Pending remote erase failed revalidation: ${check.reason}")
              return@transact RetryResult.Unresolved(check.reason)
            }
          }

          if (!InstallationRecovery.tryClaimEraseExecution()) {
            return@transact RetryResult.Unresolved("erase_in_flight")
          }
          repair = Repair.NONE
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
        repair = Repair.PAIRING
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
        repair = Repair.PAIRING
        false
      }
      is RemoteErasePairing.ParseResult.Absent -> {
        when (val rr = RemoteEraseRecord.readResult(context, sealer)) {
          is RemoteEraseRecord.ReadResult.Missing -> !RemoteEraseReceipt.exists(context)
          is RemoteEraseRecord.ReadResult.Unreadable -> {
            repair = Repair.PAIRING
            false
          }
          is RemoteEraseRecord.ReadResult.Loaded -> {
            if (rr.record.pendingEraseId != null || RemoteEraseReceipt.exists(context)) {
              repair = Repair.PAIRING
              false
            } else {
              // Ensure any leftover commitment from a previous account is invalidated and recorded as cleared.
              val reset = RemoteEraseRecord.resetResult(context, sealer)
              if (reset == RemoteEraseRecord.ResetResult.FAILED) {
                repair = Repair.PAIRING
                false
              } else if (reset == RemoteEraseRecord.ResetResult.REPLACED) {
                val loadedAfter = (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)?.record
                if (loadedAfter == null) {
                  repair = Repair.PAIRING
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
        val updated = current.withAddress(endpoint.url, keys.pubKey, keys.auth)
        when (offerStateLocked(context, current)) {
          OfferState.BLOCKED -> return
          OfferState.PENDING -> {
            // Remember only the new address. Permissions, generation and pending proof stay unchanged.
            if (updated !== current && !host.savePairing(updated)) {
              Log.w(TAG, "Could not save refreshed recovery address while an erase is pending.")
            }
            return
          }
          OfferState.READY -> Unit
        }
        if (updated !== current) {
          val published = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
            val hash = recordHash(context) ?: return@transact false
            host.savePairing(updated) && tx.publishPairing(updated, hash)
          }
          if (!published) {
            repair = Repair.PAIRING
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
        if (!current.removed && offerStateLocked(context, current) != OfferState.READY) return
        if (confirmation.pairingSecret != current.pairingSecret || confirmation.generation != current.generation ||
          confirmation.sequence != current.sequence
        ) {
          return
        }
        if (!host.savePairing(current.copy(confirmedSequence = confirmation.sequence))) {
          repair = Repair.PAIRING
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
  internal fun hasPendingProof(
    context: Context,
    record: RemoteEraseRecord,
    revision: InstallationRecovery.ProtectedRevision?,
    now: Long,
    sealer: RemoteEraseRecord.Sealer = this.sealer,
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
        if (repair != Repair.COMMAND) repair = Repair.PAIRING
        return@transact DecideAction.Rejected("not_saved")
      }
      val record = when (val read = RemoteEraseRecord.readResult(context, sealer)) {
        is RemoteEraseRecord.ReadResult.Loaded -> read.record
        is RemoteEraseRecord.ReadResult.Missing,
        is RemoteEraseRecord.ReadResult.Unreadable,
        -> return@transact DecideAction.Rejected("record_unavailable")
      }
      if (!RemoteEraseReceipt.reconcileStaging(context, sealer, record, tx)) {
        if (repair != Repair.COMMAND) repair = Repair.PAIRING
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
      if (record.pendingEraseId == null) {
        if (RemoteEraseReceipt.exists(context)) return@transact DecideAction.Rejected("reconciliation_required")
        if (repair == Repair.COMMAND) repair = Repair.NONE
      }
      val tolerance = RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS
      if (record.clockHighWater > now + tolerance) return@transact DecideAction.Rejected("clock_rollback")

      val isErase = command.action == RemoteRecoveryProtocol.Action.ERASE
      // Gate fresh commands when unreconciled, except allowing a freshly authenticated ERASE delivery
      // to resolve an existing readable pending record whose verification receipt was missing/unresolved.
      val samePendingErase = isErase && record.pendingEraseId == command.commandId
      // Classify and protect any published staged receipt before reading proof. A failed
      // unseal must end this attempt, even for a fresh delivery of the same command.
      if (isErase && !RemoteEraseReceipt.ensurePublishedStagedPromoted(context, sealer, record.pendingEraseId, record.pendingEraseUntil, currentRev)) {
        repair = Repair.PAIRING
        return@transact DecideAction.Rejected("not_saved")
      }
      val pendingWithoutProof = record.pendingEraseId != null && !hasPendingProof(context, record, currentRev, now)
      if ((needsReconciliation || pendingWithoutProof) && !samePendingErase) {
        return@transact DecideAction.Rejected("reconciliation_required")
      }
      val forgetAfter = (if (command.expiresAt == 0L) now + 2 * RemoteEraseProtocol.FRESH_SECONDS else command.expiresAt) + 2 * tolerance

      // The computer repeats an erase until it is cancelled. That is a reason to try again, not a replay.
      if (samePendingErase) {
        // A pre-receipt installation cannot attest the earlier deadline.
        val until = if (pendingWithoutProof) accepted.usableUntil else maxOf(record.pendingEraseUntil, accepted.usableUntil)
        val refreshedHandled = refreshPendingHandled(record.handled, command.commandId, forgetAfter, now)
          ?: return@transact DecideAction.Rejected("replay_capacity")
        val updated = record.copy(
          clockHighWater = maxOf(record.clockHighWater, now),
          pendingEraseUntil = until,
          handled = refreshedHandled,
        )
        return@transact commitErase(context, tx, updated, accepted)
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

      if (isErase) return@transact commitErase(context, tx, updated, accepted)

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
      if (!saved) return@transact commandWriteFailed()
      DecideAction.ExecutedLock
    }
  }

  /** Publish only after both files are staged. Preserve both on uncertain publication. */
  private fun commitErase(
    context: Context,
    tx: InstallationRecovery.Transaction,
    updated: RemoteEraseRecord,
    accepted: RemoteEraseProtocol.Decision.Accepted,
  ): DecideAction {
    if (InstallationRecovery.isEraseInFlight()) return DecideAction.Rejected("erase_in_flight")
    val id = accepted.command.commandId
    val revision = InstallationRecovery.ProtectedRevision(
      source = InstallationRecovery.Source.V2,
      id = "v2:pending:$id:${updated.pendingEraseUntil}:${java.util.UUID.randomUUID()}",
      status = InstallationRecovery.RecoveryStatus.PENDING,
      pendingRef = id,
      recordDigestHex = RemoteEraseRecord.contentHashHex(updated),
    )
    val receipt = buildReceipt(updated, accepted, updated.pendingEraseUntil, revision.id)
    if (!RemoteEraseReceipt.stage(context, receipt, sealer)) return commandWriteFailed()
    if (!RemoteEraseRecord.stage(context, updated, sealer)) {
      RemoteEraseReceipt.discardStaging(context)
      return commandWriteFailed()
    }
    if (!tx.publishRecovery(revision) ||
      !RemoteEraseRecord.promoteStaged(context) ||
      !RemoteEraseReceipt.promoteStaged(context)
    ) return commandWriteFailed()
    if (!InstallationRecovery.tryClaimEraseExecution()) return DecideAction.Rejected("erase_in_flight")
    repair = Repair.NONE
    return DecideAction.ExecuteErase
  }

  private fun commandWriteFailed(): DecideAction.Rejected {
    if (!needsReconciliation) repair = Repair.COMMAND
    return DecideAction.Rejected("not_saved")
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

  private enum class OfferState { READY, PENDING, BLOCKED }

  private fun offerStateLocked(context: Context, pairing: RemoteErasePairing): OfferState {
    fun damaged(): OfferState {
      if (repair != Repair.COMMAND) repair = Repair.PAIRING
      return OfferState.BLOCKED
    }

    return InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RETRY_PENDING) { tx ->
      if (tx.requiresRepair(InstallationRecovery.Source.V2) || !RemoteEraseRecord.reconcileStaged(context, sealer, tx)) {
        return@transact damaged()
      }
      val record = (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)?.record
        ?: return@transact damaged()
      if (!RemoteEraseReceipt.reconcileStaging(context, sealer, record, tx)) return@transact damaged()
      val revision = tx.currentRevision(InstallationRecovery.Source.V2)
      if (!recordMatchesPairing(pairing, record)) return@transact damaged()
      if (record.pendingEraseId != null) {
        val now = host.now()
        if (revision == null || !tx.authorizesRecord(record, revision) || !hasPendingProof(context, record, revision, now)) {
          return@transact damaged()
        }
        if (record.hasPendingErase(now)) return@transact OfferState.PENDING
        return@transact if (clearExpiredLocked(context, tx, record, revision) == RetryResult.ExpiredCleared) OfferState.READY else OfferState.BLOCKED
      }
      if (RemoteEraseReceipt.exists(context) || revision?.status == InstallationRecovery.RecoveryStatus.PENDING) return@transact damaged()
      if (revision?.recordDigestHex != null && revision.recordDigestHex != RemoteEraseRecord.contentHashHex(record)) return@transact damaged()
      if (!pairing.lockAllowed && !pairing.eraseAllowed && (revision?.id != revisionIdFor(pairing) || revision.recordDigestHex == null)) {
        return@transact damaged()
      }
      OfferState.READY
    }
  }

  private fun recordHash(context: Context): String? =
    (RemoteEraseRecord.readResult(context, sealer) as? RemoteEraseRecord.ReadResult.Loaded)
      ?.let { RemoteEraseRecord.contentHashHex(it.record) }

  private fun InstallationRecovery.Transaction.publishPairing(pairing: RemoteErasePairing, hash: String?): Boolean {
    val revision = InstallationRecovery.ProtectedRevision(
      source = InstallationRecovery.Source.V2,
      id = revisionIdFor(pairing),
      status = InstallationRecovery.RecoveryStatus.PAIRED,
      recordDigestHex = hash ?: return false,
    )
    return currentRevision(revision.source) == revision || publishRecovery(revision)
  }

  private fun writeRecordFor(context: Context, pairing: RemoteErasePairing): String? {
    val old = when (val read = RemoteEraseRecord.readResult(context, sealer)) {
      is RemoteEraseRecord.ReadResult.Loaded -> read.record
      is RemoteEraseRecord.ReadResult.Missing -> null
      is RemoteEraseRecord.ReadResult.Unreadable -> return null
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
    if (!tx.publishPairing(repaired, recordHash(context))) return null
    repair = Repair.NONE
    return repaired
  }

  private fun repairRecordLocked(
    context: Context,
    pairing: RemoteErasePairing,
    tx: InstallationRecovery.Transaction,
  ): RemoteErasePairing? {
    if (tx.requiresRepair(InstallationRecovery.Source.V2)) return null
    val existingRev = tx.currentRevision(InstallationRecovery.Source.V2)
    if (existingRev?.status == InstallationRecovery.RecoveryStatus.PENDING) return null
    if (RemoteEraseReceipt.exists(context)) return null
    val recordRead = RemoteEraseRecord.readResult(context, sealer)
    // An older pending command can exist solely in the locked-phone record.
    if (recordRead is RemoteEraseRecord.ReadResult.Unreadable) return null
    if ((recordRead as? RemoteEraseRecord.ReadResult.Loaded)?.record?.pendingEraseId != null) return null

    if (!pairing.lockAllowed && !pairing.eraseAllowed) {
      // Only trust an existing record for a both-disabled pairing if the persisted V2 revision
      // proves this exact revision wrote that exact record; otherwise overwrite with fresh random digests.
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
    if (!publishedRevisionAllowsPairing(pairing, existingRev, record)) {
      return null
    }
    // Every permission change also changes the secret, so comparing what is allowed also finds what is not any more.
    val matches = record != null && recordMatchesPairing(pairing, record)
    if (matches) {
      // Only reuse the current secret if the published revision matches this record; otherwise
      // fall through and rotate secret/generation so neither a stale replay log nor an interrupted
      // revision write can reactivate earlier commands or strand the pairing.
      val hash = existingRev?.recordDigestHex
      if (hash == null || hash == RemoteEraseRecord.contentHashHex(checkNotNull(record))) {
        return pairing
      }
    }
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
      repair = Repair.PAIRING
      return false
    }
    val reset = RemoteEraseRecord.resetResult(context, sealer)
    if (reset == RemoteEraseRecord.ResetResult.FAILED) {
      repair = Repair.PAIRING
      return false
    }
    if (!host.savePairing(null)) {
      repair = Repair.PAIRING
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
      repair = Repair.PAIRING
      return false
    }
    repair = Repair.NONE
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

  private fun publishedRevisionAllowsPairing(
    pairing: RemoteErasePairing,
    existingRev: InstallationRecovery.ProtectedRevision?,
    record: RemoteEraseRecord?,
  ): Boolean {
    if (existingRev == null) return true
    if (existingRev.status != InstallationRecovery.RecoveryStatus.PAIRED) return false
    if (existingRev.id.startsWith("v2:pending:")) {
      // An expired pending revision carries no pairing generation; trust it only when the committed
      // record matches both the published digest and this pairing's active commitments.
      return record != null &&
        existingRev.recordDigestHex != null &&
        existingRev.recordDigestHex == RemoteEraseRecord.contentHashHex(record) &&
        recordMatchesPairing(pairing, record)
    }
    val published = publishedPairingGeneration(existingRev) ?: return false
    return published.first == pairing.installationId && published.second <= pairing.generation
  }

  private fun publishedPairingGeneration(revision: InstallationRecovery.ProtectedRevision): Pair<String, Long>? {
    if (revision.status != InstallationRecovery.RecoveryStatus.PAIRED) return null
    val parts = revision.id.split(':')
    if (parts.size != 4 || parts[0] != "v2" || parts[1] == "pending" || parts[1] == "cleared") return null
    val generation = parts[2].toLongOrNull() ?: return null
    return parts[1] to generation
  }

  // Used by settings and the job that sends the offer.

  internal fun reconciledPairingForCopy(context: Context): RemoteErasePairing? = synchronized(lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      if (!host.isUnlocked() || needsReconciliation) return@synchronized null
      val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing?.takeUnless { it.removed }
        ?: return@synchronized null
      if (offerStateLocked(context, current) != OfferState.READY) return@synchronized null
      current
    }
  }

  internal fun offerToSend(context: Context? = null): RemoteErasePairing? = synchronized(lock) {
    synchronized(UnifiedPushLifecycle.monitor) {
      if (!host.isUnlocked() || needsReconciliation) return@synchronized null
      val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing ?: return@synchronized null
      if (current.isConfirmed || !current.isWorthSending) return@synchronized null
      if (context != null && !current.removed && offerStateLocked(context, current) != OfferState.READY) return@synchronized null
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
      if (!current.removed && offerStateLocked(context, current) != OfferState.READY) return@synchronized false
      true
    }
  }

  internal fun onOfferSent(sent: RemoteErasePairing): Unit = synchronized(lock) {
    if (needsReconciliation) return
    val current = (readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing ?: return
    if (current.installationId != sent.installationId || current.sequence != sent.sequence) return
    val next = if (current.removed) null else current.copy(sentSequence = sent.sequence, sentAt = host.now() * 1000)
    if (!host.savePairing(next)) {
      repair = Repair.PAIRING
    }
  }
}
