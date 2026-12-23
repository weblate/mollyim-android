/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import im.molly.unifiedpush.receiver.EncryptedPush.ReplayState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupOffer
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferMessage.Reason
import java.io.IOException

/**
 * The phone's rules of `backup-offer/v1`. It holds at most one offer, in memory only.
 *
 * Every step runs under [lock]. Changes of the account, the receiver, its import and the app lock take the same lock and
 * call [cancelAll], so none of them can happen between a check and what depends on it. The lock is never held while
 * waiting for the owner or the network.
 */
internal class BackupOfferGate(private val lock: Any, private val phone: Phone) {

  /** What the gate reads from and writes to the phone. All of it is called with the lock held. */
  interface Phone {
    fun isLocked(): Boolean
    fun acceptsOffers(): Boolean

    /** The account together with its confirmed, active v4 receiver, or null when there is none. */
    fun owner(): Owner?
    fun now(): Long
    fun clockHighWater(): Long?
    fun seenOffers(): List<ReplayState.Seen>?

    /** Stores both in one acknowledged write. Returns false if that failed. */
    fun commit(clockHighWater: Long, seenOffers: List<ReplayState.Seen>): Boolean
    fun offerArrived(offerId: String, expiresAt: Long)
    fun offerGone()
  }

  data class Owner(val account: String, val receiverId: String, val instance: String, val epoch: Long, val importId: String)

  enum class Ended { GONE, EXPIRED, WRONG_NUMBERS }

  /** What the owner sees. It holds neither the token nor the number. */
  class Request(val offerId: String, val address: String, val tunnel: String?, val expiresAt: Long)

  sealed interface Opened {
    class Showing(val request: Request) : Opened
    class Unavailable(val why: Ended) : Opened
  }

  sealed interface Confirmation {
    data object NotSixDigits : Confirmation
    class WrongNumber(val triesLeft: Int) : Confirmation
    class Unavailable(val why: Ended) : Confirmation
    class Accepted(val attempt: Attempt) : Confirmation
  }

  /** One confirmation. Whether it is still the current one decides if its answer may be stored, not who it was made for. */
  class Attempt internal constructor(val offer: BarkupOffer, internal val owner: Owner, internal val expiresAt: Long) {
    private val cancelled = CompletableDeferred<Unit>()

    /** Returns once the attempt is cancelled. Cancelling after the connection was stored has no effect. */
    suspend fun awaitCancelled() = cancelled.await()
    internal fun cancel() {
      cancelled.complete(Unit)
    }
  }

  class AttemptEnded(val why: Ended) : IOException("The backup request is no longer valid")

  private class Pending(val offerId: String, val expiresAt: Long, val line: String, val offer: BarkupOffer, val owner: Owner) {
    /** The screen that shows this offer now. */
    var viewer: Any? = null
    var wrongNumbers = 0
  }

  private var pending: Pending? = null
  private var pairing: Attempt? = null

  private val internalChanges = MutableStateFlow(0L)

  /** Changes whenever an offer was forgotten, so an open request can look again. */
  val changes: StateFlow<Long> = internalChanges

  /** Handles a decrypted message for connector [instance]. Returns why it was dropped, or null if the owner was told. */
  fun receive(plaintext: ByteArray, instance: String): Reason? = synchronized(lock) {
    if (phone.isLocked()) return Reason.LOCKED
    if (!phone.acceptsOffers()) return Reason.REQUESTS_OFF
    try {
      accept(BackupOfferMessage.parse(plaintext), instance)
      null
    } catch (e: BackupOfferMessage.Rejected) {
      e.reason
    }
  }

  private fun accept(message: BackupOfferMessage, instance: String) {
    fun drop(reason: Reason): Nothing = throw BackupOfferMessage.Rejected(reason)

    val owner = phone.owner() ?: drop(Reason.RECEIVER_MISMATCH)
    if (instance != owner.instance || message.instance != owner.instance || message.receiverId != owner.receiverId ||
      message.epoch != owner.epoch || message.importId != owner.importId
    ) {
      drop(Reason.RECEIVER_MISMATCH)
    }

    val now = phone.now()
    if (message.expiresAt - message.issuedAt !in 1..MAX_LIFETIME_SECONDS || message.issuedAt > now + TOLERANCE_SECONDS) drop(Reason.INVALID_TIME)
    if (message.expiresAt <= now) drop(Reason.EXPIRED)
    if (now < (phone.clockHighWater() ?: drop(Reason.NOT_SAVED))) drop(Reason.CLOCK_ROLLBACK)

    val seen = phone.seenOffers()?.filter { it.expiresAt + TOLERANCE_SECONDS > now } ?: drop(Reason.NOT_SAVED)
    if (seen.any { it.eventId == message.offerId }) drop(Reason.DUPLICATE)
    if (seen.size >= MAX_SEEN) drop(Reason.TOO_MANY_OFFERS)

    val (offer, offerExpiresAt) = BackupOfferMessage.checkOffer(message.offer)
    if (offerExpiresAt != message.expiresAt) drop(Reason.INVALID_OFFER)
    if (pairing != null || pending?.let { it.viewer != null && now < it.expiresAt } == true) drop(Reason.BUSY)

    if (!phone.commit(now, seen + ReplayState.Seen(message.offerId, message.expiresAt))) drop(Reason.NOT_SAVED)
    forgetPending()
    pending = Pending(message.offerId, message.expiresAt, message.offer, offer, owner)
    phone.offerArrived(message.offerId, message.expiresAt)
  }

