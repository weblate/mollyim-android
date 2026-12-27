/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

/**
 * Partitions long voice-note transcripts into bounded, code-point-safe chunks that stay comfortably
 * below Collieglot's per-request ceiling (8,192 UTF-16 code units / 32 KiB UTF-8), leaving 2x
 * expansion headroom for VIA_ENGLISH pivot translation.
 */
internal object TranscriptChunker {
  const val MAX_CHUNK_UTF16 = 4_000
  const val MAX_CHUNK_UTF8 = 16_384
  const val MAX_CHUNKS = 8
  private const val MIN_PREFERRED_SPLIT_RATIO = 0.5

  /**
   * Returns a non-empty list of chunks covering [transcript], or `null` when the transcript is
   * blank, contains object-replacement characters or lone UTF-16 surrogates, or exceeds [MAX_CHUNKS].
   */
  fun chunk(transcript: String): List<String>? {
    val trimmed = transcript.trim()
    if (trimmed.isEmpty() || '\uFFFC' in trimmed || hasLoneSurrogate(trimmed)) return null
    if (fitsChunk(trimmed)) return listOf(trimmed)

    val chunks = ArrayList<String>(4)
    var start = 0
    val length = trimmed.length
    while (start < length) {
      while (start < length && trimmed[start].isWhitespace()) start++
      if (start >= length) break
      if (chunks.size >= MAX_CHUNKS) return null

      val hardEnd = findHardEnd(trimmed, start)
      if (hardEnd <= start) return null

      val end = if (hardEnd == length) {
        length
      } else {
        chooseSplitPoint(trimmed, start, hardEnd)
      }
      val piece = trimmed.substring(start, end).trim()
      if (piece.isNotEmpty()) {
        if (!fitsChunk(piece)) return null
        chunks.add(piece)
      }
      start = end
    }
    return chunks.takeIf { it.isNotEmpty() && it.size <= MAX_CHUNKS }
  }

  private fun fitsChunk(text: String): Boolean =
    text.length <= MAX_CHUNK_UTF16 && utf8ByteLength(text) <= MAX_CHUNK_UTF8

  private fun findHardEnd(text: String, start: Int): Int {
    val maxUtf16End = minOf(text.length, start + MAX_CHUNK_UTF16)
    var index = start
    var utf8Bytes = 0
    while (index < maxUtf16End) {
      val codePoint = Character.codePointAt(text, index)
      val charCount = Character.charCount(codePoint)
      if (index + charCount > maxUtf16End) break
      val cpBytes = utf8BytesForCodePoint(codePoint)
      if (utf8Bytes + cpBytes > MAX_CHUNK_UTF8) break
      utf8Bytes += cpBytes
      index += charCount
    }
    return index
  }

  private fun chooseSplitPoint(text: String, start: Int, hardEnd: Int): Int {
    val minPreferred = start + ((hardEnd - start) * MIN_PREFERRED_SPLIT_RATIO).toInt()

    // 1. Prefer sentence-ending punctuation followed by whitespace (or CJK full-stop punctuation).
    var sentenceSplit = -1
    for (i in hardEnd - 1 downTo minPreferred) {
      val ch = text[i]
      if (ch == '\n' || ch == '。' || ch == '？' || ch == '！') {
        sentenceSplit = i + 1
        break
      }
      if ((ch == '.' || ch == '?' || ch == '!') && i + 1 < text.length && text[i + 1].isWhitespace()) {
        sentenceSplit = i + 1
        break
      }
    }
    if (sentenceSplit in (start + 1)..hardEnd) return sentenceSplit

    // 2. Otherwise split on the last whitespace inside the preferred window.
    for (i in hardEnd - 1 downTo minPreferred) {
      if (text[i].isWhitespace()) {
        val candidate = i + 1
        if (candidate > start) return candidate
      }
    }

    // 3. Fallback: split on any whitespace after start, else hardEnd (already code-point safe).
    for (i in minPreferred - 1 downTo start + 1) {
      if (text[i].isWhitespace()) return i + 1
    }
    return hardEnd
  }

  private fun hasLoneSurrogate(text: String): Boolean {
    var i = 0
    while (i < text.length) {
      val ch = text[i]
      if (Character.isHighSurrogate(ch)) {
        if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return true
        i += 2
      } else if (Character.isLowSurrogate(ch)) {
        return true
      } else {
        i++
      }
    }
    return false
  }

  private fun utf8ByteLength(text: String): Int {
    var bytes = 0
    var i = 0
    while (i < text.length) {
      val cp = Character.codePointAt(text, i)
      bytes += utf8BytesForCodePoint(cp)
      i += Character.charCount(cp)
    }
    return bytes
  }

  private fun utf8BytesForCodePoint(codePoint: Int): Int = when {
    codePoint <= 0x7F -> 1
    codePoint <= 0x7FF -> 2
    codePoint <= 0xFFFF -> 3
    else -> 4
  }
}
