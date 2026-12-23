/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.content.Context
import android.net.Uri
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.thoughtcrime.securesms.modelpacks.ModelDelivery
import org.signal.core.util.concurrent.SignalExecutors

internal data class SpeechDogSegment(val startMs: Long, val endMs: Long, val text: String)
internal enum class SpeechDogInstallPhase { NETWORK, IMPORT, ACTIVATING }

internal sealed interface SpeechDogState {
  data object Unavailable : SpeechDogState
  data object Connecting : SpeechDogState
  data object NeedsModel : SpeechDogState
  data object Ready : SpeechDogState
  data object Busy : SpeechDogState
  data class Installing(val phase: SpeechDogInstallPhase, val artifactId: String, val bytes: Long, val total: Long) : SpeechDogState
  data class Transcribing(val source: VoiceNoteSource, val segments: List<SpeechDogSegment>) : SpeechDogState
  data class Result(val source: VoiceNoteSource, val text: String, val segments: List<SpeechDogSegment>) : SpeechDogState
  data object Error : SpeechDogState
}

/** Conversation-scoped. The executor must run blocking work off the main thread. */
internal class SpeechDogController(
  context: Context,
  private val executor: Executor,
  private val callbackExecutor: Executor = SignalExecutors.BOUNDED,
  private val bindingFactory: ((SpeechDogBinding.Listener) -> SpeechDogBinding)? = null,
  private val delivery: ModelDelivery = ModelDelivery(context),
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
    override fun onReady() {
      if (!TranscriptionSessions.registerClear(binding, this@SpeechDogController, ::clear)) return
      refresh()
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
            if (current.get() === request && prior?.source == request.source) stateValue.value = prior.copy(segments = prior.segments + SpeechDogSegment(startMs, endMs, text))
          }
        } finally { acknowledge() }
      }
    }
    override fun onError(sessionId: Long, code: Int) { current.get()?.let { if (matches(it, sessionId)) terminalExecutor.execute { fail(it.epoch) } } }
    override fun onDisconnected() { clear() }
  }
  private val provisioner: SpeechDogModelProvisioner

  init {
    binding = bindingFactory?.invoke(listener) ?: SpeechDogBinding(context, SpeechDogIdentity(context, SpeechDogPolicy.configured()), executor, listener)
    provisioner = SpeechDogModelProvisioner(binding, delivery)
  }

  fun bind() {
    if (closed.get() || !started.compareAndSet(false, true)) return
    publicationGuard.run { if (!closed.get()) stateValue.value = SpeechDogState.Connecting }
    executor.execute { if (!binding.bind()) clear() }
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

  fun installNetwork() = install(SpeechDogInstallPhase.NETWORK) { activating, progress -> provisioner.installNetwork(activating, progress) }
  fun installOffline(asr: Uri, vad: Uri) = install(SpeechDogInstallPhase.IMPORT) { activating, progress -> provisioner.installOffline(asr, vad, activating, progress) }

  private fun install(phase: SpeechDogInstallPhase, action: (() -> Unit, (String, Long, Long) -> Unit) -> Boolean) {
    var operation = 0L
    publish(epoch.get()) {
      if (stateValue.value is SpeechDogState.NeedsModel) { operation = epoch.incrementAndGet(); stateValue.value = SpeechDogState.Installing(phase, "", 0, 0) }
    }
    if (operation == 0L) return
    executor.execute {
      try {
        if (closed.get() || epoch.get() != operation) return@execute
        val success = action(
          { publish(operation) { stateValue.value = SpeechDogState.Installing(SpeechDogInstallPhase.ACTIVATING, "", 0, 0) } },
          { id, bytes, total -> publish(operation) { stateValue.value = SpeechDogState.Installing(phase, id, bytes, total) } }
        )
        publish(operation) { stateValue.value = if (success) SpeechDogState.Ready else SpeechDogState.Error }
      } catch (_: SpeechDogProvisioningBusyException) { busy(operation) }
      catch (_: Exception) { fail(operation) }
    }
  }

  fun cancel() {
    close()
  }

  /** Recheck the companion after a busy result; retained sources are reconciled on success. */
  fun retry() {
    var operation = 0L
    publish(epoch.get()) {
      if (stateValue.value is SpeechDogState.Busy) { operation = epoch.incrementAndGet(); stateValue.value = SpeechDogState.Connecting }
    }
    if (operation != 0L) refresh(operation)
  }

  private fun refresh(operation: Long = epoch.get()) {
    executor.execute {
      try {
        val installed = provisioner.modelState() == 1
        publish(operation) { stateValue.value = if (installed) SpeechDogState.Ready else SpeechDogState.NeedsModel }
      } catch (_: SpeechDogProvisioningBusyException) { busy(operation) }
      catch (_: Exception) { fail(operation) }
    }
  }

  private fun matches(request: Request, id: Long): Boolean {
    if (id <= 0 || current.get() !== request || request.epoch != epoch.get()) return false
    return request.session.compareAndSet(0, id) || request.session.get() == id
  }

  private fun publish(operation: Long, action: () -> Unit) {
    TranscriptionSessions.publish(binding) { publicationGuard.run { if (!closed.get() && epoch.get() == operation) action() } }
  }

  private fun fail(operation: Long) = publish(operation) { current.set(null); callbacks.clear(); stateValue.value = SpeechDogState.Error }
  private fun busy(operation: Long) = publish(operation) { stateValue.value = SpeechDogState.Busy }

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
