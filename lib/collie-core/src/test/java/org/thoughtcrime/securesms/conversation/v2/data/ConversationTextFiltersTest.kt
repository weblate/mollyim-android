/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.v2.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTextFiltersTest {
  @Test
  fun `global rules apply in every chat and chat rules only apply in their chat`() {
    val group = ConversationTextFilters(globalRules = "spoiler", chatRules = "match result")
    val individual = ConversationTextFilters(globalRules = "spoiler")

    assertTrue(group.matches("Contains a SPOILER"))
    assertTrue(individual.matches("Contains a SPOILER"))
    assertTrue(group.matches("The match result is in"))
    assertFalse(individual.matches("The match result is in"))
  }

  @Test
  fun `rules treat punctuation literally and ignore empty lines`() {
    val filters = ConversationTextFilters(globalRules = "  [result]  \n\n  \r\n")

    assertTrue(filters.matches("The [RESULT]"))
    assertFalse(filters.matches("The result"))
    assertFalse(filters.matches(""))
    assertFalse(ConversationTextFilters().matches("anything"))
  }

  @Test
  fun `a caption alone can match without inspecting other message surfaces`() {
    val filters = ConversationTextFilters(globalRules = "spoiler")

    assertTrue(filters.matchesMessage("Neutral body") { sequenceOf("Neutral", "A SPOILER") })
    assertFalse(filters.matchesMessage("Neutral body") { sequenceOf("Neutral") })
    assertFalse(ConversationTextFilters().matchesMessage("Neutral body") { error("No rules need caption access") })
  }

  @Test
  fun `ruleCount counts trimmed non-empty distinct lines`() {
    assertEquals(0, ConversationTextFilters.ruleCount(null))
    assertEquals(0, ConversationTextFilters.ruleCount(""))
    assertEquals(0, ConversationTextFilters.ruleCount("  \n\r\n\t  "))
    assertEquals(1, ConversationTextFilters.ruleCount("  spoiler  \n\nspoiler\r\n"))
    assertEquals(2, ConversationTextFilters.ruleCount("spoiler\nmatch result\n  spoiler  "))
  }

  @Test
  fun `activeRuleCount reflects deduplicated global and chat rules`() {
    assertEquals(0, ConversationTextFilters().activeRuleCount)
    assertEquals(
      3,
      ConversationTextFilters(
        globalRules = "spoiler\n  alert \n\n",
        chatRules = "alert\nmatch result\r\n"
      ).activeRuleCount
    )
  }

  @Test
  fun `parseRules and rule counts deduplicate case-insensitively while preserving first-seen casing`() {
    assertEquals(
      listOf("Spoiler"),
      ConversationTextFilters.parseRules("Spoiler\nspoiler\n  SPOILER  ")
    )
    assertEquals(
      listOf("Spoiler", "Match Result"),
      ConversationTextFilters.parseRules("Spoiler", "spoiler\nMatch Result\nmatch result")
    )
    assertEquals(1, ConversationTextFilters.ruleCount("Spoiler\nspoiler"))
    assertEquals(
      1,
      ConversationTextFilters(globalRules = "Spoiler", chatRules = "spoiler").activeRuleCount
    )
  }
}
