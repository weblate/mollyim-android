/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.collie.criteria

import java.util.Locale
import java.text.Normalizer

/**
 * Evaluates [CollieCriteriaSpec] rules. Pure and synchronous: callers pass item snapshots and
 * a [FolderResolver]; nothing here touches the database or the network.
 */
object CollieCriteriaEngine {

  /**
   * Explains whether [item] matches [spec].
   *
   * @param folderId the id of the folder [spec] belongs to, if any, so `chat.inFolder`
   *   references back to it are treated as a cycle.
   * @param fullDiagnostics also evaluate groups when an id override or exception decided,
   *   for the "Why?" inspector. The oracle projection is unchanged.
   */
  fun evaluate(
    spec: CollieCriteriaSpec,
    item: CriteriaItem,
    folders: FolderResolver = FolderResolver.NONE,
    folderId: String? = null,
    fullDiagnostics: Boolean = false
  ): CriteriaEvaluationResult {
    val visiting = if (folderId != null) setOf(folderId) else emptySet()
    return evaluateInternal(spec, item, folders, visiting, fullDiagnostics)
  }

  fun matches(spec: CollieCriteriaSpec, item: CriteriaItem, folders: FolderResolver = FolderResolver.NONE, folderId: String? = null): Boolean =
    evaluate(spec, item, folders, folderId).matched

  /** The matching items in the order given by [CollieCriteriaSpec.sort]. */
  fun <T : CriteriaItem> filterAndSort(
    spec: CollieCriteriaSpec,
    items: List<T>,
    folders: FolderResolver = FolderResolver.NONE,
    folderId: String? = null
  ): List<T> = CriteriaSorter.sort(items.filter { matches(spec, it, folders, folderId) }, spec.sort, spec.domain)

  private fun evaluateInternal(
    spec: CollieCriteriaSpec,
    item: CriteriaItem,
    folders: FolderResolver,
    visiting: Set<String>,
    fullDiagnostics: Boolean
  ): CriteriaEvaluationResult {
    fun groups() = spec.matchGroups.mapIndexed { index, group ->
      GroupEvaluation(index, group.id, group.conditions.mapIndexed { i, c -> evaluateCondition(c, i, item, folders, visiting) })
    }
    fun exceptions() = spec.except.mapIndexed { i, c -> evaluateCondition(c, i, item, folders, visiting) }

    if (item.id in spec.alwaysExcludeIds) {
      return CriteriaEvaluationResult(item.id, CriteriaReasonCode.ALWAYS_EXCLUDED, groups = if (fullDiagnostics) groups() else emptyList(), exceptClauses = if (fullDiagnostics) exceptions() else emptyList())
    }
    if (item.id in spec.alwaysIncludeIds) {
      return CriteriaEvaluationResult(item.id, CriteriaReasonCode.ALWAYS_INCLUDED, groups = if (fullDiagnostics) groups() else emptyList(), exceptClauses = if (fullDiagnostics) exceptions() else emptyList())
    }

    val exceptClauses = exceptions()
    val exceptCycle = exceptClauses.any { it.outcome == ClauseOutcome.FOLDER_CYCLE }
    val firstExcept = exceptClauses.firstOrNull { it.matched }
    if (firstExcept != null) {
      return CriteriaEvaluationResult(
        itemId = item.id,
        reason = CriteriaReasonCode.MATCHED_EXCEPT,
        exceptIndex = firstExcept.index,
        groups = if (fullDiagnostics) groups() else emptyList(),
        exceptClauses = exceptClauses,
        cycleDetected = exceptCycle
      )
    }

    val groups = groups()
    val cycle = exceptCycle || groups.any { g -> g.clauses.any { it.outcome == ClauseOutcome.FOLDER_CYCLE } }
    val winner = groups.firstOrNull { it.matched }
    return if (winner != null) {
      CriteriaEvaluationResult(item.id, CriteriaReasonCode.MATCHED_GROUP, groupId = winner.groupId, groupIndex = winner.index, groups = groups, exceptClauses = exceptClauses, cycleDetected = cycle)
    } else {
      CriteriaEvaluationResult(item.id, CriteriaReasonCode.NO_MATCH_GROUP, groups = groups, exceptClauses = exceptClauses, cycleDetected = cycle)
    }
  }

  private fun evaluateCondition(
    condition: CriteriaCondition,
    index: Int,
    item: CriteriaItem,
    folders: FolderResolver,
    visiting: Set<String>
  ): ClauseEvaluation {
    val outcome = conditionOutcome(condition, item, folders, visiting)
    return ClauseEvaluation(index, condition.field, condition.op, outcome)
  }

