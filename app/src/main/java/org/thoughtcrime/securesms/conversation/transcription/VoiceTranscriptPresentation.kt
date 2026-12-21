/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.net.Uri
import org.thoughtcrime.securesms.components.voice.VoiceNotePlaybackState

internal const val COLLAPSED_TRANSCRIPT_MAX_LINES = 3
internal const val COLLAPSED_TRANSCRIPT_CHAR_LIMIT = 140
internal const val COLLAPSED_MARKER_LIMIT = 3

/**
 * Character range [startChar, endChar) inside the canonical transcript text that maps
 * unambiguously to an actual transcription segment.
 */
internal data class AlignedTranscriptSegment(
  val startChar: Int,
  val endChar: Int,
  val startMs: Long?,
  val endMs: Long?
) {
  val isSeekable: Boolean
    get() = startMs != null && startMs >= 0L

  val isHighlightable: Boolean
    get() = startMs != null && endMs != null && startMs >= 0L && endMs > startMs
}

internal data class VoiceTimestampMarker(
  val timestampMs: Long,
  val formatted: String
)

internal data class VoiceTranscriptPresentation(
  val canonicalText: String,
  val alignedSegments: List<AlignedTranscriptSegment>,
  val seekMarkers: List<VoiceTimestampMarker>,
  val exceedsCollapsedThreshold: Boolean
)

internal fun buildVoiceTranscriptPresentation(
  segments: List<VoiceTranscriptSegment>,
  fullText: String?
): VoiceTranscriptPresentation? {
  val nonBlankSegments = segments.filter { it.text.isNotBlank() }
  val canonicalText = resolveCanonicalText(nonBlankSegments, fullText) ?: return null
  val alignedSegments = alignSegmentsToTranscript(canonicalText, nonBlankSegments)
  val seekMarkers = buildSeekMarkers(segments)
  val exceedsCollapsedThreshold = canonicalText.length > COLLAPSED_TRANSCRIPT_CHAR_LIMIT ||
    canonicalText.count { it == '\n' } >= COLLAPSED_TRANSCRIPT_MAX_LINES ||
    seekMarkers.size > COLLAPSED_MARKER_LIMIT

  return VoiceTranscriptPresentation(
    canonicalText = canonicalText,
    alignedSegments = alignedSegments,
    seekMarkers = seekMarkers,
    exceedsCollapsedThreshold = exceedsCollapsedThreshold
  )
}

internal fun findActiveAlignedSegment(
  alignedSegments: List<AlignedTranscriptSegment>,
  playbackPositionMs: Long?
): AlignedTranscriptSegment? {
  if (playbackPositionMs == null || playbackPositionMs < 0L) return null
  var match: AlignedTranscriptSegment? = null
  for (segment in alignedSegments) {
    if (!segment.isHighlightable) continue
    val start = segment.startMs ?: continue
    val end = segment.endMs ?: continue
    if (playbackPositionMs >= start && playbackPositionMs < end) {
      if (match != null) {
        // Overlapping timestamps at this position are ambiguous; never guess.
        return null
      }
      match = segment
    }
  }
  return match
}

internal fun findSeekableSegmentAtOffset(
  alignedSegments: List<AlignedTranscriptSegment>,
  offset: Int
): AlignedTranscriptSegment? {
  if (offset < 0) return null
  return alignedSegments.firstOrNull { segment ->
    segment.isSeekable && offset >= segment.startChar && offset < segment.endChar
  }
}

/**
 * Resolves the active playhead position only when playback belongs strictly to this message
 * (same messageId, threadId, and attachment URI) and is actively playing.
 */
internal fun resolveScopedPlaybackPositionMs(
  playbackState: VoiceNotePlaybackState?,
  messageId: Long,
  threadId: Long,
  audioUri: Uri?
): Long? {
  if (playbackState == null ||
    playbackState == VoiceNotePlaybackState.NONE ||
    !playbackState.isPlaying ||
    playbackState.isAutoReset ||
    audioUri == null
  ) {
    return null
  }
  if (playbackState.uri != audioUri) return null
  val clip = playbackState.clipType as? VoiceNotePlaybackState.ClipType.Message ?: return null
  if (clip.messageId != messageId || clip.threadId != threadId) return null
  return playbackState.playheadPositionMillis.takeIf { it >= 0L }
}

internal fun formatVoiceTimestamp(timestampMs: Long): String {
  val totalSeconds = (timestampMs.coerceAtLeast(0L)) / 1_000L
  val hours = totalSeconds / 3_600L
  val minutes = (totalSeconds % 3_600L) / 60L
  val seconds = totalSeconds % 60L
  return if (hours > 0L) {
    "%d:%02d:%02d".format(hours, minutes, seconds)
  } else {
    "%d:%02d".format(minutes, seconds)
  }
}

private fun resolveCanonicalText(
  nonBlankSegments: List<VoiceTranscriptSegment>,
  fullText: String?
): String? {
  val explicit = fullText?.trim()?.takeIf { it.isNotEmpty() }
  if (explicit != null) return explicit
  if (nonBlankSegments.isEmpty()) return null
  val builder = StringBuilder()
  for (segment in nonBlankSegments) {
    val piece = segment.text
    if (builder.isNotEmpty() && !builder.last().isWhitespace() && !piece.first().isWhitespace()) {
      builder.append(' ')
    }
    builder.append(piece)
  }
  return builder.toString().trim().takeIf { it.isNotEmpty() }
}

