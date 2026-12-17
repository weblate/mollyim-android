/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.isolated

import android.content.Context
import android.os.Build
import android.os.Process

/** Detects isolated worker processes before ApplicationContext initializes app state. */
object IsolatedProcessStartup {
  @JvmStatic
  fun isIsolatedProcess(context: Context): Boolean {
    val uidDiffers = Process.myUid() != context.applicationInfo.uid
    return if (Build.VERSION.SDK_INT >= 28) {
      Process.isIsolated() && uidDiffers
    } else {
      uidDiffers
    }
  }
}