  private fun conditionOutcome(condition: CriteriaCondition, item: CriteriaItem, folders: FolderResolver, visiting: Set<String>): ClauseOutcome {
    val field = condition.knownField ?: return ClauseOutcome.UNKNOWN_FIELD
    if (field.domain != item.domain) return ClauseOutcome.FIELD_NOT_IN_DOMAIN
    val op = condition.knownOperator ?: return ClauseOutcome.UNSUPPORTED_OPERATOR
    if (op !in field.operators) return ClauseOutcome.UNSUPPORTED_OPERATOR
    if (!isValueValid(op, condition.value)) return ClauseOutcome.INVALID_VALUE

    if (field == CriteriaField.CHAT_IN_FOLDER) {
      return inFolderOutcome(op, condition.value.asList(), item as ChatCriteriaItem, folders, visiting)
    }

    return when (val actual = actualValue(field, condition.scope, item)) {
      null -> ClauseOutcome.VALUE_ABSENT
      else -> if (compare(op, condition.value, actual)) ClauseOutcome.MATCHED else ClauseOutcome.NOT_MATCHED
    }
  }

  private fun inFolderOutcome(
    op: CriteriaOperator,
    folderIds: List<String>,
    item: ChatCriteriaItem,
    folders: FolderResolver,
    visiting: Set<String>
  ): ClauseOutcome {
    val memberships = ArrayList<Boolean>(folderIds.size)
    for (id in folderIds) {
      if (id in visiting) return ClauseOutcome.FOLDER_CYCLE
      val folder = folders.resolve(id) ?: return ClauseOutcome.UNKNOWN_FOLDER
      val nested = evaluateInternal(folder.spec, item, folders, visiting + id, fullDiagnostics = false)
      if (nested.cycleDetected) return ClauseOutcome.FOLDER_CYCLE
      memberships += nested.matched && folder.visibility.hiddenReason(item) == null
    }
    val result = when (op) {
      CriteriaOperator.HAS_ANY -> memberships.any { it }
      CriteriaOperator.HAS_ALL -> memberships.all { it }
      CriteriaOperator.HAS_NONE -> memberships.none { it }
      else -> return ClauseOutcome.UNSUPPORTED_OPERATOR
    }
    return if (result) ClauseOutcome.MATCHED else ClauseOutcome.NOT_MATCHED
  }

  private sealed interface Actual {
    data class Set(val values: List<String>, val caseInsensitive: Boolean) : Actual
    data class Enum(val value: String) : Actual
    data class Num(val value: Double) : Actual
    data class Bool(val value: Boolean) : Actual
    data class Geo(val point: GeoPoint, val radiusMeters: Double) : Actual
    data class Text(val value: String) : Actual
  }

  private fun actualValue(field: CriteriaField, scope: TagScope?, item: CriteriaItem): Actual? {
    return when (item) {
      is ChatCriteriaItem -> when (field) {
        CriteriaField.CHAT_TYPE -> Actual.Enum(item.type)
        CriteriaField.CHAT_GROUP_MEMBER_COUNT -> item.groupMemberCount?.takeIf { it > 0 }?.let { Actual.Num(it.toDouble()) }
        CriteriaField.CHAT_IS_UNREAD -> item.isUnread?.let { Actual.Bool(it) }
        CriteriaField.CHAT_HAS_UNREAD_MENTION -> Actual.Bool(item.hasUnreadMention)
        CriteriaField.CHAT_IS_MUTED -> Actual.Bool(item.isMuted)
        CriteriaField.CHAT_IS_PINNED -> Actual.Bool(item.isPinned)
        CriteriaField.CHAT_IS_IN_CONTACTS -> Actual.Bool(item.isInContacts)
        CriteriaField.CHAT_HAS_DISAPPEARING_TIMER -> Actual.Bool(item.hasDisappearingTimer)
        CriteriaField.CHAT_TITLE -> item.title?.let { Actual.Text(it) }
        else -> null
      }

      is StoryCriteriaItem -> when (field) {
        CriteriaField.STORY_SOURCE_CONTEXT_TYPE -> item.sourceContextType?.let { Actual.Enum(it) }
        CriteriaField.STORY_IMMEDIATE_SENDER -> item.immediateSender?.let { Actual.Enum(it) }
        CriteriaField.STORY_SOURCE_GROUP -> item.sourceGroup?.let { Actual.Enum(it) }
        CriteriaField.STORY_SENDER_IN_DISTRIBUTION_LIST -> item.senderDistributionListIds?.let { Actual.Set(it, caseInsensitive = false) }
        CriteriaField.STORY_ORIGIN_TYPE -> item.originType?.let { Actual.Enum(it) }
        CriteriaField.STORY_HOP_COUNT -> item.hopCount?.let { Actual.Num(it.toDouble()) }
        CriteriaField.STORY_CORROBORATING_FRIEND_COUNT -> item.corroboratingFriendCount?.let { Actual.Num(it.toDouble()) }
        CriteriaField.STORY_TAGS -> Actual.Set(item.tags.inScope(scope ?: TagScope.DEFAULT), caseInsensitive = true)
        CriteriaField.STORY_SHARING_PREFERENCE -> item.sharingPreference?.let { Actual.Enum(it) }
        CriteriaField.STORY_HAS_COLLIE_METADATA -> item.hasCollieMetadata?.let { Actual.Bool(it) }
        CriteriaField.STORY_HAS_LOCATION -> Actual.Bool(item.location != null)
        CriteriaField.STORY_LOCATION_PRECISION -> item.locationPrecision?.takeIf { item.location != null }?.let { Actual.Enum(it) }
        CriteriaField.STORY_HAS_DIRECTION_ARROW -> item.hasDirectionArrow?.let { Actual.Bool(it) }
        CriteriaField.STORY_GEO_AREA -> {
          val radius = item.locationRadiusMeters?.takeIf { it.isFinite() && it >= 0.0 }
          if (radius == null) null else item.location?.let { Actual.Geo(it, if (item.locationPrecision == "exact") 0.0 else radius) }
        }
        CriteriaField.STORY_FORMAT -> item.format?.let { Actual.Enum(it) }
        CriteriaField.STORY_TEXT -> item.text?.let { Actual.Text(it) }
        CriteriaField.STORY_REMAINING_HOURS -> item.remainingHours?.let { Actual.Num(it) }
        else -> null
      }
    }
  }

