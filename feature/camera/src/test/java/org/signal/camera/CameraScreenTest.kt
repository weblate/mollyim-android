/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.camera

import android.app.Application
import androidx.camera.core.CameraUnavailableException
import androidx.camera.core.InitializationException
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import assertk.assertThat
import assertk.assertions.isEmpty
import com.google.common.util.concurrent.ListenableFuture
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ExecutionException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w360dp-h760dp")
class CameraScreenTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private val unavailable = mockk<ListenableFuture<ProcessCameraProvider>>()

  @Before
  fun setUp() {
    // What CameraX reports on a device with no usable camera.
    every { unavailable.get() } throws ExecutionException(InitializationException(CameraUnavailableException(CameraUnavailableException.CAMERA_ERROR)))
    mockkObject(ProcessCameraProvider.Companion)
    every { ProcessCameraProvider.getInstance(any()) } returns unavailable
  }

  @After
  fun tearDown() {
    unmockkObject(ProcessCameraProvider.Companion)
  }

  @Test
  fun `camera that fails to initialize leaves the screen usable and unbound`() {
    val events = mutableListOf<CameraScreenEvents>()

    composeTestRule.setContent {
      CameraScreen(
        state = CameraScreenState(),
        emitter = events::add
      ) {
        Text("Overlay remains visible")
      }
    }

    composeTestRule.onNodeWithText("Overlay remains visible").assertIsDisplayed()
    verify { unavailable.get() }
    assertThat(events).isEmpty()
  }
}
