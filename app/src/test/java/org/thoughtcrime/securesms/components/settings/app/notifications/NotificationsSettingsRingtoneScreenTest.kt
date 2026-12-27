/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications

import android.app.Application
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.ui.CoreUiDependenciesRule
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod
import java.util.concurrent.ConcurrentLinkedQueue
import org.signal.appsettings.R as AppSettingsR

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NotificationsSettingsRingtoneScreenTest {

  @get:Rule
  val compose = createComposeRule()

  @get:Rule
  val coreUiDependencies = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  private val context: Application = ApplicationProvider.getApplicationContext()

  private val call = Settings.System.DEFAULT_RINGTONE_URI
  private val message = Settings.System.DEFAULT_NOTIFICATION_URI
  private val lookups = ConcurrentLinkedQueue<Uri>()
  private val owner = object : LifecycleOwner {
    override val lifecycle = LifecycleRegistry(this)
  }

  private val callbacks = object : NotificationsSettingsCallbacks {
    override fun getRingtoneSummary(uri: Uri): String {
      check(Thread.currentThread() !== Looper.getMainLooper().thread)
      lookups.add(uri)
      return if (uri == message) "Note" else "Ringtone ${lookups.size}"
    }
  }

  @Test
  fun `scrolling past the call row in both directions reuses its title and skips hidden message sound`() {
    show(apiLevel = 35)
    compose.waitUntil { lookups.isNotEmpty() }
    scrollTo(AppSettingsR.string.preferences_notifications__ringtone)
    awaitLabel("Ringtone 1")
    scrollTo(R.string.NotificationsSettingsFragment__configure_unifiedpush)
    scrollTo(AppSettingsR.string.preferences__enable_notifications)
    scrollTo(AppSettingsR.string.preferences_notifications__ringtone)
    compose.onNodeWithText("Ringtone 1").assertIsDisplayed()
    assertEquals(listOf(call), lookups.toList())
  }

  @Test
  fun `legacy message sound resolves off main and a silent call skips lookup`() {
    show(apiLevel = 29, ringtone = Uri.EMPTY)
    scrollTo(AppSettingsR.string.preferences__sound)
    awaitLabel("Note")
    scrollTo(AppSettingsR.string.preferences_notifications__ringtone)
    compose.onNodeWithText(context.getString(R.string.preferences__silent)).assertIsDisplayed()
    scrollTo(AppSettingsR.string.preferences__sound)
    compose.onNodeWithText("Note").assertIsDisplayed()
    assertEquals(listOf(message), lookups.toList())
  }

  @Test
  fun `resume refreshes the default title and selection changes replace it without collapsing the row`() {
    val selected = show(apiLevel = 35, initialState = Lifecycle.State.STARTED)
    val ringtone = AppSettingsR.string.preferences_notifications__ringtone
    scrollTo(ringtone)
    val row = compose.onNodeWithText(context.getString(ringtone))
    fun rowHeight() = row.getUnclippedBoundsInRoot().let { it.bottom - it.top }
    val loadingHeight = rowHeight()

    compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
    awaitLabel("Ringtone 1")
    assertEquals(loadingHeight, rowHeight())

    compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
    compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
    awaitLabel("Ringtone 2")

    val custom = Uri.parse("content://media/internal/audio/media/42")
    compose.runOnIdle { selected.value = custom }
    awaitLabel("Ringtone 3")
    compose.runOnIdle { selected.value = Uri.EMPTY }
    compose.onNodeWithText(context.getString(R.string.preferences__silent)).assertIsDisplayed()
    assertEquals(listOf(call, call, custom), lookups.toList())
  }

  private fun show(apiLevel: Int, ringtone: Uri = call, initialState: Lifecycle.State = Lifecycle.State.RESUMED): MutableState<Uri> {
    val selected = mutableStateOf(ringtone)
    compose.runOnIdle { owner.lifecycle.currentState = initialState }
    compose.setContent {
      CompositionLocalProvider(LocalLifecycleOwner provides owner) {
        SignalTheme {
          Box(Modifier.width(360.dp).height(420.dp)) {
            NotificationsSettingsScreen(buildState(selected.value), callbacks, DeviceState(apiLevel, true))
          }
        }
      }
    }
    return selected
  }

  private fun awaitLabel(label: String) {
    compose.waitUntil { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithText(label).assertIsDisplayed()
  }

  private fun scrollTo(resId: Int) {
    compose.onNode(hasScrollAction()).performScrollToNode(hasText(context.getString(resId)))
  }

  private fun buildState(callRingtone: Uri) = NotificationsSettingsState(
    messageNotificationsState = MessageNotificationsState(
      notificationsEnabled = true,
      canEnableNotifications = true,
      sound = message,
      vibrateEnabled = true,
      ledColor = "blue",
      ledBlink = "",
      inChatSoundsEnabled = true,
      repeatAlerts = 1,
      messagePrivacy = "",
      priority = 1,
      troubleshootReason = null,
      reactionNotificationEnabled = true,
      unreadReminderEnabled = true,
      allowCallsWhileMuted = false,
      allowMentionsWhileMuted = false,
      allowRepliesWhileMuted = false,
    ),
    callNotificationsState = CallNotificationsState(
      notificationsEnabled = true,
      canEnableNotifications = true,
      ringtone = callRingtone,
      vibrateEnabled = true,
    ),
    notifyWhileLocked = false,
    canEnableNotifyWhileLocked = true,
    isLinkedDevice = false,
    preferredNotificationMethod = NotificationDeliveryMethod.WEBSOCKET,
    playServicesErrorCode = null,
    canReceiveFcm = true,
    canReceiveUnifiedPush = true,
    notifyWhenContactJoinsSignal = true,
  )
}
