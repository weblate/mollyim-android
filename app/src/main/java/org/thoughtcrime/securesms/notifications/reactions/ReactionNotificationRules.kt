/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.reactions

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import org.signal.core.models.recipients.RecipientId
import org.signal.emoji.EmojiUtil
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.profiles.NotificationProfileId
import java.util.UUID

/**
 * Semantic delivery tier for a reaction notification.
 * Kept separate from Android channel IDs and delivery scheduling so future features
 * (such as periodic notification bundling/digest) can add new tiers without migrating rules.
 */
enum class ReactionDeliveryTier(val wireName: String) {
  NOISY("noisy"),
  SILENT("silent"),
  OFF("off");

  companion object {
    fun fromWireName(value: String?): ReactionDeliveryTier? = entries.firstOrNull { it.wireName == value }
  }
}

enum class ReactionNotificationPreset {
  STANDARD,
  QUIET_EXCEPT_THUMBS,
  OFF,
  CUSTOM
}

enum class ChatReactionOverride(val wireName: String) {
  GLOBAL("global"),
  ALL_NOISY("all_noisy"),
  ALL_SILENT("all_silent"),
  OFF("off");

  companion object {
    fun fromWireName(value: String?): ChatReactionOverride? = entries.firstOrNull { it.wireName == value }
  }
}

enum class ProfileReactionOverride(val wireName: String) {
  GLOBAL("global"),
  NOISY_EXCEPTIONS_ONLY("noisy_exceptions_only"),
  ALL_SILENT("all_silent"),
  OFF("off");

  companion object {
    fun fromWireName(value: String?): ProfileReactionOverride? = entries.firstOrNull { it.wireName == value }
  }
}

/**
 * Curated emoji classes so users can route or suppress families of emojis in one tap
 * without selecting dozens of emojis individually.
 */
enum class ReactionEmojiClass(
  val id: String,
  val previewEmoji: String,
  val emojis: List<String>
) {
  YES_NO(
    id = "yes_no",
    previewEmoji = "\uD83D\uDC4D",
    emojis = listOf("\uD83D\uDC4D", "\uD83D\uDC4E", "\u2705", "\u274C")
  ),
  URGENT(
    id = "urgent",
    previewEmoji = "\u2757",
    emojis = listOf("\u2757", "\u2753", "\u203C\uFE0F", "\u2049\uFE0F", "\u26A0\uFE0F", "\uD83D\uDEA8", "\uD83D\uDC40")
  ),
  PROVOCATIVE(
    id = "provocative",
    previewEmoji = "\uD83D\uDD95",
    emojis = listOf("\uD83D\uDD95", "\uD83E\uDD2C", "\uD83D\uDE21", "\uD83D\uDE20", "\uD83E\uDD2E", "\uD83E\uDD22", "\uD83D\uDCA9", "\uD83E\uDD21")
  ),
  HEARTS(
    id = "hearts",
    previewEmoji = "\u2764\uFE0F",
    emojis = listOf(
      "\u2764\uFE0F", "\uD83E\uDE77", "\uD83E\uDDE1", "\uD83D\uDC9B", "\uD83D\uDC9A",
      "\uD83D\uDC99", "\uD83D\uDC9C", "\uD83D\uDDA4", "\uD83E\uDD0D", "\uD83E\uDD0E",
      "\uD83D\uDC96", "\uD83D\uDC95", "\uD83D\uDE4F"
    )
  ),
  LAUGHTER(
    id = "laughter",
    previewEmoji = "\uD83D\uDE02",
    emojis = listOf("\uD83D\uDE02", "\uD83E\uDD23", "\uD83D\uDE06", "\uD83D\uDE05")
  );

  fun contains(canonicalEmoji: String, canonicalize: (String) -> String = ::defaultCanonicalEmoji): Boolean {
    return emojis.any { canonicalize(it) == canonicalEmoji }
  }

  companion object {
    fun fromId(id: String?): ReactionEmojiClass? = entries.firstOrNull { it.id == id }
  }
}

