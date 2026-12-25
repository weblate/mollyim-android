/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.settings

import android.content.Context
import androidx.annotation.WorkerThread
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.theme.CustomThemeColor
import org.thoughtcrime.securesms.conversation.colors.ChatColors
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.CollieReactionNotificationValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.profiles.NotificationProfileId
import org.thoughtcrime.securesms.notifications.reactions.ChatReactionOverride
import org.thoughtcrime.securesms.notifications.reactions.ProfileReactionOverride
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationRulesCodec
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationStore
import org.thoughtcrime.securesms.service.LocalBackupListener
import org.thoughtcrime.securesms.util.DynamicTheme
import org.thoughtcrime.securesms.util.ThemePalettes
import java.util.concurrent.TimeUnit

/** The unsuffixed key holds the global choice. Scoped choices never use local database IDs. */
object PortableSettings {
  private const val PALETTE = "collie_appearance.pref_theme_palette"
  private const val PURE_BLACK = "collie_appearance.pref_pure_black"
  private const val SYSTEM_COLOR = "collie.chat_colors.system"
  private const val PREVIEWS = "settings.web_link_preview_images"
  private const val BLOCK_UNKNOWN = "pref_block_unknown"
  private const val PIN_GUARD = "pin.recovery_pin_guard_enabled"
  private const val INTERVAL = "pref_backup_interval"
  private const val MAX_FILES = "pref_backup_max_files"
  private const val REPLY = "settings.swipeToReplyTowardStart"
  private const val ARCHIVE = "collie.settings.swipeToArchive"
  private const val TIMER = "settings.storage.expire_timer_notices"
  private const val REDACT_NOTIFICATION_MENTIONS = "collie.notifications.redact_mentions_in_message_only"
  private const val MUSIC = "voice_note_recording.keep_music_playing"
  private const val FILTERS = "settings.text_filters"
  private const val REACTION_RULES = CollieReactionNotificationValues.RULES
  private const val REACTION_PER_CHAT = CollieReactionNotificationValues.PER_CHAT
  private const val REACTION_PER_PROFILE = CollieReactionNotificationValues.PER_PROFILE

  @WorkerThread
  fun capture(context: Context): Map<String, String> = buildMap {
    put(PALETTE, ThemePalettes.selectedId(context))
    put(PURE_BLACK, ThemePalettes.isPureBlackEnabled(context).toString())
    put(PREVIEWS, SignalStore.settings.isWebLinkPreviewImagesEnabled.toString())
    put(BLOCK_UNKNOWN, SignalStore.molly.blockUnknownEnabled.toString())
    put(PIN_GUARD, SignalStore.pin.recoveryPinGuardEnabled.toString())
    put(INTERVAL, SignalStore.molly.backupInterval.toString())
    put(MAX_FILES, SignalStore.molly.backupMaxFiles.toString())
    if (CollieFlags.configurableReplySwipe) put(REPLY, SignalStore.settings.swipeToReplyTowardStart.toString())
    if (CollieFlags.disableSwipeToArchive) put(ARCHIVE, SignalStore.settings.swipeToArchive.toString())
    if (CollieFlags.eventRetention) put(TIMER, SignalStore.settings.expireTimerNotices.toString())
    if (CollieFlags.notificationMessageOnly) put(REDACT_NOTIFICATION_MENTIONS, SignalStore.settings.redactNotificationMentions.toString())
    if (CollieFlags.voiceNoteAudioFocus) put(MUSIC, SignalStore.voiceNoteRecording.keepMusicPlayingWhileRecording.toString())
    if (CollieFlags.textFilters) put(FILTERS, SignalStore.settings.globalTextFilters)
    // Only the System override belongs here. The stock V2 ChatStyle carries the readable preset.
    if (CollieFlags.systemChatColor && SignalStore.chatColors.chatColors?.id == ChatColors.Id.System) put(SYSTEM_COLOR, "true")
    if (CollieFlags.textFilters || CollieFlags.systemChatColor) {
      StableRecipientKeys.forEachRecipient { id, systemColor ->
        val filters = if (CollieFlags.textFilters) SignalStore.settings.getChatTextFilters(id) else ""
        if (filters.isEmpty() && !systemColor) return@forEachRecipient
        val identity = StableRecipientKeys.key(RecipientId.from(id)) ?: return@forEachRecipient
        if (filters.isNotEmpty()) put("$FILTERS/$identity", filters)
        if (CollieFlags.systemChatColor && systemColor) put("$SYSTEM_COLOR/$identity", "true")
      }
    }
    if (CollieFlags.smartChatTabs) PortableFolders.capture(this)
    if (CollieFlags.reactionNotificationRules) {
      SignalStore.collieReactionNotifications.rulesJson?.let { put(REACTION_RULES, it) }
      ReactionNotificationStore.getAllChatOverrides().forEach { (id, override) ->
        val identity = StableRecipientKeys.key(RecipientId.from(id)) ?: return@forEach
        put("$REACTION_PER_CHAT/$identity", override.wireName)
      }
      ReactionNotificationStore.getAllProfileOverrides().forEach { (profileId, override) ->
        put("$REACTION_PER_PROFILE/$profileId", override.wireName)
      }
    }
    PortableGroups.capture(this)
  }

