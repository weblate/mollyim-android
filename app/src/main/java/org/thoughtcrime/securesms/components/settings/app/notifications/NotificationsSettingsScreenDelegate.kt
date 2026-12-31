/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.android.gms.common.ConnectionResult
import kotlinx.coroutines.flow.first
import org.signal.appsettings.notifications.CallNotificationsState as SharedCallNotificationsState
import org.signal.appsettings.notifications.DeviceState as SharedDeviceState
import org.signal.appsettings.notifications.MessageNotificationsState as SharedMessageNotificationsState
import org.signal.appsettings.notifications.NotificationsSettingsEvent
import org.signal.appsettings.notifications.NotificationsSettingsScreen as SharedNotificationsSettingsScreen
import org.signal.appsettings.notifications.NotificationsSettingsState as SharedNotificationsSettingsState
import org.signal.appsettings.notifications.SoundSummary
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Texts
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.app.notifications.reactions.ReactionSettingsRow
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.gcm.FcmUtil
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod

@Composable
internal fun DelegatedNotificationsSettingsScreen(
  state: NotificationsSettingsState,
  callbacks: NotificationsSettingsCallbacks,
  deviceState: DeviceState,
  focusPushNotifications: Boolean
) {
  val ringtoneSummary by callbacks.rememberRingtoneSummary(state.callNotificationsState.ringtone)
  val messageSoundSummary = if (deviceState.apiLevel < 30) callbacks.rememberRingtoneSummary(state.messageNotificationsState.sound) else null
  var showDialog by remember { mutableStateOf(false) }
  var hasFocusedPushNotifications by rememberSaveable { mutableStateOf(false) }

  val errorCode = state.playServicesErrorCode
  val hasPlayServicesError = errorCode != null && errorCode != ConnectionResult.SUCCESS
  val listState = rememberLazyListState(initialFirstVisibleItemIndex = if (hasPlayServicesError) 99 else 0)

  LaunchedEffect(errorCode) {
    if (hasPlayServicesError) {
      callbacks.onPlayServicesError(errorCode)
    }
  }

  LaunchedEffect(focusPushNotifications, state.isLinkedDevice) {
    if (focusPushNotifications && !hasFocusedPushNotifications) {
      val itemCount = snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
      hasFocusedPushNotifications = true
      listState.scrollToItem((itemCount - 4).coerceAtLeast(0))
    }
  }

  val sharedState = SharedNotificationsSettingsState(
    messageNotificationsState = SharedMessageNotificationsState(
      notificationsEnabled = state.messageNotificationsState.notificationsEnabled,
      canEnableNotifications = state.messageNotificationsState.canEnableNotifications,
      sound = messageSoundSummary?.value?.let { SoundSummary.Named(it) } ?: SoundSummary.Default,
      vibrateEnabled = state.messageNotificationsState.vibrateEnabled,
      ledColor = state.messageNotificationsState.ledColor,
      ledBlink = state.messageNotificationsState.ledBlink,
      inChatSoundsEnabled = state.messageNotificationsState.inChatSoundsEnabled,
      repeatAlerts = state.messageNotificationsState.repeatAlerts,
      messagePrivacy = state.messageNotificationsState.messagePrivacy,
      priority = state.messageNotificationsState.priority,
      troubleshootNotifications = deviceState.apiLevel >= 23 && state.messageNotificationsState.troubleshootReason != null,
      reactionNotificationEnabled = state.messageNotificationsState.reactionNotificationEnabled,
      unreadReminderEnabled = state.messageNotificationsState.unreadReminderEnabled,
      allowCallsWhileMuted = state.messageNotificationsState.allowCallsWhileMuted,
      allowMentionsWhileMuted = state.messageNotificationsState.allowMentionsWhileMuted,
      allowRepliesWhileMuted = state.messageNotificationsState.allowRepliesWhileMuted
    ),
    callNotificationsState = SharedCallNotificationsState(
      notificationsEnabled = state.callNotificationsState.notificationsEnabled,
      canEnableNotifications = state.callNotificationsState.canEnableNotifications,
      ringtone = SoundSummary.Named(ringtoneSummary),
      vibrateEnabled = state.callNotificationsState.vibrateEnabled
    ),
    notifyWhenContactJoinsSignal = state.notifyWhenContactJoinsSignal,
    deviceState = SharedDeviceState(
      apiLevel = deviceState.apiLevel,
      supportsNotificationChannels = deviceState.supportsNotificationChannels
    ),
    dialog = if (showDialog) SharedNotificationsSettingsState.Dialog.ConfirmReset else SharedNotificationsSettingsState.Dialog.None
  )

  SharedNotificationsSettingsScreen(
    state = sharedState,
    onEvent = { event ->
      when (event) {
        NotificationsSettingsEvent.ScreenResumed -> Unit
        NotificationsSettingsEvent.NavigateBackClicked -> callbacks.onNavigationClick()
        NotificationsSettingsEvent.TurnOnNotificationsClicked -> callbacks.onTurnOnNotificationsActionClick()
        is NotificationsSettingsEvent.MessageNotificationsToggled -> callbacks.setMessageNotificationsEnabled(event.enabled)
        is NotificationsSettingsEvent.MessagePrivacySelected -> callbacks.setMessageNotificationPrivacy(event.value)
        NotificationsSettingsEvent.WhileMutedClicked -> callbacks.onMutedClicked()
        is NotificationsSettingsEvent.ReactionNotificationsToggled -> callbacks.setReactionNotificationEnabled(event.enabled)
        is NotificationsSettingsEvent.UnreadRemindersToggled -> callbacks.setUnreadReminderEnabled(event.enabled)
        is NotificationsSettingsEvent.ContactJoinsSignalToggled -> callbacks.setNotifyWhenContactJoinsSignal(event.enabled)
        is NotificationsSettingsEvent.RepeatAlertsSelected -> callbacks.setMessageRepeatAlerts(event.value)
        NotificationsSettingsEvent.CustomizeClicked -> callbacks.onCustomizeClick()
        NotificationsSettingsEvent.MessageSoundClicked -> callbacks.launchMessageSoundSelectionIntent()
        is NotificationsSettingsEvent.MessageSoundPicked -> Unit
        is NotificationsSettingsEvent.MessageVibrateToggled -> callbacks.setMessageNotificationVibration(event.enabled)
        is NotificationsSettingsEvent.LedColorSelected -> callbacks.setMessasgeNotificationLedColor(event.value)
        is NotificationsSettingsEvent.LedBlinkSelected -> callbacks.setMessasgeNotificationLedBlink(event.value)
        is NotificationsSettingsEvent.InChatSoundsToggled -> callbacks.setMessageNotificationInChatSoundsEnabled(event.enabled)
        NotificationsSettingsEvent.TroubleshootClicked -> callbacks.onTroubleshootNotificationsClick()
        NotificationsSettingsEvent.PriorityClicked -> callbacks.launchNotificationPriorityIntent()
        is NotificationsSettingsEvent.PrioritySelected -> callbacks.setMessageNotificationPriority(event.value)
        is NotificationsSettingsEvent.CallNotificationsToggled -> callbacks.setCallNotificationsEnabled(event.enabled)
        NotificationsSettingsEvent.CallRingtoneClicked -> callbacks.launchCallsSoundSelectionIntent()
        is NotificationsSettingsEvent.CallRingtonePicked -> Unit
        is NotificationsSettingsEvent.CallVibrateToggled -> callbacks.setCallVibrateEnabled(event.enabled)
        NotificationsSettingsEvent.SoundPickerUnavailable -> Unit
        NotificationsSettingsEvent.NotificationProfilesClicked -> callbacks.onNavigationProfilesClick()
        NotificationsSettingsEvent.ResetClicked -> showDialog = true
        NotificationsSettingsEvent.ResetConfirmed -> {
          showDialog = false
          callbacks.onReset()
        }
        NotificationsSettingsEvent.DialogDismissed -> showDialog = false
        NotificationsSettingsEvent.SnackbarDismissed -> Unit
      }
    },
    listState = listState,
    contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
    privacyContent = {
      notificationPrivacyItems(state.messageNotificationsState, callbacks)
    },
    reactionRowContent = if (CollieFlags.reactionNotificationRules) {
      { ReactionSettingsRow(state.messageNotificationsState, callbacks::onReactionNotificationsClicked) }
    } else {
      null
    },
    beforeResetContent = {
      notifyWhileLockedItems(state, callbacks)
    },
    afterResetContent = {
      pushNotificationsItems(state, callbacks, focusPushNotifications)
    }
  )
}