  private fun CriteriaValue.asList(): List<String> = when (this) {
    is CriteriaValue.TextList -> values
    is CriteriaValue.Text -> listOf(value)
    else -> emptyList()
  }

  internal fun isValueValid(op: CriteriaOperator, value: CriteriaValue): Boolean = when (op) {
    CriteriaOperator.HAS_ANY, CriteriaOperator.HAS_ALL, CriteriaOperator.HAS_NONE, CriteriaOperator.IS_ANY_OF ->
      (value is CriteriaValue.TextList && value.values.isNotEmpty()) || (value is CriteriaValue.Text && value.value.isNotEmpty())

    CriteriaOperator.IS_EMPTY, CriteriaOperator.IS_NOT_EMPTY, CriteriaOperator.IS_TRUE, CriteriaOperator.IS_FALSE -> true
    CriteriaOperator.IS, CriteriaOperator.IS_NOT -> value is CriteriaValue.Text
    CriteriaOperator.CONTAINS, CriteriaOperator.NOT_CONTAINS -> value is CriteriaValue.Text && value.value.isNotEmpty()
    CriteriaOperator.GTE, CriteriaOperator.LTE, CriteriaOperator.EQ -> value is CriteriaValue.Number && value.value.isFinite()
    CriteriaOperator.BETWEEN -> value is CriteriaValue.Range &&
      (value.min != null || value.max != null) &&
      (value.min?.isFinite() ?: true) && (value.max?.isFinite() ?: true) &&
      (value.min == null || value.max == null || value.min <= value.max)

    CriteriaOperator.WITHIN_AREA, CriteriaOperator.OUTSIDE_AREA -> value is CriteriaValue.Area &&
      value.lat in -90.0..90.0 && value.lng in -180.0..180.0 && value.radiusMeters.isFinite() && value.radiusMeters >= 0.0
  }

  private fun compare(op: CriteriaOperator, expected: CriteriaValue, actual: Actual): Boolean {
    return when (actual) {
      is Actual.Set -> {
        val have = actual.values.map { it.normalize(actual.caseInsensitive) }.toSet()
        val want = expected.asList().map { it.normalize(actual.caseInsensitive) }
        when (op) {
          CriteriaOperator.HAS_ANY -> want.any { it in have }
          CriteriaOperator.HAS_ALL -> want.all { it in have }
          CriteriaOperator.HAS_NONE -> want.none { it in have }
          CriteriaOperator.IS_EMPTY -> have.isEmpty()
          CriteriaOperator.IS_NOT_EMPTY -> have.isNotEmpty()
          else -> false
        }
      }

      is Actual.Enum -> when (op) {
        CriteriaOperator.IS -> actual.value == (expected as CriteriaValue.Text).value
        CriteriaOperator.IS_NOT -> actual.value != (expected as CriteriaValue.Text).value
        CriteriaOperator.IS_ANY_OF -> actual.value in expected.asList()
        else -> false
      }

      is Actual.Num -> when (op) {
        CriteriaOperator.GTE -> actual.value >= (expected as CriteriaValue.Number).value
        CriteriaOperator.LTE -> actual.value <= (expected as CriteriaValue.Number).value
        CriteriaOperator.EQ -> actual.value == (expected as CriteriaValue.Number).value
        CriteriaOperator.BETWEEN -> {
          val range = expected as CriteriaValue.Range
          (range.min == null || actual.value >= range.min) && (range.max == null || actual.value <= range.max)
        }

        else -> false
      }

      is Actual.Bool -> when (op) {
        CriteriaOperator.IS_TRUE -> actual.value
        CriteriaOperator.IS_FALSE -> !actual.value
        else -> false
      }

      is Actual.Geo -> {
        val within = GeoMath.isWithin(expected as CriteriaValue.Area, actual.point, actual.radiusMeters)
        when (op) {
          CriteriaOperator.WITHIN_AREA -> within
          CriteriaOperator.OUTSIDE_AREA -> !within
          else -> false
        }
      }

      is Actual.Text -> {
        val contains = normalizeText(actual.value)
          .contains(normalizeText((expected as CriteriaValue.Text).value))
        when (op) {
          CriteriaOperator.CONTAINS -> contains
          CriteriaOperator.NOT_CONTAINS -> !contains
          else -> false
        }
      }
    }
  }

