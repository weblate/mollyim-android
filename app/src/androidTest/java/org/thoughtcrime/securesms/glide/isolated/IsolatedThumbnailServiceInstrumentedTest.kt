/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.flags.CollieFlags
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class IsolatedThumbnailServiceInstrumentedTest {
  @Test
  fun decodesTransparentPngAndRejectsMimeMismatchAndEnforcesSingleUse() {
    assumeTrue(CollieFlags.isolatedImageThumbnails)
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val color = 0x8020a050.toInt()
    val encodedPng = encodeSolidPng(48, 32, color)
    val expectedColor = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).let { tmp ->
      try {
        tmp.eraseColor(color)
        tmp.getPixel(0, 0)
      } finally {
        tmp.recycle()
      }
    }

    // 1. Valid transparent PNG decodes exact pixels.
    val (width, height, pixels) = decodeViaService(context, encodedPng, 100, 100, "image/png", "test_png_1")
    assertEquals(48, width)
    assertEquals(32, height)
    assertEquals(expectedColor, pixels[(height / 2) * width + (width / 2)])

    // 1b. Valid WebP decodes cleanly via auto-detect (null advertisedContentType, as used by avatars/InputStreamFactory).
    val encodedWebp = encodeSolidWebp(40, 24, 0xff1060c0.toInt())
    val (wWidth, wHeight, wPixels) = decodeViaService(context, encodedWebp, 100, 100, null, "test_webp_1b")
    assertEquals(40, wWidth)
    assertEquals(24, wHeight)
    assertEquals(0xff1060c0.toInt(), wPixels[(wHeight / 2) * wWidth + (wWidth / 2)])

    // 2. PNG bytes advertised as JPEG fail closed.
    try {
      decodeViaService(context, encodedPng, 100, 100, "image/jpeg", "test_mismatch_2")
      fail("Expected MIME mismatch to fail closed")
    } catch (_: IOException) {
      // Expected
    }

    // 3. Single-use enforcement: a second decode on the same bound instance must fail.
    val connection = TestConnection()
    val intent = Intent(context, IsolatedThumbnailService::class.java)
    val bound = bindUnique(context, intent, "test_single_use_3", connection)
    assertTrue("Failed to bind isolated service", bound)
    try {
      assertTrue("Timed out binding isolated service", connection.connected.await(5, TimeUnit.SECONDS))
      val service = requireNotNull(connection.service)
      val first = runSingleDecode(service, encodedPng, 100, 100, "image/png")
      assertEquals(48, first.first)

      // Worker exits immediately after completing the first decode; second call must fail.
      try {
        runSingleDecode(service, encodedPng, 100, 100, "image/png")
        fail("Expected second decode on single-use worker to fail")
      } catch (_: Exception) {
        // Expected (RemoteException / EOFException / IOException)
      }
    } finally {
      runCatching { context.unbindService(connection) }
    }
  }

  private fun decodeViaService(
    context: Context,
    bytes: ByteArray,
    maxWidth: Int,
    maxHeight: Int,
    mimeType: String?,
    instanceName: String
  ): Triple<Int, Int, IntArray> {
    val connection = TestConnection()
    val intent = Intent(context, IsolatedThumbnailService::class.java)
    val bound = bindUnique(context, intent, instanceName, connection)
    assertTrue("Failed to bind isolated service", bound)
    try {
      assertTrue("Timed out binding isolated service", connection.connected.await(5, TimeUnit.SECONDS))
      val service = requireNotNull(connection.service)
      return runSingleDecode(service, bytes, maxWidth, maxHeight, mimeType)
    } finally {
      runCatching { context.unbindService(connection) }
    }
  }

  private fun runSingleDecode(
    service: IIsolatedThumbnailDecoder,
    bytes: ByteArray,
    maxWidth: Int,
    maxHeight: Int,
    mimeType: String?
  ): Triple<Int, Int, IntArray> {
    val inputPipe = ParcelFileDescriptor.createPipe()
    val outputPipe = ParcelFileDescriptor.createPipe()
    val writer = Executors.newSingleThreadExecutor()
    try {
      writer.execute {
        ParcelFileDescriptor.AutoCloseOutputStream(inputPipe[1]).use { out ->
          out.write(bytes)
          out.flush()
        }
      }
      service.decode(inputPipe[0], outputPipe[1], maxWidth, maxHeight, mimeType)
      inputPipe[0].close()
      outputPipe[1].close()

      ParcelFileDescriptor.AutoCloseInputStream(outputPipe[0]).use { input ->
        val header = ThumbnailPipeProtocol.readValidatedHeader(input, mimeType, maxWidth, maxHeight)
        val raw = ByteArray(header.byteCount)
        DataInputStream(input).readFully(raw)
        assertEquals(-1, input.read())
        val pixels = IntArray(header.width * header.height)
        for (i in pixels.indices) {
          val o = i * 4
          pixels[i] = ((raw[o].toInt() and 0xff) shl 24) or
            ((raw[o + 1].toInt() and 0xff) shl 16) or
            ((raw[o + 2].toInt() and 0xff) shl 8) or
            (raw[o + 3].toInt() and 0xff)
        }
        return Triple(header.width, header.height, pixels)
      }
    } finally {
      writer.shutdownNow()
      runCatching { inputPipe[0].close() }
      runCatching { inputPipe[1].close() }
      runCatching { outputPipe[0].close() }
      runCatching { outputPipe[1].close() }
    }
  }

  private fun bindUnique(context: Context, intent: Intent, name: String, connection: ServiceConnection): Boolean {
    return if (Build.VERSION.SDK_INT >= 29) {
      context.bindIsolatedService(intent, Context.BIND_AUTO_CREATE, name, Executors.newSingleThreadExecutor(), connection)
    } else {
      context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }
  }

  private fun encodeSolidPng(width: Int, height: Int, color: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    return try {
      bitmap.eraseColor(color)
      ByteArrayOutputStream().use { out ->
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        out.toByteArray()
      }
    } finally {
      bitmap.recycle()
    }
  }

  private fun encodeSolidWebp(width: Int, height: Int, color: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    return try {
      bitmap.eraseColor(color)
      ByteArrayOutputStream().use { out ->
        val format = if (Build.VERSION.SDK_INT >= 30) {
          Bitmap.CompressFormat.WEBP_LOSSLESS
        } else {
          @Suppress("DEPRECATION")
          Bitmap.CompressFormat.WEBP
        }
        check(bitmap.compress(format, 100, out))
        out.toByteArray()
      }
    } finally {
      bitmap.recycle()
    }
  }

  private class TestConnection : ServiceConnection {
    val connected = CountDownLatch(1)
    @Volatile var service: IIsolatedThumbnailDecoder? = null

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
      service = IIsolatedThumbnailDecoder.Stub.asInterface(binder)
      connected.countDown()
    }

    override fun onServiceDisconnected(name: ComponentName) {
      service = null
      connected.countDown()
    }
  }
}
