/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.net.Uri
import android.os.CancellationSignal
import org.thoughtcrime.securesms.modelpacks.ModelDelivery
import org.thoughtcrime.securesms.modelpacks.ModelPacks
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantLock

internal class SpeechDogProvisioningBusyException : IOException("Model provisioning busy")

/** A single installation operation. All methods except cancel run off the main thread.
 * Progress reports bytes transferred, not verification or installation completion. */
internal class SpeechDogModelProvisioner(private val binding: SpeechDogBinding, private val delivery: ModelDelivery) {
  private class Cancellation {
    val signal = CancellationSignal()
    private val requested = AtomicBoolean()
    private val finished = CountDownLatch(1)
    private val lock = Any()
    private var ended = false
    fun isCancelled() = requested.get() || signal.isCanceled
    fun request() {
      synchronized(lock) {
        if (ended || !requested.compareAndSet(false, true)) return
        try { Thread({ try { signal.cancel() } finally { finished.countDown() } }, "speechdog-model-cancel").apply { isDaemon = true }.start() }
        catch (error: Throwable) { finished.countDown(); throw error }
      }
    }
    fun finish() {
      val wait = synchronized(lock) { ended = true; requested.get() }
      if (!wait) return
      var interrupted = false
      while (true) {
        try { finished.await(); break } catch (_: InterruptedException) { interrupted = true }
      }
      if (interrupted) Thread.currentThread().interrupt()
    }
  }
  private val active = AtomicReference<Cancellation?>(null)
  fun cancel() { active.get()?.request() }

  /** Reconcile an earlier ambiguous install. A verified status acknowledges retained sources. */
  fun modelState(): Int = withInstallationSlot {
    val result = binding.modelState(ModelPacks.TINYASR_MULTILINGUAL_V1)
    val acknowledged = TranscriptionSessions.consume(binding) { if (binding.isUsable() && result == 1) true else null } == true
    if (acknowledged) artifacts.forEach(delivery::cleanup)
    if (acknowledged) 1 else 0
  }

  fun installNetwork(activating: () -> Unit = {}, progress: (String, Long, Long) -> Unit): Boolean = install(activating) { signal ->
    for (id in artifacts) delivery.download(id, signal) { bytes, total ->
      TranscriptionSessions.publish(binding) { progress(id, bytes, total) }
    }
  }

  fun installOffline(asr: Uri, vad: Uri, activating: () -> Unit = {}, progress: (String, Long, Long) -> Unit): Boolean = install(activating) { signal ->
    delivery.importFile(artifacts[0], asr, signal) { bytes, total -> TranscriptionSessions.publish(binding) { progress(artifacts[0], bytes, total) } }
    delivery.importFile(artifacts[1], vad, signal) { bytes, total -> TranscriptionSessions.publish(binding) { progress(artifacts[1], bytes, total) } }
  }

  private fun install(activating: () -> Unit, acquire: (CancellationSignal) -> Unit): Boolean {
    val cancellation = Cancellation()
    val signal = cancellation.signal
    return withInstallationSlot {
      check(active.compareAndSet(null, cancellation)) { "An installation is already active" }
      try {
        if (!TranscriptionSessions.registerCancellation(binding, signal) { cancellation.request() }) throw IOException("Session unavailable")
        if (cancellation.isCancelled()) throw IOException("Installation cancelled")
        acquire(signal)
        if (cancellation.isCancelled()) throw IOException("Installation cancelled")
        TranscriptionSessions.publish(binding) { activating() }
        val result = delivery.openVerified(artifacts[0], signal).use { asr ->
          delivery.openVerified(artifacts[1], signal).use { vad ->
            if (cancellation.isCancelled()) throw IOException("Installation cancelled")
            binding.installModel(ModelPacks.TINYASR_MULTILINGUAL_V1, asr, vad)
          }
        }
        // Exceptions and cancellation are ambiguous, so retain both verified sources.
        val acknowledged = TranscriptionSessions.consume(binding) { if (!cancellation.isCancelled() && binding.isUsable() && result == 1) true else null } == true
        if (acknowledged) artifacts.forEach(delivery::cleanup)
        acknowledged
      } finally {
        TranscriptionSessions.removeCancellation(signal)
        cancellation.finish()
        active.compareAndSet(cancellation, null)
      }
    }
  }

  private companion object {
    val installationLock = ReentrantLock()
    val artifacts = listOf(ModelPacks.TINYASR_MULTILINGUAL_V1_ASR, ModelPacks.TINYASR_MULTILINGUAL_V1_VAD)
  }

  private inline fun <T> withInstallationSlot(action: () -> T): T {
    if (installationLock.isHeldByCurrentThread || !installationLock.tryLock()) throw SpeechDogProvisioningBusyException()
    try { return action() } finally { installationLock.unlock() }
  }
}
