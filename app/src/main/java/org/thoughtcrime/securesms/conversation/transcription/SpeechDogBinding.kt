/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.conversation.transcription

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.InputStream
import org.speechdog.ipc.v1.ITranscriptionCallback
import org.speechdog.ipc.v1.ITranscriptionService
import java.security.SecureRandom
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A binding is usable only after the companion proves the UID of its callback. */
internal class SpeechDogBinding(
  context: Context,
  private val identity: SpeechDogIdentity,
  private val executor: Executor,
  private val listener: Listener,
  private val awaitSubmission: (CountDownLatch) -> Boolean = { it.await(10, TimeUnit.SECONDS) },
  private val beforeTransferRegistered: () -> Unit = {},
  private val schedulePreviewAcknowledgement: (Runnable) -> Unit = { SpeechDogCleanupDispatcher.submit(it) },
  private val beforeTeardown: () -> Unit = {}
) : AutoCloseable {
  interface Listener {
    fun onReady()
    fun onResultAvailable(sessionId: Long)
    fun onError(sessionId: Long, code: Int)
    fun onDisconnected()
    fun onSegment(sessionId: Long, startMs: Long, endMs: Long, text: String, acknowledge: () -> Unit) {}
  }

  private val app = context.applicationContext
  private val closed = AtomicBoolean()
  private val cleaned = AtomicBoolean()
  private val teardownFinished = CountDownLatch(1)
  @Volatile private var remoteCancelReturnedFor = 0L
  private var teardownReservation: SpeechDogTeardownSlots.Reservation? = null
  private var handshakeStarted = false
  private val localReleased = AtomicBoolean()
  private val ready = AtomicBoolean()
  private sealed interface Publication { val id: Long }
  private data class Pending(override val id: Long) : Publication
  private data class Available(override val id: Long, val text: String) : Publication
  private val result = AtomicReference<Publication?>(null)
  private val challenge = SecureRandom().nextLong()
  private val handshakeReturned = CountDownLatch(1)
  private val lock = Any()
  private var binding = false
  private var bound = false
  private var receiverRegistered = false
  @Volatile private var expected: VerifiedSpeechDog? = null
  @Volatile private var remote: ITranscriptionService? = null
  @Volatile private var generation = 0L
  private var remoteBinder: IBinder? = null
  private val death = IBinder.DeathRecipient { scheduleClose() }
  @Volatile private var audio: RevocableAudio? = null
  private val request = RequestSlot()
  private var segments = SegmentBounds()
  private var previews = PreviewGate()
  private var streamingRequest = false
  private class Submission { val done = CountDownLatch(1); @Volatile var accepted = false }
  private var submission: Submission? = null
  private var teardownUnconfirmed = false
  private class Cancellation(val id: Long, val pending: Submission?) { val done = CountDownLatch(1); @Volatile var success = false; var abandoned = false }
  private var cancellation: Cancellation? = null

  private val callback = object : ITranscriptionCallback.Stub() {
    override fun onReady(value: Long) {
      val verified = expected ?: return
      if (closed.get() || Binder.getCallingUid() != verified.uid || value != challenge) return
      executor.execute {
        val returned = try { handshakeReturned.await(10, TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        if (!returned) { scheduleClose(); return@execute }
        val service = remote ?: return@execute
        if (closed.get() || identity.service() != verified) { scheduleClose(); return@execute }
        try {
          val currentGeneration = generation
          if (currentGeneration <= 0) { scheduleClose(); return@execute }
          service.confirmHandshake(challenge, currentGeneration, this)
          if (!closed.get() && ready.compareAndSet(false, true)) listener.onReady()
        } catch (_: Exception) { scheduleClose() }
      }
    }

    override fun onResult(generation: Long, sessionId: Long, transcript: String) {
      if (Binder.getCallingUid() != expected?.uid || generation != this@SpeechDogBinding.generation) return
      if (transcript.length > 256 * 1024) { scheduleClose(); return }
      if (!finishAudio(sessionId) || closed.get() || !ready.get()) return
      val pending = result.get() as? Pending ?: return
      if (pending.id != sessionId) return
      var published = false
      TranscriptionSessions.publish(this@SpeechDogBinding) { published = result.compareAndSet(pending, Available(sessionId, transcript)) }
      if (published) listener.onResultAvailable(sessionId)
    }

    override fun onError(generation: Long, sessionId: Long, error: Int) {
      if (Binder.getCallingUid() != expected?.uid || generation != this@SpeechDogBinding.generation) return
      if (!finishAudio(sessionId, teardownMayBeUnconfirmed(error)) || closed.get() || !ready.get()) return
      val pending = result.get() as? Pending ?: return
      if (pending.id == sessionId && result.compareAndSet(pending, null)) listener.onError(sessionId, error)
    }

    override fun onSegment(generation: Long, sessionId: Long, sequence: Long, startMs: Long, endMs: Long, text: String) {
      if (Binder.getCallingUid() != expected?.uid || generation != this@SpeechDogBinding.generation) return
      TranscriptionSessions.publish(this@SpeechDogBinding) {
        val accepted = synchronized(lock) {
          audio != null && streamingRequest && request.matches(sessionId) && previews.accept(sequence) && segments.accept(startMs, endMs, text)
        }
        if (!closed.get() && ready.get() && accepted) {
          listener.onSegment(sessionId, startMs, endMs, text) { acknowledgeSegment(generation, sessionId, sequence) }
        }
      }
    }
  }

  private fun acknowledgeSegment(expectedGeneration: Long, sessionId: Long, sequence: Long) {
    val task = Runnable {
      val allowed = synchronized(lock) {
        !closed.get() && ready.get() && audio != null && generation == expectedGeneration && request.matches(sessionId) && previews.acknowledge(sessionId, sequence)
      }
      if (allowed) runCatching { remote?.ackSegment(expectedGeneration, sessionId, sequence, callback) }
    }
    schedulePreviewAcknowledgement(task)
  }

  /** Blocking operations; call off the main thread. A Binder failure is an ambiguous result. */
  fun modelState(packId: String): Int {
    check(!closed.get() && ready.get())
    return requireNotNull(remote).getModelState(generation, packId, callback)
  }

  fun installModel(packId: String, asr: ParcelFileDescriptor, vad: ParcelFileDescriptor): Int {
    check(!closed.get() && ready.get())
    return requireNotNull(remote).installModel(generation, packId, asr, vad, callback)
  }

  internal fun isUsable(): Boolean = !closed.get() && ready.get()

  /** Returns a pending result only while the vault is unlocked. */
  fun takeResult(id: Long): String? = TranscriptionSessions.consume(this) {
    val pending = result.get() as? Available
    if (pending?.id == id && result.compareAndSet(pending, null)) pending.text else null
  }

  private fun finishAudio(id: Long, unconfirmed: Boolean = false): Boolean {
    val transfer = synchronized(lock) {
      if (audio == null || !request.matches(id) || (closed.get() && teardownReservation != null)) return false
      if (unconfirmed) teardownUnconfirmed = true
      audio.also { it?.revoke(); audio = null; if (submission == null) request.clear() }
    }
    transfer?.close()
    return true
  }

  /** Submit from a background thread. The source is consumed once and owned by this binding. */
  fun transcribe(input: InputStream, mimeType: String = "audio/aac", streaming: Boolean = false): Long {
    val service = remote
    if (closed.get() || !ready.get() || service == null) { input.close(); return 0L }
    val transfer = revocableAudio(input)
    val submitted = Submission()
    val requestId = synchronized(lock) {
      if (closed.get() || !ready.get() || teardownUnconfirmed || audio != null || result.get() != null || cancellation != null) return@synchronized 0L
      beforeTransferRegistered()
      val id = request.reserve()
      if (id == 0L) return@synchronized 0L
      audio = transfer
      segments = SegmentBounds()
      previews = PreviewGate(id)
      streamingRequest = streaming
      result.set(Pending(id))
      submission = submitted
      id
    }
    if (requestId == 0L) { transfer.close(); return 0L }
    var ambiguous = false
    val id = try {
      if (streaming) service.transcribeSegments(generation, requestId, transfer.readEnd, mimeType, callback)
      else service.transcribe(generation, requestId, transfer.readEnd, mimeType, callback)
    } catch (_: Exception) { ambiguous = true; 0L }
    submitted.accepted = id == requestId || ambiguous
    var shouldCancel = false
    var shouldClose = false
    val start = synchronized(lock) {
      if (ambiguous) teardownUnconfirmed = true
      if (submission === submitted && !(ambiguous && teardownReservation != null)) submission = null
      val shouldStart = if (id == requestId && !closed.get() && audio === transfer && request.matches(id)) true else {
        if (closed.get() && teardownReservation != null && cancellation == null) {
          shouldCancel = false
        } else if (teardownReservation != null && cancellation == null && (ambiguous || (audio === transfer && id > 0))) {
          teardownUnconfirmed = true
          closed.set(true)
          ready.set(false)
          result.set(null)
          transfer.revoke()
          shouldClose = true
        } else if (audio === transfer) {
          audio = null
          request.clear()
          val pending = result.get()
          if (pending is Pending && pending.id == requestId) result.compareAndSet(pending, null)
          shouldCancel = ambiguous || id > 0
        } else {
          shouldCancel = if (teardownReservation != null && cancellation != null) false else cancellation?.abandoned ?: (closed.get() || ambiguous)
          if (cancellation == null && !ambiguous) request.clear()
        }
        if (id > 0 && shouldCancel) teardownUnconfirmed = true
        false
      }
      submitted.done.countDown()
      shouldStart
    }
    if (start) transfer.start() else {
      transfer.close()
      if (shouldClose) close()
      val cancelId = if (ambiguous && shouldCancel) requestId else if (id > 0 && shouldCancel) id else 0L
      if (cancelId > 0) SpeechDogCleanupDispatcher.submit(Runnable { runCatching { service.cancel(generation, cancelId, callback) } })
    }
    return if (id == requestId) id else 0L
  }

  private val connection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
      val verified = expected
      if (closed.get() || verified == null || name != verified.component) { scheduleClose(); return }
      val service = ITranscriptionService.Stub.asInterface(binder)
      try {
        synchronized(lock) {
          if (closed.get()) return
          binder.linkToDeath(death, 0)
          remoteBinder = binder
          remote = service
          handshakeStarted = true
        }
        executor.execute {
          try { if (!closed.get()) generation = service.handshake(challenge, callback) }
          catch (_: Exception) { scheduleClose() }
          finally { handshakeReturned.countDown() }
        }
      } catch (_: Exception) { handshakeReturned.countDown(); scheduleClose() }
    }
    override fun onServiceDisconnected(name: ComponentName) { scheduleClose() }
    override fun onBindingDied(name: ComponentName) { scheduleClose() }
    override fun onNullBinding(name: ComponentName) { scheduleClose() }
  }

  private val replaced = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      if (intent.data?.schemeSpecificPart == SpeechDogIdentity.PACKAGE) scheduleClose()
    }
  }

  /** Call off the main thread: this hashes the installed companion APK. */
  fun bind(): Boolean {
    if (!TranscriptionSessions.register(this)) return false
    val verified = identity.service() ?: run { TranscriptionSessions.remove(this); return false }
    val reservation = SpeechDogTeardownSlots.reserve() ?: run { TranscriptionSessions.remove(this); return false }
    val started = synchronized(lock) {
      if (closed.get() || binding || bound || receiverRegistered) false else {
        teardownReservation = reservation
        binding = true
        expected = verified
        true
      }
    }
    if (!started) { reservation.release(); TranscriptionSessions.remove(this); return false }
    var boundSuccessfully = false
    var bindAttempted = false
    try {
      val filter = IntentFilter(Intent.ACTION_PACKAGE_REPLACED).apply { addDataScheme("package") }
      if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(replaced, filter, Context.RECEIVER_NOT_EXPORTED)
      else @Suppress("DEPRECATION") app.registerReceiver(replaced, filter)
      val receiverClaimed = synchronized(lock) {
        if (closed.get()) false else { receiverRegistered = true; true }
      }
      if (!receiverClaimed) { app.unregisterReceiver(replaced); return false }
      bindAttempted = true
      val acquired = app.bindService(Intent().setComponent(verified.component), connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
      boundSuccessfully = synchronized(lock) {
        if (acquired && !closed.get()) { bound = true; true } else false
      }
    } catch (_: Exception) {
      boundSuccessfully = false
    } finally {
      if (bindAttempted && !boundSuccessfully) runCatching { app.unbindService(connection) }
      val removeReceiver = synchronized(lock) {
        binding = false
        if (!boundSuccessfully && receiverRegistered) { receiverRegistered = false; true } else false
      }
      if (removeReceiver) runCatching { app.unregisterReceiver(replaced) }
      if (!boundSuccessfully) close()
    }
    return boundSuccessfully
  }

  internal fun revoke() {
    synchronized(lock) {
      closed.set(true)
      ready.set(false)
      result.set(null)
      audio?.revoke()
    }
  }

  /** Call off the main thread. False means termination was not confirmed. */
  fun cancel(): Boolean = cancel(false)

  private fun cancel(waitForSubmission: Boolean): Boolean {
    var transfer: RevocableAudio? = null
    var id = 0L
    var pending: Submission? = null
    var owner = false
    val state: Cancellation
    synchronized(lock) {
      val existing = cancellation
      if (existing != null) state = existing
      else {
        result.set(null)
        if (audio == null && submission == null) return !teardownUnconfirmed
        audio?.revoke()
        id = request.clear()
        pending = submission
        state = Cancellation(id, pending)
        cancellation = state
        owner = true
        transfer = audio
        audio = null
      }
    }
    if (!owner) {
      return try {
        val finished = if (waitForSubmission) { state.done.await(); true } else state.done.await(20, TimeUnit.SECONDS)
        if (finished && waitForSubmission && state.abandoned) {
          state.pending?.done?.await()
          if (state.pending?.accepted == true && state.id > 0) runCatching { requireNotNull(remote).cancel(generation, state.id, callback); remoteCancelReturnedFor = state.id }
        }
        finished && state.success
      } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
    }
    try {
      transfer?.close()
      val submitted = try { pending?.done?.let { if (waitForSubmission) { it.await(); true } else awaitSubmission(it) } ?: true } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
      val needsRemote = id > 0 && (pending == null || pending?.accepted == true)
      if (!submitted) {
        val lateReply = synchronized(lock) {
          teardownUnconfirmed = true
          state.abandoned = true
          pending != null && pending!!.done.count == 0L && pending!!.accepted && id > 0
        }
        if (synchronized(lock) { teardownReservation != null }) close()
        else if (lateReply) SpeechDogCleanupDispatcher.submit(Runnable { runCatching { remote?.cancel(generation, id, callback) } })
      }
      state.success = submitted && (!needsRemote || runCatching { requireNotNull(remote).cancel(generation, id, callback); remoteCancelReturnedFor = id }.isSuccess) && synchronized(lock) { !teardownUnconfirmed }
      return state.success
    } finally {
      state.done.countDown()
      synchronized(lock) { if (state.success && cancellation === state) cancellation = null }
    }
  }

  private fun scheduleClose() { close() }

  /** Revoke and release local Android resources independently of remote cleanup. */
  internal fun releaseLocal() {
    revoke()
    val transfer = synchronized(lock) { audio }
    transfer?.close()
    requestTeardown()
    if (!localReleased.compareAndSet(false, true)) return
    TranscriptionSessions.remove(this)
    val resources = synchronized(lock) {
      Triple(bound, receiverRegistered, remoteBinder).also { bound = false; receiverRegistered = false; remoteBinder = null }
    }
    if (resources.first) runCatching { app.unbindService(connection) }
    if (resources.second) runCatching { app.unregisterReceiver(replaced) }
    runCatching { resources.third?.unlinkToDeath(death, 0) }
    listener.onDisconnected()
  }

  private fun requestTeardown() {
    val reservation = synchronized(lock) { teardownReservation } ?: return
    if (!cleaned.compareAndSet(false, true)) return
    reservation.submit {
      try {
        beforeTeardown()
        val waitForHandshake = synchronized(lock) { handshakeStarted }
        if (waitForHandshake) handshakeReturned.await()
        cancel(true)
        runCatching { remote?.closeHandshake(generation, callback) }
      } finally { teardownFinished.countDown() }
    }
  }

  /** Test synchronization: true only if remote cancel returned normally for this request. */
  internal fun awaitRemoteCancelReturn(id: Long, timeout: Long, unit: TimeUnit): Boolean =
    id > 0 && teardownFinished.await(timeout, unit) && remoteCancelReturnedFor == id

  override fun close() { releaseLocal() }
}
