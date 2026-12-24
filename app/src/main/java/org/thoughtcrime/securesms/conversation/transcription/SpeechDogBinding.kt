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
import android.os.Bundle
import android.os.IBinder
import im.collie.speechdog.ipc.v1.ITranscriptionCallback
import im.collie.speechdog.ipc.v1.ITranscriptionService
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class SpeechDogServiceInfo(
  val apiVersion: Int,
  val modelReady: Boolean,
  val modelName: String = "",
  val languages: List<String> = emptyList(),
  val features: Set<String> = emptySet(),
  val maxAudioBytes: Int = SpeechDogContract.DEFAULT_MAX_AUDIO_BYTES,
  val maxAudioSeconds: Int = SpeechDogContract.DEFAULT_MAX_AUDIO_SECONDS
) {
  companion object {
    fun fromBundle(bundle: Bundle?): SpeechDogServiceInfo? {
      if (bundle == null) return null
      val apiVersion = bundle.getInt(SpeechDogContract.INFO_API_VERSION, 0)
      if (apiVersion != SpeechDogContract.API_VERSION_V1) return null
      return SpeechDogServiceInfo(
        apiVersion = apiVersion,
        modelReady = bundle.getBoolean(SpeechDogContract.INFO_MODEL_READY, false),
        modelName = bundle.getString(SpeechDogContract.INFO_MODEL_NAME).orEmpty(),
        languages = bundle.getStringArrayList(SpeechDogContract.INFO_LANGUAGES).orEmpty(),
        features = bundle.getStringArrayList(SpeechDogContract.INFO_FEATURES).orEmpty().toSet(),
        maxAudioBytes = bundle.getInt(SpeechDogContract.INFO_MAX_AUDIO_BYTES, SpeechDogContract.DEFAULT_MAX_AUDIO_BYTES),
        maxAudioSeconds = bundle.getInt(SpeechDogContract.INFO_MAX_AUDIO_SECONDS, SpeechDogContract.DEFAULT_MAX_AUDIO_SECONDS)
      )
    }
  }
}

