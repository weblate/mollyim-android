/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import java.util.Locale

/**
 * Pure helper for matching Collie app-name phonetic aliases in the app-name position of a voice
 * command (e.g. "send a message on Kali"). Never matches recipient names, and never auto-sends.
 *
 * Kept internal until a FLOSS assistant consumer reads manifest metadata; see docs/ANDROID-AUTO.md.
 */
object AssistantVoiceAliases {

  val APP_NAME_ALIASES: Set<String> = setOf("collie", "kali", "cali", "callie")

  enum class SlotRole {
    APP_NAME,
    RECIPIENT_NAME
  }

  fun matchesAppName(spokenTerm: String?, role: SlotRole): Boolean {
    if (role != SlotRole.APP_NAME || spokenTerm.isNullOrBlank()) {
      return false
    }
    val normalized = spokenTerm.trim().lowercase(Locale.ROOT)
    return normalized in APP_NAME_ALIASES
  }
}
