/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.settings

import org.signal.core.database.select
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.ServiceId.PNI
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.orNull
import org.signal.core.util.requireLong
import org.thoughtcrime.securesms.conversation.colors.ChatColors
import org.thoughtcrime.securesms.database.RecipientTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.groups.BadGroupIdException
import org.thoughtcrime.securesms.groups.GroupId

/** Only look up existing rows. Importing preferences must never create or merge recipients. */
object StableRecipientKeys {
  private val phone = Regex("\\+[1-9][0-9]{1,14}")

  fun key(recipientId: RecipientId): String? {
    val record = SignalDatabase.recipients.getExistingRecords(listOf(recipientId))[recipientId] ?: return null
    return when {
      record.groupId != null -> record.groupId.takeUnless { it.isMms }?.let { "group:$it" }
      record.aci != null -> record.aci.takeIf { it.isValid && it != ACI.DELETED_CONTACT }?.let { "aci:$it" }
      record.pni != null -> record.pni.takeIf { it.isValid }?.let { "pni:${it.rawUuid}" }
      else -> record.e164?.takeIf(phone::matches)?.let { "e164:$it" }
    }
  }

  fun resolve(key: String): RecipientId? {
    val id = key.substringAfter(':', "")
    if (id.isEmpty() || id.length > 100) return null
    return when (key.substringBefore(':')) {
      "aci" -> ACI.parseOrNull(id)?.takeIf { it.isValid && it != ACI.DELETED_CONTACT && it.toString() == id }
        ?.let { SignalDatabase.recipients.getByAci(it).orNull() }
      "pni" -> PNI.parseOrNull(id)?.takeIf { it.isValid && it.rawUuid.toString() == id }
        ?.let { SignalDatabase.recipients.getByPni(it).orNull() }
      "e164" -> id.takeIf(phone::matches)?.let { SignalDatabase.recipients.getByE164(it).orNull() }
      "group" -> group(key)?.let { SignalDatabase.recipients.getByGroupId(it).orNull() }
      else -> null
    }
  }

  private val recipientIdentity = Regex("^(aci|pni|e164|group):")

  /** The key this device would export for the recipient [identity] names, or null if no row matches. */
  internal fun canonical(identity: String): String? = resolve(identity)?.let(::key)

  /**
   * Re-key per-chat entries to the identity this device exports, so preview, the stale-value check and
   * apply all compare one key per recipient. Aliases with one value merge; conflicting aliases are
   * dropped, independent of file order. Returns the entries and the number dropped.
   */
  internal fun canonicalize(imported: Map<String, String>, canonical: (String) -> String? = ::canonical): Pair<Map<String, String>, Int> {
    val grouped = imported.entries.groupBy { (key, _) ->
      val slash = key.indexOf('/')
      val identity = if (slash < 0) null else key.substring(slash + 1)
      if (identity != null && recipientIdentity.containsMatchIn(identity)) {
        canonical(identity)?.let { key.substring(0, slash + 1) + it } ?: key
      } else {
        key
      }
    }
    var dropped = 0
    val result = mutableMapOf<String, String>()
    for ((key, entries) in grouped) {
      val values = entries.mapTo(mutableSetOf()) { it.value }
      if (values.size == 1) result[key] = values.single() else dropped += entries.size
    }
    return result to dropped
  }

  internal fun group(key: String): GroupId? {
    if (!key.startsWith("group:") || key.length > 106) return null
    val id = key.removePrefix("group:")
    return try {
      GroupId.parse(id).takeIf { !it.isMms && it.toString() == id }
    } catch (_: BadGroupIdException) {
      null
    }
  }

  /** Scan only IDs and explicit colors. Resolve identities only for rows with per-chat preferences. */
  internal fun forEachRecipient(visit: (id: Long, systemColor: Boolean) -> Unit) {
    SignalDatabase.rawDatabase
      .select(RecipientTable.ID, RecipientTable.CUSTOM_CHAT_COLORS_ID)
      .from(RecipientTable.TABLE_NAME)
      .run()
      .use { cursor ->
        while (cursor.moveToNext()) {
          visit(cursor.requireLong(RecipientTable.ID), cursor.requireLong(RecipientTable.CUSTOM_CHAT_COLORS_ID) == ChatColors.Id.System.longValue)
        }
      }
  }
}
