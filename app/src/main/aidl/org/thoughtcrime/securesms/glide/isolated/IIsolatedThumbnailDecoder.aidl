/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated;

import android.os.ParcelFileDescriptor;

interface IIsolatedThumbnailDecoder {
  oneway void decode(
    in ParcelFileDescriptor input,
    in ParcelFileDescriptor output,
    int maxWidth,
    int maxHeight,
    String advertisedContentType
  );
}