  /** The screen [viewer] shows the waiting request, if it is still [offerId]. It never opens another one. */
  fun open(offerId: String, viewer: Any): Opened = synchronized(lock) {
    when (val current = current(offerId)) {
      is Current.No -> {
        // A notification can outlive its offer, for example when the app was restarted.
        if (pending == null) phone.offerGone()
        Opened.Unavailable(current.why)
      }
      is Current.Yes -> {
        current.pending.viewer = viewer
        val routes = checkNotNull(current.pending.offer.privateRoutes)
        val address = routes.origins.first()
        val tunnel = routes.tunnel?.toString()?.removeSuffix("/")
        Opened.Showing(Request(offerId, "https://${address.host}:${address.port}", tunnel, current.pending.expiresAt))
      }
    }
  }

  /**
   * [viewer] no longer shows the request, and it was not answered. A newer offer may replace it now, unless another screen
   * has opened it in the meantime.
   */
  fun hide(offerId: String, viewer: Any): Unit = synchronized(lock) {
    pending?.takeIf { it.offerId == offerId && it.viewer === viewer }?.viewer = null
  }

  fun isWaiting(offerId: String): Boolean = synchronized(lock) { pending?.offerId == offerId }

  /** The owner said no, or the time is over. A confirmation that is already pairing is not affected. */
  fun decline(offerId: String): Unit = synchronized(lock) {
    if (pending?.offerId == offerId) forgetPending()
  }

  /** Drops whatever waits for an answer, for example because the owner turned these requests off. */
  fun declineWaiting(): Unit = synchronized(lock) { forgetPending() }

  /** The owner typed [entry]. The right number uses up the offer and starts an attempt with its own handle. */
  fun confirm(offerId: String, entry: String): Confirmation = synchronized(lock) {
    val waiting = when (val current = current(offerId)) {
      is Current.No -> return Confirmation.Unavailable(current.why)
      is Current.Yes -> current.pending
    }
    if (waiting.viewer == null) return Confirmation.Unavailable(Ended.GONE)
    if (!SIX_DIGITS.matches(entry)) return Confirmation.NotSixDigits
    if (entry != BackupOfferMessage.confirmationCode(waiting.line)) {
      waiting.wrongNumbers++
      if (waiting.wrongNumbers < MAX_WRONG_NUMBERS) return Confirmation.WrongNumber(MAX_WRONG_NUMBERS - waiting.wrongNumbers)
      forgetPending()
      return Confirmation.Unavailable(Ended.WRONG_NUMBERS)
    }
    forgetPending()
    val attempt = Attempt(waiting.offer, waiting.owner, waiting.expiresAt)
    pairing = attempt
    Confirmation.Accepted(attempt)
  }

  /** Runs right before each use of the network. Ends [attempt] and throws if it may not go on. */
  fun checkBeforeNetwork(attempt: Attempt): Unit = synchronized(lock) {
    if (pairing !== attempt) throw AttemptEnded(Ended.GONE)
    val now = phone.now()
    val why = when {
      now >= attempt.expiresAt -> Ended.EXPIRED
      !maySave(attempt) || now < (phone.clockHighWater() ?: Long.MAX_VALUE) -> Ended.GONE
      else -> return
    }
    cancel(attempt)
    throw AttemptEnded(why)
  }

  /**
   * The server accepted [attempt]'s token. Runs [store] only if that attempt is still the current one. A late answer to a
   * cancelled attempt changes nothing, not even a newer attempt.
   */
  fun finish(attempt: Attempt, store: () -> Boolean): Boolean = synchronized(lock) {
    if (pairing !== attempt) return false
    var stored = false
    try {
      stored = maySave(attempt) && store()
    } finally {
      if (stored) pairing = null else cancel(attempt)
    }
    stored
  }

  /** Ends [attempt] and no other. */
  fun cancel(attempt: Attempt): Unit = synchronized(lock) {
    if (pairing === attempt) pairing = null
    attempt.cancel()
  }

  /** The app locked, or the account, receiver or import changed. Changing back brings nothing back. */
  fun cancelAll(): Unit = synchronized(lock) {
    pairing?.let(::cancel)
    forgetPending()
  }

  private fun maySave(attempt: Attempt): Boolean = !phone.isLocked() && phone.owner() == attempt.owner

  private sealed interface Current {
    class Yes(val pending: Pending) : Current
    class No(val why: Ended) : Current
  }

  private fun current(offerId: String): Current {
    val waiting = pending?.takeIf { it.offerId == offerId } ?: return Current.No(Ended.GONE)
    val now = phone.now()
    val why = when {
      phone.isLocked() -> Ended.GONE
      now >= waiting.expiresAt -> Ended.EXPIRED
      now < (phone.clockHighWater() ?: Long.MAX_VALUE) || phone.owner() != waiting.owner -> Ended.GONE
      else -> return Current.Yes(waiting)
    }
    forgetPending()
    return Current.No(why)
  }

  private fun forgetPending() {
    if (pending == null) return
    pending = null
    phone.offerGone()
    internalChanges.value++
  }

  companion object {
    const val CODE_LENGTH = 6
    private const val MAX_LIFETIME_SECONDS = 660L
    private const val TOLERANCE_SECONDS = 60L
    private const val MAX_SEEN = 32
    private const val MAX_WRONG_NUMBERS = 3
    private val SIX_DIGITS = Regex("[0-9]{$CODE_LENGTH}")
  }
}
