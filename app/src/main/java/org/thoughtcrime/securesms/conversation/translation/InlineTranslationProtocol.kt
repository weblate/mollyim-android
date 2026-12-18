/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import org.collie.translation.ipc.v1.CapabilitySnapshot
import org.collie.translation.ipc.v1.TranslationContract
import org.collie.translation.ipc.v1.TranslationResult
import org.collie.translation.ipc.v2.CapabilitySnapshotV2
import java.util.Locale

internal enum class TranslationMode { DIRECT, VIA_ENGLISH }

internal data class TranslationDirection(val source: String, val target: String, val mode: TranslationMode = TranslationMode.DIRECT)

internal data class InlineTranslationCapabilities(
  val capabilityEpoch: Long,
  val grantEpoch: Long,
  val maxInputUtf16: Int,
  val maxInputUtf8: Int,
  val maxOutputUtf16: Int,
  val maxOutputUtf8: Int,
  val readyDirections: Set<TranslationDirection>,
  val englishPivot: Boolean
) {
  private val englishTargets = if (englishPivot) {
    readyDirections.filter { it.source == ENGLISH }.map { it.target }.sorted()
  } else emptyList()

  fun supports(direction: TranslationDirection): Boolean = when (direction.mode) {
    TranslationMode.DIRECT -> direction in readyDirections
    TranslationMode.VIA_ENGLISH -> direction.source != direction.target &&
      direction.target in englishTargets && canPivotFrom(direction.source)
  }

  fun pivotSources(): List<String> = readyDirections.asSequence()
    .filter { it.target == ENGLISH && englishTargets.any { target -> target != it.source } }
    .map { it.source }
    .sorted()
    .toList()

  fun pivotTargets(source: String): List<String> =
    if (canPivotFrom(source)) englishTargets.filter { it != source } else emptyList()

  private fun canPivotFrom(source: String): Boolean =
    englishPivot && source != ENGLISH && TranslationDirection(source, ENGLISH) in readyDirections

  fun acceptsInput(text: String): Boolean = validText(text, maxInputUtf16, maxInputUtf8)

  fun isReplyTo(reply: TranslationResult, session: String, request: String): Boolean =
    reply.requestToken == request && reply.sessionToken == session && matches(reply.capabilityEpoch, reply.grantEpoch)

  fun output(reply: TranslationResult): String? =
    reply.translatedText?.takeIf {
      reply.statusCode == TranslationContract.STATUS_OK && validText(it, maxOutputUtf16, maxOutputUtf8)
    }

  fun matches(capabilityEpoch: Long, grantEpoch: Long): Boolean =
    capabilityEpoch == this.capabilityEpoch && grantEpoch == this.grantEpoch

  companion object {
    const val VERSION = 1
    const val PIVOT_VERSION = 2
    private const val ENGLISH = "en"
    val sessionToken = Regex("[A-Za-z0-9_-]{16,128}")
    private val languageTag = Regex("[a-z]{2,3}(-[A-Z][a-z]{3})?(-([A-Z]{2}|[0-9]{3}))?(-([a-z0-9]{5,8}|[0-9][a-z0-9]{3}))*")

    fun parse(snapshot: CapabilitySnapshot): InlineTranslationCapabilities? {
      if (snapshot.protocolVersion < VERSION || snapshot.minSupportedClientVersion != VERSION) return null
      return parseDirectRoutes(snapshot, englishPivot = false)
    }

    fun parse(snapshot: CapabilitySnapshotV2): InlineTranslationCapabilities? {
      val capabilities = snapshot.capabilities ?: return null
      if (capabilities.protocolVersion != PIVOT_VERSION || capabilities.minSupportedClientVersion != PIVOT_VERSION) return null
      return parseDirectRoutes(capabilities, englishPivot = snapshot.pivotTag == ENGLISH)
    }

    private fun parseDirectRoutes(snapshot: CapabilitySnapshot, englishPivot: Boolean): InlineTranslationCapabilities? {
      if (snapshot.statusCode != TranslationContract.STATUS_OK ||
        snapshot.capabilityEpoch <= 0 ||
        snapshot.grantEpoch <= 0 ||
        snapshot.providerFlags and TranslationContract.FLAG_SUPPORTS_PAIR_SETUP_INTENT.inv() != 0 ||
        snapshot.maxInputUtf16 !in 1..TranslationContract.MAX_INPUT_UTF16 ||
        snapshot.maxInputUtf8 !in 1..TranslationContract.MAX_INPUT_UTF8 ||
        snapshot.maxOutputUtf16 !in 1..TranslationContract.MAX_OUTPUT_UTF16 ||
        snapshot.maxOutputUtf8 !in 1..TranslationContract.MAX_OUTPUT_UTF8 ||
        snapshot.maxOutstandingPerCaller !in 1..TranslationContract.MAX_OUTSTANDING_PER_CALLER_CEILING
      ) return null

      val routes = snapshot.routes ?: return null
      if (routes.size > TranslationContract.MAX_ROUTES) return null
      val directions = HashSet<TranslationDirection>()
      val ready = LinkedHashSet<TranslationDirection>()
      for (route in routes) {
        if (route == null) return null
        val source = route.sourceTag ?: return null
        val target = route.targetTag ?: return null
        if (!validTag(source) || !validTag(target) || source == target) return null
        val direction = TranslationDirection(source, target)
        if (!directions.add(direction)) return null
        if (route.supportedDetectionModes and TranslationContract.DETECTION_FIXED_SOURCE.inv() != 0) return null
        when (route.readiness) {
          TranslationContract.READINESS_READY -> {
            if (route.supportedDetectionModes and TranslationContract.DETECTION_FIXED_SOURCE != 0) ready.add(direction)
          }
          TranslationContract.READINESS_NEEDS_SETUP, TranslationContract.READINESS_UNAVAILABLE -> Unit
          else -> return null
        }
      }
      return InlineTranslationCapabilities(
        snapshot.capabilityEpoch,
        snapshot.grantEpoch,
        snapshot.maxInputUtf16,
        snapshot.maxInputUtf8,
        snapshot.maxOutputUtf16,
        snapshot.maxOutputUtf8,
        ready,
        englishPivot
      )
    }

    internal fun validTag(tag: String): Boolean =
      tag.length in 2..35 &&
        languageTag.matches(tag) &&
        tag.substringBefore('-') !in setOf("iw", "in", "ji", "und") &&
        Locale.forLanguageTag(tag).toLanguageTag() == tag

    private fun validText(text: String, maxUtf16: Int, maxUtf8: Int): Boolean {
      if (text.isEmpty() || text.length > maxUtf16) return false
      var index = 0
      var bytes = 0
      while (index < text.length) {
        val ch = text[index++]
        bytes += when {
          ch.isHighSurrogate() -> {
            if (index == text.length || !text[index++].isLowSurrogate()) return false
            4
          }
          ch.isLowSurrogate() -> return false
          ch.code < 0x80 -> 1
          ch.code < 0x800 -> 2
          else -> 3
        }
        if (bytes > maxUtf8) return false
      }
      return true
    }
  }
}
