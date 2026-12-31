/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.collie.criteria

import org.junit.Assert.assertEquals
import org.junit.Test

class CriteriaOperatorsTest {
  private fun matches(item: CriteriaItem, field: CriteriaField, op: CriteriaOperator, value: CriteriaValue = CriteriaValue.None): Boolean {
    val condition = CriteriaCondition(field, op, value)
    return CollieCriteriaEngine.matches(CollieCriteriaSpec(item.domain, matchGroups = listOf(MatchGroup("g", listOf(condition)))), item)
  }

  @Test fun `set operators respect membership and empty sets`() {
    val tagged = StoryCriteriaItem("s", tags = StoryTags(original = listOf("alpha", "beta")))
    val empty = StoryCriteriaItem("e")
    val field = CriteriaField.STORY_TAGS
    val both = CriteriaValue.TextList(listOf("ALPHA", "beta"))
    val mixed = CriteriaValue.TextList(listOf("alpha", "absent"))
    assertEquals(true, matches(tagged, field, CriteriaOperator.HAS_ANY, mixed))
    assertEquals(true, matches(tagged, field, CriteriaOperator.HAS_ALL, both))
    assertEquals(false, matches(tagged, field, CriteriaOperator.HAS_ALL, mixed))
    assertEquals(false, matches(tagged, field, CriteriaOperator.HAS_NONE, mixed))
    assertEquals(true, matches(empty, field, CriteriaOperator.HAS_NONE, mixed))
    assertEquals(true, matches(empty, field, CriteriaOperator.IS_EMPTY))
    assertEquals(true, matches(tagged, field, CriteriaOperator.IS_NOT_EMPTY))
  }

  @Test fun `enum text boolean and numeric operators fail closed on missing values`() {
    val chat = ChatCriteriaItem("c", ChatType.GROUP, title = "Family Group", groupMemberCount = 4, isUnread = true)
    val absent = ChatCriteriaItem("a", ChatType.GROUP, isUnread = null)
    val type = CriteriaField.CHAT_TYPE
    assertEquals(true, matches(chat, type, CriteriaOperator.IS, CriteriaValue.Text(ChatType.GROUP)))
    assertEquals(true, matches(chat, type, CriteriaOperator.IS_NOT, CriteriaValue.Text(ChatType.DIRECT)))
    assertEquals(true, matches(chat, type, CriteriaOperator.IS_ANY_OF, CriteriaValue.TextList(listOf(ChatType.GROUP))))
    assertEquals(true, matches(chat, CriteriaField.CHAT_TITLE, CriteriaOperator.CONTAINS, CriteriaValue.Text("family")))
    assertEquals(true, matches(chat, CriteriaField.CHAT_TITLE, CriteriaOperator.NOT_CONTAINS, CriteriaValue.Text("work")))
    assertEquals(false, matches(absent, CriteriaField.CHAT_TITLE, CriteriaOperator.NOT_CONTAINS, CriteriaValue.Text("work")))
    assertEquals(true, matches(chat, CriteriaField.CHAT_IS_UNREAD, CriteriaOperator.IS_TRUE))
    assertEquals(false, matches(absent, CriteriaField.CHAT_IS_UNREAD, CriteriaOperator.IS_FALSE))
    val field = CriteriaField.CHAT_GROUP_MEMBER_COUNT
    for (op in listOf(CriteriaOperator.GTE, CriteriaOperator.LTE, CriteriaOperator.EQ)) {
      assertEquals(true, matches(chat, field, op, CriteriaValue.Number(4.0)))
      assertEquals(false, matches(absent, field, op, CriteriaValue.Number(4.0)))
      assertEquals(false, matches(chat.copy(groupMemberCount = 0), field, op, CriteriaValue.Number(0.0)))
    }
    assertEquals(true, matches(chat, field, CriteriaOperator.BETWEEN, CriteriaValue.Range(4.0, 4.0)))
    assertEquals(false, matches(absent, field, CriteriaOperator.BETWEEN, CriteriaValue.Range(0.0, 5.0)))
    assertEquals(false, matches(StoryCriteriaItem("s"), CriteriaField.STORY_FORMAT, CriteriaOperator.IS_NOT, CriteriaValue.Text("photo")))
  }

