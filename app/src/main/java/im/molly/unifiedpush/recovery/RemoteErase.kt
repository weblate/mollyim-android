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
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.RemoteEraseOfferJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.KeyCachingService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import java.util.concurrent.TimeUnit

/**
 * Remote lock and erase from the owner's computer.
 *
 * It uses a push registration of its own. Unlinking Signal, turning off push for messages or pairing them again
 * therefore leaves it working. [RemoteEraseRecord] is all a locked phone needs to act on a command.
 */
object RemoteErase {
  private val TAG = Log.tag(RemoteErase::class.java)

  /** The connector and the push distributor can see this name, so it does not say what it is for. */
  const val INSTANCE = "aux-1"
  private val RESEND_OFFER_MS = TimeUnit.HOURS.toMillis(12)

  /** Taken before [UnifiedPushLifecycle.monitor], never inside it: a remote command locks the app, which takes that one. */
  private val lock = Any()

  /** Everything outside this feature that it touches. Tests replace it. */
  internal interface Host {
    fun now(): Long = System.currentTimeMillis() / 1000L

    /** False while the encrypted database cannot be read. */
    fun isUnlocked(): Boolean = !KeyCachingService.isLocked() && SignalStore.isInitialized
    fun accountId(): String? = SignalStore.account.aci?.toString()
    var pairing: RemoteErasePairing?
    fun isPassphraseReady(context: Context): Boolean = RemoteRecoveryHandler.isPassphraseLockReady(context)
    fun register(context: Context): Boolean
    fun unregister(context: Context)
    fun sendOffer() = RemoteEraseOfferJob.enqueue()
    fun lockApp(context: Context) = RemoteRecoveryHandler.triggerAppLock(context)
    fun eraseApp(context: Context): Boolean = RemoteRecoveryHandler.clearApplicationUserData(context)
    fun removeOldVersion(context: Context)
  }

  private object App : Host {
    override var pairing: RemoteErasePairing?
      get() = RemoteErasePairing.parse(SignalStore.unifiedpush.remoteErasePairing)
      set(value) {
        SignalStore.unifiedpush.remoteErasePairing = value?.serialize()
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

    override fun removeOldVersion(context: Context) {
      if (!RemoteRecoveryStore.removeAfterReplacement(context)) Log.w(TAG, "The earlier pairing is still active. Trying again at the next unlock.")
    }
  }

  @VisibleForTesting
  internal var host: Host = App

  @VisibleForTesting
  internal var sealer: RemoteEraseRecord.Sealer = RemoteEraseRecord.KeyStoreSealer

  fun ownsInstance(instance: String): Boolean = instance == INSTANCE

  // Settings. All of these need the unlocked database.

  enum class PairResult { PAIRED, INVALID_KEY, NO_ACCOUNT, NO_PUSH, NOT_SAVED }

  fun pairing(): RemoteErasePairing? = synchronized(lock) {
    if (host.isUnlocked()) host.pairing?.takeUnless { it.removed } else null
  }

  fun pair(context: Context, controllerPublicKey: String): PairResult = synchronized(lock) {
    val account = host.accountId() ?: return PairResult.NO_ACCOUNT
    val created = RemoteErasePairing.create(account, Build.MODEL.orEmpty(), controllerPublicKey) ?: return PairResult.INVALID_KEY
    if (!RemoteEraseRecord.reset(context, sealer)) return PairResult.NOT_SAVED
    host.pairing = created
    if (!host.register(context)) {
      host.pairing = null
      return PairResult.NO_PUSH
    }
    PairResult.PAIRED
  }

  /** Null leaves that permission as it is. False if the change was not saved or Collie has no passphrase to lock with. */
  fun setAllowed(context: Context, lock: Boolean? = null, erase: Boolean? = null): Boolean = synchronized(this.lock) {
    val current = host.pairing?.takeUnless { it.removed } ?: return false
    @Suppress("NAME_SHADOWING")
    val lock = lock ?: current.lockAllowed

    @Suppress("NAME_SHADOWING")
    val erase = erase ?: current.eraseAllowed
    if (lock == current.lockAllowed && erase == current.eraseAllowed) return true
    if (lock && !current.lockAllowed && !host.isPassphraseReady(context)) return false
    val updated = current.withPermissions(lock, erase)
    // The database goes first. If the app stops between the two writes, the next unlock repairs the record.
    host.pairing = updated
    val saved = writeRecordFor(context, updated)
    offerIfNeeded(context, updated)
    saved
  }

  /** Stops accepting commands at once, then tells the computer when that is still possible. */
  fun remove(context: Context): Boolean = synchronized(lock) {
    // The pairing stays visible after a failure, so the user can try again.
    if (!RemoteEraseRecord.reset(context, sealer)) return false
    val current = host.pairing
    val farewell = current?.withPermissions(lock = false, erase = false)?.copy(removed = true)
    host.pairing = farewell?.takeIf { it.isWorthSending }
    if (host.pairing != null) host.sendOffer()
    host.unregister(context)
    true
  }

