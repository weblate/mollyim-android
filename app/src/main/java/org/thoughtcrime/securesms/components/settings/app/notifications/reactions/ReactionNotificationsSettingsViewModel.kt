/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications.reactions

import android.app.NotificationManager
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.signal.core.util.ServiceUtil
import org.signal.core.util.concurrent.SignalDispatchers
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.reactions.CustomEmojiGroup
import org.thoughtcrime.securesms.notifications.reactions.ReactionDeliveryTier
import org.thoughtcrime.securesms.notifications.reactions.ReactionEmojiClass
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationPreset
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationRules
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.storage.StorageSyncHelper

enum class ChannelStatusSummary {
  BLOCKED,
  SILENT,
  SOUND_AND_VIBRATE,
  SOUND_ONLY,
  VIBRATE_ONLY,
  UNKNOWN
}

data class ReactionNotificationsUiState(
  val masterEnabled: Boolean = true,
  val rules: ReactionNotificationRules = ReactionNotificationRules.STANDARD,
  val supportsNotificationChannels: Boolean = NotificationChannels.supported(),
  val noisyChannelStatus: ChannelStatusSummary = ChannelStatusSummary.UNKNOWN,
  val silentChannelStatus: ChannelStatusSummary = ChannelStatusSummary.UNKNOWN,
  val lastMovedMessage: MovedNotice? = null
) {
  val activePreset: ReactionNotificationPreset
    get() = rules.preset(masterEnabled)

  data class MovedNotice(
    val label: String,
    val destination: ReactionDeliveryTier,
    val id: Long = System.nanoTime()
  )
}

class ReactionNotificationsSettingsViewModel : ViewModel() {

  private val _state = MutableStateFlow(loadState())
  val state: StateFlow<ReactionNotificationsUiState> = _state.asStateFlow()

  fun refresh() {
    _state.update { loadState(previousMoved = it.lastMovedMessage) }
  }

  fun selectPreset(preset: ReactionNotificationPreset) {
    when (preset) {
      ReactionNotificationPreset.OFF -> {
        setMasterEnabled(false)
      }
      ReactionNotificationPreset.STANDARD -> {
        setMasterEnabled(true)
        persistRules(ReactionNotificationRules.STANDARD)
      }
      ReactionNotificationPreset.QUIET_EXCEPT_THUMBS -> {
        setMasterEnabled(true)
        persistRules(ReactionNotificationRules.QUIET_EXCEPT_THUMBS)
      }
      ReactionNotificationPreset.CUSTOM -> {
        setMasterEnabled(true)
      }
    }
  }

  fun setUnassignedTier(tier: ReactionDeliveryTier) {
    val updated = _state.value.rules.copy(unassigned = tier)
    persistRules(updated)
  }

  fun addEmoji(emoji: String, target: ReactionDeliveryTier) {
    val (updated, movedFrom) = _state.value.rules.withEmojiInBucket(emoji, target)
    persistRules(
      updated,
      movedNotice = movedFrom?.let { ReactionNotificationsUiState.MovedNotice(label = emoji, destination = target) }
    )
  }

  fun removeEmoji(emoji: String) {
    persistRules(_state.value.rules.withoutEmoji(emoji))
  }

  fun addClass(emojiClass: ReactionEmojiClass, target: ReactionDeliveryTier, displayLabel: String) {
    val (updated, movedFrom) = _state.value.rules.withClassInBucket(emojiClass, target)
    persistRules(
      updated,
      movedNotice = movedFrom?.let { ReactionNotificationsUiState.MovedNotice(label = displayLabel, destination = target) }
    )
  }

  fun removeClass(emojiClass: ReactionEmojiClass) {
    persistRules(_state.value.rules.withoutClass(emojiClass))
  }