  @WorkerThread
  fun validate(context: Context, key: String, value: String): String? {
    val name = key.substringBefore('/')
    val identity = if (name == key) null else key.substringAfter('/')
    if (identity != null && identity.isBlank()) return null
    return try {
      when (name) {
        SYSTEM_COLOR -> value.takeIf { CollieFlags.systemChatColor && it == "true" && knownChat(identity) }
        FILTERS -> value.takeIf { CollieFlags.textFilters && knownChat(identity) }
        PortableFolders.KEY -> if (CollieFlags.smartChatTabs) PortableFolders.validate(identity, value) else null
        REACTION_RULES -> if (CollieFlags.reactionNotificationRules && identity == null) {
          ReactionNotificationRulesCodec.encodeRules(ReactionNotificationRulesCodec.decodeRulesStrict(value))
        } else {
          null
        }
        REACTION_PER_CHAT -> value.takeIf {
          CollieFlags.reactionNotificationRules &&
            identity != null &&
            knownChat(identity) &&
            ChatReactionOverride.fromWireName(it) != null
        }
        REACTION_PER_PROFILE -> value.takeIf {
          CollieFlags.reactionNotificationRules &&
            identity != null &&
            runCatching { NotificationProfileId.from(identity) }.isSuccess &&
            ProfileReactionOverride.fromWireName(it) != null
        }
        PortableGroups.HUB, PortableGroups.ADMISSION -> PortableGroups.validate(name, identity, value)
        else -> if (identity == null) validateGlobal(name, value) else null
      }
    } catch (_: IllegalArgumentException) {
      // Invalid enum, malformed JSON or a failed domain invariant skips only this entry.
      null
    }
  }

  private fun knownChat(identity: String?): Boolean = identity == null || StableRecipientKeys.resolve(identity) != null

  private fun validateGlobal(name: String, value: String): String? {
    return when (name) {
      PALETTE -> palette(value, DynamicTheme.isDynamicColorsAvailable())
      INTERVAL -> value.takeIf { it == TimeUnit.DAYS.toMillis(1).toString() || it == TimeUnit.DAYS.toMillis(7).toString() }
      MAX_FILES -> value.toIntOrNull()?.takeIf { it in 1..10 }?.toString()
      PURE_BLACK, PREVIEWS, BLOCK_UNKNOWN, PIN_GUARD -> value.toBooleanStrictOrNull()?.toString()
      REPLY -> value.takeIf { CollieFlags.configurableReplySwipe }?.toBooleanStrictOrNull()?.toString()
      ARCHIVE -> value.takeIf { CollieFlags.disableSwipeToArchive }?.toBooleanStrictOrNull()?.toString()
      TIMER -> value.takeIf { CollieFlags.eventRetention }?.toBooleanStrictOrNull()?.toString()
      REDACT_NOTIFICATION_MENTIONS -> value.takeIf { CollieFlags.notificationMessageOnly }?.toBooleanStrictOrNull()?.toString()
      MUSIC -> value.takeIf { CollieFlags.voiceNoteAudioFocus }?.toBooleanStrictOrNull()?.toString()
      else -> null
    }
  }

