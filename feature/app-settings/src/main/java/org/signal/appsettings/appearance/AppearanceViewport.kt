/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.appearance

import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity

/**
 * The first measure after a palette change can precede system bar insets. A taller viewport
 * would permanently clamp the restored scroll offset near the end of the list. Limit only
 * that initial layout, then let the window resize freely, including on devices without bars.
 */
@Composable
internal fun Modifier.preserveViewportOnRecreation(): Modifier {
  var viewportHeight by rememberSaveable { mutableIntStateOf(0) }
  var restoring by remember { mutableStateOf(viewportHeight > 0) }
  val limited = if (restoring) heightIn(max = with(LocalDensity.current) { viewportHeight.toDp() }) else this
  return limited.onGloballyPositioned {
    viewportHeight = it.size.height
    restoring = false
  }
}
