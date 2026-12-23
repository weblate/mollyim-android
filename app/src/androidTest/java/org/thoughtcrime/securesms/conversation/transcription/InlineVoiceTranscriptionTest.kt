/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.thoughtcrime.securesms.R

class InlineVoiceTranscriptionTest {
  @get:Rule val compose = createComposeRule()
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private fun text(id: Int) = context.getString(id)

  @Test fun reusedTranscriptUsesCurrentTextLayoutAndSeekCallback() {
    var message by mutableStateOf(1)
    var firstSeek = -1L
    var secondSeek = -1L
    val firstCallback: (Long) -> Unit = { firstSeek = it }
    val secondCallback: (Long) -> Unit = { secondSeek = it }
    val segment = VoiceTranscriptSegment("Hello", 12_000L, 13_000L)
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Complete(listOf(segment), if (message == 1) "xx Hello alpha" else "x\n Hello beta"),
          modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = {},
          onSeekToTimestamp = if (message == 1) firstCallback else secondCallback,
          onOpenSpeechDog = {}, onManageModel = {}, messageKey = message,
          modifier = Modifier.width(212.dp)
        )
      }
    }
    fun tapHello(text: String) {
      val layouts = mutableListOf<TextLayoutResult>()
      compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it.invoke(layouts) }
      val position = layouts.single().getBoundingBox(4).center
      compose.onNodeWithText(text).performTouchInput { click(position) }
    }
    tapHello("xx Hello alpha")
    assertEquals(12_000L, firstSeek)
    compose.runOnIdle { message = 2 }
    tapHello("x\n Hello beta")
    assertEquals(12_000L, secondSeek)
    assertEquals(12_000L, firstSeek)
  }

  @Test fun busyModelCanBeRetriedWithoutOfferingTranscription() {
    var model by mutableStateOf<VoiceModelState>(VoiceModelState.Busy)
    var retries = 0
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Idle, modelState = model,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = {},
          onOpenSpeechDog = {},
          onManageModel = { retries++; model = VoiceModelState.Checking },
          messageKey = 1
        )
      }
    }
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__model_busy)).assertIsDisplayed()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__transcribe)).assertDoesNotExist()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__retry)).performClick()
    assertEquals(1, retries)
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__model_busy)).assertDoesNotExist()
  }

  @Test fun needsModelShowsOpenSpeechDogAction() {
    var opened = 0
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Idle, modelState = VoiceModelState.NeedsModel,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = {},
          onOpenSpeechDog = { opened++ }, onManageModel = {}, messageKey = 1
        )
      }
    }
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__model_missing)).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__open_speechdog)).assertIsDisplayed().performClick()
    assertEquals(1, opened)
  }

  @Test fun updateRequiredShowsUpdateSpeechDogAction() {
    var opened = 0
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Idle, modelState = VoiceModelState.UpdateRequired,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = {},
          onOpenSpeechDog = { opened++ }, onManageModel = {}, messageKey = 1
        )
      }
    }
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__update_speechdog)).assertIsDisplayed().performClick()
    assertEquals(1, opened)
  }

  @Test fun wrongKeyDialogShowsScaryWarningAndUseAnywayOverride() {
    var approved = 0
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Idle, modelState = VoiceModelState.WrongKey(canUseAnyway = true),
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = {},
          onOpenSpeechDog = {}, onManageModel = {}, onUseAnyway = { approved++ }, messageKey = 1
        )
      }
    }
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__wrong_key_review)).performClick()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__wrong_key_title)).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__wrong_key_body)).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__wrong_key_dont_use)).assertIsDisplayed().performClick()
    assertEquals(0, approved)

    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__wrong_key_review)).performClick()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__wrong_key_use_anyway)).assertIsDisplayed().performClick()
    assertEquals(1, approved)
  }

  @Test fun anotherRunningNoteDisablesTranscription() {
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Idle, modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = {},
          onOpenSpeechDog = {}, onManageModel = {}, messageKey = 1, transcriptionBusy = true
        )
      }
    }
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__transcribe)).assertDoesNotExist()
  }

  @Test fun shortTranscriptHidesExpandAndSeeksWithoutDuplicatingText() {
    var seek = -1L
    val segments = listOf(
      VoiceTranscriptSegment("first", 12_000L),
      VoiceTranscriptSegment("second"),
      VoiceTranscriptSegment("third")
    )
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Complete(segments, fullText = "The complete transcript"),
          modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = { seek = it },
          onOpenSpeechDog = {}, onManageModel = {},
          messageKey = 1
        )
      }
    }
    compose.onNodeWithText("The complete transcript").assertIsDisplayed()
    compose.onNodeWithText("first").assertDoesNotExist()
    compose.onNodeWithText("third").assertDoesNotExist()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__expand)).assertDoesNotExist()
    compose.onNodeWithContentDescription(context.getString(R.string.CollieVoiceTranscription__seek_at, "0:12")).performClick()
    assertEquals(12_000L, seek)
  }

  @Test fun longTranscriptExpansionResetsForAnotherMessageAndPlaybackHighlightsExactRangeOnly() {
    var key by mutableStateOf(1)
    var playbackMs by mutableStateOf<Long?>(null)
    var seek = -1L
    val segments = listOf(
      VoiceTranscriptSegment("First sentence here.", 0L, 1_500L),
      VoiceTranscriptSegment("Second sentence after pause.", 2_500L, 4_000L),
      VoiceTranscriptSegment("Third sentence continues.", 5_000L, 6_500L),
      VoiceTranscriptSegment("Fourth sentence finishes.", 7_000L, 8_500L)
    )
    val full = segments.joinToString(" ") { it.text }
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Complete(segments, fullText = full),
          modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = { seek = it },
          onOpenSpeechDog = {}, onManageModel = {},
          messageKey = key,
          playbackPositionMs = playbackMs,
          modifier = Modifier.width(212.dp),
          reducedMotion = true
        )
      }
    }
    compose.onNodeWithContentDescription(context.getString(R.string.CollieVoiceTranscription__seek_at, "0:07")).assertDoesNotExist()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__copy_transcript)).assertIsDisplayed()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__expand)).assertIsDisplayed()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__expand)).performClick()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__collapse)).assertIsDisplayed()
    compose.onNodeWithContentDescription(context.getString(R.string.CollieVoiceTranscription__seek_at, "0:07")).performScrollTo().assertIsDisplayed().performClick()
    assertEquals(7_000L, seek)

    compose.runOnIdle { playbackMs = 3_000L }
    val highlightedNode = compose.onNodeWithText(full).fetchSemanticsNode()
    val activeSpans = highlightedNode.config[SemanticsProperties.Text].single().spanStyles
    assertEquals(1, activeSpans.size)
    assertEquals(TextDecoration.Underline, activeSpans.single().item.textDecoration)
    assertEquals("Second sentence after pause.", full.substring(activeSpans.single().start, activeSpans.single().end))

    compose.runOnIdle { playbackMs = 2_000L }
    val gapSpans = compose.onNodeWithText(full).fetchSemanticsNode().config[SemanticsProperties.Text].single().spanStyles
    assertTrue(gapSpans.isEmpty())

    compose.runOnIdle { key = 2 }
    compose.onNodeWithContentDescription(context.getString(R.string.CollieVoiceTranscription__seek_at, "0:07")).assertDoesNotExist()
    compose.onNodeWithContentDescription(context.getString(R.string.CollieVoiceTranscription__seek_at, "0:00")).assertIsDisplayed()
  }

  @Test fun runningTranscriptShowsPreviewAndCanBeCancelled() {
    var cancelled = false
    var state by mutableStateOf<VoiceTranscriptionState>(VoiceTranscriptionState.Running(streamingText = "Partial speech"))
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = state, modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = { cancelled = true; state = VoiceTranscriptionState.Idle }, onSeekToTimestamp = {},
          onOpenSpeechDog = {}, onManageModel = {}, messageKey = 1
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