  // App events.

  /** The database has just become readable, or the app came to the foreground. */
  @JvmStatic
  fun onUnlocked(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    synchronized(lock) {
      if (!host.isUnlocked()) return
      val current = host.pairing
      if (current == null) {
        // Written every time, so a leftover from an interrupted change cannot stay active without the user seeing it.
        RemoteEraseRecord.write(context, RemoteEraseRecord.unused(), sealer)
        return
      }
      if (current.removed) {
        host.sendOffer()
        return
      }
      val account = host.accountId()
      if (account != null && account != current.accountId) {
        Log.w(TAG, "This phone now belongs to another account. Removing the pairing.")
        forget(context)
        return
      }
      if (current.lockAllowed && !host.isPassphraseReady(context)) {
        setAllowed(context, lock = false)
      }
      val repaired = repairRecord(context, host.pairing ?: return)
      // Finds out whether the push address changed while the phone was locked or the user switched distributors.
      host.register(context)
      offerIfNeeded(context, repaired)
      if (!repaired.isConfirmed) return
    }
    // Repeated here in case the app stopped, or saving failed, right after the confirmation.
    host.removeOldVersion(context)
  }

  /** Runs without the database. Retries an erase that Android refused or that was interrupted. */
  @JvmStatic
  fun resumePendingErase(context: Context) {
    if (!CollieFlags.remoteRecovery || !RemoteEraseRecord.exists(context)) return
    SignalExecutors.BOUNDED_IO.execute {
      synchronized(lock) {
        if (!RemoteRecoveryHandler.isDirectBootLocked(context)) retryPendingErase(context)
      }
    }
  }

  @VisibleForTesting
  internal fun retryPendingErase(context: Context) {
    val record = RemoteEraseRecord.read(context, sealer) ?: return
    if (record.pendingEraseId == null) return
    val now = host.now()
    if (record.hasPendingErase(now) && record.clockHighWater <= now + RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS) {
      eraseOrLock(context)
    } else {
      // The owner may have cancelled it since. If not, the computer sends it again.
      Log.i(TAG, "Dropped an erase that is too old to try again.")
      val handled = record.handled.filter { it.commandId != record.pendingEraseId }
      RemoteEraseRecord.write(context, record.copy(pendingEraseId = null, pendingEraseUntil = 0, handled = handled), sealer)
    }
  }

  /** Remote lock has no effect without an app passphrase, so it is turned off and the computer is told. */
  fun onPassphraseDisabled(context: Context) {
    synchronized(lock) {
      if (!host.isUnlocked()) return
      val current = host.pairing ?: return
      if (current.lockAllowed) setAllowed(context, lock = false)
    }
  }

