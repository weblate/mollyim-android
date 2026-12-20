/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.thoughtcrime.securesms.R

class InlineVoiceTranscriptionTest {
  @get:Rule val compose = createComposeRule()
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private fun text(id: Int) = context.getString(id)

  @Test fun modelChoicesAndCancellationAreVisible() {
    var model by mutableStateOf<VoiceModelState>(VoiceModelState.NotInstalled)
    var choice = ""
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Idle, modelState = model,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = {},
          onInstallModel = { choice = "download"; model = VoiceModelState.Installing(canPause = true) },
          onCancelModelInstall = { choice = "cancel"; model = VoiceModelState.NotInstalled },
          onManageModel = {}, onImportModel = { choice = "import" }, messageKey = 1,
          onPauseModelInstall = { choice = "pause"; model = VoiceModelState.Paused },
          onResumeModelInstall = { choice = "resume"; model = VoiceModelState.Installing(canPause = true) }
        )
      }
    }
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__install_model_description)).performClick()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__import_model)).performClick()
    assertEquals("import", choice)
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__download_model)).performClick()
    assertEquals("download", choice)
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__pause)).performClick()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__model_paused)).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__resume)).performClick()
    assertEquals("resume", choice)
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__cancel_model_install)).performClick()
    assertEquals("cancel", choice)
  }

  @Test fun importAndActivationDoNotOfferNetworkPause() {
    var model by mutableStateOf<VoiceModelState>(VoiceModelState.Installing())
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Idle, modelState = model,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = {}, onInstallModel = {},
          onCancelModelInstall = {}, onManageModel = {}, onImportModel = {},
          onResumeModelInstall = {}, onPauseModelInstall = {}, messageKey = 1
        )
      }
    }
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__pause)).assertDoesNotExist()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__cancel_model_install)).assertIsDisplayed()
    compose.runOnIdle { model = VoiceModelState.Installing(activating = true) }
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__pause)).assertDoesNotExist()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__cancel_model_install)).assertDoesNotExist()
  }

  @Test fun anotherRunningNoteDisablesTranscription() {
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Idle, modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = {}, onInstallModel = {},
          onCancelModelInstall = {}, onManageModel = {}, onImportModel = {},
          onResumeModelInstall = {}, messageKey = 1, transcriptionBusy = true
        )
      }
    }
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__transcribe)).assertDoesNotExist()
  }

  @Test fun transcriptControlsSeekAndExpansionResetForAnotherMessage() {
    var key by mutableStateOf(1)
    var seek = -1L
    val segments = listOf(VoiceTranscriptSegment("first", 12000), VoiceTranscriptSegment("second"), VoiceTranscriptSegment("third"))
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Complete(segments, fullText = "The complete transcript"), modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = { seek = it },
          onInstallModel = {}, onCancelModelInstall = {}, onManageModel = {}, onImportModel = {}, onResumeModelInstall = {}, messageKey = key
        )
      }
    }
    compose.onNodeWithText("The complete transcript").assertIsDisplayed()
    compose.onNodeWithText("third").assertDoesNotExist()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__expand)).performClick()
    compose.onNodeWithText("third").assertIsDisplayed()
    compose.onNodeWithText("first").performClick()
    assertEquals(12000L, seek)
    compose.runOnIdle { key = 2 }
    compose.onNodeWithText("third").assertDoesNotExist()
  }

  @Test fun runningTranscriptShowsPreviewAndCanBeCancelled() {
    var cancelled = false
    var state by mutableStateOf<VoiceTranscriptionState>(VoiceTranscriptionState.Running(streamingText = "Partial speech"))
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = state, modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = { cancelled = true; state = VoiceTranscriptionState.Idle }, onSeekToTimestamp = {},
          onInstallModel = {}, onCancelModelInstall = {}, onManageModel = {}, onImportModel = {}, onResumeModelInstall = {}, messageKey = 1
        )
      }
    }
    compose.onNodeWithText("Partial speech").assertIsDisplayed()
    compose.runOnIdle { state = VoiceTranscriptionState.Running(streamingText = "Updated partial speech") }
    compose.onNodeWithText("Partial speech").assertDoesNotExist()
    compose.onNodeWithText("Updated partial speech").assertIsDisplayed()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__cancel)).performClick()
    compose.runOnIdle { assertEquals(true, cancelled) }
    compose.onNodeWithText("Updated partial speech").assertDoesNotExist()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__transcribe)).assertIsDisplayed()
  }
}
