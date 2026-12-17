/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.cache

import android.content.Context
import android.graphics.Bitmap
import com.bumptech.glide.Glide
import com.bumptech.glide.Registry
import com.bumptech.glide.load.Option
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.ResourceDecoder
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.engine.Resource
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool
import com.bumptech.glide.load.resource.bitmap.BitmapResource
import org.signal.core.util.bitmaps.ImageSizeLimit
import org.signal.glide.common.io.InputStreamFactory
import org.signal.glide.load.resource.bitmap.Downsampler
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.glide.isolated.IsolatedThumbnailDecoder

/**
 * A Glide [ResourceDecoder] that decodes [Bitmap]s from [InputStreamFactory] instances.
 * Routes decoding through [IsolatedThumbnailDecoder] when Collie's media-isolation
 * hardening toggle is enabled.
 */
class InputStreamFactoryBitmapDecoder(
  private val downsampler: Downsampler,
  private val bitmapPool: BitmapPool? = null,
  private val isolatedDecoder: IsolatedThumbnailDecoder? = null
) : ResourceDecoder<InputStreamFactory, Bitmap> {

  companion object {
    @JvmField
    val BYPASS_ISOLATED_DECODING: Option<Boolean> = Option.memory(
      "org.thoughtcrime.securesms.glide.BYPASS_ISOLATED_DECODING",
      false
    )
  }

  constructor(
    context: Context,
    glide: Glide,
    registry: Registry
  ) : this(
    downsampler = Downsampler(registry.imageHeaderParsers, context.resources.displayMetrics, glide.bitmapPool, glide.arrayPool),
    bitmapPool = glide.bitmapPool,
    isolatedDecoder = IsolatedThumbnailDecoder(context.applicationContext)
  )

  override fun handles(source: InputStreamFactory, options: Options): Boolean = true

  override fun decode(source: InputStreamFactory, width: Int, height: Int, options: Options): Resource<Bitmap?>? {
    val isolated = isolatedDecoder
    val pool = bitmapPool
    val bypass = options.get(BYPASS_ISOLATED_DECODING) == true
    if (!bypass && isolated != null && pool != null && IsolatedThumbnailDecoder.isEnabled()) {
      val bitmap = isolated.decodeStream(
        streamProvider = { source.create() },
        requestedWidth = width,
        requestedHeight = height
      )
      return BitmapResource.obtain(bitmap, pool) as Resource<Bitmap?>?
    }
    if (!bypass && CollieFlags.isolatedImageThumbnails) {
      if (source.create().use { ImageSizeLimit.exceedsLimit(it) }) {
        throw GlideException("Image is too large to decode")
      }
      val isWebp = source.create().buffered().use { WebpSanitizerCheck.isWebp(it) }
      if (isWebp && source.create().buffered().use { !WebpSanitizerCheck.isSanitized(it) }) {
        throw GlideException("WebP image failed sanitization")
      }
    }
    return downsampler.decode(source, width, height, options)
  }
}
