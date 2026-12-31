/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.core.ui.compose

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.SubcomposeLayout

/**
 * Collie: drop-in wrapper around Material 3 [Scaffold] that keeps body padding synchronized
 * with the bars on the frame [contentWindowInsets] or [scrollBehavior] change.
 *
 * Material 3 1.4+ [Scaffold] mutates a single remembered `MutableState<PaddingValues>` during
 * its measure pass before measuring body content. When `WindowInsets` arrive after an initial
 * layout (such as on activity recreation during a theme change), `TopAppBar` grows on that frame
 * while body content skips re-measuring until `Snapshot.sendApplyNotifications()` runs on the
 * next frame, causing a one-frame vertical jump.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SynchronizedScaffold(
  modifier: Modifier = Modifier,
  topBar: @Composable () -> Unit = {},
  bottomBar: @Composable () -> Unit = {},
  snackbarHost: @Composable () -> Unit = {},
  containerColor: Color = MaterialTheme.colorScheme.background,
  contentColor: Color = contentColorFor(containerColor),
  contentWindowInsets: WindowInsets = ScaffoldDefaults.contentWindowInsets,
  scrollBehavior: TopAppBarScrollBehavior? = null,
  content: @Composable (PaddingValues) -> Unit
) {
  Scaffold(
    modifier = modifier,
    topBar = topBar,
    bottomBar = bottomBar,
    snackbarHost = snackbarHost,
    containerColor = containerColor,
    contentColor = contentColor,
    contentWindowInsets = contentWindowInsets
  ) { scaffoldPadding ->
    SynchronizedScaffoldContent(
      scaffoldPadding = scaffoldPadding,
      contentWindowInsets = contentWindowInsets,
      scrollBehavior = scrollBehavior,
      content = content
    )
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SynchronizedScaffoldContent(
  scaffoldPadding: PaddingValues,
  contentWindowInsets: WindowInsets,
  scrollBehavior: TopAppBarScrollBehavior? = null,
  content: @Composable (PaddingValues) -> Unit
) {
  SubcomposeLayout { constraints ->
    contentWindowInsets.getTop(this)
    contentWindowInsets.getBottom(this)
    contentWindowInsets.getLeft(this, layoutDirection)
    contentWindowInsets.getRight(this, layoutDirection)
    scrollBehavior?.state?.heightOffset

    val resolved = PaddingValues(
      start = scaffoldPadding.calculateStartPadding(layoutDirection),
      top = scaffoldPadding.calculateTopPadding(),
      end = scaffoldPadding.calculateEndPadding(layoutDirection),
      bottom = scaffoldPadding.calculateBottomPadding()
    )
    val placeables = subcompose(Unit) { content(resolved) }.map { it.measure(constraints) }
    val width = (placeables.maxOfOrNull { it.width } ?: 0).coerceIn(constraints.minWidth, constraints.maxWidth)
    val height = (placeables.maxOfOrNull { it.height } ?: 0).coerceIn(constraints.minHeight, constraints.maxHeight)
    layout(width, height) {
      placeables.forEach { it.place(0, 0) }
    }
  }
}
