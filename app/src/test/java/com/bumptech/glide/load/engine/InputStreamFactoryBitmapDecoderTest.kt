/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.bumptech.glide.load.engine

import android.app.Application
import android.graphics.Bitmap
import com.bumptech.glide.Glide
import com.bumptech.glide.Registry
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPoolAdapter
import com.bumptech.glide.load.engine.bitmap_recycle.LruArrayPool
import com.bumptech.glide.load.resource.bitmap.DefaultImageHeaderParser
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.signal.core.util.crypto.AttachmentSecretProvider
import org.signal.glide.SignalGlideDependencies
import org.signal.glide.common.io.InputStreamFactory
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.glide.SignalGlideComponents
import org.thoughtcrime.securesms.glide.cache.InputStreamFactoryBitmapDecoder
import org.thoughtcrime.securesms.glide.isolated.IsolatedThumbnailDecoder
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Exercises the registered bitmap path. Glide's DecodeCallback is package-private. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InputStreamFactoryBitmapDecoderTest {
  private val registry = Registry().register(DefaultImageHeaderParser())
  private var enabled = false

  @Before
  fun setUp() {
    mockkObject(CollieFlags, IsolatedThumbnailDecoder.Companion, SignalGlideDependencies)
    every { SignalGlideDependencies.application } returns RuntimeEnvironment.getApplication()
    every { CollieFlags.isolatedImageThumbnails } returns true
    every { IsolatedThumbnailDecoder.isEnabled() } answers { enabled }
    mockkStatic(AttachmentSecretProvider::class, AppDependencies::class)
    val provider = mockk<AttachmentSecretProvider>()
    every { AttachmentSecretProvider.getInstance(any(), any()) } returns provider
    every { provider.orCreateAttachmentSecret.modernKey } returns ByteArray(32)
    val client = OkHttpClient()
    every { AppDependencies.okHttpClient } returns client
    every { AppDependencies.signalOkHttpClient } returns client
  }

  @After
  fun tearDown() {
    unmockkStatic(AttachmentSecretProvider::class, AppDependencies::class)
    unmockkObject(CollieFlags, IsolatedThumbnailDecoder.Companion, SignalGlideDependencies)
  }

  @Test
  fun `Beta with isolation off opens PNG once for size, once for type and once for decode`() {
    val bytes = ByteArrayOutputStream().use {
      Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
      it.toByteArray()
    }
    assertEquals(3, countOpens(bytes))
  }

  @Test
  fun `Beta with isolation off opens WebP only once more for sanitization`() {
    assertEquals(4, countOpens(webp))
  }

  @Test
  fun `compression bypass still validates WebP once`() {
    enabled = true
    assertEquals(4, countOpens(webp, Options().set(InputStreamFactoryBitmapDecoder.BYPASS_ISOLATED_DECODING, true)))
  }

  @Test
  fun `Stable still validates WebP once`() {
    every { CollieFlags.isolatedImageThumbnails } returns false
    assertEquals(4, countOpens(webp))
  }

  private fun countOpens(bytes: ByteArray, options: Options = Options()): Int {
    val glide = mockk<Glide>()
    every { glide.bitmapPool } returns BitmapPoolAdapter()
    every { glide.arrayPool } returns LruArrayPool()
    SignalGlideComponents().registerComponents(RuntimeEnvironment.getApplication(), glide, registry)

    var opens = 0
    val factory = object : InputStreamFactory {
      override fun create(): InputStream {
        opens++
        return bytes.inputStream()
      }
    }
    val path = checkNotNull(registry.getLoadPath(InputStreamFactory::class.java, Bitmap::class.java, Bitmap::class.java))
    val resource = path.load(registry.getRewinder<InputStreamFactory>(factory), options, 8, 8) { it }
    assertEquals(8, resource.get().width)
    resource.recycle()
    return opens
  }

  private val webp = byteArrayOf(
    82, 73, 70, 70, 28, 0, 0, 0, 87, 69, 66, 80, 86, 80, 56, 76, 15, 0,
    0, 0, 47, 7, -64, 1, 0, 7, 16, -3, -113, -2, 7, 34, -94, -1, 1, 0
  )
}
