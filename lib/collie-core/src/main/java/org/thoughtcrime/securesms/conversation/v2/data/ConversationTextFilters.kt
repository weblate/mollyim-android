/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.v2.data

import java.util.Locale

/**
 * Literal, case-insensitive rules applied to the message body or caption displayed in a conversation.
 */
data class ConversationTextFilters(private val globalRules: String = "", private val chatRules: String = "") {
  private val phrases = parseRules(globalRules, chatRules)

  val activeRuleCount: Int
    get() = phrases.size

  fun matchesMessage(body: CharSequence, captions: () -> Sequence<String>): Boolean {
    return phrases.isNotEmpty() && (matches(body) || captions().any(::matches))
  }

  fun matches(body: CharSequence): Boolean {
    return phrases.any { phrase -> body.contains(phrase, ignoreCase = true) }
  }

  companion object {
    @JvmStatic
    fun parseRules(vararg rawRules: String?): List<String> {
      return rawRules.asSequence()
        .filterNotNull()
        .flatMap { it.lineSequence() }
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinctBy { it.lowercase(Locale.ROOT) }
        .toList()
    }

    @JvmStatic
    fun ruleCount(rawRules: String?): Int = parseRules(rawRules).size
  }
}
