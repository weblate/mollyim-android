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
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationUiState
import java.util.Locale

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

  @Test fun shortTranscriptHidesExpandTimestampsAndCopyWhileTextTapSeeks() {
    var seek = -1L
    val segments = listOf(
      VoiceTranscriptSegment("The complete", 12_000L, 13_000L),
      VoiceTranscriptSegment("transcript", 13_500L, 14_500L)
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
    compose.onNodeWithText("0:12").assertDoesNotExist()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__copy)).assertDoesNotExist()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__expand)).assertDoesNotExist()
    val layouts = mutableListOf<TextLayoutResult>()
    compose.onNodeWithText("The complete transcript").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it.invoke(layouts) }
    val position = layouts.single().getBoundingBox(2).center
    compose.onNodeWithText("The complete transcript").performTouchInput { click(position) }
    assertEquals(12_000L, seek)
  }

  @Test fun longTranscriptChevronExpansionResetsAndUnderlinesOnlyWithVisualAid() {
    var key by mutableStateOf(1)
    var playbackMs by mutableStateOf<Long?>(null)
    var visualAid by mutableStateOf(false)
    val segments = listOf(
      VoiceTranscriptSegment("First sentence here about the weekend plans.", 0L, 1_500L),
      VoiceTranscriptSegment("Second sentence after a quick pause.", 2_500L, 4_000L),
      VoiceTranscriptSegment("Third sentence continues with extra details.", 5_000L, 6_500L),
      VoiceTranscriptSegment("Fourth sentence finishes everything up.", 7_000L, 8_500L)
    )
    val full = segments.joinToString(" ") { it.text }
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Complete(segments, fullText = full),
          modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = {},
          onOpenSpeechDog = {}, onManageModel = {},
          messageKey = key,
          playbackPositionMs = playbackMs,
          modifier = Modifier.width(212.dp),
          reducedMotion = true,
          underlineActiveSegment = visualAid
        )
      }
    }
    compose.onNodeWithText("0:00").assertDoesNotExist()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__copy)).assertDoesNotExist()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__expand)).assertIsDisplayed().performClick()
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__collapse)).assertIsDisplayed()

    compose.runOnIdle { playbackMs = 3_000L }
    val defaultSpans = compose.onNodeWithText(full).fetchSemanticsNode().config[SemanticsProperties.Text].single().spanStyles
    assertTrue("Underline must not be added unless visual aid is enabled", defaultSpans.isEmpty())

    compose.runOnIdle { visualAid = true }
    val highlightedNode = compose.onNodeWithText(full).fetchSemanticsNode()
    val activeSpans = highlightedNode.config[SemanticsProperties.Text].single().spanStyles
    assertEquals(1, activeSpans.size)
    assertEquals(TextDecoration.Underline, activeSpans.single().item.textDecoration)
    assertEquals("Second sentence after a quick pause.", full.substring(activeSpans.single().start, activeSpans.single().end))

    compose.runOnIdle { playbackMs = 2_000L }
    val gapSpans = compose.onNodeWithText(full).fetchSemanticsNode().config[SemanticsProperties.Text].single().spanStyles
    assertTrue(gapSpans.isEmpty())

    compose.runOnIdle { key = 2 }
    compose.onNodeWithContentDescription(text(R.string.CollieVoiceTranscription__expand)).assertIsDisplayed()
  }

  @Test fun longPressOnTranscriptInvokesCallbackWithoutSeeking() {
    var longPressed = 0
    var sought = -1L
    val segment = VoiceTranscriptSegment("Hold this transcript", 4_000L, 6_000L)
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Complete(listOf(segment), fullText = "Hold this transcript"),
          modelState = VoiceModelState.Ready,
          onTranscribe = {}, onCancel = {}, onSeekToTimestamp = { sought = it },
          onOpenSpeechDog = {}, onManageModel = {},
          onLongPress = { longPressed++ },
          messageKey = 1
        )
      }
    }
    compose.onNodeWithText("Hold this transcript").performTouchInput { longClick() }
    compose.runOnIdle {
      assertEquals(1, longPressed)
      assertEquals(-1L, sought)
    }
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

  @Test fun failedStateWithUnavailableModelRendersSingleErrorAndSingleRetry() {
    var retriedTranscribe = 0
    var retriedModel = 0
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Failed,
          modelState = VoiceModelState.Unavailable,
          onTranscribe = { retriedTranscribe++ },
          onCancel = {},
          onSeekToTimestamp = {},
          onOpenSpeechDog = {},
          onManageModel = { retriedModel++ },
          messageKey = 1
        )
      }
    }
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__failed)).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__model_unavailable)).assertDoesNotExist()
    compose.onAllNodesWithText(text(R.string.CollieVoiceTranscription__retry)).assertCountEquals(1)
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__retry)).performClick()
    assertEquals(1, retriedTranscribe)
    assertEquals(0, retriedModel)
  }

  @Test fun failedStateWithBlockingModelRendersModelGuidanceOnly() {
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Failed,
          modelState = VoiceModelState.NeedsModel,
          onTranscribe = {},
          onCancel = {},
          onSeekToTimestamp = {},
          onOpenSpeechDog = {},
          onManageModel = {},
          messageKey = 1
        )
      }
    }
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__model_missing)).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__open_speechdog)).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__failed)).assertDoesNotExist()
    compose.onAllNodesWithText(text(R.string.CollieVoiceTranscription__retry)).assertCountEquals(0)
  }

  @Test fun completeTranscriptWithUnavailableModelHidesModelError() {
    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Complete(
            segments = listOf(VoiceTranscriptSegment("Already transcribed.", 0L, 1_500L)),
            fullText = "Already transcribed."
          ),
          modelState = VoiceModelState.Unavailable,
          onTranscribe = {},
          onCancel = {},
          onSeekToTimestamp = {},
          onOpenSpeechDog = {},
          onManageModel = {},
          messageKey = 1
        )
      }
    }
    compose.onNodeWithText("Already transcribed.").assertIsDisplayed()
    compose.onNodeWithText(text(R.string.CollieVoiceTranscription__model_unavailable)).assertDoesNotExist()
    compose.onAllNodesWithText(text(R.string.CollieVoiceTranscription__retry)).assertCountEquals(0)
  }

  @Test fun translatedTranscriptRendersCompactBlockTogglesAndOpensGlobeMenu() {
    var translationState by mutableStateOf<InlineTranslationUiState>(
      InlineTranslationUiState.Translated("Hey, are we still meeting for dinner tonight?", collapsed = false, source = "es")
    )
    var copied: String? = null
    var longPressed = 0

    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Complete(
            segments = listOf(VoiceTranscriptSegment("Oye, ¿todavía nos vemos para cenar esta noche?", 0L, 2_500L)),
            fullText = "Oye, ¿todavía nos vemos para cenar esta noche?"
          ),
          modelState = VoiceModelState.Ready,
          onTranscribe = {},
          onCancel = {},
          onSeekToTimestamp = {},
          onOpenSpeechDog = {},
          onManageModel = {},
          onLongPress = { longPressed++ },
          messageKey = 41,
          translationState = translationState,
          onTranslationHideOrCancel = {
            val current = translationState as? InlineTranslationUiState.Translated ?: return@InlineVoiceTranscription
            translationState = current.copy(collapsed = !current.collapsed)
          },
          onCopyTranslation = { copied = it }
        )
      }
    }

    compose.onNodeWithText("Oye, ¿todavía nos vemos para cenar esta noche?").assertIsDisplayed()
    compose.onNodeWithText("Hey, are we still meeting for dinner tonight?").assertIsDisplayed()

    // Long-pressing translated text forwards to the bubble long-press handler.
    compose.onNodeWithText("Hey, are we still meeting for dinner tonight?").performTouchInput { longClick() }
    assertEquals(1, longPressed)

    // Long-pressing the globe button opens the menu with language header, Copy, and Hide.
    compose.onNodeWithContentDescription(text(R.string.InlineTranslation__hide)).performTouchInput { longClick() }
    val expectedFrom = context.getString(R.string.InlineTranslation__from, Locale.forLanguageTag("es").displayName)
    compose.onNodeWithText(expectedFrom).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.conversation_selection__menu_copy)).performClick()
    assertEquals("Hey, are we still meeting for dinner tonight?", copied)

    // Tapping globe collapses to a slim Show translation strip, and tapping again re-expands.
    compose.onNodeWithContentDescription(text(R.string.InlineTranslation__hide)).performClick()
    compose.onNodeWithText(text(R.string.InlineTranslation__show)).assertIsDisplayed()
    compose.onNodeWithText("Hey, are we still meeting for dinner tonight?").assertDoesNotExist()

    compose.onNodeWithText(text(R.string.InlineTranslation__show)).performClick()
    compose.onNodeWithText("Hey, are we still meeting for dinner tonight?").assertIsDisplayed()
  }

  @Test fun pendingAndUnavailableTranscriptTranslationStatesWireActions() {
    var translationState by mutableStateOf<InlineTranslationUiState>(InlineTranslationUiState.Pending)
    var cancelled = 0
    var retried = 0
    var dismissed = 0

    compose.setContent {
      MaterialTheme {
        InlineVoiceTranscription(
          state = VoiceTranscriptionState.Complete(
            segments = listOf(VoiceTranscriptSegment("¿Puedes traer las llaves?", 0L, 1_500L)),
            fullText = "¿Puedes traer las llaves?"
          ),
          modelState = VoiceModelState.Ready,
          onTranscribe = {},
          onCancel = {},
          onSeekToTimestamp = {},
          onOpenSpeechDog = {},
          onManageModel = {},
          messageKey = 42,
          translationState = translationState,
          onTranslationHideOrCancel = { cancelled++ },
          onTranslationRetry = { retried++ },
          onTranslationDismiss = { dismissed++ }
        )
      }
    }

    compose.onNodeWithText(text(R.string.InlineTranslation__header_translating)).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.InlineTranslation__cancel)).performClick()
    assertEquals(1, cancelled)

    translationState = InlineTranslationUiState.Unavailable
    compose.onNodeWithText(text(R.string.InlineTranslation__error_unavailable)).assertIsDisplayed()
    compose.onNodeWithText(text(R.string.InlineTranslation__retry)).performClick()
    assertEquals(1, retried)
    compose.onNodeWithContentDescription(text(R.string.InlineTranslation__dismiss)).performClick()
    assertEquals(1, dismissed)
  }
}
