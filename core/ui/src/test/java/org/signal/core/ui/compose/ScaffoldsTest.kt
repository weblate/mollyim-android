/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.core.ui.compose

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ScaffoldsTest {

  @get:Rule
  val compose = createComposeRule()

  @Test
  fun `Settings scaffold updates body padding on the same frame status and navigation bar insets arrive`() {
    assertNoSingleFrameInsetLag {
      Scaffolds.Settings(
        title = "Settings",
        onNavigationClick = {}
      ) { paddingValues ->
        Box(
          modifier = Modifier
            .fillMaxSize()
            .padding(paddingValues)
            .testTag(CONTENT_TAG)
        ) {
          Text("Body")
        }
      }
    }
  }

  @Test
  fun `Default scaffold updates body padding on the same frame status and navigation bar insets arrive`() {
    assertNoSingleFrameInsetLag {
      Scaffolds.Default(
        title = "Default",
        onNavigationClick = {},
        navigationIconRes = android.R.drawable.ic_menu_close_clear_cancel
      ) { paddingValues ->
        Box(
          modifier = Modifier
            .fillMaxSize()
            .padding(paddingValues)
            .testTag(CONTENT_TAG)
        ) {
          Text("Body")
        }
      }
    }
  }

  @Test
  fun `TitlePane scaffold updates body padding on the same frame status and navigation bar insets arrive`() {
    assertNoSingleFrameInsetLag {
      Scaffolds.TitlePane(
        title = "TitlePane",
        onNavigateUpClick = {},
        topAppBarActions = {},
        snackbarHostState = remember { SnackbarHostState() },
        primaryContent = {
          Box(
            modifier = Modifier
              .fillMaxSize()
              .testTag(CONTENT_TAG)
          ) {
            Text("Body")
          }
        }
      )
    }
  }

  private fun assertNoSingleFrameInsetLag(content: @androidx.compose.runtime.Composable () -> Unit) {
    var hostView: View? = null
    compose.mainClock.autoAdvance = false
    compose.setContent {
      hostView = LocalView.current
      content()
    }

    fun stepAndMeasureContent(): Pair<Float, Float> {
      // Flush writes made before this frame (such as incoming WindowInsets or the previous frame's
      // measure pass); writes made during this frame's measure pass stay unflushed until the next frame.
      compose.runOnUiThread { Snapshot.sendApplyNotifications() }
      compose.mainClock.advanceTimeByFrame()
      compose.runOnUiThread { (hostView as RootForTest).measureAndLayoutForTest() }
      val root = (hostView as RootForTest).semanticsOwner.unmergedRootSemanticsNode
      val node = checkNotNull(findByTag(root, CONTENT_TAG)) { "Missing $CONTENT_TAG" }
      return node.boundsInRoot.top to node.boundsInRoot.bottom
    }

    val (f0Top, f0Bottom) = stepAndMeasureContent()

    val statusBarPx = 84
    val navBarPx = 48
    compose.runOnUiThread {
      val insets = WindowInsetsCompat.Builder()
        .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusBarPx, 0, 0))
        .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navBarPx))
        .build()
      ViewCompat.dispatchApplyWindowInsets(checkNotNull(hostView), insets)
    }

    val (f1Top, f1Bottom) = stepAndMeasureContent()
    val (f2Top, f2Bottom) = stepAndMeasureContent()

    assertThat(f1Top).isGreaterThan(f0Top)
    assertThat(f1Top).isEqualTo(f0Top + statusBarPx)
    assertThat(f1Top).isEqualTo(f2Top)
    assertThat(f1Bottom).isEqualTo(f0Bottom - navBarPx)
    assertThat(f1Bottom).isEqualTo(f2Bottom)
  }

  private fun findByTag(node: SemanticsNode, tag: String): SemanticsNode? {
    if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
    for (child in node.children) {
      findByTag(child, tag)?.let { return it }
    }
    return null
  }

  companion object {
    private const val CONTENT_TAG = "scaffold-body-content"
  }
}