private fun buildSeekMarkers(segments: List<VoiceTranscriptSegment>): List<VoiceTimestampMarker> {
  val seenSeconds = HashSet<Long>()
  val markers = ArrayList<VoiceTimestampMarker>()
  for (segment in segments) {
    val startMs = segment.timestampMs ?: continue
    if (startMs < 0L) continue
    val bucketSecond = startMs / 1_000L
    if (seenSeconds.add(bucketSecond)) {
      markers.add(VoiceTimestampMarker(startMs, formatVoiceTimestamp(startMs)))
    }
  }
  return markers
}

private fun alignSegmentsToTranscript(
  canonicalText: String,
  nonBlankSegments: List<VoiceTranscriptSegment>
): List<AlignedTranscriptSegment> {
  if (nonBlankSegments.isEmpty()) return emptyList()
  alignExactSequential(canonicalText, nonBlankSegments)?.let { return it }
  return alignUniquePartial(canonicalText, nonBlankSegments)
}

/**
 * Pass A: Every non-blank segment matches sequentially across the entire [canonicalText]
 * with only whitespace between segments. Because coverage is 1-to-1, repeated phrases
 * remain completely unambiguous.
 */
private fun alignExactSequential(
  canonicalText: String,
  segments: List<VoiceTranscriptSegment>
): List<AlignedTranscriptSegment>? {
  var cursor = 0
  val aligned = ArrayList<AlignedTranscriptSegment>(segments.size)
  for (segment in segments) {
    while (cursor < canonicalText.length && canonicalText[cursor].isWhitespace()) {
      cursor++
    }
    val trimmed = segment.text.trim()
    val end = matchAtWithNormalizedWhitespace(canonicalText, cursor, trimmed) ?: return null
    val startMs = segment.timestampMs?.takeIf { it >= 0L }
    val endMs = segment.endTimestampMs?.takeIf { startMs != null && it > startMs }
    aligned.add(
      AlignedTranscriptSegment(
        startChar = cursor,
        endChar = end,
        startMs = startMs,
        endMs = endMs
      )
    )
    cursor = end
  }
  while (cursor < canonicalText.length && canonicalText[cursor].isWhitespace()) {
    cursor++
  }
  return if (cursor == canonicalText.length) aligned else null
}

/**
 * Pass B: When streaming previews were partially dropped or edited in final text, only map
 * segments whose trimmed text occurs uniquely in [canonicalText] (case-insensitive check for
 * duplicates), uniquely among candidate segments, at word boundaries, and in strict order.
 */
private fun alignUniquePartial(
  canonicalText: String,
  segments: List<VoiceTranscriptSegment>
): List<AlignedTranscriptSegment> {
  val candidates = segments.filter { segment ->
    val startMs = segment.timestampMs
    startMs != null && startMs >= 0L && segment.text.any(Char::isLetterOrDigit)
  }
  if (candidates.isEmpty()) return emptyList()

  val normalizedCounts = HashMap<String, Int>()
  for (segment in candidates) {
    val key = normalizeForComparison(segment.text)
    normalizedCounts[key] = (normalizedCounts[key] ?: 0) + 1
  }

  val aligned = ArrayList<AlignedTranscriptSegment>()
  var previousEnd = 0
  var previousStartMs = -1L

  for (segment in candidates) {
    val startMs = segment.timestampMs ?: continue
    if (startMs < previousStartMs) continue
    val trimmed = segment.text.trim()
    val key = normalizeForComparison(trimmed)
    if (normalizedCounts[key] != 1) continue

    val occurrences = findBoundaryOccurrences(canonicalText, trimmed)
    if (occurrences.size != 1) continue

    val (startChar, endChar) = occurrences.single()
    if (startChar < previousEnd) continue

    val endMs = segment.endTimestampMs?.takeIf { it > startMs }
    aligned.add(
      AlignedTranscriptSegment(
        startChar = startChar,
        endChar = endChar,
        startMs = startMs,
        endMs = endMs
      )
    )
    previousEnd = endChar
    previousStartMs = startMs
  }
  return aligned
}

private fun matchAtWithNormalizedWhitespace(
  text: String,
  startIndex: Int,
  pattern: String,
  ignoreCase: Boolean = false
): Int? {
  var ti = startIndex
  var pi = 0
  while (pi < pattern.length) {
    if (pattern[pi].isWhitespace()) {
      while (pi < pattern.length && pattern[pi].isWhitespace()) pi++
      if (ti >= text.length || !text[ti].isWhitespace()) return null
      while (ti < text.length && text[ti].isWhitespace()) ti++
    } else {
      if (ti >= text.length || !text[ti].equals(pattern[pi], ignoreCase = ignoreCase)) return null
      ti++
      pi++
    }
  }
  return ti
}

private fun findBoundaryOccurrences(text: String, pattern: String): List<Pair<Int, Int>> {
  if (pattern.isEmpty() || pattern.length > text.length) return emptyList()
  val matches = ArrayList<Pair<Int, Int>>()
  val startsWithWord = pattern.first().isLetterOrDigit()
  val endsWithWord = pattern.last().isLetterOrDigit()

  for (i in text.indices) {
    if (startsWithWord && i > 0 && text[i - 1].isLetterOrDigit()) continue
    val end = matchAtWithNormalizedWhitespace(text, i, pattern, ignoreCase = true) ?: continue
    if (endsWithWord && end < text.length && text[end].isLetterOrDigit()) continue
    matches.add(i to end)
  }
  return matches
}

private fun normalizeForComparison(text: String): String {
  val trimmed = text.trim()
  val out = StringBuilder(trimmed.length)
  var inSpace = false
  for (ch in trimmed) {
    if (ch.isWhitespace()) {
      if (!inSpace) {
        out.append(' ')
        inSpace = true
      }
    } else {
      out.append(ch.lowercaseChar())
      inSpace = false
    }
  }
  return out.toString()
}