private fun LazyListScope.notifyWhileLockedItems(
  state: NotificationsSettingsState,
  callbacks: NotificationsSettingsCallbacks
) {
  item {
    Texts.SectionHeader(stringResource(R.string.NotificationsSettingsFragment__notify_when))
  }

  item {
    Rows.ToggleRow(
      text = stringResource(R.string.NotificationsSettingsFragment__new_activity_while_locked),
      label = stringResource(R.string.NotificationsSettingsFragment__receive_notifications_for_messages_or_missed_calls_when_the_app_is_locked),
      checked = state.notifyWhileLocked,
      onCheckChanged = { enabled ->
        callbacks.setNotifyNewActivityWhileLocked(enabled, state.canEnableNotifyWhileLocked)
      }
    )
  }
}

private fun LazyListScope.pushNotificationsItems(
  state: NotificationsSettingsState,
  callbacks: NotificationsSettingsCallbacks,
  focusPushNotifications: Boolean
) {
  item {
    Dividers.Default()
  }

  item(key = "push-notifications") {
    if (focusPushNotifications) {
      Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
      ) {
        Column {
          Text(
            text = stringResource(R.string.CollieSetup__delivery_title),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 4.dp)
              .semantics { liveRegion = LiveRegionMode.Polite }
          )
          Text(
            text = stringResource(R.string.NotificationsSettingsFragment__push_notifications),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() }
          )
          Text(
            text = stringResource(R.string.CollieSetup__delivery_settings_hint),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp)
          )
        }
      }
    } else {
      Texts.SectionHeader(
        text = stringResource(R.string.NotificationsSettingsFragment__push_notifications),
        modifier = Modifier.semantics { heading() }
      )
    }
  }

  item {
    Rows.TextRow(
      text = {
        Text(
          text = stringResource(R.string.NotificationsSettingsFragment__select_your_preferred_service_for_push_notifications),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    )
  }

  val notificationMethods = availableNotificationMethods(state.isLinkedDevice, FcmUtil.isSupported())

  val showAlertIcon = when (state.preferredNotificationMethod) {
    NotificationDeliveryMethod.FCM -> !state.canReceiveFcm
    NotificationDeliveryMethod.WEBSOCKET -> false
    NotificationDeliveryMethod.UNIFIEDPUSH -> !state.canReceiveUnifiedPush
  }

  item {
    Rows.RadioListRow(
      text = stringResource(R.string.NotificationsSettingsFragment__delivery_service),
      labels = notificationMethods.map { method -> stringResource(method.stringId) }.toTypedArray(),
      values = notificationMethods.map { method -> method.serialize() }.toTypedArray(),
      selectedValue = state.preferredNotificationMethod.name,
      trailingIcon = if (showAlertIcon) {
        {
          Icon(
            painter = painterResource(android.R.drawable.ic_dialog_alert),
            contentDescription = stringResource(R.string.notification_delivery_service_unavailable),
            tint = colorResource(R.color.signal_alert_primary)
          )
        }
      } else {
        null
      },
      onSelected = { selected ->
        callbacks.onNotificationMethodChanged(
          state.preferredNotificationMethod to NotificationDeliveryMethod.deserialize(selected),
          state.relayDisclosure,
        )
      },
    )
  }

  item {
    Rows.TextRow(
      text = stringResource(R.string.NotificationsSettingsFragment__configure_unifiedpush),
      enabled = state.preferredNotificationMethod == NotificationDeliveryMethod.UNIFIEDPUSH,
      onClick = callbacks::onNavigationUnifiedPushSettings
    )
  }
}

internal fun availableNotificationMethods(isLinkedDevice: Boolean, isFcmSupported: Boolean): List<NotificationDeliveryMethod> =
  NotificationDeliveryMethod.entries.filter { method ->
    when (method) {
      NotificationDeliveryMethod.FCM -> isFcmSupported
      NotificationDeliveryMethod.WEBSOCKET -> true
      NotificationDeliveryMethod.UNIFIEDPUSH -> true
    }
  }
