/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.cache

import android.app.Application
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPoolAdapter
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.glide.common.io.InputStreamFactory
import org.signal.glide.load.resource.bitmap.Downsampler
import org.thoughtcrime.securesms.glide.isolated.IsolatedThumbnailDecoder
import java.io.IOException
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class InputStreamFactoryBitmapDecoderRoutingTest {
  private val downsampler = mockk<Downsampler>()
  private val worker = mockk<IsolatedThumbnailDecoder>()
  private val decoder = InputStreamFactoryBitmapDecoder(downsampler, BitmapPoolAdapter(), worker)
  private var enabled = true

  @Before
  fun setUp() {
    mockkObject(IsolatedThumbnailDecoder.Companion)
    every { IsolatedThumbnailDecoder.isEnabled() } answers { enabled }
  }

  @After
  fun tearDown() {
    unmockkObject(IsolatedThumbnailDecoder.Companion)
  }

  @Test
  fun `worker failure does not parse or retry on the host`() {
    every { worker.decodeStream(any(), any(), any(), any(), any(), any(), any()) } throws IOException()
    val source = Factory(oversized)

    assertThrows(IOException::class.java) { decoder.decode(source, 8, 8, Options()) }

    assertEquals(0, source.opens)
    verify { downsampler wasNot Called }
  }

  @Test
  fun `turning off isolation after handles still guards the host decode`() {
    val source = Factory(oversized)
    val options = Options()
    decoder.handles(source, options)
    enabled = false

    assertThrows(GlideException::class.java) { decoder.decode(source, 8, 8, options) }
    assertThrows(GlideException::class.java) { decoder.decode(Factory(malformedWebp), 8, 8, options) }
    verify { downsampler wasNot Called }
  }

  @Test
  fun `bypass and absent worker both require size and WebP checks`() {
    val bypass = Options().set(InputStreamFactoryBitmapDecoder.BYPASS_ISOLATED_DECODING, true)
    val noWorker = InputStreamFactoryBitmapDecoder(downsampler)
    for (bytes in listOf(oversized, malformedWebp)) {
      assertThrows(GlideException::class.java) { decoder.decode(Factory(bytes), 8, 8, bypass) }
      assertThrows(GlideException::class.java) { noWorker.decode(Factory(bytes), 8, 8, Options()) }
    }
    verify { downsampler wasNot Called }
  }

  @Test
  fun `a failed header read aborts the Glide decode path`() {
    val source = object : InputStreamFactory {
      override fun create(): InputStream = throw IOException()
    }
    assertThrows(GlideException::class.java) { InputStreamFactoryBitmapDecoder(downsampler).decode(source, 8, 8, Options()) }
    verify { downsampler wasNot Called }
  }

  private class Factory(private val bytes: ByteArray) : InputStreamFactory {
    var opens = 0

    override fun create(): InputStream {
      opens++
      return bytes.inputStream()
    }
  }

  private val oversized = "GIF89a".toByteArray() + ByteArray(6) { -1 }
  private val malformedWebp = "RIFF".toByteArray() + byteArrayOf(64, 0, 0, 0) + "WEBP".toByteArray() + ByteArray(56)
}
