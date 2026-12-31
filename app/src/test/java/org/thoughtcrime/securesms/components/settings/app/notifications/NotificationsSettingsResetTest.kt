/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.preferences.widgets.NotificationPrivacyPreference
import org.thoughtcrime.securesms.testutil.SignalStoreRule

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class NotificationsSettingsResetTest {

  @get:Rule
  val store = SignalStoreRule()

  @Test
  fun `reset hides sender and message without confirming a preview choice`() {
    val settings = SignalStore.settings
    val defaultPrivacy = settings.messageNotificationsPrivacy
    assertEquals("none", defaultPrivacy.toString())
    SignalStore.collieSetup.notificationPrivacyChosen = false
    settings.messageNotificationsPrivacy = NotificationPrivacyPreference("contact")
    assertEquals("contact", settings.messageNotificationsPrivacy.toString())

    // Run the real global reset without touching Android channels, per-chat data or sync.
    val viewModel = mockk<NotificationsSettingsViewModel>(relaxUnitFun = true)
    every { viewModel.resetSettings() } answers { callOriginal() }
    mockkStatic(ViewModel::viewModelScope) {
      every { viewModel.viewModelScope } returns CoroutineScope(Job().apply { cancel() })
      viewModel.resetSettings()
    }

    assertEquals(defaultPrivacy, settings.messageNotificationsPrivacy)
    assertFalse(SignalStore.collieSetup.notificationPrivacyChosen)
  }
}