  @Test fun `geographic modes use circle geometry and missing location fails both operators`() {
    val area = CriteriaValue.Area(0.0, 0.0, 1000.0)
    val story = StoryCriteriaItem("s", hasLocation = true, locationLat = 0.0, locationLng = 0.0, locationRadiusMeters = 1500.0)
    assertEquals(true, matches(story, CriteriaField.STORY_GEO_AREA, CriteriaOperator.WITHIN_AREA, area))
    assertEquals(false, matches(story, CriteriaField.STORY_GEO_AREA, CriteriaOperator.WITHIN_AREA, area.copy(approximateMode = ApproximateMode.FULLY_INSIDE)))
    assertEquals(true, matches(story, CriteriaField.STORY_GEO_AREA, CriteriaOperator.OUTSIDE_AREA, area.copy(approximateMode = ApproximateMode.FULLY_INSIDE)))
    for (op in listOf(CriteriaOperator.WITHIN_AREA, CriteriaOperator.OUTSIDE_AREA)) assertEquals(false, matches(StoryCriteriaItem("missing"), CriteriaField.STORY_GEO_AREA, op, area))
  }

  @Test fun `empty groups and overrides follow precedence`() {
    val item = ChatCriteriaItem("x", ChatType.DIRECT)
    val empty = CollieCriteriaSpec(CriteriaDomain.CHAT)
    assertEquals(false, CollieCriteriaEngine.matches(empty, item))
    assertEquals(true, CollieCriteriaEngine.matches(empty.copy(matchGroups = listOf(MatchGroup("g"))), item))
    assertEquals(true, CollieCriteriaEngine.matches(empty.copy(alwaysIncludeIds = listOf("x")), item))
    assertEquals(false, CollieCriteriaEngine.matches(empty.copy(alwaysIncludeIds = listOf("x"), alwaysExcludeIds = listOf("x")), item))
  }

  @Test fun `empty operands are invalid and text is compared in normalized form`() {
    val story = StoryCriteriaItem("s", text = "Café ", tags = StoryTags(original = listOf("a")))
    for (op in listOf(CriteriaOperator.HAS_ANY, CriteriaOperator.HAS_ALL, CriteriaOperator.HAS_NONE)) {
      assertEquals(false, matches(story, CriteriaField.STORY_TAGS, op, CriteriaValue.TextList(emptyList())))
    }
    for (op in listOf(CriteriaOperator.CONTAINS, CriteriaOperator.NOT_CONTAINS)) {
      assertEquals(false, matches(story, CriteriaField.STORY_TEXT, op, CriteriaValue.Text("")))
    }
    assertEquals(true, matches(story, CriteriaField.STORY_TEXT, CriteriaOperator.CONTAINS, CriteriaValue.Text("CAFE\u0301")))
    assertEquals(true, matches(story, CriteriaField.STORY_TEXT, CriteriaOperator.CONTAINS, CriteriaValue.Text(" ")))
    assertEquals(false, matches(ChatCriteriaItem("c", ChatType.DIRECT), CriteriaField.CHAT_TYPE, CriteriaOperator.IS_ANY_OF, CriteriaValue.TextList(emptyList())))
  }

  @Test fun `story tags match identically across NFD and NFC forms`() {
    val story = StoryCriteriaItem("s", tags = StoryTags(original = listOf("Café", "re\u0301sume\u0301")))
    val field = CriteriaField.STORY_TAGS
    assertEquals(true, matches(story, field, CriteriaOperator.HAS_ANY, CriteriaValue.TextList(listOf("CAFE\u0301", "missing"))))
    assertEquals(true, matches(story, field, CriteriaOperator.HAS_ANY, CriteriaValue.TextList(listOf("R\u00c9SUM\u00c9"))))
    assertEquals(true, matches(story, field, CriteriaOperator.HAS_ALL, CriteriaValue.TextList(listOf("cafe\u0301", "r\u00e9sum\u00e9"))))
    assertEquals(false, matches(story, field, CriteriaOperator.HAS_NONE, CriteriaValue.TextList(listOf("CAFE\u0301"))))
    assertEquals(false, matches(story, field, CriteriaOperator.HAS_NONE, CriteriaValue.TextList(listOf("r\u00e9sum\u00e9"))))
    assertEquals(true, matches(story, field, CriteriaOperator.HAS_NONE, CriteriaValue.TextList(listOf("other"))))
  }