data class CustomEmojiGroup(
  val id: String = UUID.randomUUID().toString(),
  val name: String,
  val emojis: List<String>
) {
  val previewEmoji: String
    get() = emojis.firstOrNull() ?: "\u2728"

  fun contains(canonicalEmoji: String, canonicalize: (String) -> String = ::defaultCanonicalEmoji): Boolean {
    return emojis.any { canonicalize(it) == canonicalEmoji }
  }
}

data class ReactionBucketRule(
  val emojis: List<String> = emptyList(),
  val classes: List<ReactionEmojiClass> = emptyList(),
  val customGroupIds: List<String> = emptyList()
) {
  val isEmpty: Boolean
    get() = emojis.isEmpty() && classes.isEmpty() && customGroupIds.isEmpty()
}

/**
 * Pure, immutable reaction routing configuration.
 *
 * Out of the box, [STANDARD] preserves stock Signal behavior (all reactions route to [ReactionDeliveryTier.NOISY]).
 * Switching to [QUIET_EXCEPT_THUMBS] routes 👍 and 👎 to [ReactionDeliveryTier.NOISY] and all other
 * reactions to [ReactionDeliveryTier.SILENT].
 */
data class ReactionNotificationRules(
  val noisy: ReactionBucketRule = ReactionBucketRule(),
  val silent: ReactionBucketRule = ReactionBucketRule(),
  val off: ReactionBucketRule = ReactionBucketRule(),
  val unassigned: ReactionDeliveryTier = ReactionDeliveryTier.NOISY,
  val customGroups: List<CustomEmojiGroup> = emptyList()
) {
  fun bucket(tier: ReactionDeliveryTier): ReactionBucketRule = when (tier) {
    ReactionDeliveryTier.NOISY -> noisy
    ReactionDeliveryTier.SILENT -> silent
    ReactionDeliveryTier.OFF -> off
  }

  fun preset(masterEnabled: Boolean): ReactionNotificationPreset {
    if (!masterEnabled) return ReactionNotificationPreset.OFF
    if (this == STANDARD) return ReactionNotificationPreset.STANDARD
    if (this == QUIET_EXCEPT_THUMBS) return ReactionNotificationPreset.QUIET_EXCEPT_THUMBS
    return ReactionNotificationPreset.CUSTOM
  }

  /**
   * Adds [emoji] (canonicalized) to [target], removing it from any other bucket so an emoji
   * never appears in two explicit buckets at once. Returns the updated rules and the previous
   * explicit bucket if the emoji was moved.
   */
  fun withEmojiInBucket(
    emoji: String,
    target: ReactionDeliveryTier,
    canonicalize: (String) -> String = ::defaultCanonicalEmoji
  ): Pair<ReactionNotificationRules, ReactionDeliveryTier?> {
    val canonical = canonicalize(emoji).trim()
    if (canonical.isEmpty()) return this to null

    val previousBucket = explicitEmojiBucket(canonical, canonicalize)
    val cleaned = withoutEmoji(canonical, canonicalize)
    val updated = cleaned.updateBucket(target) { bucket ->
      bucket.copy(emojis = (bucket.emojis + canonical).distinct())
    }
    val movedFrom = previousBucket?.takeIf { it != target }
    return updated to movedFrom
  }

  fun withoutEmoji(
    emoji: String,
    canonicalize: (String) -> String = ::defaultCanonicalEmoji
  ): ReactionNotificationRules {
    val canonical = canonicalize(emoji).trim()
    return copy(
      noisy = noisy.copy(emojis = noisy.emojis.filterNot { canonicalize(it) == canonical }),
      silent = silent.copy(emojis = silent.emojis.filterNot { canonicalize(it) == canonical }),
      off = off.copy(emojis = off.emojis.filterNot { canonicalize(it) == canonical })
    )
  }

  fun withClassInBucket(
    emojiClass: ReactionEmojiClass,
    target: ReactionDeliveryTier
  ): Pair<ReactionNotificationRules, ReactionDeliveryTier?> {
    val previousBucket = explicitClassBucket(emojiClass)
    val cleaned = withoutClass(emojiClass)
    val updated = cleaned.updateBucket(target) { bucket ->
      bucket.copy(classes = (bucket.classes + emojiClass).distinct())
    }
    val movedFrom = previousBucket?.takeIf { it != target }
    return updated to movedFrom
  }

  fun withoutClass(emojiClass: ReactionEmojiClass): ReactionNotificationRules {
    return copy(
      noisy = noisy.copy(classes = noisy.classes.filterNot { it == emojiClass }),
      silent = silent.copy(classes = silent.classes.filterNot { it == emojiClass }),
      off = off.copy(classes = off.classes.filterNot { it == emojiClass })
    )
  }

  fun customGroup(groupId: String): CustomEmojiGroup? = customGroups.firstOrNull { it.id == groupId }

  fun customGroupBucket(groupId: String): ReactionDeliveryTier? = when {
    groupId in noisy.customGroupIds -> ReactionDeliveryTier.NOISY
    groupId in silent.customGroupIds -> ReactionDeliveryTier.SILENT
    groupId in off.customGroupIds -> ReactionDeliveryTier.OFF
    else -> null
  }

  /**
   * Creates or updates a user-defined [CustomEmojiGroup], canonicalizing its emojis.
   * When [assignToTier] is non-null, routes the group exclusively into that bucket.
   */
  fun upsertCustomGroup(
    group: CustomEmojiGroup,
    assignToTier: ReactionDeliveryTier? = null,
    canonicalize: (String) -> String = ::defaultCanonicalEmoji
  ): Pair<ReactionNotificationRules, ReactionDeliveryTier?> {
    val cleanName = group.name.trim().take(ReactionNotificationRulesCodec.MAX_GROUP_NAME_LENGTH)
    val cleanEmojis = group.emojis.map { canonicalize(it).trim() }.filter { it.isNotEmpty() }.distinct()
    if (cleanName.isEmpty() || cleanEmojis.isEmpty()) return this to null

    val normalized = group.copy(name = cleanName, emojis = cleanEmojis)
    val updatedGroups = if (customGroups.any { it.id == normalized.id }) {
      customGroups.map { if (it.id == normalized.id) normalized else it }
    } else {
      customGroups + normalized
    }
    val withGroup = copy(customGroups = updatedGroups)
    return if (assignToTier != null) {
      withGroup.withCustomGroupInBucket(normalized.id, assignToTier)
    } else {
      withGroup to null
    }
  }

  fun withCustomGroupInBucket(
    groupId: String,
    target: ReactionDeliveryTier
  ): Pair<ReactionNotificationRules, ReactionDeliveryTier?> {
    if (customGroup(groupId) == null) return this to null
    val previousBucket = customGroupBucket(groupId)
    val cleaned = withoutCustomGroupFromBuckets(groupId)
    val updated = cleaned.updateBucket(target) { bucket ->
      bucket.copy(customGroupIds = (bucket.customGroupIds + groupId).distinct())
    }
    val movedFrom = previousBucket?.takeIf { it != target }
    return updated to movedFrom
  }

  fun withoutCustomGroupFromBuckets(groupId: String): ReactionNotificationRules {
    return copy(
      noisy = noisy.copy(customGroupIds = noisy.customGroupIds.filterNot { it == groupId }),
      silent = silent.copy(customGroupIds = silent.customGroupIds.filterNot { it == groupId }),
      off = off.copy(customGroupIds = off.customGroupIds.filterNot { it == groupId })
    )
  }

  fun deleteCustomGroup(groupId: String): ReactionNotificationRules {
    return withoutCustomGroupFromBuckets(groupId).copy(
      customGroups = customGroups.filterNot { it.id == groupId }
    )
  }

  /**
   * Resolves the delivery tier for [emoji].
   * Precedence:
   * 1. Master reaction toggle
   * 2. Active Notification Profile reaction override
   * 3. Per-conversation reaction override
   * 4. Explicit individual emoji bucket (overrides classes)
   * 5. Explicit emoji class bucket
   * 6. Unassigned fallback
   */
  fun resolve(
    masterEnabled: Boolean,
    emoji: String,
    chatOverride: ChatReactionOverride = ChatReactionOverride.GLOBAL,
    profileOverride: ProfileReactionOverride = ProfileReactionOverride.GLOBAL,
    canonicalize: (String) -> String = ::defaultCanonicalEmoji
  ): ReactionDeliveryTier {
    if (!masterEnabled) return ReactionDeliveryTier.OFF

    when (profileOverride) {
      ProfileReactionOverride.OFF -> return ReactionDeliveryTier.OFF
      ProfileReactionOverride.ALL_SILENT -> return ReactionDeliveryTier.SILENT
      ProfileReactionOverride.NOISY_EXCEPTIONS_ONLY -> {
        val base = resolveWithoutProfile(emoji, chatOverride, canonicalize)
        return if (base == ReactionDeliveryTier.NOISY) ReactionDeliveryTier.NOISY else ReactionDeliveryTier.OFF
      }
      ProfileReactionOverride.GLOBAL -> Unit
    }

    return resolveWithoutProfile(emoji, chatOverride, canonicalize)
  }

  private fun resolveWithoutProfile(
    emoji: String,
    chatOverride: ChatReactionOverride,
    canonicalize: (String) -> String
  ): ReactionDeliveryTier {
    when (chatOverride) {
      ChatReactionOverride.OFF -> return ReactionDeliveryTier.OFF
      ChatReactionOverride.ALL_SILENT -> return ReactionDeliveryTier.SILENT
      ChatReactionOverride.ALL_NOISY -> return ReactionDeliveryTier.NOISY
      ChatReactionOverride.GLOBAL -> Unit
    }

    val canonical = canonicalize(emoji).trim()
    if (canonical.isNotEmpty()) {
      explicitEmojiBucket(canonical, canonicalize)?.let { return it }
      customGroupBucketForEmoji(canonical, canonicalize)?.let { return it }
      classBucketForEmoji(canonical, canonicalize)?.let { return it }
    }
    return unassigned
  }

  private fun customGroupBucketForEmoji(
    canonical: String,
    canonicalize: (String) -> String
  ): ReactionDeliveryTier? {
    fun matches(groupIds: List<String>): Boolean = groupIds.any { id ->
      customGroup(id)?.contains(canonical, canonicalize) == true
    }
    return when {
      matches(noisy.customGroupIds) -> ReactionDeliveryTier.NOISY
      matches(silent.customGroupIds) -> ReactionDeliveryTier.SILENT
      matches(off.customGroupIds) -> ReactionDeliveryTier.OFF
      else -> null
    }
  }

  private fun explicitEmojiBucket(
    canonical: String,
    canonicalize: (String) -> String
  ): ReactionDeliveryTier? = when {
    noisy.emojis.any { canonicalize(it) == canonical } -> ReactionDeliveryTier.NOISY
    silent.emojis.any { canonicalize(it) == canonical } -> ReactionDeliveryTier.SILENT
    off.emojis.any { canonicalize(it) == canonical } -> ReactionDeliveryTier.OFF
    else -> null
  }

  private fun explicitClassBucket(emojiClass: ReactionEmojiClass): ReactionDeliveryTier? = when {
    emojiClass in noisy.classes -> ReactionDeliveryTier.NOISY
    emojiClass in silent.classes -> ReactionDeliveryTier.SILENT
    emojiClass in off.classes -> ReactionDeliveryTier.OFF
    else -> null
  }

  private fun classBucketForEmoji(
    canonical: String,
    canonicalize: (String) -> String
  ): ReactionDeliveryTier? = when {
    noisy.classes.any { it.contains(canonical, canonicalize) } -> ReactionDeliveryTier.NOISY
    silent.classes.any { it.contains(canonical, canonicalize) } -> ReactionDeliveryTier.SILENT
    off.classes.any { it.contains(canonical, canonicalize) } -> ReactionDeliveryTier.OFF
    else -> null
  }

  private fun updateBucket(
    tier: ReactionDeliveryTier,
    transform: (ReactionBucketRule) -> ReactionBucketRule
  ): ReactionNotificationRules = when (tier) {
    ReactionDeliveryTier.NOISY -> copy(noisy = transform(noisy))
    ReactionDeliveryTier.SILENT -> copy(silent = transform(silent))
    ReactionDeliveryTier.OFF -> copy(off = transform(off))
  }

  companion object {
    const val THUMBS_UP = "\uD83D\uDC4D"
    const val THUMBS_DOWN = "\uD83D\uDC4E"

    /** Stock Signal behavior: all reactions route to the Noisy (Reactions) channel. */
    val STANDARD = ReactionNotificationRules(
      noisy = ReactionBucketRule(),
      silent = ReactionBucketRule(),
      off = ReactionBucketRule(),
      unassigned = ReactionDeliveryTier.NOISY
    )

    /** Recommended quiet preset: 👍 and 👎 stay noisy, everything else routes to Silent reactions. */
    val QUIET_EXCEPT_THUMBS = ReactionNotificationRules(
      noisy = ReactionBucketRule(emojis = listOf(THUMBS_UP, THUMBS_DOWN)),
      silent = ReactionBucketRule(),
      off = ReactionBucketRule(),
      unassigned = ReactionDeliveryTier.SILENT
    )
  }
}