/**
 * A binding verifies SpeechDog identity before binding, after connecting, and before sending audio,
 * and rejects any Binder callback whose calling UID does not match the verified companion UID.
 */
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
    fun onReady(info: SpeechDogServiceInfo)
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
  private val localReleased = AtomicBoolean()
  private val ready = AtomicBoolean()
  private sealed interface Publication { val id: Long }
  private data class Pending(override val id: Long) : Publication
  private data class Available(override val id: Long, val text: String) : Publication
  private val result = AtomicReference<Publication?>(null)
  private val lock = Any()
  private var binding = false
  private var bound = false
  private var receiverRegistered = false
  @Volatile private var expected: SpeechDogInstallStatus.Verified? = null
  @Volatile private var remote: ITranscriptionService? = null
  @Volatile private var serviceInfo: SpeechDogServiceInfo? = null
  private var remoteBinder: IBinder? = null
  private val death = IBinder.DeathRecipient { scheduleClose() }
  @Volatile private var audio: RevocableAudio? = null
  private val request = RequestSlot()
  private var activePending: Pending? = null
  private var segments = SegmentBounds()
  private var previews = PreviewGate()
  private var streamingRequest = false
  private class Submission {
    val done = CountDownLatch(1)
    @Volatile var accepted = false
    @Volatile var sessionId = 0L
  }
  private var submission: Submission? = null
  private var teardownUnconfirmed = false
  private class Cancellation(val id: Long, val pending: Submission?) { val done = CountDownLatch(1); @Volatile var success = false; var abandoned = false }
  private var cancellation: Cancellation? = null

  private val callback = object : ITranscriptionCallback.Stub() {
    override fun onSegment(sessionId: Long, sequence: Long, startMs: Long, endMs: Long, text: String?) {
      if (Binder.getCallingUid() != expected?.uid) return
      val segmentText = text ?: return
      TranscriptionSessions.publish(this@SpeechDogBinding) {
        val accepted = synchronized(lock) {
          audio != null && streamingRequest && request.matches(sessionId) && previews.accept(sessionId, sequence) && segments.accept(startMs, endMs, segmentText)
        }
        if (!closed.get() && ready.get() && accepted) {
          listener.onSegment(sessionId, startMs, endMs, segmentText) { acknowledgeSegment(sessionId, sequence) }
        }
      }
    }

    override fun onResult(sessionId: Long, transcript: String?) {
      if (Binder.getCallingUid() != expected?.uid) return
      val resultText = transcript ?: ""
      if (resultText.length > 256 * 1024) { scheduleClose(); return }
      val pending = finishAudio(sessionId) ?: return
      if (closed.get() || !ready.get()) return
      var published = false
      TranscriptionSessions.publish(this@SpeechDogBinding) { published = result.compareAndSet(pending, Available(sessionId, resultText)) }
      if (published) listener.onResultAvailable(sessionId)
    }

    override fun onError(sessionId: Long, error: Int) {
      if (Binder.getCallingUid() != expected?.uid) return
      val pending = finishAudio(sessionId, teardownMayBeUnconfirmed(error)) ?: return
      if (closed.get() || !ready.get()) return
      if (result.compareAndSet(pending, null)) listener.onError(sessionId, error)
    }
  }

  private fun acknowledgeSegment(sessionId: Long, sequence: Long) {
    val task = Runnable {
      val allowed = synchronized(lock) {
        !closed.get() && ready.get() && audio != null && request.matches(sessionId) && previews.acknowledge(sessionId, sequence)
      }
      if (allowed) runCatching { remote?.ackSegment(sessionId, sequence, callback) }
    }
    schedulePreviewAcknowledgement(task)
  }

  /** Blocking operation; call off the main thread. Re-verifies companion identity before querying. */
  fun queryServiceInfo(): SpeechDogServiceInfo? {
    val service = remote
    val verified = expected
    if (!isUsable() || service == null || verified == null) return null
    if (runCatching { identity.service() }.getOrNull() != verified) { scheduleClose(); return null }
    val info = runCatching { SpeechDogServiceInfo.fromBundle(service.getServiceInfo()) }.getOrNull()
    if (info == null) { scheduleClose(); return null }
    serviceInfo = info
    return info
  }

  internal fun isUsable(): Boolean = synchronized(lock) { !closed.get() && ready.get() && !teardownUnconfirmed }

  /** Returns a pending result only while the vault is unlocked. */
  fun takeResult(id: Long): String? = TranscriptionSessions.consume(this) {
    val pending = result.get() as? Available
    if (pending?.id == id && result.compareAndSet(pending, null)) pending.text else null
  }

  private fun finishAudio(id: Long, unconfirmed: Boolean = false): Pending? {
    var pending: Pending? = null
    val transfer = synchronized(lock) {
      if (audio == null || !request.matches(id) || (closed.get() && teardownReservation != null)) return null
      if (unconfirmed) teardownUnconfirmed = true
      pending = activePending
      activePending = null
      audio.also { it?.revoke(); audio = null; if (submission == null) request.clear() }
    }
    transfer?.close()
    return pending
  }

  /** Submit from a background thread. The source is consumed once and owned by this binding. */
  fun transcribe(
    input: InputStream,
    mimeType: String = "audio/aac",
    streaming: Boolean = false,
    languageHint: String? = null
  ): Long {
    val service = remote
    val verified = expected
    if (!isUsable() || service == null || verified == null) { runCatching { input.close() }; return 0L }
    val current = try {
      identity.service()
    } catch (error: Throwable) {
      runCatching { input.close() }
      scheduleClose()
      if (error is Error) throw error
      return 0L
    }
    if (current != verified) { runCatching { input.close() }; scheduleClose(); return 0L }
    val transfer = revocableAudio(input)
    val submitted = Submission()
    val requestId = synchronized(lock) {
      if (closed.get() || !ready.get() || teardownUnconfirmed || audio != null || result.get() != null || cancellation != null) return@synchronized 0L
      beforeTransferRegistered()
      val id = request.reserve()
      if (id == 0L) return@synchronized 0L
      val pending = Pending(id)
      audio = transfer
      activePending = pending
      segments = SegmentBounds()
      previews = PreviewGate()
      streamingRequest = streaming
      result.set(pending)
      submission = submitted
      id
    }
    if (requestId == 0L) { transfer.close(); return 0L }
    val options = Bundle().apply {
      putBoolean(SpeechDogContract.OPTION_STREAMING, streaming)
      if (!languageHint.isNullOrBlank()) putString(SpeechDogContract.OPTION_LANGUAGE_HINT, languageHint)
    }
    var ambiguous = false
    val id = try {
      service.transcribe(requestId, transfer.readEnd, mimeType, options, callback)
    } catch (_: Exception) { ambiguous = true; 0L }
    var shouldCancel = false
    var shouldClose = false
    var acceptedByRemote = false
    val start = synchronized(lock) {
      val earlySessionId = request.active
      val sessionValid = if (id > 0L) request.completeSubmission(id) else false
      acceptedByRemote = id > 0L && (sessionValid || cancellation != null || closed.get())
      submitted.sessionId = when {
        id > 0L -> id
        ambiguous -> earlySessionId.takeIf { it > 0L } ?: requestId
        else -> 0L
      }
      submitted.accepted = acceptedByRemote || ambiguous
      if (ambiguous) teardownUnconfirmed = true
      if (submission === submitted && !(ambiguous && teardownReservation != null)) submission = null
      val shouldStart = if (id > 0L && sessionValid && !closed.get() && audio === transfer) true else {
        if (closed.get() && teardownReservation != null && cancellation == null) {
          shouldCancel = false
        } else if (teardownReservation != null && cancellation == null && (ambiguous || (audio === transfer && id > 0L))) {
          teardownUnconfirmed = true
          closed.set(true)
          ready.set(false)
          result.set(null)
          activePending = null
          transfer.revoke()
          shouldClose = true
        } else if (audio === transfer) {
          audio = null
          request.clear()
          activePending?.let { result.compareAndSet(it, null) }
          activePending = null
          shouldCancel = ambiguous || id > 0L
        } else {
          shouldCancel = if (teardownReservation != null && cancellation != null) false else cancellation?.abandoned ?: (closed.get() || ambiguous)
          if (cancellation == null && !ambiguous) request.clear()
        }
        if (id > 0L && shouldCancel) teardownUnconfirmed = true
        false
      }
      submitted.done.countDown()
      shouldStart
    }
    if (start) transfer.start() else {
      transfer.close()
      if (shouldClose) close()
      val cancelId = if (shouldCancel) submitted.sessionId else 0L
      if (cancelId > 0L) SpeechDogCleanupDispatcher.submit(Runnable { runCatching { service.cancel(cancelId, callback) } })
    }
    return if (acceptedByRemote) id else 0L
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
        }
        executor.execute {
          try {
            if (closed.get()) return@execute
            if (identity.service() != verified) { scheduleClose(); return@execute }
            val info = SpeechDogServiceInfo.fromBundle(service.getServiceInfo())
            if (info == null || closed.get() || identity.service() != verified) { scheduleClose(); return@execute }
            serviceInfo = info
            if (!closed.get() && ready.compareAndSet(false, true)) listener.onReady(info)
          } catch (_: Exception) {
            scheduleClose()
          }
        }
      } catch (_: Exception) {
        scheduleClose()
      }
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

  /** Call off the main thread: verifies companion signing identity before binding. */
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
      val filter = IntentFilter().apply {
        addAction(Intent.ACTION_PACKAGE_REPLACED)
        addAction(Intent.ACTION_PACKAGE_REMOVED)
        addDataScheme("package")
      }
      if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(replaced, filter, Context.RECEIVER_NOT_EXPORTED)
      else @Suppress("DEPRECATION") app.registerReceiver(replaced, filter)
      val receiverClaimed = synchronized(lock) {
        if (closed.get()) false else { receiverRegistered = true; true }
      }
      if (!receiverClaimed) { app.unregisterReceiver(replaced); return false }
      bindAttempted = true
      val intent = Intent(SpeechDogIdentity.ACTION_TRANSCRIBE).setComponent(verified.component)
      val acquired = app.bindService(intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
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
      activePending = null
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
        activePending = null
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
          val cancelId = state.pending?.sessionId?.takeIf { it > 0L } ?: state.id
          if (state.pending?.accepted == true && cancelId > 0L) {
            runCatching { requireNotNull(remote).cancel(cancelId, callback); remoteCancelReturnedFor = cancelId }
          }
        }
        finished && state.success
      } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
    }
    try {
      transfer?.close()
      val submitted = try { pending?.done?.let { if (waitForSubmission) { it.await(); true } else awaitSubmission(it) } ?: true } catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
      val cancelId = pending?.sessionId?.takeIf { it > 0L } ?: id
      val needsRemote = cancelId > 0L && (pending == null || pending?.accepted == true)
      if (!submitted) {
        val lateCancelId = synchronized(lock) {
          teardownUnconfirmed = true
          state.abandoned = true
          val resolved = pending?.sessionId?.takeIf { it > 0L } ?: id
          if (pending != null && pending!!.done.count == 0L && pending!!.accepted && resolved > 0L) resolved else 0L
        }
        if (synchronized(lock) { teardownReservation != null }) close()
        else if (lateCancelId > 0L) SpeechDogCleanupDispatcher.submit(Runnable { runCatching { remote?.cancel(lateCancelId, callback) } })
      }
      state.success = submitted && (!needsRemote || runCatching { requireNotNull(remote).cancel(cancelId, callback); remoteCancelReturnedFor = cancelId }.isSuccess) && synchronized(lock) { !teardownUnconfirmed }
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
        cancel(true)
      } finally { teardownFinished.countDown() }
    }
  }

  /** Test synchronization: true only if remote cancel returned normally for this request. */
  internal fun awaitRemoteCancelReturn(id: Long, timeout: Long, unit: TimeUnit): Boolean =
    id > 0 && teardownFinished.await(timeout, unit) && remoteCancelReturnedFor == id

  override fun close() { releaseLocal() }
}
