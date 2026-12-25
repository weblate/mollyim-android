/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.settings

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.ServiceId.PNI
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.database.RecipientTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.RecipientRecord
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.util.ThemePalettes
import java.util.Optional

class PortableSettingsTest {
  private val context = mockk<Context>()

  @Test
  fun `only the schedule and snapshot counts available in settings are accepted`() {
    fun interval(value: String) = PortableSettings.validate(context, "pref_backup_interval", value)
    fun count(value: String) = PortableSettings.validate(context, "pref_backup_max_files", value)

    assertEquals("86400000", interval("86400000"))
    assertEquals("604800000", interval("604800000"))
    assertNull(interval("3600000"))
    assertNull(interval("-1"))
    assertEquals("1", count("1"))
    assertEquals("10", count("10"))
    assertNull(count("0"))
    assertNull(count("11"))
    assertNull(count("2147483648"))
  }

  @Test
  fun `unknown names malformed booleans and local IDs cannot be applied`() {
    val invalid = mapOf(
      "pref_block_unknown" to "TRUE",
      "pref_block_unknown/aci:123" to "false",
      "pin.recovery_pin_guard_enabled" to "0",
      "settings.text_filters/" to "hidden",
      "settings.text_filters/123" to "hidden",
      "collie.chat_colors.system" to "false",
      "pref_backup_round_sync_enabled" to "true"
    )
    assertEquals(emptySet<String>(), PortableSettings.apply(context, invalid))
    assertEquals("false", PortableSettings.validate(context, "pref_block_unknown", "false"))
  }

  @Test
  fun `palette fallback is limited to recognizable dynamic selections`() {
    assertEquals(ThemePalettes.COLLIE, PortableSettings.palette(ThemePalettes.SYSTEM, false))
    assertEquals(ThemePalettes.SYSTEM, PortableSettings.palette(ThemePalettes.SYSTEM, true))
    assertNull(PortableSettings.palette("custom:zzzzzz", false))
    assertEquals(if (CollieFlags.customAppearanceColor) ThemePalettes.COLLIE else null, PortableSettings.palette("custom:af2031", false))
  }

  @Test
  fun `an account remains the same after recipient IDs change and a missing account never falls back to a phone`() {
    val source = RecipientId.from(42L)
    val target = RecipientId.from(52L)
    val account = ACI.parseOrThrow("11111111-1111-4111-8111-111111111111")
    val phoneId = PNI.parseOrThrow("22222222-2222-4222-8222-222222222222")
    val record = mockk<RecipientRecord> {
      every { groupId } returns null
      every { aci } returns account
      every { pni } returns phoneId
      every { e164 } returns "+12025550123"
    }
    val table = mockk<RecipientTable> {
      every { getExistingRecords(listOf(source)) } returns mapOf(source to record)
      every { getByAci(account) } returns Optional.of(target) andThen Optional.empty()
      every { getByPni(phoneId) } returns Optional.of(target)
      every { getByE164("+12025550123") } returns Optional.of(target)
    }
    mockkObject(SignalDatabase)
    try {
      every { SignalDatabase.recipients } returns table
      val key = requireNotNull(StableRecipientKeys.key(source))
      assertEquals("aci:$account", key)
      assertEquals(target, StableRecipientKeys.resolve(key))
      assertNull(StableRecipientKeys.resolve(key))
      every { record.aci } returns null
      assertEquals("pni:${phoneId.rawUuid}", StableRecipientKeys.key(source))
      assertEquals(target, StableRecipientKeys.resolve("pni:${phoneId.rawUuid}"))
      every { record.pni } returns null
      assertEquals("e164:+12025550123", StableRecipientKeys.key(source))
      assertEquals(target, StableRecipientKeys.resolve("e164:+12025550123"))
    } finally {
      unmockkObject(SignalDatabase)
    }
  }

  @Test
  fun `group keys round trip exactly and never accept MMS or database identifiers`() {
    val group = GroupId.v2orThrow(ByteArray(32) { it.toByte() })
    assertEquals(group, StableRecipientKeys.group("group:$group"))
    assertNull(StableRecipientKeys.group("group:${GroupId.mms(ByteArray(16))}"))
    assertNull(StableRecipientKeys.group("group:$group/other"))
    assertNull(StableRecipientKeys.resolve("group:42"))
    assertNull(StableRecipientKeys.resolve("42"))
    assertNull(StableRecipientKeys.resolve("e164:12345"))
    assertNull(StableRecipientKeys.resolve("pni:PNI:11111111-1111-4111-8111-111111111111"))
  }

  @Test
  fun `folder bounds survive a round trip and invalid bounds cannot hide chats`() {
    val input = """{"groupSizeRule":{"minMembers":2,"maxMembers":9},"criteria":null}"""
    assertEquals(input, PortableFolders.normalizeRules(input))
    assertThrows(IllegalArgumentException::class.java) { PortableFolders.normalizeRules(input.replace(":2", ":10")) }
    assertThrows(IllegalArgumentException::class.java) { PortableFolders.normalizeRules(input.replace(":2", ":1")) }
    assertThrows(IllegalArgumentException::class.java) { PortableFolders.normalizeRules("{}") }
  }

  @Test
  fun `mention redaction setting validates as strict boolean only when feature flag is enabled`() {
    val expectedTrue = if (CollieFlags.notificationMessageOnly) "true" else null
    val expectedFalse = if (CollieFlags.notificationMessageOnly) "false" else null
    assertEquals(expectedTrue, PortableSettings.validate(context, "collie.notifications.redact_mentions_in_message_only", "true"))
    assertEquals(expectedFalse, PortableSettings.validate(context, "collie.notifications.redact_mentions_in_message_only", "false"))
    assertNull(PortableSettings.validate(context, "collie.notifications.redact_mentions_in_message_only", "yes"))
    assertNull(PortableSettings.validate(context, "collie.notifications.redact_mentions_in_message_only/aci:123", "true"))
  }
}