fun defaultCanonicalEmoji(emoji: String): String {
  return try {
    EmojiUtil.getCanonicalRepresentation(emoji)
  } catch (_: Throwable) {
    emoji
  }
}

object ReactionNotificationRulesCodec {
  private const val VERSION = 1
  private const val MAX_EMOJIS_PER_BUCKET = 256
  private const val MAX_EMOJI_LENGTH = 32
  internal const val MAX_CUSTOM_GROUPS = 32
  internal const val MAX_GROUP_NAME_LENGTH = 40
  private const val MAX_GROUP_ID_LENGTH = 64

  private val mapper = ObjectMapper()
    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

  fun encodeRules(rules: ReactionNotificationRules): String {
    val root = mapper.createObjectNode()
    root.put("version", VERSION)
    root.put("unassigned", rules.unassigned.wireName)
    root.set<com.fasterxml.jackson.databind.JsonNode>("noisy", encodeBucket(rules.noisy))
    root.set<com.fasterxml.jackson.databind.JsonNode>("silent", encodeBucket(rules.silent))
    root.set<com.fasterxml.jackson.databind.JsonNode>("off", encodeBucket(rules.off))
    if (rules.customGroups.isNotEmpty()) {
      val groupsArray = root.putArray("customGroups")
      rules.customGroups.forEach { group ->
        val node = mapper.createObjectNode()
        node.put("id", group.id)
        node.put("name", group.name)
        node.putArray("emojis").apply { group.emojis.forEach(::add) }
        groupsArray.add(node)
      }
    }
    return mapper.writeValueAsString(root)
  }

