/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.After
import org.junit.runner.RunWith
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class RevocableAudioTest {
  @After fun awaitSourceCleanup() {
    assertTrue("source cleanup did not finish", SpeechDogSourceCleanupDispatcher.awaitIdle(30, TimeUnit.SECONDS))
  }

  @Test fun sourceFailureIsNotOrdinaryEof() {
    val input = object : InputStream() {
      var first = true
      override fun read(): Int { if (first) { first = false; return 7 }; throw java.io.IOException("fixture failure") }
      override fun read(bytes: ByteArray, offset: Int, length: Int): Int { bytes[offset] = read().toByte(); return 1 }
    }
    val transfer = revocableAudio(input)
    val reader = ParcelFileDescriptor.AutoCloseInputStream(transfer.readEnd)
    try {
      transfer.start()
      assertEquals(7, reader.read())
      try { assertEquals(-1, reader.read()); transfer.readEnd.checkError(); throw AssertionError("source failure was reported as EOF") }
      catch (_: java.io.IOException) { }
    } finally { reader.close(); transfer.close() }
  }

  @Test fun revocationStopsAnUncooperativeReader() {
    val secondRead = CountDownLatch(1)
    val continueRead = CountDownLatch(1)
    val input = object : InputStream() {
      var index = 0
      override fun read(): Int {
        if (index++ == 0) return 7
        secondRead.countDown()
        continueRead.await(30, TimeUnit.SECONDS)
        return 8
      }
      override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        bytes[offset] = read().toByte()
        return 1
      }
    }
    val transfer = revocableAudio(input)
    val reader = ParcelFileDescriptor.AutoCloseInputStream(transfer.readEnd)
    try {
      transfer.start()
      assertEquals(7, reader.read())
      assertTrue(secondRead.await(30, TimeUnit.SECONDS))
      transfer.revoke()
      continueRead.countDown()
      try { assertEquals(-1, reader.read()); transfer.readEnd.checkError(); throw AssertionError("revocation was reported as EOF") }
      catch (_: java.io.IOException) { }
    } finally { continueRead.countDown(); reader.close(); transfer.close() }
  }
}
