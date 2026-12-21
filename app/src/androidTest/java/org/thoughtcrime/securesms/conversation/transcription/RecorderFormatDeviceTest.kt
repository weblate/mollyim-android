/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.Manifest
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.audio.MediaRecorderWrapper
import org.thoughtcrime.securesms.contacts.TurnOffContactJoinedNotificationsActivity
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Checks a silent emulator recording from Collie's actual MediaRecorder backend. */
@RunWith(AndroidJUnit4::class)
class RecorderFormatDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)

  @Test fun mediaRecorderProducesAdts() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.RECORD_AUDIO)
    val foreground = harness.launchActivity<TurnOffContactJoinedNotificationsActivity>()
    val pipe = ParcelFileDescriptor.createPipe()
    val headerReady = CountDownLatch(1)
    val readerDone = CountDownLatch(1)
    val header = AtomicReference<ByteArray>()
    val recorder = MediaRecorderWrapper()
    try {
      Thread {
        try {
          ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { input ->
            val first = ByteArray(7)
            var count = 0
            while (count < first.size) {
              val n = input.read(first, count, first.size - count)
              if (n < 0) break
              count += n
            }
            if (count == first.size) header.set(first)
            headerReady.countDown()
            val scratch = ByteArray(4096)
            while (input.read(scratch) >= 0) Unit
            scratch.fill(0)
          }
        } finally { headerReady.countDown(); readerDone.countDown() }
      }.start()
      recorder.start(pipe[1])
      assertTrue("Recorder produced no ADTS header", headerReady.await(30, TimeUnit.SECONDS))
      val bytes = requireNotNull(header.get())
      assertEquals(0xff, bytes[0].toInt() and 0xff)
      assertEquals(0xf0, bytes[1].toInt() and 0xf6)
    } finally {
      recorder.stop()
      runCatching { pipe[1].close() }
      assertTrue("Recorder pipe did not close", readerDone.await(30, TimeUnit.SECONDS))
      foreground.close()
    }
  }
}