  private fun encodeBucket(bucket: ReactionBucketRule) = mapper.createObjectNode().apply {
    putArray("emojis").apply { bucket.emojis.forEach(::add) }
    putArray("classes").apply { bucket.classes.forEach { add(it.id) } }
    if (bucket.customGroupIds.isNotEmpty()) {
      putArray("customGroupIds").apply { bucket.customGroupIds.forEach(::add) }
    }
  }

  fun decodeRulesOrDefault(raw: String?): ReactionNotificationRules {
    if (raw.isNullOrBlank()) return ReactionNotificationRules.STANDARD
    return runCatching { decodeRulesStrict(raw) }.getOrDefault(ReactionNotificationRules.STANDARD)
  }

  fun decodeRulesStrict(raw: String): ReactionNotificationRules {
    val root = mapper.readTree(raw)
    require(root.isObject) { "Rules JSON must be an object" }
    require(root.path("version").isInt && root.path("version").intValue() == VERSION) { "Unsupported version" }
    val unassigned = requireNotNull(ReactionDeliveryTier.fromWireName(root.path("unassigned").asText(null))) { "Invalid unassigned tier" }
    val customGroups = decodeCustomGroups(root.path("customGroups"))
    val validGroupIds = customGroups.map { it.id }.toSet()
    val noisy = decodeBucket(root.path("noisy"), validGroupIds)
    val silent = decodeBucket(root.path("silent"), validGroupIds)
    val off = decodeBucket(root.path("off"), validGroupIds)
    return ReactionNotificationRules(
      noisy = noisy,
      silent = silent,
      off = off,
      unassigned = unassigned,
      customGroups = customGroups
    )
  }

