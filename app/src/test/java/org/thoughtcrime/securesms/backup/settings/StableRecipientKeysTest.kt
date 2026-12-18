/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StableRecipientKeysTest {
  private val aci = "aci:5d2b5d0c-6a1f-4a8e-9f3e-2b7c1a9d4e10"
  private val phone = "e164:+15555550123"
  private val filters = "settings.text_filters"
  private val calls = "collie.local_call_permissions"

  // Both spellings name one local recipient, which this device exports by ACI.
  private fun canonical(key: String) = StableRecipientKeys.canonicalKey(key) { if (it == aci || it == phone) aci else null }

  private fun preview(imported: Map<String, String>, current: Map<String, String> = emptyMap()) = SettingsDiff.preview(
    imported,
    portableOnly = false,
    canonicalKey = ::canonical,
    current = { current },
    validate = { _, value, _ -> value.takeUnless { it == "INVALID" } },
    warning = { _, _, _ -> null }
  )

  @Test
  fun `only recipient keys that resolve are respelled`() {
    assertEquals("$filters/$aci", canonical("$filters/$phone"))
    for (key in listOf(filters, "$filters/e164:+15555550999", "$calls/allCallingDisabled", "collie.chat_folders.overlay.v1/42")) {
      assertEquals(key, canonical(key))
    }
  }

  @Test
  fun `a phone number key shows the current value stored under the ACI`() {
    val change = preview(mapOf("$filters/$phone" to "new"), mapOf("$filters/$aci" to "old")).changes.single()
    assertEquals("$filters/$aci", change.key)
    assertEquals("old", change.current)
  }

  @Test
  fun `matching duplicates merge and conflicting ones are skipped`() {
    val merged = preview(mapOf("$filters/$aci" to "same", "$filters/$phone" to "same"))
    assertEquals("same", merged.changes.single().value)
    assertEquals(0, merged.skipped)

    val conflict = preview(mapOf("$calls/$aci" to "BLOCK", "$calls/$phone" to "ALLOW"))
    assertTrue(conflict.changes.isEmpty())
    assertEquals(2, conflict.skipped)
  }

  @Test
  fun `an invalid duplicate does not veto a valid block`() {
    val result = preview(mapOf("$calls/$aci" to "BLOCK", "$calls/$phone" to "INVALID"))
    assertEquals("BLOCK", result.changes.single().value)
    assertEquals(1, result.skipped)
  }
}
