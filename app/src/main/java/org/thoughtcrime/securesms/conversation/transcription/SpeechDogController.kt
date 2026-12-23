/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.content.Context
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.signal.core.util.concurrent.SignalExecutors
import org.thoughtcrime.securesms.service.KeyCachingService

internal data class SpeechDogSegment(val startMs: Long, val endMs: Long, val text: String)

internal sealed interface SpeechDogState {
  data object NotInstalled : SpeechDogState
  data class UpdateRequired(val installedVersion: Long, val minimumVersion: Long) : SpeechDogState
  data class WrongKey(
    val packageName: String,
    val certificateSha256: String,
    val firstInstallTime: Long,
    val revoked: Boolean = false
  ) : SpeechDogState
  data object Unavailable : SpeechDogState
  data object Connecting : SpeechDogState
  data object NeedsModel : SpeechDogState
  data object Ready : SpeechDogState
  data object Busy : SpeechDogState
  data class Transcribing(val source: VoiceNoteSource, val segments: List<SpeechDogSegment>) : SpeechDogState
  data class Result(val source: VoiceNoteSource, val text: String, val segments: List<SpeechDogSegment>) : SpeechDogState
  data object Error : SpeechDogState
}

/** Conversation-scoped. The executor must run blocking work off the main thread. */
internal class SpeechDogController(
  context: Context,
  private val executor: Executor,
  private val callbackExecutor: Executor = SignalExecutors.BOUNDED,
  private val identity: SpeechDogIdentity = SpeechDogIdentity(context, SpeechDogPolicy.configured()),
  private val bindingFactory: ((SpeechDogBinding.Listener) -> SpeechDogBinding)? = null,
  private val terminalExecutor: Executor = SignalExecutors.BOUNDED
) : AutoCloseable {
  private data class Request(val source: VoiceNoteSource, val epoch: Long, val session: AtomicLong = AtomicLong())
  private val stateValue = MutableStateFlow<SpeechDogState>(SpeechDogState.Unavailable)
  private val publicationGuard = PublicationGuard()
  val state: StateFlow<SpeechDogState> = stateValue
  private val closed = AtomicBoolean(false)
  private val started = AtomicBoolean(false)
  private val epoch = AtomicLong()
  private val current = AtomicReference<Request?>(null)
  private val callbacks = SerialExecutor(callbackExecutor)
  private lateinit var binding: SpeechDogBinding
  internal val listener = object : SpeechDogBinding.Listener {
    override fun onReady(info: SpeechDogServiceInfo) {
      if (!TranscriptionSessions.registerClear(binding, this@SpeechDogController, ::clear)) return
      publish(epoch.get()) {
        stateValue.value = if (info.modelReady) SpeechDogState.Ready else SpeechDogState.NeedsModel
      }
    }

    override fun onResultAvailable(sessionId: Long) {
      val request = current.get() ?: return
      if (!matches(request, sessionId)) return
      terminalExecutor.execute {
        if (!matches(request, sessionId)) return@execute
        val text = binding.takeResult(sessionId) ?: return@execute
        if (!runCatching { request.source.isCurrent() }.getOrDefault(false)) { cancel(); return@execute }
        publish(request.epoch) {
          val prior = stateValue.value as? SpeechDogState.Transcribing
          if (current.compareAndSet(request, null) && prior?.source == request.source) {
            callbacks.clear()
            stateValue.value = SpeechDogState.Result(request.source, text, prior.segments)
          }
        }
      }
    }

    override fun onSegment(sessionId: Long, startMs: Long, endMs: Long, text: String, acknowledge: () -> Unit) {
      val request = current.get() ?: return
      if (!matches(request, sessionId)) return
      callbacks.execute {
        try {
          if (!runCatching { request.source.isCurrent() }.getOrDefault(false)) { cancel(); return@execute }
          publish(request.epoch) {
            val prior = stateValue.value as? SpeechDogState.Transcribing
            if (current.get() === request && prior?.source == request.source) {
              stateValue.value = prior.copy(segments = prior.segments + SpeechDogSegment(startMs, endMs, text))
            }
          }
        } finally { acknowledge() }
      }
    }

    override fun onError(sessionId: Long, code: Int) {
      current.get()?.let { request ->
        if (matches(request, sessionId)) {
          terminalExecutor.execute {
            when (code) {
              SpeechDogContract.ERROR_NO_MODEL -> publish(request.epoch) {
                current.set(null)
                callbacks.clear()
                stateValue.value = SpeechDogState.NeedsModel
              }
              SpeechDogContract.ERROR_BUSY -> publish(request.epoch) {
                current.set(null)
                callbacks.clear()
                stateValue.value = SpeechDogState.Busy
              }
              else -> fail(request.epoch)
            }
          }
        }
      }
    }

    override fun onDisconnected() { clear() }
  }

  init {
    binding = bindingFactory?.invoke(listener) ?: SpeechDogBinding(context, identity, executor, listener)
  }

  fun bind() {
    if (closed.get() || !started.compareAndSet(false, true)) return
    val operation = epoch.get()
    publicationGuard.run { if (!closed.get()) stateValue.value = SpeechDogState.Connecting }
    executor.execute {
      if (closed.get() || epoch.get() != operation) return@execute
      when (val status = identity.status()) {
        SpeechDogInstallStatus.NotInstalled -> publishPreBind(operation, SpeechDogState.NotInstalled)
        is SpeechDogInstallStatus.UpdateRequired -> publishPreBind(
          operation,
          SpeechDogState.UpdateRequired(status.installedVersion, status.minimumVersion)
        )
        is SpeechDogInstallStatus.WrongKey -> publishPreBind(
          operation,
          SpeechDogState.WrongKey(status.packageName, status.certificateSha256, status.firstInstallTime, status.revoked)
        )
        is SpeechDogInstallStatus.Verified -> {
          if (!binding.bind()) clear()
        }
      }
    }
  }

  fun allowUnofficial(wrongKey: SpeechDogState.WrongKey): Boolean {
    return identity.allowUnofficial(
      SpeechDogInstallStatus.WrongKey(
        packageName = wrongKey.packageName,
        certificateSha256 = wrongKey.certificateSha256,
        firstInstallTime = wrongKey.firstInstallTime,
        revoked = wrongKey.revoked
      )
    )
  }

  fun transcribe(source: VoiceNoteSource) {
    var pending: Request? = null
    publish(epoch.get()) {
      if (stateValue.value is SpeechDogState.Ready && current.get() == null) {
        val request = Request(source, epoch.incrementAndGet())
        current.set(request)
        stateValue.value = SpeechDogState.Transcribing(source, emptyList())
        pending = request
      }
    }
    val request = pending ?: return
    executor.execute {
      try {
        if (closed.get() || epoch.get() != request.epoch) return@execute
        val id = binding.transcribe(source.open(), source.mimeType, streaming = true)
        if (id <= 0 || (current.get() === request && !matches(request, id))) fail(request.epoch)
      } catch (_: Exception) { fail(request.epoch) }
    }
  }

  fun cancel() {
    close()
  }

  /** Recheck SpeechDog service info after Busy or NeedsModel (e.g., returning from SpeechDog). */
  fun retry() {
    var operation = 0L
    publish(epoch.get()) {
      if (stateValue.value is SpeechDogState.Busy || stateValue.value is SpeechDogState.NeedsModel) {
        operation = epoch.incrementAndGet()
        stateValue.value = SpeechDogState.Connecting
      }
    }
    if (operation != 0L) refresh(operation)
  }

  private fun refresh(operation: Long = epoch.get()) {
    executor.execute {
      try {
        val info = binding.queryServiceInfo()
        if (info == null) {
          fail(operation)
        } else {
          publish(operation) {
            stateValue.value = if (info.modelReady) SpeechDogState.Ready else SpeechDogState.NeedsModel
          }
        }
      } catch (_: Exception) { fail(operation) }
    }
  }

  private fun matches(request: Request, id: Long): Boolean {
    if (id <= 0 || current.get() !== request || request.epoch != epoch.get()) return false
    return request.session.compareAndSet(0, id) || request.session.get() == id
  }

  private fun publish(operation: Long, action: () -> Unit) {
    TranscriptionSessions.publish(binding) { publicationGuard.run { if (!closed.get() && epoch.get() == operation) action() } }
  }

  private fun publishPreBind(operation: Long, next: SpeechDogState) {
    publicationGuard.run {
      if (!closed.get() && !KeyCachingService.isLocked() && epoch.get() == operation) {
        stateValue.value = next
      }
    }
  }

  private fun fail(operation: Long) = publish(operation) { current.set(null); callbacks.clear(); stateValue.value = SpeechDogState.Error }

  private fun clear() = publicationGuard.run { epoch.incrementAndGet(); current.set(null); callbacks.clear(); stateValue.value = SpeechDogState.Unavailable }

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    binding.releaseLocal()
    clear()
    TranscriptionSessions.removeClear(this)
    binding.close()
  }
}

private class SerialExecutor(private val executor: Executor) : Executor {
  private class Entry(var action: Runnable?)
  private val queue = java.util.ArrayDeque<Entry>()
  private var scheduled: Entry? = null
  private var running = false
  fun clear() { synchronized(queue) { scheduled?.action = null; queue.forEach { it.action = null }; queue.clear() } }
  override fun execute(command: Runnable) {
    synchronized(queue) {
      queue.addLast(Entry(command))
      if (running) return
      running = true
    }
    schedule()
  }
  private fun schedule() {
    val next = synchronized(queue) {
      if (queue.isEmpty()) { running = false; return }
      queue.removeFirst().also { scheduled = it }
    }
    val task = Runnable {
      val action = synchronized(queue) { next.action.also { next.action = null; if (scheduled === next) scheduled = null } }
      try { action?.run() } finally { schedule() }
    }
    try { executor.execute(task) }
    catch (_: java.util.concurrent.RejectedExecutionException) { Thread(task, "speechdog-callback").start() }
  }
}
