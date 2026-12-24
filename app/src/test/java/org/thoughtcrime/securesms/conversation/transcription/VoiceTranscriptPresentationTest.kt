/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.components.voice.VoiceNotePlaybackState

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class VoiceTranscriptPresentationTest {

  @Test fun `full sequential alignment maps repeated words unambiguously`() {
    val segments = listOf(
      VoiceTranscriptSegment("yes", 0L, 400L),
      VoiceTranscriptSegment("yes", 900L, 1_300L)
    )
    val presentation = requireNotNull(buildVoiceTranscriptPresentation(segments, fullText = "yes yes"))

    assertEquals("yes yes", presentation.canonicalText)
    assertEquals(2, presentation.alignedSegments.size)
    assertEquals(AlignedTranscriptSegment(0, 3, 0L, 400L), presentation.alignedSegments[0])
    assertEquals(AlignedTranscriptSegment(4, 7, 900L, 1_300L), presentation.alignedSegments[1])

    assertEquals(presentation.alignedSegments[0], findActiveAlignedSegment(presentation.alignedSegments, 200L))
    // Gap between 400ms and 900ms has no active highlight.
    assertNull(findActiveAlignedSegment(presentation.alignedSegments, 400L))
    assertNull(findActiveAlignedSegment(presentation.alignedSegments, 650L))
    assertEquals(presentation.alignedSegments[1], findActiveAlignedSegment(presentation.alignedSegments, 900L))
    assertNull(findActiveAlignedSegment(presentation.alignedSegments, 1_300L))
  }

  @Test fun `partial alignment maps only unique non-overlapping phrases when previews drop`() {
    val segments = listOf(
      VoiceTranscriptSegment("Meet at noon", 0L, 1_200L),
      VoiceTranscriptSegment("and call me.", 3_500L, 4_800L)
    )
    val full = "Meet at noon near the station and call me."
    val presentation = requireNotNull(buildVoiceTranscriptPresentation(segments, fullText = full))

    assertEquals(full, presentation.canonicalText)
    assertEquals(2, presentation.alignedSegments.size)
    assertEquals("Meet at noon", full.substring(presentation.alignedSegments[0].startChar, presentation.alignedSegments[0].endChar))
    assertEquals("and call me.", full.substring(presentation.alignedSegments[1].startChar, presentation.alignedSegments[1].endChar))

    // Dropped middle phrase ("near the station") gets no guessed timing or highlight.
    assertNull(findActiveAlignedSegment(presentation.alignedSegments, 2_200L))
    assertNull(findSeekableSegmentAtOffset(presentation.alignedSegments, full.indexOf("station")))
    assertEquals(3_500L, findSeekableSegmentAtOffset(presentation.alignedSegments, full.indexOf("call"))?.startMs)
  }

  @Test fun `partial alignment rejects ambiguous repeated phrases and word-interior fragments`() {
    val repeated = listOf(VoiceTranscriptSegment("okay", 1_500L, 2_000L))
    val repeatedPresentation = requireNotNull(
      buildVoiceTranscriptPresentation(repeated, fullText = "Okay, okay, I will be there.")
    )
    assertTrue(repeatedPresentation.alignedSegments.isEmpty())
    assertNull(findActiveAlignedSegment(repeatedPresentation.alignedSegments, 1_700L))
    // Real timestamp still remains available as a seek marker without duplicating text.
    assertEquals(listOf(VoiceTimestampMarker(1_500L, "0:01")), repeatedPresentation.seekMarkers)

    val interior = listOf(VoiceTranscriptSegment("he", 500L, 800L))
    val interiorPresentation = requireNotNull(
      buildVoiceTranscriptPresentation(interior, fullText = "Be there soon.")
    )
    assertTrue(interiorPresentation.alignedSegments.isEmpty())
  }

  @Test fun `partial alignment rejects duplicate candidate segment text`() {
    val segments = listOf(
      VoiceTranscriptSegment("hello", 0L, 500L),
      VoiceTranscriptSegment("hello", 1_000L, 1_500L)
    )
    val presentation = requireNotNull(
      buildVoiceTranscriptPresentation(segments, fullText = "hello everyone")
    )
    assertTrue(presentation.alignedSegments.isEmpty())
  }

  @Test fun `missing end timestamp allows seeking without fabricating highlight range`() {
    val segments = listOf(
      VoiceTranscriptSegment("First line", timestampMs = 5_000L, endTimestampMs = null),
      VoiceTranscriptSegment("Second line", timestampMs = 10_000L, endTimestampMs = 10_000L)
    )
    val presentation = requireNotNull(
      buildVoiceTranscriptPresentation(segments, fullText = "First line Second line")
    )
    assertEquals(2, presentation.alignedSegments.size)
    assertTrue(presentation.alignedSegments[0].isSeekable)
    assertFalse(presentation.alignedSegments[0].isHighlightable)
    assertFalse(presentation.alignedSegments[1].isHighlightable)
    assertNull(findActiveAlignedSegment(presentation.alignedSegments, 5_000L))
    assertNull(findActiveAlignedSegment(presentation.alignedSegments, 10_000L))
    assertEquals(5_000L, findSeekableSegmentAtOffset(presentation.alignedSegments, 2)?.startMs)
  }

  @Test fun `overlapping highlightable timestamps at the same playhead produce no ambiguous highlight`() {
    val segments = listOf(
      VoiceTranscriptSegment("First part", 0L, 1_500L),
      VoiceTranscriptSegment("Second part", 1_000L, 2_500L)
    )
    val presentation = requireNotNull(
      buildVoiceTranscriptPresentation(segments, fullText = "First part Second part")
    )
    assertEquals(0L, findActiveAlignedSegment(presentation.alignedSegments, 500L)?.startMs)
    // Overlap [1000, 1500) is ambiguous, so no highlight is shown.
    assertNull(findActiveAlignedSegment(presentation.alignedSegments, 1_200L))
    assertEquals(1_000L, findActiveAlignedSegment(presentation.alignedSegments, 1_800L)?.startMs)
  }

  @Test fun `short transcript does not request expansion while long or multiline transcript does`() {
    val short = requireNotNull(
      buildVoiceTranscriptPresentation(
        listOf(VoiceTranscriptSegment("Five minutes away.", 0L, 1_200L)),
        fullText = "Five minutes away."
      )
    )
    assertFalse(short.exceedsCollapsedThreshold)

    val longText = "a ".repeat(90).trim()
    val longPresentation = requireNotNull(buildVoiceTranscriptPresentation(emptyList(), fullText = longText))
    assertTrue(longPresentation.exceedsCollapsedThreshold)

    val multiline = requireNotNull(
      buildVoiceTranscriptPresentation(emptyList(), fullText = "one\ntwo\nthree\nfour")
    )
    assertTrue(multiline.exceedsCollapsedThreshold)

    val shortWithManySegments = requireNotNull(
      buildVoiceTranscriptPresentation(
        listOf(
          VoiceTranscriptSegment("one", 0L, 900L),
          VoiceTranscriptSegment("two", 2_000L, 2_900L),
          VoiceTranscriptSegment("three", 4_000L, 4_900L),
          VoiceTranscriptSegment("four", 6_000L, 6_900L)
        ),
        fullText = "one two three four"
      )
    )
    assertFalse(shortWithManySegments.exceedsCollapsedThreshold)
    assertEquals(listOf("0:00", "0:02", "0:04", "0:06"), shortWithManySegments.seekMarkers.map { it.formatted })
  }

  @Test fun `seek markers deduplicate same second and ignore negative timestamps`() {
    val presentation = requireNotNull(
      buildVoiceTranscriptPresentation(
        listOf(
          VoiceTranscriptSegment("bad", -500L, 100L),
          VoiceTranscriptSegment("a", 12_100L, 12_400L),
          VoiceTranscriptSegment("b", 12_600L, 12_900L),
          VoiceTranscriptSegment("c", 65_000L, 66_000L)
        ),
        fullText = "bad a b c"
      )
    )
    assertEquals(
      listOf(VoiceTimestampMarker(12_100L, "0:12"), VoiceTimestampMarker(65_000L, "1:05")),
      presentation.seekMarkers
    )
  }

  @Test fun `playback scoping requires matching messageId threadId uri and active playing state`() {
    val uriA = Uri.parse("content://voice/1")
    val uriB = Uri.parse("content://voice/2")
    val clip = VoiceNotePlaybackState.ClipType.Message(
      messageId = 42L,
      senderId = RecipientId.from(1L),
      threadRecipientId = RecipientId.from(2L),
      messagePosition = 0L,
      threadId = 7L,
      timestamp = 1_000L
    )
    val playing = VoiceNotePlaybackState(
      uri = uriA,
      playheadPositionMillis = 3_400L,
      trackDuration = 10_000L,
      isAutoReset = false,
      speed = 1f,
      isPlaying = true,
      clipType = clip
    )

    assertEquals(3_400L, resolveScopedPlaybackPositionMs(playing, messageId = 42L, threadId = 7L, audioUri = uriA))
    assertNull(resolveScopedPlaybackPositionMs(playing.asPaused(), messageId = 42L, threadId = 7L, audioUri = uriA))
    assertNull(resolveScopedPlaybackPositionMs(playing.copy(isAutoReset = true), messageId = 42L, threadId = 7L, audioUri = uriA))
    assertNull(resolveScopedPlaybackPositionMs(playing, messageId = 99L, threadId = 7L, audioUri = uriA))
    assertNull(resolveScopedPlaybackPositionMs(playing, messageId = 42L, threadId = 8L, audioUri = uriA))
    assertNull(resolveScopedPlaybackPositionMs(playing, messageId = 42L, threadId = 7L, audioUri = uriB))
    assertNull(resolveScopedPlaybackPositionMs(playing.copy(clipType = VoiceNotePlaybackState.ClipType.Draft), messageId = 42L, threadId = 7L, audioUri = uriA))
    assertNull(resolveScopedPlaybackPositionMs(VoiceNotePlaybackState.NONE, messageId = 42L, threadId = 7L, audioUri = uriA))
  }

  @Test fun `blank transcript returns null presentation`() {
    assertNull(buildVoiceTranscriptPresentation(emptyList(), fullText = "   "))
    assertNotNull(buildVoiceTranscriptPresentation(listOf(VoiceTranscriptSegment("Hello", 0L, 500L)), fullText = null))
  }
}
