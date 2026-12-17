/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.cache

import com.bumptech.glide.load.Options
import org.signal.core.util.bitmaps.ImageSizeLimit
import org.signal.glide.common.io.InputStreamFactory
import org.thoughtcrime.securesms.glide.isolated.IsolatedThumbnailDecoder

class OversizedImageStreamFactoryDecoder<DecodeType : Any> @JvmOverloads constructor(
  private val skipWhenIsolated: Boolean = false
) : OversizedImageResourceDecoder<InputStreamFactory, DecodeType>() {
  override fun shouldCheck(options: Options): Boolean {
    if (!skipWhenIsolated) return true
    return !IsolatedThumbnailDecoder.isEnabled() || options.get(InputStreamFactoryBitmapDecoder.BYPASS_ISOLATED_DECODING) == true
  }

  override fun exceedsLimit(source: InputStreamFactory): Boolean {
    return source.create().use { ImageSizeLimit.exceedsLimit(it) }
  }
}