  internal fun palette(value: String, dynamicColors: Boolean): String? {
    val seed = CustomThemeColor.fromSelection(value)
    return when {
      seed != null && !CollieFlags.customAppearanceColor -> null
      !dynamicColors && (seed != null || value == ThemePalettes.SYSTEM) -> ThemePalettes.COLLIE
      seed != null -> CustomThemeColor.selection(seed)
      else -> value.takeIf(ThemePalettes::isSelectable)
    }
  }

  /** Revalidate at the point of use, including identities that may have disappeared since preview. */
  @WorkerThread
  fun apply(context: Context, changes: Map<String, String>): Set<String> = buildSet {
    val admissions = mutableMapOf<String, String>()
    for ((key, raw) in changes) {
      val value = validate(context, key, raw) ?: continue
      val name = key.substringBefore('/')
      val identity = if (name == key) null else key.substringAfter('/')
      when (name) {
        PALETTE -> SignalStore.settings.setColorPalette(value)
        PURE_BLACK -> SignalStore.settings.isPureBlackEnabled = value.toBooleanStrict()
        PREVIEWS -> SignalStore.settings.isWebLinkPreviewImagesEnabled = value.toBooleanStrict()
        BLOCK_UNKNOWN -> SignalStore.molly.blockUnknownEnabled = value.toBooleanStrict()
        PIN_GUARD -> SignalStore.pin.recoveryPinGuardEnabled = value.toBooleanStrict()
        INTERVAL -> {
          SignalStore.molly.backupInterval = value.toLong()
          LocalBackupListener.setNextBackupTimeToIntervalFromNow(context)
          LocalBackupListener.schedule(context)
        }
        MAX_FILES -> SignalStore.molly.backupMaxFiles = value.toInt()
        REPLY -> SignalStore.settings.swipeToReplyTowardStart = value.toBooleanStrict()
        ARCHIVE -> SignalStore.settings.swipeToArchive = value.toBooleanStrict()
        TIMER -> SignalStore.settings.expireTimerNotices = value.toBooleanStrict()
        REDACT_NOTIFICATION_MENTIONS -> SignalStore.settings.redactNotificationMentions = value.toBooleanStrict()
        MUSIC -> SignalStore.voiceNoteRecording.keepMusicPlayingWhileRecording = value.toBooleanStrict()
        FILTERS -> if (identity == null) {
          SignalStore.settings.globalTextFilters = value
        } else {
          // Resolve and write under the writer lock that recipient merges take.
          SignalDatabase.runInTransaction {
            StableRecipientKeys.resolve(identity)?.also { SignalStore.settings.setChatTextFilters(it.toLong(), value) }
          } ?: continue
        }
        SYSTEM_COLOR -> if (identity == null) {
          SignalStore.chatColors.chatColors = ChatColors.system()
        } else {
          SignalDatabase.runInTransaction {
            StableRecipientKeys.resolve(identity)?.also { SignalDatabase.recipients.setColor(it, ChatColors.system()) }
          } ?: continue
        }
        PortableFolders.KEY -> PortableFolders.apply(identity, value)
        REACTION_RULES -> SignalStore.collieReactionNotifications.rulesJson = value
        REACTION_PER_CHAT -> {
          val override = ChatReactionOverride.fromWireName(value) ?: continue
          SignalDatabase.runInTransaction {
            StableRecipientKeys.resolve(requireNotNull(identity))?.also {
              ReactionNotificationStore.setChatOverride(it, override)
            }
          } ?: continue
        }
        REACTION_PER_PROFILE -> {
          val override = ProfileReactionOverride.fromWireName(value) ?: continue
          val profileId = runCatching { NotificationProfileId.from(requireNotNull(identity)) }.getOrNull() ?: continue
          ReactionNotificationStore.setProfileOverride(profileId, override)
        }
        PortableGroups.HUB -> PortableGroups.applyHub(requireNotNull(identity), value)
        PortableGroups.ADMISSION -> {
          admissions[key] = value
          continue
        }
        else -> continue
      }
      add(key)
    }
    if (any { it.substringBefore('/') == SYSTEM_COLOR }) AppDependencies.databaseObserver.notifyChatColorsListeners()
    if (admissions.isNotEmpty()) addAll(PortableGroups.applyAdmission(admissions))
  }
}
