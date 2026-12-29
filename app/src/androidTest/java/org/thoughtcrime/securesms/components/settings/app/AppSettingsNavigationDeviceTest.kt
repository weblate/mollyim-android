/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.components.settings.app

import android.content.ContentValues
import android.app.Activity
import android.graphics.Bitmap
import android.os.Environment
import android.provider.MediaStore
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.Lifecycle
import androidx.navigation.fragment.NavHostFragment
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.account.AccountSettingsTestTags
import org.signal.appsettings.appearance.AppearanceSettingsTestTags
import org.signal.appsettings.collie.CallsSettingsTestTags
import org.signal.appsettings.collie.CollieSettingsTestTags
import org.signal.appsettings.collie.UsbLockMode
import org.signal.appsettings.collie.UsbLockPreset
import org.signal.appsettings.collie.UsbLockSettingsTestTags
import org.signal.appsettings.help.HelpSettingsTestTags
import org.signal.appsettings.home.AppSettingsTestTags
import org.signal.appsettings.privacy.PrivacySettingsTestTags
import org.signal.appsettings.routes.AppSettingsNavigation
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.AppSettingsRoute
import org.signal.appsettings.routes.AppSettingsRouter
import org.signal.core.ui.compose.split.detailEntry
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.ui.isSplitPane
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.R
import org.signal.appsettings.R as AppSettingsR
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.util.SignalE164Util
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.Espresso.pressBackUnconditionally
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.signal.mediaviewer.MediaViewerScreenTestTags
import org.signal.core.models.media.TransformProperties
import org.thoughtcrime.securesms.attachments.UriAttachment
import org.thoughtcrime.securesms.components.settings.conversation.ConversationSettingsActivity
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageTestHelper
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.mediapreview.MediaIntentFactory
import org.thoughtcrime.securesms.mediaviewer.MediaViewerActivity
import org.thoughtcrime.securesms.mms.OutgoingMessage
import androidx.compose.ui.test.assertIsSelected
import org.signal.appsettings.phonenumberprivacy.PhoneNumberPrivacySettingsTestTags
import org.thoughtcrime.securesms.components.settings.app.privacy.pnp.PhoneNumberPrivacySettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import org.signal.appsettings.usernameedit.UsernameEditTestTags
import org.signal.core.util.Result
import org.signal.libsignal.usernames.Username
import org.thoughtcrime.securesms.profiles.manage.UsernameState
import org.thoughtcrime.securesms.profiles.manage.username.UsernameEditRepository
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class AppSettingsNavigationDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)
  @get:Rule val compose = createComposeRule()

  @Test
  fun splitPaneHomeSelectionFollowsSectionChange() {
    val router = AppSettingsRouter(SavedStateHandle())
    compose.setContent {
      SignalTheme {
        AppSettingsNavigation(
          router = router,
          onClose = {},
          home = { selected ->
            Text(if (selected == AppSettingsRoute.ChatsRoute.Chats) "selected chats" else if (selected == AppSettingsRoute.AppearanceRoute.Appearance) "selected appearance" else "no selection")
          },
          defaultDetailRoute = AppSettingsRoute.ChatsRoute.Chats,
          detailEntries = {
            detailEntry<AppSettingsRoute.ChatsRoute.Chats> { Text("Chats detail") }
            detailEntry<AppSettingsRoute.AppearanceRoute.Appearance> { Text("Appearance detail") }
          }
        )
      }
    }
    compose.waitForIdle()
    compose.waitUntil(10_000) { router.selectedRoute.value == AppSettingsRoute.ChatsRoute.Chats }
    compose.onNodeWithText("selected chats").assertIsDisplayed()
    compose.runOnIdle {
      router.onEvent(AppSettingsNavigationEvent.NavigateToScreen(AppSettingsRoute.AppearanceRoute.Appearance, replacesDetail = true))
    }
    compose.waitForIdle()
    compose.waitUntil(10_000) { router.selectedRoute.value == AppSettingsRoute.AppearanceRoute.Appearance }
    compose.onNodeWithText("selected appearance").assertIsDisplayed()
  }

  @Test
  fun settingsHomeOpensAppearanceAndBackMatchesLayout() {
    val context = harness.context
    val intent = AppSettingsActivity.home(context)
    assertEquals(AppSettingsNavigationActivity::class.java.name, intent.component?.className)

    ActivityScenario.launch<AppSettingsNavigationActivity>(intent).use { scenario ->
      awaitNode(AppSettingsTestTags.ROW_APPEARANCE)
      compose.onNodeWithTag(AppSettingsTestTags.ROW_APPEARANCE).assertIsDisplayed()

      val splitPane = AtomicBoolean()
      scenario.onActivity { splitPane.set(it.resources.isSplitPane()) }
      withScreenSecurityTemporarilyDisabled(scenario) {
        captureScreenshot(scenario, "settings-home")
        compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_APPEARANCE))
        compose.onNodeWithTag(AppSettingsTestTags.ROW_APPEARANCE).performClick()
        awaitNode(AppearanceSettingsTestTags.ROW_THEME)
        compose.onNodeWithTag(AppearanceSettingsTestTags.ROW_THEME).assertIsDisplayed()
        captureScreenshot(scenario, "appearance-settings")
      }

      if (splitPane.get()) {
        pressBackUnconditionally()
        compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
      } else {
        pressBack()
        compose.waitUntil(10_000) {
          compose.onAllNodesWithTag(AppearanceSettingsTestTags.ROW_THEME)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
        compose.onNodeWithTag(AppSettingsTestTags.ROW_APPEARANCE).assertIsDisplayed()
      }
    }
  }

  @Test
  fun independentPassphraseLockControlsShowBothTimeouts() {
    val context = harness.context
    val molly = SignalStore.molly
    val originalPassphrase = PlainTextKeyValueStore.passphraseLockEnabled
    val originalScreenOff = molly.passphraseLockTrigger
    val originalScreenOffTimeout = molly.passphraseLockTimeout
    val originalInactivity = molly.appInactivityLockEnabled
    val originalInactivityTimeout = molly.appInactivityLockTimeout
    val instrumentation = InstrumentationRegistry.getInstrumentation()

    try {
      instrumentation.runOnMainSync {
        // Use the fixture's cached key. Long timeouts keep this screenshot test in the app process.
        PlainTextKeyValueStore.passphraseLockEnabled = true
        molly.passphraseLockTrigger = originalScreenOff.withScreenOffTimeoutEnabled(true)
        molly.passphraseLockTimeout = 7 * 3600L
        molly.appInactivityLockEnabled = true
        molly.appInactivityLockTimeout = 2 * 3600L
        KeyCachingService.onInactivitySettingsChanged()
      }
      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
        awaitNode(AppSettingsTestTags.ROW_PRIVACY)
        compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_PRIVACY))
        compose.onNodeWithTag(AppSettingsTestTags.ROW_PRIVACY).performClick()
        awaitNode(PrivacySettingsTestTags.SCROLLER)
        compose.onNodeWithTag(PrivacySettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(PrivacySettingsTestTags.ROW_INACTIVITY_TIMEOUT))
        compose.onNodeWithTag(PrivacySettingsTestTags.ROW_SCREEN_OFF_LOCK).assertIsDisplayed()
        compose.onNodeWithTag(PrivacySettingsTestTags.ROW_SCREEN_OFF_TIMEOUT).assertIsDisplayed()
        compose.onNodeWithTag(PrivacySettingsTestTags.ROW_INACTIVITY_LOCK).assertIsDisplayed()
        compose.onNodeWithTag(PrivacySettingsTestTags.ROW_INACTIVITY_TIMEOUT).assertIsDisplayed()
        compose.onNodeWithText("7 hours").assertIsDisplayed()
        compose.onNodeWithText("2 hours").assertIsDisplayed()
        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "independent-lockdown-triggers")
        }
      }
    } finally {
      instrumentation.runOnMainSync {
        PlainTextKeyValueStore.passphraseLockEnabled = originalPassphrase
        molly.passphraseLockTrigger = originalScreenOff
        molly.passphraseLockTimeout = originalScreenOffTimeout
        molly.appInactivityLockEnabled = originalInactivity
        molly.appInactivityLockTimeout = originalInactivityTimeout
        KeyCachingService.onInactivitySettingsChanged()
      }
    }
  }

  @Test
  fun accountAndSupportRemainAvailableWithoutSignalCheckout() {
    val context = harness.context
    val collieSupport = context.getString(R.string.AppSettingsFragment__donate_to_collie)
    val mollySupport = context.getString(R.string.AppSettingsFragment__donate_to_molly)
    ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
      awaitNode(AppSettingsTestTags.ROW_ACCOUNT)
      val home = compose.onNodeWithTag(AppSettingsTestTags.SCROLLER)

      withScreenSecurityTemporarilyDisabled(scenario) {
        home.performScrollToNode(hasText(collieSupport))
        compose.onNodeWithText(collieSupport).assertIsDisplayed()
        if (CollieFlags.donateScreen) {
          compose.onNodeWithText(mollySupport).assertDoesNotExist()
        } else {
          compose.onNodeWithText(mollySupport).assertExists()
        }
        captureScreenshot(scenario, "settings-support")

        home.performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_ACCOUNT))
        compose.onNodeWithTag(AppSettingsTestTags.ROW_ACCOUNT).performClick()
        awaitNode(AccountSettingsTestTags.ROW_LINKED_DEVICES)
        compose.onNodeWithText("Manage existing Signal donations").assertDoesNotExist()
        captureScreenshot(scenario, "account-settings")
      }
    }
  }

  @Test
  fun timerNoticeRetentionControlsCaptureApi35Evidence() {
    assumeTrue("Requires TrailBlazer Beta eventRetention", CollieFlags.eventRetention)
    ActivityScenario.launch<AppSettingsActivity>(AppSettingsActivity.manageStorage(harness.context)).use { scenario ->
      compose.waitUntil(15_000) {
        compose.onAllNodesWithText("Auto-delete timer-change notices").fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithText("Auto-delete timer-change notices").assertIsDisplayed()
      withScreenSecurityTemporarilyDisabled(scenario) {
        captureScreenshot(scenario, "event-expiry-storage")
      }
    }

    val intent = ConversationSettingsActivity.forRecipient(harness.context, harness.self)
    ActivityScenario.launch<ConversationSettingsActivity>(intent).use { scenario ->
      compose.waitUntil(15_000) {
        compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().singleOrNull()?.let { node ->
          val rows = node.config.getOrNull(SemanticsProperties.CollectionInfo)?.rowCount ?: 0
          rows > 0 && node.boundsInRoot.width > 0f && node.boundsInRoot.height > 0f
        } == true
      }
      compose.onNode(hasScrollAction()).performScrollToNode(hasText("Timer-change notices"))
      compose.waitUntil(15_000) {
        compose.onAllNodesWithText("Timer-change notices").fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithText("Timer-change notices").assertIsDisplayed()
      compose.onNodeWithText("Use device default").assertIsDisplayed()
      withScreenSecurityTemporarilyDisabled(scenario) {
        captureScreenshot(scenario, "event-expiry-chat")
      }
    }
  }

  @Test
  fun callsOpensFromSettingsAfterBackingOutOfNotifications() {
    // Notifications leaves the fragment-based Settings home on the back stack.
    ActivityScenario.launch<AppSettingsActivity>(AppSettingsActivity.notifications(harness.context)).use { scenario ->
      val enableNotifications = harness.context.getString(AppSettingsR.string.preferences__enable_notifications)
      compose.waitUntil(15_000) {
        compose.onAllNodesWithText(enableNotifications).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
      }
      pressBack()
      awaitNode(AppSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_COLLIE))
      compose.onNodeWithTag(AppSettingsTestTags.ROW_COLLIE).performClick()
      awaitNode(CollieSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(CollieSettingsTestTags.ROW_CALLS))
      withScreenSecurityTemporarilyDisabled(scenario) {
        captureScreenshot(scenario, "legacy-collie-privacy")
        compose.onNodeWithTag(CollieSettingsTestTags.ROW_CALLS).performClick()
        awaitNode(CallsSettingsTestTags.SCROLLER)
        compose.onNodeWithTag(CallsSettingsTestTags.SCROLLER).assertIsDisplayed()
        captureScreenshot(scenario, "legacy-collie-calls")
      }
      pressBack()
      awaitNode(CollieSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(CollieSettingsTestTags.ROW_CALLS).assertIsDisplayed()
    }
  }

  @Test
  fun navigationOpensNotificationsStorageAndLinkedDevices() {
    ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(harness.context)).use {
      fun openHomeRow(tag: String) {
        awaitNode(AppSettingsTestTags.SCROLLER)
        compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
      }

      openHomeRow(AppSettingsTestTags.ROW_NOTIFICATIONS)
      captureLegacyDestination(R.id.notificationsSettingsFragment, "notifications-settings")
      openHomeRow(AppSettingsTestTags.ROW_DATA_AND_STORAGE)
      captureLegacyDestination(R.id.storagePreferenceFragment, "data-and-storage")
      openHomeRow(AppSettingsTestTags.ROW_ACCOUNT)
      awaitNode(AccountSettingsTestTags.ROW_LINKED_DEVICES)
      compose.onNodeWithTag(AccountSettingsTestTags.ROW_LINKED_DEVICES).performClick()
      captureLegacyDestination(R.id.linkDeviceFragment, "linked-devices")
    }
  }

  @Test
  fun deletedMessageCleanupIsBetaOnlyAndPersists() {
    val context = harness.context
    val settings = SignalStore.settings
    val original = settings.deletedMessageCleanupEnabled
    val tag = CollieSettingsTestTags.ROW_DELETED_MESSAGE_CLEANUP

    fun openHardening() {
      awaitNode(AppSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_COLLIE))
      compose.onNodeWithTag(AppSettingsTestTags.ROW_COLLIE).performClick()
      awaitNode(CollieSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(CollieSettingsTestTags.SECTION_HARDENING))
    }

    fun cleanupSwitch(): SemanticsNodeInteraction {
      compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(tag))
      return compose.onNode(isToggleable() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
    }

    try {
      settings.deletedMessageCleanupEnabled = !CollieFlags.deletedMessageCleanup
      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
        openHardening()
        withScreenSecurityTemporarilyDisabled(scenario) {
          if (CollieFlags.deletedMessageCleanup) {
            cleanupSwitch().assertIsOff()
            captureScreenshot(scenario, "trailblazer-deleted-message-cleanup-off")
            compose.onNodeWithTag(tag).performClick()
            cleanupSwitch().assertIsOn()
            assertTrue(settings.deletedMessageCleanupEnabled)
            captureScreenshot(scenario, "trailblazer-deleted-message-cleanup-on")
          } else {
            compose.onNodeWithTag(tag).assertDoesNotExist()
            captureScreenshot(scenario, "stable-hardening-no-deleted-message-cleanup")
          }
        }
      }

      if (CollieFlags.deletedMessageCleanup) {
        ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use {
          openHardening()
          cleanupSwitch().assertIsOn()
          compose.onNodeWithTag(tag).performClick()
          cleanupSwitch().assertIsOff()
          assertFalse(settings.deletedMessageCleanupEnabled)
        }
      }
    } finally {
      settings.deletedMessageCleanupEnabled = original
    }
  }

  @Test
  fun usbLockInHardeningShowsDefaultsAndPersistsIndependentSelections() {
    assumeTrue("Requires TrailBlazer Beta usbLock", CollieFlags.usbLock)
    val context = harness.context
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val molly = SignalStore.molly
    val originalPassphrase = PlainTextKeyValueStore.passphraseLockEnabled
    val originalTrigger = molly.passphraseLockTrigger
    val originalSelection = molly.usbLockModes
    val selectedModes = setOf(UsbLockMode.MTP, UsbLockMode.PTP)

    fun openUsbLock() {
      awaitNode(AppSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_COLLIE))
      compose.onNodeWithTag(AppSettingsTestTags.ROW_COLLIE).performClick()
      awaitNode(CollieSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(CollieSettingsTestTags.ROW_USB_LOCK))
      compose.onNodeWithTag(CollieSettingsTestTags.ROW_USB_LOCK).performClick()
      awaitNode(UsbLockSettingsTestTags.SCROLLER)
    }

    fun option(mode: UsbLockMode): SemanticsNodeInteraction {
      val tag = UsbLockSettingsTestTags.option(mode)
      compose.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(tag))
      return compose.onNodeWithTag(tag)
    }

    try {
      instrumentation.runOnMainSync {
        PlainTextKeyValueStore.passphraseLockEnabled = true
        molly.passphraseLockTrigger = originalTrigger.withScreenOffTimeoutEnabled(false)
        molly.usbLockModes = 0
      }

      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
        openUsbLock()
        UsbLockMode.entries.forEach { option(it).assertIsOff() }
        option(UsbLockMode.POWER)
        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "usb-lock-defaults")
        }
        selectedModes.forEach { option(it).performClick().assertIsOn() }
        assertEquals(UsbLockMode.MTP.mask or UsbLockMode.PTP.mask, molly.usbLockModes)
      }

      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
        openUsbLock()
        UsbLockMode.entries.forEach { mode ->
          if (mode in selectedModes) option(mode).assertIsOn() else option(mode).assertIsOff()
        }
        option(UsbLockMode.MTP)
        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "usb-lock-selected")
        }
      }
    } finally {
      instrumentation.runOnMainSync {
        molly.usbLockModes = originalSelection
        molly.passphraseLockTrigger = originalTrigger
        PlainTextKeyValueStore.passphraseLockEnabled = originalPassphrase
      }
    }
  }

  @Test
  fun usbLockPassphraseCtaOpensPrivacyAndPresetsPersist() {
    assumeTrue("Requires TrailBlazer Beta usbLock", CollieFlags.usbLock)
    val context = harness.context
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val molly = SignalStore.molly
    val originalPassphrase = PlainTextKeyValueStore.passphraseLockEnabled
    val originalTrigger = molly.passphraseLockTrigger
    val originalSelection = molly.usbLockModes
    val originalCustom = molly.usbLockCustomModes

    fun openUsbLock() {
      awaitNode(AppSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_COLLIE))
      compose.onNodeWithTag(AppSettingsTestTags.ROW_COLLIE).performClick()
      awaitNode(CollieSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(CollieSettingsTestTags.ROW_USB_LOCK))
      compose.onNodeWithTag(CollieSettingsTestTags.ROW_USB_LOCK).performClick()
      awaitNode(UsbLockSettingsTestTags.SCROLLER)
    }

    try {
      instrumentation.runOnMainSync {
        PlainTextKeyValueStore.passphraseLockEnabled = false
        molly.passphraseLockTrigger = originalTrigger.withScreenOffTimeoutEnabled(false)
        molly.usbLockModes = 0
        molly.usbLockCustomModes = null
      }

      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
        openUsbLock()
        compose.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
          .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.PASSPHRASE_CARD))
        compose.onNodeWithTag(UsbLockSettingsTestTags.PASSPHRASE_CARD).assertIsDisplayed()
        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "usb-lock-no-passphrase")
        }
        compose.onNodeWithTag(UsbLockSettingsTestTags.PASSPHRASE_CTA).performClick()
        awaitNode(PrivacySettingsTestTags.SCROLLER)
        compose.onNodeWithTag(PrivacySettingsTestTags.SCROLLER)
          .performScrollToNode(hasTestTag(PrivacySettingsTestTags.ROW_PASSPHRASE_LOCK))
        compose.onNodeWithTag(PrivacySettingsTestTags.ROW_PASSPHRASE_LOCK).assertIsDisplayed()
      }

      instrumentation.runOnMainSync {
        PlainTextKeyValueStore.passphraseLockEnabled = true
        molly.usbLockModes = 0
        molly.usbLockCustomModes = null
      }

      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
        openUsbLock()
        compose.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
          .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.PRESETS_ROW))
        compose.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.DATA_CONNECTIONS)).performClick()
        compose.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.DATA_CONNECTIONS)).assertIsSelected()
        compose.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.ALL)).assertIsNotSelected()
        assertEquals(UsbLockPreset.DATA_CONNECTIONS.mask, molly.usbLockModes)
        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "usb-lock-preset-data")
        }

        // Customize from Computer + USB power, switch to All, then recall Custom.
        compose.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.COMPUTER_CONNECTIONS)).performClick()
        compose.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
          .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.option(UsbLockMode.POWER)))
        compose.onNodeWithTag(UsbLockSettingsTestTags.option(UsbLockMode.POWER)).performClick()
        val expectedCustom = UsbLockPreset.COMPUTER_CONNECTIONS.mask or UsbLockMode.POWER.mask
        assertEquals(expectedCustom, molly.usbLockModes)
        assertEquals(expectedCustom, molly.usbLockCustomModes)

        compose.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
          .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.PRESETS_CARD))
        compose.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.ALL)).performClick()
        assertEquals(UsbLockPreset.ALL.mask, molly.usbLockModes)

        compose.onNodeWithTag(UsbLockSettingsTestTags.CUSTOM_BUTTON).performClick()
        compose.onNodeWithTag(UsbLockSettingsTestTags.CUSTOM_BUTTON).assertIsSelected()
        assertEquals(expectedCustom, molly.usbLockModes)
        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "usb-lock-custom")
        }
      }
    } finally {
      instrumentation.runOnMainSync {
        molly.usbLockModes = originalSelection
        molly.usbLockCustomModes = originalCustom
        molly.passphraseLockTrigger = originalTrigger
        PlainTextKeyValueStore.passphraseLockEnabled = originalPassphrase
      }
    }
  }

  @Test
  fun stableCollieSettingsAndProjectLogAreVisibleWithoutBetaFeatures() {
    val context = harness.context
    ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
      awaitNode(AppSettingsTestTags.SCROLLER)
      withScreenSecurityTemporarilyDisabled(scenario) {
        compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_COLLIE))
        compose.onNodeWithTag(AppSettingsTestTags.ROW_COLLIE).performClick()
        awaitNode(CollieSettingsTestTags.ROW_APP_UPDATES)
        compose.onNodeWithTag(CollieSettingsTestTags.ROW_APP_UPDATES).assertIsDisplayed()
        compose.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertDoesNotExist()
        compose.onNodeWithTag(CollieSettingsTestTags.SECTION_PRIVACY).assertDoesNotExist()
        compose.onNodeWithTag(CollieSettingsTestTags.SECTION_HARDENING).assertIsDisplayed()
        compose.onNodeWithTag(CollieSettingsTestTags.ROW_GROUP_PRIVACY).assertDoesNotExist()
        compose.onNodeWithTag(CollieSettingsTestTags.ROW_CALLS).assertDoesNotExist()
        captureScreenshot(scenario, "stable-collie-settings")
      }
    }

    ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
      awaitNode(AppSettingsTestTags.SCROLLER)
      withScreenSecurityTemporarilyDisabled(scenario) {
        compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_HELP))
        compose.onNodeWithTag(AppSettingsTestTags.ROW_HELP).performClick()
        awaitNode(HelpSettingsTestTags.SCROLLER)
        compose.onNodeWithTag(HelpSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(HelpSettingsTestTags.ROW_PROJECT_LOG))
        compose.onNodeWithTag(HelpSettingsTestTags.ROW_PROJECT_LOG).performClick()
        val projectLogIntro = context.getString(R.string.CollieLog__intro)
        compose.waitUntil(15_000) {
          compose.onAllNodesWithText(projectLogIntro).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithText(projectLogIntro).assertIsDisplayed()
        captureScreenshot(scenario, "stable-project-log")
      }
    }
  }

  @Test
  fun trailblazerBluetoothVoiceNoteInputLabsToggleDefaultsOffAndCanBeEnabled() {
    assumeTrue("TrailBlazer-only Labs setting", CollieFlags.bluetoothVoiceNoteInput)
    val context = harness.context
    val original = SignalStore.labs.bluetoothVoiceNoteInput

    ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
      try {
        SignalStore.labs.bluetoothVoiceNoteInput = false
        awaitNode(AppSettingsTestTags.SCROLLER)
        withScreenSecurityTemporarilyDisabled(scenario) {
          compose.onNodeWithTag(AppSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_COLLIE))
          compose.onNodeWithTag(AppSettingsTestTags.ROW_COLLIE).performClick()
          compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER)
            .performScrollToNode(hasTestTag(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT))
          awaitNode(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT)
          compose.onNodeWithTag(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT).assertIsDisplayed()
          compose.onNode(isToggleable() and hasAnyAncestor(hasTestTag(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT)), useUnmergedTree = true).assertIsOff()
          captureScreenshot(scenario, "trailblazer-bluetooth-voice-note-input-off")

          compose.onNodeWithTag(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT).performClick()
          compose.onNode(isToggleable() and hasAnyAncestor(hasTestTag(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT)), useUnmergedTree = true).assertIsOn()
          assertTrue(SignalStore.labs.bluetoothVoiceNoteInput)
          captureScreenshot(scenario, "trailblazer-bluetooth-voice-note-input-on")
        }
      } finally {
        SignalStore.labs.bluetoothVoiceNoteInput = original
      }
    }
  }

  @Test
  fun stableMediaMenuDoesNotOfferLocalAttachmentRemoval() {
    val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("images/theme_sample.png").use { it.readBytes() }
    val uri = AppDependencies.blobs.forData(bytes).withMimeType("image/png").createForSingleSessionInMemory()
    val attachment = UriAttachment(
      dataUri = uri,
      contentType = "image/png",
      transferState = AttachmentTable.TRANSFER_PROGRESS_DONE,
      size = bytes.size.toLong(),
      width = 160,
      height = 90,
      fileName = "theme_sample.png",
      fastPreflightId = null,
      voiceNote = false,
      borderless = false,
      videoGif = false,
      quote = false,
      quoteTargetContentType = null,
      caption = "Stable API 35 media fixture",
      stickerLocator = null,
      blurHash = null,
      audioHash = null,
      transformProperties = TransformProperties.empty()
    )
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(harness.self)
    val messageId = MessageTestHelper.insert(OutgoingMessage(
      threadRecipient = harness.self,
      sentTimeMillis = System.currentTimeMillis(),
      body = "Stable API 35 media fixture",
      isSecure = true,
      attachments = listOf(attachment)
    ), threadId)
    try {
      SignalDatabase.messages.markAsSent(messageId, true)
      val stored = SignalDatabase.attachments.getAttachmentsForMessage(messageId).single()
      val record = checkNotNull(SignalDatabase.media.getViewableGalleryMediaForAttachment(threadId, stored.attachmentId.id))
      val intent = MediaIntentFactory.intentFromMediaRecord(harness.context, record, leftIsRecent = false, allMediaInRail = false)
      val args = MediaIntentFactory.requireArguments(intent.extras!!).skipSharedElementTransition(true)
      ActivityScenario.launch<MediaViewerActivity>(MediaIntentFactory.create(harness.context, args).setClass(harness.context, MediaViewerActivity::class.java)).use { scenario ->
        compose.waitUntil(20_000) {
          compose.onAllNodesWithTag(MediaViewerScreenTestTags.OVERFLOW_BUTTON).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        withScreenSecurityTemporarilyDisabled(scenario) {
          compose.onNodeWithTag(MediaViewerScreenTestTags.OVERFLOW_BUTTON).performClick()
          compose.onNodeWithTag(MediaViewerScreenTestTags.MENU_SAVE).assertIsDisplayed()
          compose.onNodeWithTag(MediaViewerScreenTestTags.MENU_REMOVE_ATTACHMENT).assertDoesNotExist()
          captureScreenshot(scenario, "stable-media-menu")
        }
      }
    } finally {
      SignalDatabase.messages.deleteMessage(messageId)
    }
  }

  private fun awaitNode(tag: String) {
    compose.waitUntil(15_000) {
      compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }
  }

  @Test
  fun settingsProfilePhoneNumberCanBeRevealedAndHidden() {
    val number = SignalE164Util.prettyPrint(harness.self.e164.get())
    ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(harness.context)).use { scenario ->
      awaitNode(AppSettingsTestTags.BUTTON_PHONE_VISIBILITY)
      withScreenSecurityTemporarilyDisabled(scenario) {
        val reveal = compose.onNodeWithTag(AppSettingsTestTags.BUTTON_PHONE_VISIBILITY)
        compose.onNodeWithText(number, useUnmergedTree = true).assertDoesNotExist()
        captureScreenshot(scenario, "settings-profile-number-hidden")

        reveal.performClick()
        compose.onNodeWithText(number, useUnmergedTree = true).assertIsDisplayed()
        captureScreenshot(scenario, "settings-profile-number-revealed")

        reveal.performClick()
        compose.onNodeWithText(number, useUnmergedTree = true).assertDoesNotExist()
      }
    }
  }

  @Test
  fun phoneNumberExposureChangesRequireConfirmationAndCaptureApi35Evidence() {
    var sharing = false
    var discoverable = false
    mockkObject(PhoneNumberPrivacySettingsRepository)
    every { PhoneNumberPrivacySettingsRepository.isPhoneNumberSharingEnabled() } answers { sharing }
    every { PhoneNumberPrivacySettingsRepository.isDiscoverableByPhoneNumber() } answers { discoverable }
    coEvery { PhoneNumberPrivacySettingsRepository.setPhoneNumberSharingEnabled(any()) } coAnswers { sharing = firstArg() }
    coEvery { PhoneNumberPrivacySettingsRepository.setDiscoverableByPhoneNumber(any()) } coAnswers { discoverable = firstArg() }
    coEvery { PhoneNumberPrivacySettingsRepository.tryDisableDiscoverability() } answers {
      if (!sharing) discoverable = false
      !sharing
    }

    try {
      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(harness.context)).use { scenario ->
        awaitNode(AppSettingsTestTags.ROW_PRIVACY)
        compose.onNodeWithTag(AppSettingsTestTags.ROW_PRIVACY).performClick()
        awaitNode(PrivacySettingsTestTags.ROW_PHONE_NUMBER)
        compose.onNodeWithTag(PrivacySettingsTestTags.ROW_PHONE_NUMBER).performClick()
        awaitNode(PhoneNumberPrivacySettingsTestTags.ROW_EVERYONE_CAN_SEE)

        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "phone-exposure-settings-before")

          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_EVERYONE_CAN_SEE).performClick()
          compose.onNodeWithText("Cancel").assertIsDisplayed()
          captureScreenshot(scenario, "phone-exposure-sharing-confirmation")
          compose.onNodeWithText("Cancel").performClick()
          assertEquals(false, sharing)
          assertEquals(false, discoverable)
          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_NOBODY_CAN_SEE).assertIsSelected()

          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_EVERYONE_CAN_SEE).performClick()
          awaitConfirmationCountdown()
          compose.onNodeWithText("Continue").performClick()
          compose.waitUntil(10_000) { sharing && discoverable }
          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_EVERYONE_CAN_SEE).assertIsSelected()
          captureScreenshot(scenario, "phone-exposure-sharing-after-accept")

          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_NOBODY_CAN_SEE).performClick()
          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.SCROLLER)
            .performScrollToNode(hasTestTag(PhoneNumberPrivacySettingsTestTags.ROW_NOBODY_CAN_FIND))
          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_NOBODY_CAN_FIND).performClick()
          compose.onNodeWithText("Are you sure?").assertIsDisplayed()
          compose.onNodeWithText("OK").performClick()
          compose.waitUntil(10_000) { !sharing && !discoverable }

          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.SCROLLER)
            .performScrollToNode(hasTestTag(PhoneNumberPrivacySettingsTestTags.ROW_EVERYONE_CAN_FIND))
          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_EVERYONE_CAN_FIND).performClick()
          compose.onNodeWithText("Cancel").assertIsDisplayed()
          captureScreenshot(scenario, "phone-exposure-discoverability-confirmation")
          compose.onNodeWithText("Cancel").performClick()
          assertEquals(false, sharing)
          assertEquals(false, discoverable)

          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_EVERYONE_CAN_FIND).performClick()
          awaitConfirmationCountdown()
          compose.onNodeWithText("Continue").performClick()
          compose.waitUntil(10_000) { !sharing && discoverable }
          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_EVERYONE_CAN_FIND).assertIsSelected()
          captureScreenshot(scenario, "phone-exposure-discoverability-after-accept")
        }
      }
    } finally {
      unmockkObject(PhoneNumberPrivacySettingsRepository)
    }
  }

  private fun awaitConfirmationCountdown() {
    compose.waitUntil(7_000) {
      compose.onAllNodesWithText("Continue").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }
  }

  @Test
  fun linkedSharingChangeBlocksPendingDiscoverabilityConfirmation() {
    val sharing = AtomicBoolean(false)
    mockkObject(PhoneNumberPrivacySettingsRepository)
    every { PhoneNumberPrivacySettingsRepository.isPhoneNumberSharingEnabled() } answers { sharing.get() }
    every { PhoneNumberPrivacySettingsRepository.isDiscoverableByPhoneNumber() } returns true
    coEvery { PhoneNumberPrivacySettingsRepository.tryDisableDiscoverability() } answers { !sharing.get() }
    try {
      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(harness.context)).use { scenario ->
        awaitNode(AppSettingsTestTags.ROW_PRIVACY)
        compose.onNodeWithTag(AppSettingsTestTags.ROW_PRIVACY).performClick()
        awaitNode(PrivacySettingsTestTags.ROW_PHONE_NUMBER)
        compose.onNodeWithTag(PrivacySettingsTestTags.ROW_PHONE_NUMBER).performClick()
        awaitNode(PhoneNumberPrivacySettingsTestTags.SCROLLER)

        withScreenSecurityTemporarilyDisabled(scenario) {
          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.SCROLLER)
            .performScrollToNode(hasTestTag(PhoneNumberPrivacySettingsTestTags.ROW_NOBODY_CAN_FIND))
          compose.onNodeWithTag(PhoneNumberPrivacySettingsTestTags.ROW_NOBODY_CAN_FIND).performClick()
          compose.onNodeWithText("Are you sure?").assertIsDisplayed()

          sharing.set(true)
          compose.onNodeWithText("OK").performClick()
          compose.onNodeWithText("To change this setting", substring = true).assertIsDisplayed()
          coVerify(exactly = 1) { PhoneNumberPrivacySettingsRepository.tryDisableDiscoverability() }
          captureScreenshot(scenario, "phone-discoverability-sharing-changed")
        }
      }
    } finally {
      unmockkObject(PhoneNumberPrivacySettingsRepository)
    }
  }

  @Test
  fun generateNicknameUsesReservationAndCapturesApi35Evidence() {
    assumeTrue("Requires TrailBlazer Beta generateUsernameNickname", CollieFlags.generateUsernameNickname)
    val reserved = java.util.concurrent.atomic.AtomicReference<String>()
    mockkObject(UsernameEditRepository)
    every { UsernameEditRepository.getUsername() } returns null
    every { UsernameEditRepository.isNetworkConnected() } returns true
    coEvery { UsernameEditRepository.reserveUsername(any(), any()) } answers {
      val nickname = firstArg<String>()
      val username = "$nickname.42"
      reserved.set(username)
      Result.success(UsernameState.Reserved(Username(username)))
    }
    try {
      val intent = AppSettingsNavigationActivity.createIntent(harness.context, AppSettingsRoute.AccountRoute.Username())
      ActivityScenario.launch<AppSettingsNavigationActivity>(intent).use { scenario ->
        awaitNode(UsernameEditTestTags.SCROLLER)

        withScreenSecurityTemporarilyDisabled(scenario) {
          val scroller = compose.onNodeWithTag(UsernameEditTestTags.SCROLLER)

          fun setKeyboardVisible(visible: Boolean) {
            val ime = WindowInsets.Type.ime()
            scenario.onActivity {
              val controller = checkNotNull(it.window.insetsController)
              if (visible) controller.show(ime) else controller.hide(ime)
            }
            compose.waitUntil(10_000) {
              var matches = false
              scenario.onActivity {
                val insets = it.window.decorView.rootWindowInsets
                matches = insets != null && insets.isVisible(ime) == visible && (insets.getInsets(ime).bottom > 0) == visible
              }
              matches
            }
            compose.waitForIdle()
          }

          fun assertEditorVisible() {
            for (tag in listOf(
              UsernameEditTestTags.USERNAME,
              UsernameEditTestTags.GENERATE_NICKNAME_BUTTON,
              UsernameEditTestTags.GENERATE_MEMORABLE_NICKNAME_BUTTON,
              UsernameEditTestTags.NICKNAME_INPUT,
              UsernameEditTestTags.BUTTON_SUBMIT
            )) {
              val node = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode()
              assertEquals("$tag must be fully visible", node.size.height.toFloat(), node.boundsInRoot.height, 1f)
            }
            compose.onNodeWithText(reserved.get()).assertIsDisplayed()
            compose.onNodeWithTag(UsernameEditTestTags.BUTTON_SUBMIT).assertIsEnabled()
          }

          setKeyboardVisible(true)
          scroller.performScrollToNode(hasTestTag(UsernameEditTestTags.GENERATE_NICKNAME_BUTTON))
          captureScreenshot(scenario, "username-before-generate")

          fun generateAndCheck(tag: String, nicknamePattern: Regex, screenshot: String) {
            reserved.set(null)
            scroller.performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).performClick()
            compose.waitUntil(10_000) {
              val username = reserved.get()
              username != null && compose.onAllNodesWithText(username).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            assertTrue(reserved.get().substringBefore('.').matches(nicknamePattern))
            compose.onNodeWithTag(UsernameEditTestTags.BUTTON_SUBMIT).assertIsEnabled()
            coVerify(exactly = 0) { UsernameEditRepository.confirmUsernameAndCreateNewLink(any()) }
            captureScreenshot(scenario, screenshot)
          }

          generateAndCheck(UsernameEditTestTags.GENERATE_NICKNAME_BUTTON, Regex("[A-Za-z][A-Za-z0-9]{31}"), "username-generated")
          generateAndCheck(UsernameEditTestTags.GENERATE_MEMORABLE_NICKNAME_BUTTON, Regex("[a-z]+_[a-z]+_[a-z]+[0-9]{4}"), "username-generated-memorable")

          assertEditorVisible()
          val preview = compose.onNodeWithTag(UsernameEditTestTags.USERNAME)
          val editingTop = preview.fetchSemanticsNode().positionInRoot.y
          setKeyboardVisible(false)
          captureScreenshot(scenario, "username-generated-memorable-closed")
          assertEditorVisible()
          assertTrue("Closing the keyboard should restore space for the emblem", preview.fetchSemanticsNode().positionInRoot.y > editingTop)
        }
      }
    } finally {
      unmockkObject(UsernameEditRepository)
    }
  }

  @Test
  fun settingsRearrangementAndCollieSettingsCaptureApi35Evidence() {
    val context = harness.context
    val collieTitle = context.getString(AppSettingsR.string.CollieSettings__title)
    val collieSupport = context.getString(R.string.AppSettingsFragment__donate_to_collie)
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val backup = SignalStore.backup
    val originalLocalEnabled = backup.newLocalBackupsEnabled
    val originalLocalLastBackupTime = backup.newLocalBackupsLastBackupTime
    val originalLocalLastBackupFailed = backup.newLocalBackupsLastBackupFailed

    try {
      instrumentation.runOnMainSync {
        backup.newLocalBackupsEnabled = true
        backup.newLocalBackupsLastBackupTime = System.currentTimeMillis()
        backup.newLocalBackupsLastBackupFailed = false
      }

      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use { scenario ->
        awaitNode(AppSettingsTestTags.ROW_ACCOUNT)
        val homeScroller = compose.onNodeWithTag(AppSettingsTestTags.SCROLLER)

        withScreenSecurityTemporarilyDisabled(scenario) {
          compose.onNodeWithTag(AppSettingsTestTags.ROW_ACCOUNT).assertIsDisplayed()
          compose.onNodeWithTag(AppSettingsTestTags.ROW_APPEARANCE).assertIsDisplayed()
          captureScreenshot(scenario, "settings-home-top")

          homeScroller.performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_BACKUPS))
          compose.onNodeWithTag(AppSettingsTestTags.ROW_BACKUPS).assertIsDisplayed()
          compose.onNodeWithTag(AppSettingsTestTags.ICON_BACKUP_HEALTHY, useUnmergedTree = true).assertIsDisplayed()

          homeScroller.performScrollToNode(hasText(collieSupport))
          compose.onNodeWithTag(AppSettingsTestTags.ROW_COLLIE).assertIsDisplayed()
          val collieLabel = compose.onNodeWithTag(AppSettingsTestTags.ROW_COLLIE)
            .fetchSemanticsNode()
            .config[SemanticsProperties.Text]
            .single()
          assertEquals(collieTitle, collieLabel.text)
          assertTrue(
            "Collie title should be bold",
            collieLabel.spanStyles.any {
              it.start == 0 && it.end == collieLabel.length && it.item.fontWeight == FontWeight.Bold
            }
          )
          assertTrue(
            "Collie title should not be italic",
            collieLabel.spanStyles.none { it.item.fontStyle == FontStyle.Italic }
          )
          compose.onNodeWithText(collieSupport).assertIsDisplayed()
          captureScreenshot(scenario, "settings-home-bottom")

          homeScroller.performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_COLLIE))
          compose.onNodeWithTag(AppSettingsTestTags.ROW_COLLIE).performClick()

          awaitNode(CollieSettingsTestTags.SCROLLER)
          awaitNode(CollieSettingsTestTags.ROW_APP_UPDATES)
          compose.onNodeWithTag(CollieSettingsTestTags.ROW_APP_UPDATES).assertIsDisplayed()
          val hasChatsSection = CollieFlags.configurableReplySwipe ||
            CollieFlags.disableSwipeToArchive ||
            CollieFlags.textFilters ||
            CollieFlags.voiceNoteAudioFocus
          if (hasChatsSection) {
            compose.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertIsDisplayed()
          } else {
            compose.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertDoesNotExist()
          }
          captureScreenshot(scenario, "collie-settings-top")

          val collieScroller = compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER)
          val hasPrivacySection = CollieFlags.groupAdmission || CollieFlags.callSafety
          if (hasPrivacySection) {
            collieScroller.performScrollToNode(hasTestTag(CollieSettingsTestTags.SECTION_PRIVACY))
            compose.onNodeWithTag(CollieSettingsTestTags.SECTION_PRIVACY).assertIsDisplayed()
          } else {
            compose.onNodeWithTag(CollieSettingsTestTags.SECTION_PRIVACY).assertDoesNotExist()
          }
          collieScroller.performScrollToNode(hasTestTag(CollieSettingsTestTags.SECTION_HARDENING))
          compose.onNodeWithTag(CollieSettingsTestTags.SECTION_HARDENING).assertIsDisplayed()
          collieScroller.performScrollToNode(hasTestTag(CollieSettingsTestTags.SECTION_LABS))
          compose.onNodeWithTag(CollieSettingsTestTags.SECTION_LABS).assertIsDisplayed()
          val lastLabsTag = if (CollieFlags.bluetoothVoiceNoteInput) {
            CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT
          } else {
            CollieSettingsTestTags.ROW_STARRED_MESSAGES
          }
          collieScroller.performScrollToNode(hasTestTag(lastLabsTag))
          compose.onNodeWithTag(lastLabsTag).assertIsDisplayed()
          captureScreenshot(scenario, "collie-settings-bottom")
        }
      }
    } finally {
      instrumentation.runOnMainSync {
        backup.newLocalBackupsEnabled = originalLocalEnabled
        backup.newLocalBackupsLastBackupTime = originalLocalLastBackupTime
        backup.newLocalBackupsLastBackupFailed = originalLocalLastBackupFailed
      }
    }
  }

  private fun captureLegacyDestination(destination: Int, name: String) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    var legacyHost: AppSettingsActivity? = null
    compose.waitUntil(15_000) {
      instrumentation.runOnMainSync {
        legacyHost = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
          .filterIsInstance<AppSettingsActivity>()
          .firstOrNull { activity ->
            val navHost = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
            activity.hasWindowFocus() && navHost?.navController?.currentDestination?.id == destination
          }
      }
      legacyHost != null
    }
    val activity = checkNotNull(legacyHost)
    val onActivity: ((Activity) -> Unit) -> Unit = { action ->
      instrumentation.runOnMainSync { action(activity) }
    }
    try {
      withScreenSecurityTemporarilyDisabled(onActivity) {
        captureScreenshot(name, targetWindow = activity.window, onActivity = onActivity)
      }
    } finally {
      instrumentation.runOnMainSync { activity.finish() }
      compose.waitForIdle()
    }
  }

  private fun <T : Activity> withScreenSecurityTemporarilyDisabled(
    scenario: ActivityScenario<T>,
    block: () -> Unit
  ) = withScreenSecurityTemporarilyDisabled({ action -> scenario.onActivity { action(it) } }, block)

  private fun withScreenSecurityTemporarilyDisabled(
    onActivity: ((Activity) -> Unit) -> Unit,
    block: () -> Unit
  ) {
    val hadSecureFlag = AtomicBoolean()
    onActivity { activity ->
      hadSecureFlag.set(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
      activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    try {
      block()
    } finally {
      onActivity { activity ->
        if (hadSecureFlag.get()) {
          activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
          activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
      }
    }
  }

  private fun awaitScreenshotFrame(onActivity: ((Activity) -> Unit) -> Unit) {
    compose.waitForIdle()

    // Compose can report idle before the window submits a frame with the new content or security flags.
    val frameCommitted = CountDownLatch(1)
    val callback = Runnable { frameCommitted.countDown() }
    onActivity { activity ->
      val decor = activity.window.decorView
      assertTrue("Settings must use hardware rendering for frame capture", decor.isHardwareAccelerated)
      decor.viewTreeObserver.registerFrameCommitCallback(callback)
      decor.postInvalidateOnAnimation()
    }
    try {
      assertTrue("Settings did not submit its rendered frame", frameCommitted.await(15, TimeUnit.SECONDS))
    } finally {
      onActivity { activity ->
        val observer = activity.window.decorView.viewTreeObserver
        if (observer.isAlive) observer.unregisterFrameCommitCallback(callback)
      }
    }
    InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
  }

  private fun <T : Activity> captureScreenshot(
    scenario: ActivityScenario<T>,
    name: String
  ) = captureScreenshot(name) { action -> scenario.onActivity { action(it) } }

  private fun captureScreenshot(
    name: String,
    targetWindow: Window? = null,
    onActivity: ((Activity) -> Unit) -> Unit
  ) {
    awaitScreenshotFrame(onActivity)
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val bitmap = checkNotNull(if (targetWindow == null) automation.takeScreenshot() else automation.takeScreenshot(targetWindow)) {
      "Could not capture Settings screenshot"
    }
    val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/collie-settings-navigation/"
    try {
      onActivity { activity ->
        val resolver = activity.contentResolver
        resolver.delete(
          MediaStore.Downloads.EXTERNAL_CONTENT_URI,
          "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
          arrayOf("$name.png", relativePath)
        )
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.png")
          put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
          put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
          put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        checkNotNull(resolver.openOutputStream(uri)).use {
          assertTrue("Could not encode Settings screenshot", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
      }
    } finally {
      bitmap.recycle()
    }
  }
}
