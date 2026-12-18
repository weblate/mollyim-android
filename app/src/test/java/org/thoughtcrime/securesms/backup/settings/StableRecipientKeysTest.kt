/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class StableRecipientKeysTest {
  private val aci = "aci:5d2b5d0c-6a1f-4a8e-9f3e-2b7c1a9d4e10"
  private val phone = "e164:+15555550123"
  private val filters = "settings.text_filters"
  private val calls = DeviceCallSettings.PREFIX

  // Both aliases name the same local recipient, which this device exports by ACI.
  private val lookup: (String) -> String? = { if (it == aci || it == phone) aci else null }

  @Test
  fun `alias keys are rewritten to the identity this device exports`() {
    val (entries, dropped) = StableRecipientKeys.canonicalize(mapOf("$filters/$phone" to "spoiler"), lookup)

    assertEquals(mapOf("$filters/$aci" to "spoiler"), entries)
    assertEquals(0, dropped)
  }

  @Test
  fun `aliases with one value merge and conflicting aliases are dropped`() {
    val (entries, dropped) = StableRecipientKeys.canonicalize(
      mapOf(
        "$calls$aci" to "BLOCK",
        "$calls$phone" to "ALLOW",
        "$filters/$aci" to "spoiler",
        "$filters/$phone" to "spoiler"
      ),
      lookup
    )

    assertEquals(mapOf("$filters/$aci" to "spoiler"), entries)
    assertEquals(2, dropped)
  }

  @Test
  fun `global, unresolved and non-recipient keys keep their spelling`() {
    val imported = mapOf(
      filters to "global",
      "$filters/e164:+15555550999" to "unknown",
      DeviceCallSettings.DISABLED to "false",
      "collie.chat_folders.overlay.v1/42" to "{}"
    )

    assertEquals(imported to 0, StableRecipientKeys.canonicalize(imported, lookup))
  }
}
