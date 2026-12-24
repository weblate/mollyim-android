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
  private val context: Context,
  private val executor: Executor,
  private val callbackExecutor: Executor = SignalExecutors.BOUNDED,
  private val identity: SpeechDogIdentity = SpeechDogIdentity(context, SpeechDogPolicy.configured()),
  private val bindingFactory: ((SpeechDogBinding.Listener) -> SpeechDogBinding)? = null,
  private val terminalExecutor: Executor = SignalExecutors.BOUNDED
) : AutoCloseable {
  private data class Request(val source: VoiceNoteSource, val epoch: Long, val session: AtomicLong = AtomicLong())
  private val stateValue = MutableStateFlow<SpeechDogState>(SpeechDogState.Unavailable)
  private val publicationGuard = PublicationGuard()
  private val bindingLock = Any()
  val state: StateFlow<SpeechDogState> = stateValue
  private val closed = AtomicBoolean(false)
  private val started = AtomicBoolean(false)
  private val epoch = AtomicLong()
  private val current = AtomicReference<Request?>(null)
  private val callbacks = SerialExecutor(callbackExecutor)
  @Volatile private var binding: SpeechDogBinding
  internal val listener = object : SpeechDogBinding.Listener {
    override fun onReady(info: SpeechDogServiceInfo) = onReadyFor(binding, info)
    override fun onResultAvailable(sessionId: Long) = onResultAvailableFor(binding, sessionId)
    override fun onSegment(sessionId: Long, startMs: Long, endMs: Long, text: String, acknowledge: () -> Unit) =
      onSegmentFor(binding, sessionId, startMs, endMs, text, acknowledge)
    override fun onError(sessionId: Long, code: Int) = onErrorFor(binding, sessionId, code)
    override fun onDisconnected() = onDisconnectedFor(binding)
  }

  init {
    binding = createBinding()
  }

  private fun createBinding(): SpeechDogBinding {
    var owner: SpeechDogBinding? = null
    val scopedListener = object : SpeechDogBinding.Listener {
      override fun onReady(info: SpeechDogServiceInfo) {
        val target = owner ?: return
        onReadyFor(target, info)
      }
      override fun onResultAvailable(sessionId: Long) {
        val target = owner ?: return
        onResultAvailableFor(target, sessionId)
      }
      override fun onSegment(sessionId: Long, startMs: Long, endMs: Long, text: String, acknowledge: () -> Unit) {
        val target = owner ?: return
        onSegmentFor(target, sessionId, startMs, endMs, text, acknowledge)
      }
      override fun onError(sessionId: Long, code: Int) {
        val target = owner ?: return
        onErrorFor(target, sessionId, code)
      }
      override fun onDisconnected() {
        val target = owner ?: return
        onDisconnectedFor(target)
      }
    }
    return (bindingFactory?.invoke(scopedListener) ?: SpeechDogBinding(context, identity, executor, scopedListener)).also {
      owner = it
    }
  }

  private fun onReadyFor(target: SpeechDogBinding, info: SpeechDogServiceInfo) {
    if (binding !== target) return
    if (!TranscriptionSessions.registerClear(target, this@SpeechDogController) { if (binding === target) clear() }) return
    publish(target, epoch.get()) {
      if (binding === target) {
        stateValue.value = if (info.modelReady) SpeechDogState.Ready else SpeechDogState.NeedsModel
      }
    }
  }

  private fun onResultAvailableFor(target: SpeechDogBinding, sessionId: Long) {
    if (binding !== target) return
    val request = current.get() ?: return
    if (!matches(request, sessionId)) return
    terminalExecutor.execute {
      if (binding !== target || !matches(request, sessionId)) return@execute
      val text = target.takeResult(sessionId) ?: return@execute
      if (!runCatching { request.source.isCurrent() }.getOrDefault(false)) { cancel(); return@execute }
      publish(target, request.epoch) {
        val prior = stateValue.value as? SpeechDogState.Transcribing
        if (binding === target && current.compareAndSet(request, null) && prior?.source == request.source) {
          callbacks.clear()
          stateValue.value = SpeechDogState.Result(request.source, text, prior.segments)
        }
      }
    }
  }

  private fun onSegmentFor(target: SpeechDogBinding, sessionId: Long, startMs: Long, endMs: Long, text: String, acknowledge: () -> Unit) {
    if (binding !== target) return
    val request = current.get() ?: return
    if (!matches(request, sessionId)) return
    callbacks.execute {
      try {
        if (binding !== target || !matches(request, sessionId)) return@execute
        if (!runCatching { request.source.isCurrent() }.getOrDefault(false)) { cancel(); return@execute }
        publish(target, request.epoch) {
          val prior = stateValue.value as? SpeechDogState.Transcribing
          if (binding === target && current.get() === request && prior?.source == request.source) {
            stateValue.value = prior.copy(segments = prior.segments + SpeechDogSegment(startMs, endMs, text))
          }
        }
      } finally { acknowledge() }
    }
  }

  private fun onErrorFor(target: SpeechDogBinding, sessionId: Long, code: Int) {
    if (binding !== target) return
    current.get()?.let { request ->
      if (matches(request, sessionId)) {
        terminalExecutor.execute {
          if (binding !== target) return@execute
          when (code) {
            SpeechDogContract.ERROR_NO_MODEL -> publish(target, request.epoch) {
              current.set(null)
              callbacks.clear()
              stateValue.value = SpeechDogState.NeedsModel
            }
            SpeechDogContract.ERROR_BUSY -> publish(target, request.epoch) {
              current.set(null)
              callbacks.clear()
              stateValue.value = SpeechDogState.Busy
            }
            else -> fail(target, request.epoch)
          }
        }
      }
    }
  }

  private fun onDisconnectedFor(target: SpeechDogBinding) {
    if (binding === target) clear()
  }

  fun bind() {
    if (closed.get() || !started.compareAndSet(false, true)) return
    val operation = epoch.get()
    publicationGuard.run { if (!closed.get()) stateValue.value = SpeechDogState.Connecting }
    connectBinding(binding, operation)
  }

  private fun connectBinding(target: SpeechDogBinding, operation: Long) {
    executor.execute {
      if (closed.get() || epoch.get() != operation || binding !== target) return@execute
      try {
        when (val status = identity.status()) {
          SpeechDogInstallStatus.NotInstalled -> publishPreBind(target, operation, SpeechDogState.NotInstalled)
          is SpeechDogInstallStatus.UpdateRequired -> publishPreBind(
            target,
            operation,
            SpeechDogState.UpdateRequired(status.installedVersion, status.minimumVersion)
          )
          is SpeechDogInstallStatus.WrongKey -> publishPreBind(
            target,
            operation,
            SpeechDogState.WrongKey(status.packageName, status.certificateSha256, status.firstInstallTime, status.revoked)
          )
          is SpeechDogInstallStatus.Verified -> {
            if (!target.bind() && binding === target) clear()
          }
        }
      } catch (_: Exception) {
        if (binding === target) clear()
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
    var shouldFail = false
    val active = binding
    val currentEpoch = epoch.get()
    publish(active, currentEpoch) {
      val readyForRequest = stateValue.value is SpeechDogState.Ready || stateValue.value is SpeechDogState.Result
      if (binding === active && readyForRequest && current.get() == null) {
        if (active.isUsable()) {
          val request = Request(source, epoch.incrementAndGet())
          current.set(request)
          stateValue.value = SpeechDogState.Transcribing(source, emptyList())
          pending = request
        } else {
          shouldFail = true
        }
      }
    }
    if (shouldFail) {
      fail(active, currentEpoch)
      return
    }
    val request = pending ?: return
    executor.execute {
      try {
        if (closed.get() || epoch.get() != request.epoch || binding !== active) return@execute
        val id = active.transcribe(source.open(), source.mimeType, streaming = true)
        if (id <= 0 || (current.get() === request && !matches(request, id))) fail(active, request.epoch)
      } catch (_: Exception) { fail(active, request.epoch) }
    }
  }

  fun cancel() {
    close()
  }

  /**
   * Recheck SpeechDog after Busy or NeedsModel (e.g., returning from SpeechDog).
   * If the current binding is no longer usable (such as after an error that left
   * teardown unconfirmed), close it and establish a fresh binding rather than reusing it.
   */
  fun retry() {
    var operation = 0L
    val active = binding
    var shouldRebind = false
    publicationGuard.run {
      if (!closed.get() && !KeyCachingService.isLocked() && (stateValue.value is SpeechDogState.Busy || stateValue.value is SpeechDogState.NeedsModel)) {
        operation = epoch.incrementAndGet()
        stateValue.value = SpeechDogState.Connecting
        shouldRebind = !active.isUsable()
      }
    }
    if (operation == 0L) return
    if (shouldRebind) rebind(operation) else refresh(active, operation)
  }

  private fun rebind(operation: Long) {
    val previous: SpeechDogBinding?
    val replacement: SpeechDogBinding?
    synchronized(bindingLock) {
      if (closed.get() || epoch.get() != operation) {
        previous = null
        replacement = null
      } else {
        previous = binding
        replacement = createBinding()
        binding = replacement
      }
    }
    if (replacement == null) return
    TranscriptionSessions.removeClear(this)
    previous?.close()
    connectBinding(replacement, operation)
  }

  private fun refresh(target: SpeechDogBinding, operation: Long) {
    executor.execute {
      try {
        if (closed.get() || epoch.get() != operation || binding !== target) return@execute
        val info = target.queryServiceInfo()
        if (info == null) {
          if (binding === target) rebind(operation)
        } else {
          publish(target, operation) {
            if (binding === target) {
              stateValue.value = if (info.modelReady) SpeechDogState.Ready else SpeechDogState.NeedsModel
            }
          }
        }
      } catch (_: Exception) { fail(target, operation) }
    }
  }

  private fun matches(request: Request, id: Long): Boolean {
    if (id <= 0 || current.get() !== request || request.epoch != epoch.get()) return false
    return request.session.compareAndSet(0, id) || request.session.get() == id
  }

  private fun publish(target: SpeechDogBinding, operation: Long, action: () -> Unit) {
    TranscriptionSessions.publish(target) { publicationGuard.run { if (!closed.get() && binding === target && epoch.get() == operation) action() } }
  }

  private fun publishPreBind(target: SpeechDogBinding, operation: Long, next: SpeechDogState) {
    publicationGuard.run {
      if (!closed.get() && !KeyCachingService.isLocked() && binding === target && epoch.get() == operation) {
        stateValue.value = next
      }
    }
  }

  private fun fail(target: SpeechDogBinding, operation: Long) = publish(target, operation) { current.set(null); callbacks.clear(); stateValue.value = SpeechDogState.Error }

  private fun clear() = publicationGuard.run { epoch.incrementAndGet(); current.set(null); callbacks.clear(); stateValue.value = SpeechDogState.Unavailable }

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    val active = synchronized(bindingLock) { binding }
    active.releaseLocal()
    clear()
    TranscriptionSessions.removeClear(this)
    active.close()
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