  private fun decodeCustomGroups(node: com.fasterxml.jackson.databind.JsonNode): List<CustomEmojiGroup> {
    if (node.isMissingNode || node.isNull) return emptyList()
    require(node.isArray && node.size() <= MAX_CUSTOM_GROUPS) { "Invalid customGroups array" }
    val seenIds = mutableSetOf<String>()
    return node.map { item ->
      require(item.isObject) { "Custom group must be an object" }
      val idNode = item.path("id")
      require(idNode.isTextual) { "Custom group id must be text" }
      val id = idNode.textValue().trim()
      require(id.isNotEmpty() && id.length <= MAX_GROUP_ID_LENGTH && seenIds.add(id)) { "Invalid custom group id" }

      val nameNode = item.path("name")
      require(nameNode.isTextual) { "Custom group name must be text" }
      val name = nameNode.textValue().trim()
      require(name.isNotEmpty() && name.length <= MAX_GROUP_NAME_LENGTH) { "Invalid custom group name" }

      val emojis = decodeEmojiArray(item.path("emojis"))
      require(emojis.isNotEmpty()) { "Custom group must contain at least one emoji" }
      CustomEmojiGroup(id = id, name = name, emojis = emojis)
    }
  }

  private fun decodeEmojiArray(emojisNode: com.fasterxml.jackson.databind.JsonNode): List<String> {
    if (emojisNode.isMissingNode || emojisNode.isNull) return emptyList()
    require(emojisNode.isArray && emojisNode.size() <= MAX_EMOJIS_PER_BUCKET) { "Invalid emojis array" }
    return emojisNode.map { item ->
      require(item.isTextual) { "Emoji must be text" }
      val text = item.textValue().trim()
      require(text.isNotEmpty() && text.length <= MAX_EMOJI_LENGTH) { "Invalid emoji length" }
      text
    }.distinct()
  }

