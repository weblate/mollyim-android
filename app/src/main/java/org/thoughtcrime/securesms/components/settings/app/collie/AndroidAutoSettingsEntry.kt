/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.collie

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.signal.appsettings.collie.AndroidAutoConnectionStatus
import org.signal.appsettings.collie.AndroidAutoSettingsScreen
import org.signal.appsettings.collie.AndroidAutoSettingsState
import org.signal.appsettings.collie.AndroidAutoVisibilityChoice
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.AppSettingsRoute
import org.signal.appsettings.routes.navigateBack
import org.signal.appsettings.routes.navigateTo
import org.signal.core.util.concurrent.SignalExecutors
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.connected.CarProjectionDetector
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceExposureMode
import org.thoughtcrime.securesms.notifications.connected.ProjectionState
import org.thoughtcrime.securesms.util.CommunicationActions
import org.thoughtcrime.securesms.util.ConversationUtil

private const val GOOGLE_VOICE_ACTIVITY_CONTROLS_URL = "https://support.google.com/accounts/answer/6030020"

@Composable
fun AndroidAutoSettingsEntry(parentEventEmitter: (AppSettingsNavigationEvent) -> Unit) {
  val context = LocalContext.current

  fun buildState(status: AndroidAutoConnectionStatus): AndroidAutoSettingsState {
    val store = SignalStore.androidAuto
    val consented = store.accountDisclosureConsent
    val linked = SignalStore.account.isMultiDevice
    return AndroidAutoSettingsState(
      connectionStatus = status,
      visibilityChoice = if (consented) store.connectedMode.toUiChoice() else AndroidAutoVisibilityChoice.HIDE_DETAILS,
      accountDisclosureConsent = consented,
      hasLinkedDevices = linked,
      allowVoiceReplies = store.voiceRepliesAllowed(linked),
      excludeDisappearing = store.excludeDisappearing,
      excludeViewOnce = store.excludeViewOnce,
      excludeArchived = store.excludeArchived,
      excludeMessageRequests = store.excludeMessageRequests,
      alwaysWithholdExcluded = store.alwaysWithholdExcluded,
      suppressWatchBridgingForExcluded = store.suppressWatchBridgingForExcluded,
      showCallSettingsButton = CollieFlags.callSafety
    )
  }

  val projection by CarProjectionDetector.state.collectAsStateWithLifecycle()
  val connectionStatus = projection.toUiStatus()
  var state by remember(connectionStatus) { mutableStateOf(buildState(connectionStatus)) }

  LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { state = buildState(connectionStatus) }

  LaunchedEffect(Unit) {
    withContext(Dispatchers.IO) {
      CarProjectionDetector.ensureObserving(context)
      CarProjectionDetector.queryState(context)
    }
  }

  fun refreshNotificationsAndShortcuts(refreshShortcuts: Boolean = false) {
    val appContext = context.applicationContext
    SignalExecutors.BOUNDED.execute {
      AppDependencies.messageNotifier.updateNotification(appContext)
      if (refreshShortcuts) {
        ConversationUtil.refreshRecipientShortcuts()
      }
    }
  }

  AndroidAutoSettingsScreen(
    state = state,
    onVisibilitySelected = { choice, consented ->
      SignalStore.androidAuto.setDisclosure(choice.toStorageMode(), consented)
      state = buildState(connectionStatus)
      refreshNotificationsAndShortcuts()
    },
    onAllowVoiceRepliesChanged = { allowed ->
      SignalStore.androidAuto.setVoiceReplies(allowed, linkedWarningShown = state.hasLinkedDevices)
      state = buildState(connectionStatus)
      refreshNotificationsAndShortcuts()
    },
    onExcludeDisappearingChanged = { excluded ->
      SignalStore.androidAuto.excludeDisappearing = excluded
      state = buildState(connectionStatus)
      refreshNotificationsAndShortcuts(refreshShortcuts = true)
    },
    onExcludeViewOnceChanged = { excluded ->
      SignalStore.androidAuto.excludeViewOnce = excluded
      state = buildState(connectionStatus)
      refreshNotificationsAndShortcuts()
    },
    onExcludeArchivedChanged = { excluded ->
      SignalStore.androidAuto.excludeArchived = excluded
      state = buildState(connectionStatus)
      refreshNotificationsAndShortcuts(refreshShortcuts = true)
    },
    onExcludeMessageRequestsChanged = { excluded ->
      SignalStore.androidAuto.excludeMessageRequests = excluded
      state = buildState(connectionStatus)
      refreshNotificationsAndShortcuts(refreshShortcuts = true)
    },
    onAlwaysWithholdChanged = { always ->
      SignalStore.androidAuto.alwaysWithholdExcluded = always
      state = buildState(connectionStatus)
      refreshNotificationsAndShortcuts()
    },
    onSuppressWatchBridgingChanged = { suppress ->
      SignalStore.androidAuto.suppressWatchBridgingForExcluded = suppress
      state = buildState(connectionStatus)
      refreshNotificationsAndShortcuts()
    },
    onOpenVoiceActivityControls = {
      CommunicationActions.openBrowserLink(context, GOOGLE_VOICE_ACTIVITY_CONTROLS_URL)
    },
    onOpenCallSettings = {
      parentEventEmitter.navigateTo(AppSettingsRoute.CollieCalls)
    },
    onBack = { parentEventEmitter.navigateBack() }
  )
}

private fun ConnectedDeviceExposureMode.toUiChoice(): AndroidAutoVisibilityChoice {
  return when (this) {
    ConnectedDeviceExposureMode.HIDE_DETAILS -> AndroidAutoVisibilityChoice.HIDE_DETAILS
    ConnectedDeviceExposureMode.SENDER_ONLY -> AndroidAutoVisibilityChoice.SENDER_ONLY
    ConnectedDeviceExposureMode.NAME_AND_MESSAGE -> AndroidAutoVisibilityChoice.NAME_AND_MESSAGE
  }
}

private fun AndroidAutoVisibilityChoice.toStorageMode(): ConnectedDeviceExposureMode {
  return when (this) {
    AndroidAutoVisibilityChoice.HIDE_DETAILS -> ConnectedDeviceExposureMode.HIDE_DETAILS
    AndroidAutoVisibilityChoice.SENDER_ONLY -> ConnectedDeviceExposureMode.SENDER_ONLY
    AndroidAutoVisibilityChoice.NAME_AND_MESSAGE -> ConnectedDeviceExposureMode.NAME_AND_MESSAGE
  }
}

private fun ProjectionState.toUiStatus(): AndroidAutoConnectionStatus {
  return when (this) {
    ProjectionState.CONNECTED -> AndroidAutoConnectionStatus.CONNECTED
    ProjectionState.DISCONNECTED -> AndroidAutoConnectionStatus.DISCONNECTED
    ProjectionState.UNAVAILABLE -> AndroidAutoConnectionStatus.UNAVAILABLE
    ProjectionState.INDETERMINATE -> AndroidAutoConnectionStatus.INDETERMINATE
  }
}
