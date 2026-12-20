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

internal data class ScribeSegment(val startMs: Long, val endMs: Long, val text: String)
internal enum class ScribeInstallPhase { NETWORK, IMPORT, ACTIVATING }

internal sealed interface ScribeState {
  data object Unavailable : ScribeState
  data object Connecting : ScribeState
  data object NeedsModel : ScribeState
  data object Ready : ScribeState
  data object Busy : ScribeState
  data class Installing(val phase: ScribeInstallPhase, val artifactId: String, val bytes: Long, val total: Long) : ScribeState
  data class Transcribing(val source: VoiceNoteSource, val segments: List<ScribeSegment>) : ScribeState
  data class Result(val source: VoiceNoteSource, val text: String, val segments: List<ScribeSegment>) : ScribeState
  data object Error : ScribeState
}

/** Conversation-scoped. The executor must run blocking work off the main thread. */
internal class ScribeController(
  context: Context,
  private val executor: Executor,
  private val callbackExecutor: Executor = SignalExecutors.BOUNDED,
  private val bindingFactory: ((ScribeBinding.Listener) -> ScribeBinding)? = null,
  private val delivery: ModelDelivery = ModelDelivery(context),
  private val terminalExecutor: Executor = SignalExecutors.BOUNDED
) : AutoCloseable {
  private data class Request(val source: VoiceNoteSource, val epoch: Long, val session: AtomicLong = AtomicLong())
  private val stateValue = MutableStateFlow<ScribeState>(ScribeState.Unavailable)
  private val publicationGuard = PublicationGuard()
  val state: StateFlow<ScribeState> = stateValue
  private val closed = AtomicBoolean(false)
  private val started = AtomicBoolean(false)
  private val epoch = AtomicLong()
  private val current = AtomicReference<Request?>(null)
  private val callbacks = SerialExecutor(callbackExecutor)
  private lateinit var binding: ScribeBinding
  internal val listener = object : ScribeBinding.Listener {
    override fun onReady() {
      if (!TranscriptionSessions.registerClear(binding, this@ScribeController, ::clear)) return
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
          val prior = stateValue.value as? ScribeState.Transcribing
          if (current.compareAndSet(request, null) && prior?.source == request.source) {
            callbacks.clear()
            stateValue.value = ScribeState.Result(request.source, text, prior.segments)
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
            val prior = stateValue.value as? ScribeState.Transcribing
            if (current.get() === request && prior?.source == request.source) stateValue.value = prior.copy(segments = prior.segments + ScribeSegment(startMs, endMs, text))
          }
        } finally { acknowledge() }
      }
    }
    override fun onError(sessionId: Long, code: Int) { current.get()?.let { if (matches(it, sessionId)) terminalExecutor.execute { fail(it.epoch) } } }
    override fun onDisconnected() { clear() }
  }
  private val provisioner: ScribeModelProvisioner

  init {
    binding = bindingFactory?.invoke(listener) ?: ScribeBinding(context, ScribeIdentity(context, ScribePolicy.configured()), executor, listener)
    provisioner = ScribeModelProvisioner(binding, delivery)
  }

  fun bind() {
    if (closed.get() || !started.compareAndSet(false, true)) return
    publicationGuard.run { if (!closed.get()) stateValue.value = ScribeState.Connecting }
    executor.execute { if (!binding.bind()) clear() }
  }

  fun transcribe(source: VoiceNoteSource) {
    var pending: Request? = null
    publish(epoch.get()) {
      if (stateValue.value is ScribeState.Ready && current.get() == null) {
        val request = Request(source, epoch.incrementAndGet())
        current.set(request)
        stateValue.value = ScribeState.Transcribing(source, emptyList())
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

  fun installNetwork() = install(ScribeInstallPhase.NETWORK) { activating, progress -> provisioner.installNetwork(activating, progress) }
  fun installOffline(asr: Uri, vad: Uri) = install(ScribeInstallPhase.IMPORT) { activating, progress -> provisioner.installOffline(asr, vad, activating, progress) }

  private fun install(phase: ScribeInstallPhase, action: (() -> Unit, (String, Long, Long) -> Unit) -> Boolean) {
    var operation = 0L
    publish(epoch.get()) {
      if (stateValue.value is ScribeState.NeedsModel) { operation = epoch.incrementAndGet(); stateValue.value = ScribeState.Installing(phase, "", 0, 0) }
    }
    if (operation == 0L) return
    executor.execute {
      try {
        if (closed.get() || epoch.get() != operation) return@execute
        val success = action(
          { publish(operation) { stateValue.value = ScribeState.Installing(ScribeInstallPhase.ACTIVATING, "", 0, 0) } },
          { id, bytes, total -> publish(operation) { stateValue.value = ScribeState.Installing(phase, id, bytes, total) } }
        )
        publish(operation) { stateValue.value = if (success) ScribeState.Ready else ScribeState.Error }
      } catch (_: ScribeProvisioningBusyException) { busy(operation) }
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
      if (stateValue.value is ScribeState.Busy) { operation = epoch.incrementAndGet(); stateValue.value = ScribeState.Connecting }
    }
    if (operation != 0L) refresh(operation)
  }

  private fun refresh(operation: Long = epoch.get()) {
    executor.execute {
      try {
        val installed = provisioner.modelState() == 1
        publish(operation) { stateValue.value = if (installed) ScribeState.Ready else ScribeState.NeedsModel }
      } catch (_: ScribeProvisioningBusyException) { busy(operation) }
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

  private fun fail(operation: Long) = publish(operation) { current.set(null); callbacks.clear(); stateValue.value = ScribeState.Error }
  private fun busy(operation: Long) = publish(operation) { stateValue.value = ScribeState.Busy }

  private fun clear() = publicationGuard.run { epoch.incrementAndGet(); current.set(null); callbacks.clear(); stateValue.value = ScribeState.Unavailable }

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    binding.revoke()
    clear()
    TranscriptionSessions.removeClear(this)
    ScribeCleanupDispatcher.submit(Runnable { provisioner.cancel() })
    ScribeCleanupDispatcher.submit(Runnable { binding.close() })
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
    catch (_: java.util.concurrent.RejectedExecutionException) { Thread(task, "scribe-callback").start() }
  }
}