  /** Relinking the same account keeps the pairing. A different account must pair again. */
  @JvmStatic
  fun onAccountChanging(newAccountId: String) {
    if (!CollieFlags.remoteRecovery || !AppDependencies.isInitialized) return
    synchronized(lock) {
      val current = host.pairing ?: return
      if (current.accountId != newAccountId) forget(AppDependencies.application)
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
  internal fun needsDistributor(): Boolean = CollieFlags.remoteRecovery && synchronized(lock) { !host.isUnlocked() || pairing() != null }

  // Push callbacks for [INSTANCE].

  fun onNewEndpoint(context: Context, endpoint: PushEndpoint) {
    if (endpoint.temporary) return
    val keys = endpoint.pubKeySet ?: return
    synchronized(lock) {
      // A locked phone asks for the address again after unlocking.
      if (!host.isUnlocked()) return
      val current = host.pairing?.takeUnless { it.removed } ?: return
      val updated = current.withAddress(endpoint.url, keys.pubKey, keys.auth)
      if (updated !== current) host.pairing = updated
      offerIfNeeded(context, updated)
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
      if (!host.isUnlocked()) return
      val current = host.pairing ?: return
      if (confirmation.pairingSecret != current.pairingSecret || confirmation.generation != current.generation ||
        confirmation.sequence != current.sequence
      ) {
        return
      }
      host.pairing = current.copy(confirmedSequence = confirmation.sequence)
      true
    }
    if (replaced) host.removeOldVersion(context)
  }

  @VisibleForTesting
  internal fun onCommand(context: Context, body: ByteArray): String = synchronized(lock) {
    val outcome = decide(context, body)
    Log.i(TAG, "Remote command: $outcome")
    outcome
  }

  private fun decide(context: Context, body: ByteArray): String {
    val record = RemoteEraseRecord.read(context, sealer) ?: return "record_unavailable"
    val now = host.now()
    val accepted = when (val decision = RemoteEraseProtocol.verify(body, record::digest, now)) {
      is RemoteEraseProtocol.Decision.Accepted -> decision
      is RemoteEraseProtocol.Decision.Rejected -> return decision.reason
    }
    val command = accepted.command
    if (command.product != RemoteRecoveryProtocol.expectedProduct()) return "product_mismatch"
    val tolerance = RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS
    if (record.clockHighWater > now + tolerance) return "clock_rollback"

    val isErase = command.action == RemoteRecoveryProtocol.Action.ERASE
    // The computer repeats an erase until it is cancelled. That is a reason to try again, not a replay.
    if (isErase && record.pendingEraseId == command.commandId) {
      val until = maxOf(record.pendingEraseUntil, accepted.usableUntil)
      RemoteEraseRecord.write(context, record.copy(clockHighWater = maxOf(record.clockHighWater, now), pendingEraseUntil = until), sealer)
      return eraseOrLock(context)
    }
    val known = record.handled.filter { it.forgetAfter > now }
    if (known.any { it.commandId == command.commandId }) return "replay"
    if (!isErase && !host.isPassphraseReady(context)) return "passphrase_lock_disabled"

    val forgetAfter = (if (command.expiresAt == 0L) now + 2 * RemoteEraseProtocol.FRESH_SECONDS else command.expiresAt) + 2 * tolerance
    // A new erase replaces one that Android refused. That one never ran, so it may still count when it is sent again.
    val done = if (isErase) known.filter { it.commandId != record.pendingEraseId } else known
    val updated = record.copy(
      clockHighWater = maxOf(record.clockHighWater, now),
      pendingEraseId = if (isErase) command.commandId else record.pendingEraseId,
      pendingEraseUntil = if (isErase) accepted.usableUntil else record.pendingEraseUntil,
      handled = (done + RemoteEraseRecord.Handled(command.commandId, forgetAfter))
        .sortedBy { it.forgetAfter }.takeLast(RemoteEraseRecord.MAX_HANDLED),
    )
    val saved = RemoteEraseRecord.write(context, updated, sealer)
    if (isErase) return eraseOrLock(context)
    if (!saved) return "not_saved"
    host.lockApp(context)
    return "locked"
  }

  private fun eraseOrLock(context: Context): String {
    Log.w(TAG, "Erasing all app data on request of the owner.")
    val erased = runCatching { host.eraseApp(context) }.getOrDefault(false)
    if (erased) return "erased"
    host.lockApp(context)
    return "erase_failed"
  }

  private fun writeRecordFor(context: Context, pairing: RemoteErasePairing): Boolean {
    val old = RemoteEraseRecord.read(context, sealer)
    val updated = RemoteEraseRecord(
      lockDigest = pairing.digest(RemoteRecoveryProtocol.Action.LOCK) ?: RemoteEraseRecord.randomDigest(),
      eraseDigest = pairing.digest(RemoteRecoveryProtocol.Action.ERASE) ?: RemoteEraseRecord.randomDigest(),
      clockHighWater = old?.clockHighWater ?: 0,
    )
    return RemoteEraseRecord.write(context, updated, sealer) || RemoteEraseRecord.reset(context, sealer).let { false }
  }

  private fun repairRecord(context: Context, pairing: RemoteErasePairing): RemoteErasePairing {
    if (!pairing.lockAllowed && !pairing.eraseAllowed) {
      writeRecordFor(context, pairing)
      return pairing
    }
    val record = RemoteEraseRecord.read(context, sealer)
    // Every permission change also changes the secret, so comparing what is allowed also finds what is not any more.
    val matches = record != null && RemoteRecoveryProtocol.Action.entries.all { action ->
      pairing.digest(action)?.contentEquals(record.digest(action)) ?: true
    }
    if (matches) return pairing
    // The list of handled commands cannot be trusted either, so nothing sent before may count any more.
    val renewed = pairing.withPermissions(pairing.lockAllowed, pairing.eraseAllowed)
    host.pairing = renewed
    writeRecordFor(context, renewed)
    return renewed
  }

  private fun forget(context: Context) {
    RemoteEraseRecord.reset(context, sealer)
    host.pairing = null
    host.unregister(context)
  }

  private fun offerIfNeeded(context: Context, pairing: RemoteErasePairing) {
    if (pairing.isConfirmed || !pairing.isWorthSending) return
    val waiting = pairing.sentSequence == pairing.sequence &&
      host.now() * 1000 - pairing.sentAt in 0 until RESEND_OFFER_MS
    if (!waiting) host.sendOffer()
  }

  // Used by the job that sends the offer.

  internal fun offerToSend(): RemoteErasePairing? = synchronized(lock) {
    if (host.isUnlocked()) host.pairing?.takeIf { !it.isConfirmed && it.isWorthSending } else null
  }

  internal fun onOfferSent(sent: RemoteErasePairing) = synchronized(lock) {
    val current = host.pairing ?: return
    if (current.installationId != sent.installationId || current.sequence != sent.sequence) return
    host.pairing = if (current.removed) null else current.copy(sentSequence = sent.sequence, sentAt = host.now() * 1000)
  }
}