  private fun decodeBucket(
    node: com.fasterxml.jackson.databind.JsonNode,
    validGroupIds: Set<String>
  ): ReactionBucketRule {
    if (node.isMissingNode || node.isNull) return ReactionBucketRule()
    require(node.isObject) { "Bucket must be an object" }

    val emojis = decodeEmojiArray(node.path("emojis"))

    val classesNode = node.path("classes")
    val classes = if (classesNode.isMissingNode || classesNode.isNull) {
      emptyList()
    } else {
      require(classesNode.isArray) { "Invalid classes array" }
      classesNode.map { item ->
        require(item.isTextual) { "Class id must be text" }
        requireNotNull(ReactionEmojiClass.fromId(item.textValue())) { "Unknown emoji class: ${item.textValue()}" }
      }.distinct()
    }

    val customGroupIdsNode = node.path("customGroupIds")
    val customGroupIds = if (customGroupIdsNode.isMissingNode || customGroupIdsNode.isNull) {
      emptyList()
    } else {
      require(customGroupIdsNode.isArray) { "Invalid customGroupIds array" }
      customGroupIdsNode.map { item ->
        require(item.isTextual) { "Custom group id must be text" }
        val id = item.textValue().trim()
        require(id in validGroupIds) { "Unknown custom group id: $id" }
        id
      }.distinct()
    }

    return ReactionBucketRule(emojis = emojis, classes = classes, customGroupIds = customGroupIds)
  }

  fun encodeStringMap(entries: Map<String, String>): String {
    val root = mapper.createObjectNode()
    entries.toSortedMap().forEach { (k, v) -> root.put(k, v) }
    return mapper.writeValueAsString(root)
  }

  fun decodeStringMap(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching {
      val root = mapper.readTree(raw)
      if (!root.isObject) return emptyMap()
      buildMap {
        root.fields().forEachRemaining { (k, v) ->
          if (v.isTextual) put(k, v.textValue())
        }
      }
    }.getOrDefault(emptyMap())
  }
}

/**
 * Runtime access facade over [SignalStore.collieReactionNotifications].
 */
object ReactionNotificationStore {

  fun getRules(): ReactionNotificationRules {
    if (!CollieFlags.reactionNotificationRules || !SignalStore.isInitialized) {
      return ReactionNotificationRules.STANDARD
    }
    return ReactionNotificationRulesCodec.decodeRulesOrDefault(SignalStore.collieReactionNotifications.rulesJson)
  }

  fun setRules(rules: ReactionNotificationRules) {
    SignalStore.collieReactionNotifications.rulesJson = ReactionNotificationRulesCodec.encodeRules(rules)
  }