  fun saveCustomGroup(group: CustomEmojiGroup, assignToTier: ReactionDeliveryTier?) {
    val (updated, movedFrom) = _state.value.rules.upsertCustomGroup(group, assignToTier)
    persistRules(
      updated,
      movedNotice = if (movedFrom != null && assignToTier != null) {
        ReactionNotificationsUiState.MovedNotice(label = group.name.trim(), destination = assignToTier)
      } else {
        null
      }
    )
  }

  fun assignCustomGroup(groupId: String, target: ReactionDeliveryTier) {
    val group = _state.value.rules.customGroup(groupId) ?: return
    val (updated, movedFrom) = _state.value.rules.withCustomGroupInBucket(groupId, target)
    persistRules(
      updated,
      movedNotice = movedFrom?.let { ReactionNotificationsUiState.MovedNotice(label = group.name, destination = target) }
    )
  }

  fun unassignCustomGroup(groupId: String) {
    persistRules(_state.value.rules.withoutCustomGroupFromBuckets(groupId))
  }

  fun deleteCustomGroup(groupId: String) {
    persistRules(_state.value.rules.deleteCustomGroup(groupId))
  }

  fun clearMovedNotice() {
    _state.update { it.copy(lastMovedMessage = null) }
  }

  private fun setMasterEnabled(enabled: Boolean) {
    if (SignalStore.settings.reactionNotifications != enabled) {
      SignalStore.settings.reactionNotifications = enabled
      viewModelScope.launch(SignalDispatchers.Default) {
        SignalDatabase.recipients.markNeedsSync(Recipient.self().id)
        StorageSyncHelper.scheduleSyncForDataChange()
      }
    }
    _state.update { it.copy(masterEnabled = enabled) }
  }

  private fun persistRules(
    rules: ReactionNotificationRules,
    movedNotice: ReactionNotificationsUiState.MovedNotice? = null
  ) {
    _state.update { it.copy(rules = rules, lastMovedMessage = movedNotice) }
    viewModelScope.launch(SignalDispatchers.Default) {
      ReactionNotificationStore.setRules(rules)
    }
  }

  private fun loadState(
    previousMoved: ReactionNotificationsUiState.MovedNotice? = null
  ): ReactionNotificationsUiState {
    val supported = NotificationChannels.supported()
    return ReactionNotificationsUiState(
      masterEnabled = SignalStore.settings.reactionNotifications,
      rules = ReactionNotificationStore.getRules(),
      supportsNotificationChannels = supported,
      noisyChannelStatus = if (supported) readChannelStatus(NotificationChannels.REACTIONS) else ChannelStatusSummary.UNKNOWN,
      silentChannelStatus = if (supported) readChannelStatus(NotificationChannels.REACTIONS_SILENT) else ChannelStatusSummary.UNKNOWN,
      lastMovedMessage = previousMoved
    )
  }

  private fun readChannelStatus(channelId: String): ChannelStatusSummary {
    if (!NotificationChannels.supported()) return ChannelStatusSummary.UNKNOWN
    val manager = ServiceUtil.getNotificationManager(AppDependencies.application)
    val channel = manager.getNotificationChannel(channelId) ?: return ChannelStatusSummary.UNKNOWN
    if (channel.importance == NotificationManager.IMPORTANCE_NONE) {
      return ChannelStatusSummary.BLOCKED
    }
    if (channel.importance < NotificationManager.IMPORTANCE_DEFAULT) {
      return ChannelStatusSummary.SILENT
    }
    val hasSound = channel.sound != null && channel.sound != Uri.EMPTY
    val hasVibrate = NotificationChannels.isVibrationEnabled(channel)
    return when {
      hasSound && hasVibrate -> ChannelStatusSummary.SOUND_AND_VIBRATE
      hasSound -> ChannelStatusSummary.SOUND_ONLY
      hasVibrate -> ChannelStatusSummary.VIBRATE_ONLY
      else -> ChannelStatusSummary.SILENT
    }
  }

  class Factory : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      return requireNotNull(modelClass.cast(ReactionNotificationsSettingsViewModel()))
    }
  }
}