  @Test fun `alphabetical sort normalizes NFD and NFC titles identically`() {
    val items = listOf(
      ChatCriteriaItem("nfc", ChatType.DIRECT, title = "\u00e9clair", lastActivityMs = 100L),
      ChatCriteriaItem("nfd", ChatType.DIRECT, title = "E\u0301clair", lastActivityMs = 200L),
      ChatCriteriaItem("f", ChatType.DIRECT, title = "Falcon", lastActivityMs = 300L)
    )
    val asc = CriteriaSorter.sort(items, SortSpec(SortKey.ALPHABETICAL.wire, SortDirection.ASC, pinnedFirst = false), CriteriaDomain.CHAT)
    val desc = CriteriaSorter.sort(items, SortSpec(SortKey.ALPHABETICAL.wire, SortDirection.DESC, pinnedFirst = false), CriteriaDomain.CHAT)
    assertEquals(listOf("f", "nfd", "nfc"), asc.map { it.id })
    assertEquals(listOf("nfd", "nfc", "f"), desc.map { it.id })

    val tieById = listOf(
      ChatCriteriaItem("b", ChatType.DIRECT, title = "\u00e9", lastActivityMs = 100L),
      ChatCriteriaItem("a", ChatType.DIRECT, title = "e\u0301", lastActivityMs = 100L)
    )
    assertEquals(
      listOf("a", "b"),
      CriteriaSorter.sort(tieById, SortSpec(SortKey.ALPHABETICAL.wire, SortDirection.ASC, pinnedFirst = false), CriteriaDomain.CHAT).map { it.id }
    )
  }

  @Test fun `full diagnostics include exceptions after an id override`() {
    val condition = CriteriaCondition(CriteriaField.CHAT_TYPE, CriteriaOperator.IS, CriteriaValue.Text(ChatType.GROUP))
    val spec = CollieCriteriaSpec(CriteriaDomain.CHAT, except = listOf(condition), alwaysIncludeIds = listOf("x"))
    val result = CollieCriteriaEngine.evaluate(spec, ChatCriteriaItem("x", ChatType.DIRECT), fullDiagnostics = true)
    assertEquals(CriteriaReasonCode.ALWAYS_INCLUDED, result.reason)
    assertEquals(listOf(false), result.exceptClauses.map { it.matched })
    assertEquals(null, result.toOracle().conditionResults)
  }

  @Test fun `invalid story radius fails both geo predicates`() {
    val area = CriteriaValue.Area(0.0, 0.0, 1000.0)
    for (radius in listOf(null, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
      val story = StoryCriteriaItem("s", hasLocation = true, locationLat = 0.0, locationLng = 0.0, locationRadiusMeters = radius)
      for (op in listOf(CriteriaOperator.WITHIN_AREA, CriteriaOperator.OUTSIDE_AREA)) assertEquals(false, matches(story, CriteriaField.STORY_GEO_AREA, op, area))
    }
  }

  @Test fun `missing group conditions are rejected but an explicit empty array is accepted`() {
    for (conditions in listOf("", ",\"conditions\":null")) {
      val json = """{"schemaVersion":1,"domain":"chat","matchGroups":[{"id":"g"$conditions}]}"""
      try {
        CollieCriteriaJson.parse(json)
        throw AssertionError("Expected malformed conditions to be rejected")
      } catch (_: CriteriaParseException) { }
    }
    val explicit = CollieCriteriaJson.parse("""{"schemaVersion":1,"domain":"chat","matchGroups":[{"id":"g","conditions":[]}]}""")
    assertEquals(true, CollieCriteriaEngine.matches(explicit, ChatCriteriaItem("x", ChatType.DIRECT)))
  }

  @Test fun `legacy folder settings round trip noncanonical size flags`() {
    val configs = listOf(
      SmartChatFolderConfig(groupSizeRule = GroupSizeRule()),
      SmartChatFolderConfig(includeAllGroupChats = false, groupSizeRule = GroupSizeRule(minMembers = 3))
    )
    for (config in configs) assertEquals(config, ChatFolderCriteriaAdapter.toChatFolderConfig(ChatFolderCriteriaAdapter.fromChatFolderConfig(config)))
    for (config in configs) {
      val criteria = ChatFolderCriteriaAdapter.fromChatFolderConfig(config)
      val changed = criteria.copy(visibility = criteria.visibility.copy(showOnlyUnread = true), spec = criteria.spec.copy(alwaysIncludeIds = listOf("new")))
      assertEquals(config.copy(showOnlyUnread = true, includedChats = listOf("new")), ChatFolderCriteriaAdapter.toChatFolderConfig(changed))
    }
  }
}