  fun getChatOverride(recipientId: RecipientId): ChatReactionOverride {
    if (!CollieFlags.reactionNotificationRules || !SignalStore.isInitialized) {
      return ChatReactionOverride.GLOBAL
    }
    val map = ReactionNotificationRulesCodec.decodeStringMap(SignalStore.collieReactionNotifications.perChatOverridesJson)
    return ChatReactionOverride.fromWireName(map[recipientId.serialize()]) ?: ChatReactionOverride.GLOBAL
  }

  fun getAllChatOverrides(): Map<Long, ChatReactionOverride> {
    if (!SignalStore.isInitialized) return emptyMap()
    val map = ReactionNotificationRulesCodec.decodeStringMap(SignalStore.collieReactionNotifications.perChatOverridesJson)
    return buildMap {
      for ((key, value) in map) {
        val id = key.toLongOrNull() ?: continue
        val override = ChatReactionOverride.fromWireName(value)?.takeIf { it != ChatReactionOverride.GLOBAL } ?: continue
        put(id, override)
      }
    }
  }

  fun setChatOverride(recipientId: RecipientId, override: ChatReactionOverride) {
    val mutable = ReactionNotificationRulesCodec.decodeStringMap(SignalStore.collieReactionNotifications.perChatOverridesJson).toMutableMap()
    if (override == ChatReactionOverride.GLOBAL) {
      mutable.remove(recipientId.serialize())
    } else {
      mutable[recipientId.serialize()] = override.wireName
    }
    SignalStore.collieReactionNotifications.perChatOverridesJson = if (mutable.isEmpty()) null else ReactionNotificationRulesCodec.encodeStringMap(mutable)
  }

  fun getProfileOverride(profileId: NotificationProfileId?): ProfileReactionOverride {
    if (profileId == null || !CollieFlags.reactionNotificationRules || !SignalStore.isInitialized) {
      return ProfileReactionOverride.GLOBAL
    }
    val map = ReactionNotificationRulesCodec.decodeStringMap(SignalStore.collieReactionNotifications.perProfileOverridesJson)
    return ProfileReactionOverride.fromWireName(map[profileId.serialize()]) ?: ProfileReactionOverride.GLOBAL
  }

  fun getAllProfileOverrides(): Map<String, ProfileReactionOverride> {
    if (!SignalStore.isInitialized) return emptyMap()
    val map = ReactionNotificationRulesCodec.decodeStringMap(SignalStore.collieReactionNotifications.perProfileOverridesJson)
    return buildMap {
      for ((key, value) in map) {
        val override = ProfileReactionOverride.fromWireName(value)?.takeIf { it != ProfileReactionOverride.GLOBAL } ?: continue
        put(key, override)
      }
    }
  }

  fun setProfileOverride(profileId: NotificationProfileId, override: ProfileReactionOverride) {
    val mutable = ReactionNotificationRulesCodec.decodeStringMap(SignalStore.collieReactionNotifications.perProfileOverridesJson).toMutableMap()
    if (override == ProfileReactionOverride.GLOBAL) {
      mutable.remove(profileId.serialize())
    } else {
      mutable[profileId.serialize()] = override.wireName
    }
    SignalStore.collieReactionNotifications.perProfileOverridesJson = if (mutable.isEmpty()) null else ReactionNotificationRulesCodec.encodeStringMap(mutable)
  }

  fun resetAll() {
    SignalStore.collieReactionNotifications.rulesJson = null
    SignalStore.collieReactionNotifications.perChatOverridesJson = null
    SignalStore.collieReactionNotifications.perProfileOverridesJson = null
  }

  fun resolveForNotification(
    emoji: String,
    recipientId: RecipientId,
    activeProfileId: NotificationProfileId?
  ): ReactionDeliveryTier {
    val masterEnabled = SignalStore.settings.reactionNotifications
    if (!CollieFlags.reactionNotificationRules) {
      return if (masterEnabled) ReactionDeliveryTier.NOISY else ReactionDeliveryTier.OFF
    }
    return getRules().resolve(
      masterEnabled = masterEnabled,
      emoji = emoji,
      chatOverride = getChatOverride(recipientId),
      profileOverride = getProfileOverride(activeProfileId)
    )
  }
}
