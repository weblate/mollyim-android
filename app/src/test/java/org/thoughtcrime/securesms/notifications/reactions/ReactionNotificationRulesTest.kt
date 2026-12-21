/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.reactions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.thoughtcrime.securesms.backup.settings.CollieSettingsSnapshot
import org.thoughtcrime.securesms.keyvalue.CollieReactionNotificationValues

class ReactionNotificationRulesTest {

  private val skinToneCanonicalizer: (String) -> String = { emoji ->
    when (emoji) {
      "\uD83D\uDC4D\uD83C\uDFFD", "\uD83D\uDC4D\uD83C\uDFFF" -> ReactionNotificationRules.THUMBS_UP
      "\uD83D\uDD95\uD83C\uDFFB" -> "\uD83D\uDD95"
      else -> emoji
    }
  }

  @Test
  fun `standard preset matches stock Signal behavior`() {
    val rules = ReactionNotificationRules.STANDARD
    assertEquals(ReactionNotificationPreset.STANDARD, rules.preset(masterEnabled = true))
    assertEquals(ReactionDeliveryTier.NOISY, rules.resolve(masterEnabled = true, emoji = "❤️", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.NOISY, rules.resolve(masterEnabled = true, emoji = "👍", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.OFF, rules.resolve(masterEnabled = false, emoji = "👍", canonicalize = skinToneCanonicalizer))
  }

  @Test
  fun `quiet except thumbs preset routes thumbs noisy and all others silent including skin tones`() {
    val rules = ReactionNotificationRules.QUIET_EXCEPT_THUMBS
    assertEquals(ReactionNotificationPreset.QUIET_EXCEPT_THUMBS, rules.preset(masterEnabled = true))
    assertEquals(ReactionDeliveryTier.NOISY, rules.resolve(true, "👍", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.NOISY, rules.resolve(true, "👍🏽", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.NOISY, rules.resolve(true, "👎", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.SILENT, rules.resolve(true, "❤️", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.SILENT, rules.resolve(true, "😂", canonicalize = skinToneCanonicalizer))
  }

  @Test
  fun `emoji classes suppress provocative emojis while individual emoji overrides class`() {
    val (withProvocativeOff, _) = ReactionNotificationRules.QUIET_EXCEPT_THUMBS
      .withClassInBucket(ReactionEmojiClass.PROVOCATIVE, ReactionDeliveryTier.OFF)
    val (withClownNoisy, _) = withProvocativeOff
      .withEmojiInBucket("🤡", ReactionDeliveryTier.NOISY, skinToneCanonicalizer)

    assertEquals(ReactionDeliveryTier.OFF, withClownNoisy.resolve(true, "🖕", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.OFF, withClownNoisy.resolve(true, "🖕🏻", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.OFF, withClownNoisy.resolve(true, "🤬", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.NOISY, withClownNoisy.resolve(true, "🤡", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.NOISY, withClownNoisy.resolve(true, "👍", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.SILENT, withClownNoisy.resolve(true, "❤️", canonicalize = skinToneCanonicalizer))
  }

  @Test
  fun `moving an emoji between buckets enforces exclusivity and reports previous bucket`() {
    val (moved, movedFrom) = ReactionNotificationRules.QUIET_EXCEPT_THUMBS
      .withEmojiInBucket("👍🏽", ReactionDeliveryTier.SILENT, skinToneCanonicalizer)

    assertEquals(ReactionDeliveryTier.NOISY, movedFrom)
    assertEquals(listOf(ReactionNotificationRules.THUMBS_DOWN), moved.noisy.emojis)
    assertEquals(listOf(ReactionNotificationRules.THUMBS_UP), moved.silent.emojis)

    val (sameBucket, movedAgain) = moved.withEmojiInBucket("👍", ReactionDeliveryTier.SILENT, skinToneCanonicalizer)
    assertNull(movedAgain)
    assertEquals(moved, sameBucket)
  }

  @Test
  fun `profile and per-chat override precedence is deterministic`() {
    val rules = ReactionNotificationRules.QUIET_EXCEPT_THUMBS

    assertEquals(
      ReactionDeliveryTier.NOISY,
      rules.resolve(true, "❤️", chatOverride = ChatReactionOverride.ALL_NOISY, canonicalize = skinToneCanonicalizer)
    )
    assertEquals(
      ReactionDeliveryTier.SILENT,
      rules.resolve(true, "👍", chatOverride = ChatReactionOverride.ALL_SILENT, canonicalize = skinToneCanonicalizer)
    )
    assertEquals(
      ReactionDeliveryTier.OFF,
      rules.resolve(true, "👍", chatOverride = ChatReactionOverride.OFF, canonicalize = skinToneCanonicalizer)
    )

    // Profile NOISY_EXCEPTIONS_ONLY lets noisy exceptions through and drops silent ones
    assertEquals(
      ReactionDeliveryTier.NOISY,
      rules.resolve(true, "👍", profileOverride = ProfileReactionOverride.NOISY_EXCEPTIONS_ONLY, canonicalize = skinToneCanonicalizer)
    )
    assertEquals(
      ReactionDeliveryTier.OFF,
      rules.resolve(true, "❤️", profileOverride = ProfileReactionOverride.NOISY_EXCEPTIONS_ONLY, canonicalize = skinToneCanonicalizer)
    )

    // Profile ALL_SILENT silences even noisy chat overrides
    assertEquals(
      ReactionDeliveryTier.SILENT,
      rules.resolve(true, "👍", chatOverride = ChatReactionOverride.ALL_NOISY, profileOverride = ProfileReactionOverride.ALL_SILENT, canonicalize = skinToneCanonicalizer)
    )

    // Profile OFF suppresses everything
    assertEquals(
      ReactionDeliveryTier.OFF,
      rules.resolve(true, "👍", chatOverride = ChatReactionOverride.ALL_NOISY, profileOverride = ProfileReactionOverride.OFF, canonicalize = skinToneCanonicalizer)
    )
  }

  @Test
  fun `codec round-trips rules and rejects invalid payloads`() {
    val original = ReactionNotificationRules(
      noisy = ReactionBucketRule(emojis = listOf("👍", "👎"), classes = listOf(ReactionEmojiClass.URGENT)),
      silent = ReactionBucketRule(emojis = listOf("❤️"), classes = listOf(ReactionEmojiClass.HEARTS)),
      off = ReactionBucketRule(classes = listOf(ReactionEmojiClass.PROVOCATIVE)),
      unassigned = ReactionDeliveryTier.SILENT
    )

    val encoded = ReactionNotificationRulesCodec.encodeRules(original)
    assertEquals(original, ReactionNotificationRulesCodec.decodeRulesStrict(encoded))
    assertEquals(ReactionNotificationRules.STANDARD, ReactionNotificationRulesCodec.decodeRulesOrDefault("not json"))

    assertThrows(IllegalArgumentException::class.java) {
      ReactionNotificationRulesCodec.decodeRulesStrict("""{"version":99,"unassigned":"silent"}""")
    }
    assertThrows(IllegalArgumentException::class.java) {
      ReactionNotificationRulesCodec.decodeRulesStrict("""{"version":1,"unassigned":"unknown"}""")
    }
  }

  @Test
  fun `settings snapshot round-trips reaction notification keys`() {
    val encodedRules = ReactionNotificationRulesCodec.encodeRules(ReactionNotificationRules.QUIET_EXCEPT_THUMBS)
    val values = mapOf(
      CollieReactionNotificationValues.RULES to encodedRules,
      "${CollieReactionNotificationValues.PER_CHAT}/aci:11111111-1111-1111-1111-111111111111" to ChatReactionOverride.ALL_SILENT.wireName,
      "${CollieReactionNotificationValues.PER_PROFILE}/22222222-2222-2222-2222-222222222222" to ProfileReactionOverride.NOISY_EXCEPTIONS_ONLY.wireName
    )

    val bytes = CollieSettingsSnapshot.encode(values)
    assertEquals(values, CollieSettingsSnapshot.decode(bytes))
  }

  @Test
  fun `custom emoji groups support create, edit, move, delete, and precedence over built-in classes`() {
    val workGroup = CustomEmojiGroup(id = "grp-work", name = "Work", emojis = listOf("🔥", "👍🏽"))
    val (withGroup, _) = ReactionNotificationRules.QUIET_EXCEPT_THUMBS
      .withClassInBucket(ReactionEmojiClass.PROVOCATIVE, ReactionDeliveryTier.OFF).first
      .upsertCustomGroup(workGroup, assignToTier = ReactionDeliveryTier.NOISY, canonicalize = skinToneCanonicalizer)

    // Custom group routes 🔥 noisy
    assertEquals(ReactionDeliveryTier.NOISY, withGroup.resolve(true, "🔥", canonicalize = skinToneCanonicalizer))

    // Custom group overrides built-in class (🤬 is in PROVOCATIVE/OFF, put it in custom NOISY group)
    val editedGroup = workGroup.copy(name = "VIP", emojis = listOf("🔥", "🤬"))
    val (afterEdit, _) = withGroup.upsertCustomGroup(editedGroup, assignToTier = null, canonicalize = skinToneCanonicalizer)
    assertEquals("VIP", afterEdit.customGroup("grp-work")?.name)
    assertEquals(ReactionDeliveryTier.NOISY, afterEdit.resolve(true, "🤬", canonicalize = skinToneCanonicalizer))

    // Individual emoji still overrides custom group
    val (withIndividualOff, _) = afterEdit.withEmojiInBucket("🔥", ReactionDeliveryTier.OFF, skinToneCanonicalizer)
    assertEquals(ReactionDeliveryTier.OFF, withIndividualOff.resolve(true, "🔥", canonicalize = skinToneCanonicalizer))

    // Moving custom group between buckets enforces exclusivity
    val (moved, movedFrom) = afterEdit.withCustomGroupInBucket("grp-work", ReactionDeliveryTier.SILENT)
    assertEquals(ReactionDeliveryTier.NOISY, movedFrom)
    assertEquals(ReactionDeliveryTier.SILENT, moved.customGroupBucket("grp-work"))
    assertEquals(ReactionDeliveryTier.SILENT, moved.resolve(true, "🔥", canonicalize = skinToneCanonicalizer))

    // Deleting custom group removes definition and all bucket references
    val deleted = moved.deleteCustomGroup("grp-work")
    assertNull(deleted.customGroup("grp-work"))
    assertNull(deleted.customGroupBucket("grp-work"))
    assertEquals(ReactionDeliveryTier.SILENT, deleted.resolve(true, "🔥", canonicalize = skinToneCanonicalizer))
    assertEquals(ReactionDeliveryTier.OFF, deleted.resolve(true, "🤬", canonicalize = skinToneCanonicalizer))
  }

  @Test
  fun `codec round-trips custom groups, stays compatible with v1 without custom groups, and rejects dangling ids`() {
    val group = CustomEmojiGroup(id = "grp-1", name = "Party", emojis = listOf("🎉", "🥳"))
    val (rules, _) = ReactionNotificationRules.QUIET_EXCEPT_THUMBS
      .upsertCustomGroup(group, assignToTier = ReactionDeliveryTier.NOISY, canonicalize = skinToneCanonicalizer)

    val encoded = ReactionNotificationRulesCodec.encodeRules(rules)
    assertEquals(rules, ReactionNotificationRulesCodec.decodeRulesStrict(encoded))

    // Backwards-compatible v1 JSON without customGroups/customGroupIds still decodes
    val legacyV1 = """{"version":1,"unassigned":"silent","noisy":{"emojis":["👍"],"classes":[]},"silent":{"emojis":[],"classes":[]},"off":{"emojis":[],"classes":[]}}"""
    val decodedLegacy = ReactionNotificationRulesCodec.decodeRulesStrict(legacyV1)
    assertEquals(emptyList<CustomEmojiGroup>(), decodedLegacy.customGroups)
    assertEquals(listOf("👍"), decodedLegacy.noisy.emojis)

    // Dangling customGroupIds rejected
    assertThrows(IllegalArgumentException::class.java) {
      ReactionNotificationRulesCodec.decodeRulesStrict(
        """{"version":1,"unassigned":"silent","noisy":{"emojis":[],"classes":[],"customGroupIds":["missing"]},"silent":{"emojis":[],"classes":[]},"off":{"emojis":[],"classes":[]}}"""
      )
    }

    // Snapshot round-trip with custom groups
    val snapshotValues = mapOf(CollieReactionNotificationValues.RULES to encoded)
    assertEquals(snapshotValues, CollieSettingsSnapshot.decode(CollieSettingsSnapshot.encode(snapshotValues)))
  }
}
