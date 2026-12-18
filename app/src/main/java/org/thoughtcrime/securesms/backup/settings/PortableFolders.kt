/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.settings

import kotlinx.serialization.json.Json
import org.thoughtcrime.securesms.collie.criteria.CollieCriteriaJson
import org.thoughtcrime.securesms.collie.criteria.CriteriaDomain
import org.thoughtcrime.securesms.collie.criteria.CriteriaIssueCode
import org.thoughtcrime.securesms.collie.criteria.CriteriaValidator
import org.thoughtcrime.securesms.components.settings.app.chats.folders.ChatFolderId
import org.thoughtcrime.securesms.components.settings.app.chats.folders.ChatFolderRecord
import org.thoughtcrime.securesms.components.settings.app.chats.folders.CollieCatchAllConfig
import org.thoughtcrime.securesms.components.settings.app.chats.folders.CollieChatFolderEvaluator
import org.thoughtcrime.securesms.components.settings.app.chats.folders.CollieChatFolderRulesStore
import org.thoughtcrime.securesms.components.settings.app.chats.folders.CollieChatFolderRulesStore.FolderRules
import org.thoughtcrime.securesms.components.settings.app.chats.folders.CollieGroupSizeRule
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.CollieChatFolderValues

internal object PortableFolders {
  const val KEY = CollieChatFolderValues.OVERLAY
  private val json = Json { encodeDefaults = true }

  fun capture(target: MutableMap<String, String>) {
    val overlay = CollieChatFolderRulesStore.overlay()
    // The All tab can be regenerated with a new UUID. Its behavior is a global choice.
    target[KEY] = json.encodeToString(CollieCatchAllConfig.serializer(), overlay.catchAll)
    for (folder in SignalDatabase.chatFolders.getCurrentChatFolders()) {
      if (folder.folderType == ChatFolderRecord.FolderType.ALL) continue
      val id = folder.chatFolderId.toString()
      val rules = overlay.folders[id] ?: continue
      val criteria = CollieChatFolderRulesStore.criteria(folder.chatFolderId)?.let(CollieCriteriaJson::toJson)
      if (rules.groupSizeRule != null || criteria != null) {
        target["$KEY/$id"] = json.encodeToString(FolderRules.serializer(), FolderRules(rules.groupSizeRule, criteria))
      }
    }
  }

  fun validate(identity: String?, value: String): String? {
    if (identity == null) {
      val config = json.decodeFromString(CollieCatchAllConfig.serializer(), value)
      val name = CollieCatchAllConfig.capCatchAllName(config.customName.trim())
      return json.encodeToString(CollieCatchAllConfig.serializer(), config.copy(customName = name))
    }
    if (SignalDatabase.chatFolders.getCurrentChatFolders().none { it.folderType != ChatFolderRecord.FolderType.ALL && it.chatFolderId.toString() == identity }) return null
    return normalizeRules(value)
  }

  internal fun normalizeRules(value: String): String {
    val rules = json.decodeFromString(FolderRules.serializer(), value)
    val size = rules.groupSizeRule?.let {
      require(CollieGroupSizeRule.validate(it.minMembers, it.maxMembers) == null)
      CollieGroupSizeRule.of(it.minMembers, it.maxMembers)
    }
    val criteria = rules.criteria?.let {
      require(CollieFlags.criteriaRuleBuilder)
      // Explicit include/exclude IDs are local thread IDs. The synced folder supplies them.
      val spec = CollieChatFolderEvaluator.stripExceptions(CollieCriteriaJson.parse(it))
      require(spec.domain == CriteriaDomain.CHAT)
      require(CriteriaValidator.validate(spec).all { issue -> issue.code == CriteriaIssueCode.NO_MATCH_GROUPS })
      CollieCriteriaJson.toJson(spec)
    }
    require(size != null || criteria != null)
    return json.encodeToString(FolderRules.serializer(), FolderRules(size, criteria))
  }

  fun apply(identity: String?, value: String) {
    if (identity == null) {
      CollieChatFolderRulesStore.setCatchAll(json.decodeFromString(CollieCatchAllConfig.serializer(), value))
    } else {
      val rules = json.decodeFromString(FolderRules.serializer(), value)
      CollieChatFolderRulesStore.setFolderRules(ChatFolderId.from(identity), rules.groupSizeRule, rules.criteria?.let(CollieCriteriaJson::parse))
    }
  }
}