  private fun String.normalize(caseInsensitive: Boolean) = if (caseInsensitive) normalizeText(this) else this
}

/** Deterministic ordering shared with Desktop. */
object CriteriaSorter {

  /**
   * Sorts by [sort]: pinned chats first when asked, then the primary key in [SortSpec.direction]
   * with missing values last in either direction, then the domain timestamp descending
   * (`lastActivityMs` / `createdAtMs`, missing last), then `id` ascending by UTF-16 code unit.
   */
  fun <T : CriteriaItem> sort(items: List<T>, sort: SortSpec, domain: CriteriaDomain): List<T> {
    val key = sort.knownKey?.takeUnless { it == SortKey.DEFAULT } ?: SortSpec.defaultFor(domain).knownKey!!
    val direction = if (key == SortKey.UNREAD_FIRST) SortDirection.DESC else sort.direction
    val keyComparator = Comparator<T> { a, b -> compareKeys(primaryKey(key, a, sort), primaryKey(key, b, sort), direction) }
    val pinned = Comparator<T> { a, b ->
      if (!sort.pinnedFirst) 0 else (b as? ChatCriteriaItem)?.isPinned.compareFlag((a as? ChatCriteriaItem)?.isPinned)
    }
    val timestamp = Comparator<T> { a, b -> compareKeys(timestamp(a), timestamp(b), SortDirection.DESC) }
    val id = Comparator<T> { a, b -> a.id.compareTo(b.id) }
    return items.sortedWith(pinned.then(keyComparator).then(timestamp).then(id))
  }

  private fun Boolean?.compareFlag(other: Boolean?): Int = (this == true).compareTo(other == true)

  private fun timestamp(item: CriteriaItem): Comparable<Any>? = when (item) {
    is ChatCriteriaItem -> item.lastActivityMs
    is StoryCriteriaItem -> item.createdAtMs
  }.asComparable()

  @Suppress("UNCHECKED_CAST")
  private fun Any?.asComparable(): Comparable<Any>? = this as Comparable<Any>?

  private fun primaryKey(key: SortKey, item: CriteriaItem, sort: SortSpec): Comparable<Any>? = when (item) {
    is ChatCriteriaItem -> when (key) {
      SortKey.LAST_ACTIVITY -> item.lastActivityMs
      SortKey.UNREAD_FIRST -> item.isUnread
      SortKey.ALPHABETICAL -> item.title?.let(::normalizeText)
      SortKey.GROUP_SIZE -> item.groupMemberCount
      else -> null
    }

    is StoryCriteriaItem -> when (key) {
      SortKey.NEWEST -> item.createdAtMs
      SortKey.SOONEST_EXPIRING -> item.expiresAtMs
      SortKey.MOST_FRIENDS_SHARED -> item.corroboratingFriendCount
      SortKey.NEAREST_TO_AREA -> {
        val anchor = sort.anchor
        val location = item.location
        if (anchor != null && anchor.lat in -90.0..90.0 && anchor.lng in -180.0..180.0 && location != null) GeoMath.distanceMeters(anchor, location) else null
      }

      else -> null
    }
  }.asComparable()

  /** Missing values sort last regardless of [direction]. */
  private fun compareKeys(a: Comparable<Any>?, b: Comparable<Any>?, direction: SortDirection): Int = when {
    a == null && b == null -> 0
    a == null -> 1
    b == null -> -1
    direction == SortDirection.ASC -> a.compareTo(b)
    else -> b.compareTo(a)
  }
}

private fun normalizeText(text: String): String =
  Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT)
