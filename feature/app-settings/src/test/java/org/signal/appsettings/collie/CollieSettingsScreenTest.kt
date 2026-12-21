/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.appsettings.R
import org.signal.appsettings.labs.LabsSettingsEvent
import org.signal.appsettings.labs.LabsSettingsState
import org.signal.appsettings.labs.LabsSettingsTestTags

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CollieSettingsScreenTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private val events = mutableListOf<LabsSettingsEvent>()

  @Test
  fun `reply direction follows the layout direction and can be reversed`() {
    val layoutDirection = mutableStateOf(LayoutDirection.Ltr)
    val towardStart = mutableStateOf(false)
    composeTestRule.setContent {
      CompositionLocalProvider(LocalLayoutDirection provides layoutDirection.value) {
        CollieSettingsScreen(
          state = LabsSettingsState(),
          onEvent = {},
          showSwipeToReplyDirection = true,
          swipeToReplyTowardStart = towardStart.value,
          onSwipeToReplyDirectionChanged = { towardStart.value = it }
        )
      }
    }

    val tag = CollieSettingsTestTags.ROW_SWIPE_TO_REPLY
    scrollTo(tag)
    composeTestRule.onNodeWithText("Swipe right").assertIsDisplayed()
    composeTestRule.onNodeWithTag(tag).performClick()
    composeTestRule.onNodeWithText("Swipe left").performClick()
    composeTestRule.onNodeWithText("Swipe left").assertIsDisplayed()

    composeTestRule.runOnIdle {
      assertThat(towardStart.value).isTrue()
      layoutDirection.value = LayoutDirection.Rtl
    }
    composeTestRule.onNodeWithText("Swipe right").assertIsDisplayed()
    composeTestRule.onNodeWithTag(tag).performClick()
    composeTestRule.onNodeWithText("Swipe left").performClick()
    composeTestRule.onNodeWithText("Swipe left").assertIsDisplayed()
    composeTestRule.runOnIdle {
      assertThat(!towardStart.value).isTrue()
    }
  }

  @Test
  fun `the Collie screen contains a Labs section`() {
    setContent(LabsSettingsState())

    composeTestRule.onNodeWithText("Collie").assertIsDisplayed()
    scrollTo(CollieSettingsTestTags.SECTION_LABS)
    composeTestRule.onNodeWithText("Labs").assertIsDisplayed()
  }

  @Test
  fun `Beta-gated Collie settings rows are hidden when disabled`() {
    setContent(LabsSettingsState())
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_PRIVACY).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_SWIPE_TO_REPLY).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_SWIPE_TO_ARCHIVE).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_TEXT_FILTERS).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSLATION).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_CALLS).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_USB_LOCK).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_VOICE_NOTE_AUDIO_FOCUS).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT).assertDoesNotExist()
  }

  @Test
  fun `Chats section appears when any of its flags is enabled`() {
    var showSwipeToReply by mutableStateOf(false)
    var showSwipeToArchive by mutableStateOf(false)
    var onTextFiltersClick by mutableStateOf<(() -> Unit)?>(null)
    var showVoiceNoteAudioFocus by mutableStateOf(false)

    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showSwipeToReplyDirection = showSwipeToReply,
        showSwipeToArchive = showSwipeToArchive,
        onTextFiltersClick = onTextFiltersClick,
        showVoiceNoteAudioFocus = showVoiceNoteAudioFocus
      )
    }

    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertDoesNotExist()

    composeTestRule.runOnIdle { showSwipeToReply = true }
    scrollTo(CollieSettingsTestTags.SECTION_CHATS)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertIsDisplayed()

    composeTestRule.runOnIdle {
      showSwipeToReply = false
      showSwipeToArchive = true
    }
    scrollTo(CollieSettingsTestTags.SECTION_CHATS)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertIsDisplayed()

    composeTestRule.runOnIdle {
      showSwipeToArchive = false
      onTextFiltersClick = {}
    }
    scrollTo(CollieSettingsTestTags.SECTION_CHATS)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertIsDisplayed()

    composeTestRule.runOnIdle {
      onTextFiltersClick = null
      showVoiceNoteAudioFocus = true
    }
    scrollTo(CollieSettingsTestTags.SECTION_CHATS)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertIsDisplayed()
  }

  @Test
  fun `no leading divider is rendered when app updates and chats are hidden`() {
    var showAppUpdates by mutableStateOf(false)
    var showSwipeToArchive by mutableStateOf(true)
    var showCalls by mutableStateOf(false)
    var showHardening by mutableStateOf(false)

    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showAppUpdates = showAppUpdates,
        showSwipeToArchive = showSwipeToArchive,
        showCalls = showCalls,
        showHardening = showHardening
      )
    }

    val topWithoutDivider = composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS)
      .assertIsDisplayed()
      .fetchSemanticsNode()
      .boundsInRoot
      .top

    composeTestRule.runOnIdle {
      showSwipeToArchive = false
      showHardening = true
    }
    val hardeningTop = composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_HARDENING)
      .assertIsDisplayed()
      .fetchSemanticsNode()
      .boundsInRoot
      .top
    assertThat(hardeningTop).isEqualTo(topWithoutDivider)

    composeTestRule.runOnIdle {
      showHardening = false
    }
    val labsTop = composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_LABS)
      .assertIsDisplayed()
      .fetchSemanticsNode()
      .boundsInRoot
      .top
    assertThat(labsTop).isEqualTo(topWithoutDivider)

    composeTestRule.runOnIdle {
      showCalls = true
    }
    val privacyTop = composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_PRIVACY)
      .assertIsDisplayed()
      .fetchSemanticsNode()
      .boundsInRoot
      .top
    assertThat(privacyTop).isEqualTo(topWithoutDivider)

    composeTestRule.runOnIdle {
      showAppUpdates = true
      showCalls = false
      showHardening = true
    }
    val hardeningWithAppUpdatesTop = composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_HARDENING)
      .assertIsDisplayed()
      .fetchSemanticsNode()
      .boundsInRoot
      .top
    assertThat(hardeningWithAppUpdatesTop).isGreaterThan(topWithoutDivider)
  }

  @Test
  fun `Bluetooth voice note input is hidden unless the edition enables it`() {
    setContent(LabsSettingsState())
    scrollTo(CollieSettingsTestTags.ROW_STARRED_MESSAGES)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT).assertDoesNotExist()
  }

  @Test
  fun `Bluetooth voice note input starts off when shown`() {
    setContent(LabsSettingsState(), showBluetoothVoiceNoteInput = true)
    scrollTo(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT).assertIsDisplayed()
    switchIn(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT).assertIsOff()
  }

  @Test
  fun `Bluetooth voice note input toggle emits the opt in event`() {
    setContent(LabsSettingsState(), showBluetoothVoiceNoteInput = true)
    val tag = CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT
    scrollTo(tag)

    composeTestRule.onNodeWithTag(tag).performClick()

    assertThat(events).containsExactly(LabsSettingsEvent.BluetoothVoiceNoteInputToggled(true))
  }

  @Test
  fun `swipe to archive is enabled by default`() {
    composeTestRule.setContent {
      CollieSettingsScreen(state = LabsSettingsState(), onEvent = {}, showSwipeToArchive = true)
    }
    val tag = CollieSettingsTestTags.ROW_SWIPE_TO_ARCHIVE
    scrollTo(tag)

    switchIn(tag).assertIsOn()
  }

  @Test
  fun `swipe to archive can be disabled and enabled again`() {
    var enabled by mutableStateOf(true)
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showSwipeToArchive = true,
        swipeToArchive = enabled,
        onSwipeToArchiveChanged = { enabled = it }
      )
    }
    val tag = CollieSettingsTestTags.ROW_SWIPE_TO_ARCHIVE
    scrollTo(tag)

    composeTestRule.onNodeWithTag(tag).performClick()
    switchIn(tag).assertIsOff()
    composeTestRule.onNodeWithTag(tag).performClick()
    switchIn(tag).assertIsOn()
  }

  @Test
  fun `Hardening is hidden by default`() {
    setContent(LabsSettingsState())

    composeTestRule.onNodeWithText("Hardening").assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_USB_LOCK).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_PROTECT_BACKUP_KEY).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_RECOVERY_PIN_GUARD).assertDoesNotExist()
  }

  @Test
  fun `Hardening lets the caller authorize recovery protection updates`() {
    val pinChanges = mutableListOf<Boolean>()
    val backupChanges = mutableListOf<Boolean>()
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showHardening = true,
        onRecoveryPinGuardChanged = { pinChanges += it },
        protectBackupKey = true,
        onProtectBackupKeyChanged = { backupChanges += it }
      )
    }

    scrollTo(CollieSettingsTestTags.SECTION_HARDENING)
    composeTestRule.onNodeWithText("Hardening").assertIsDisplayed()
    val pin = CollieSettingsTestTags.ROW_RECOVERY_PIN_GUARD
    scrollTo(pin)
    switchIn(pin).assertIsOff()
    composeTestRule.onNodeWithTag(pin).performSemanticsAction(SemanticsActions.OnClick)
    switchIn(pin).assertIsOff()
    assertThat(pinChanges).containsExactly(true)

    val backup = CollieSettingsTestTags.ROW_PROTECT_BACKUP_KEY
    scrollTo(backup)
    switchIn(backup).assertIsOn()
    composeTestRule.onNodeWithTag(backup).performSemanticsAction(SemanticsActions.OnClick)
    switchIn(backup).assertIsOn()
    assertThat(backupChanges).containsExactly(false)
  }

  @Test
  fun `deleted message cleanup is shown only when the feature is enabled`() {
    var showDeletedMessageCleanup by mutableStateOf(false)
    var deletedMessageCleanupEnabled by mutableStateOf(false)
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showHardening = true,
        showDeletedMessageCleanup = showDeletedMessageCleanup,
        deletedMessageCleanupEnabled = deletedMessageCleanupEnabled,
        onDeletedMessageCleanupChanged = { deletedMessageCleanupEnabled = it }
      )
    }

    val tag = CollieSettingsTestTags.ROW_DELETED_MESSAGE_CLEANUP
    scrollTo(CollieSettingsTestTags.SECTION_HARDENING)
    composeTestRule.onNodeWithTag(tag).assertDoesNotExist()
    composeTestRule.runOnIdle { showDeletedMessageCleanup = true }
    scrollTo(tag)
    switchIn(tag).assertIsOff()
    composeTestRule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    switchIn(tag).assertIsOn()
  }

  @Test
  fun `isolate media decoding is shown only when the feature is enabled`() {
    var showIsolateMediaDecoding by mutableStateOf(false)
    var isolateMediaDecodingEnabled by mutableStateOf(false)
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showHardening = true,
        showIsolateMediaDecoding = showIsolateMediaDecoding,
        isolateMediaDecodingEnabled = isolateMediaDecodingEnabled,
        onIsolateMediaDecodingChanged = { isolateMediaDecodingEnabled = it }
      )
    }

    val tag = CollieSettingsTestTags.ROW_ISOLATE_MEDIA_DECODING
    scrollTo(CollieSettingsTestTags.SECTION_HARDENING)
    composeTestRule.onNodeWithTag(tag).assertDoesNotExist()
    composeTestRule.runOnIdle { showIsolateMediaDecoding = true }
    scrollTo(tag)
    switchIn(tag).assertIsOff()
    composeTestRule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    switchIn(tag).assertIsOn()
  }

  @Test
  fun `USB lock row opens its settings from Hardening`() {
    var opened = false
    composeTestRule.setContent {
      CollieSettingsScreen(state = LabsSettingsState(), onEvent = {}, showHardening = true, showUsbLock = true, onUsbLockClicked = { opened = true })
    }

    val tag = CollieSettingsTestTags.ROW_USB_LOCK
    scrollTo(tag)
    composeTestRule.onNodeWithTag(tag).performClick()
    assertThat(opened).isTrue()
  }

  @Test
  fun `USB lock starts with every option unchecked and only enables choices with a passphrase`() {
    var passphraseConfigured by mutableStateOf(false)
    var selectedModes by mutableStateOf(0)
    composeTestRule.setContent {
      UsbLockSettingsScreen(
        selectedModes = selectedModes,
        passphraseConfigured = passphraseConfigured,
        onModeChanged = { mode, selected ->
          selectedModes = if (selected) selectedModes or mode.mask else selectedModes and mode.mask.inv()
        },
        onBack = {}
      )
    }

    fun option(mode: UsbLockMode) = composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.option(mode))
    UsbLockMode.entries.forEach { mode ->
      composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(UsbLockSettingsTestTags.option(mode)))
      option(mode).assertIsOff().assertIsNotEnabled()
    }
    composeTestRule.runOnIdle { passphraseConfigured = true }
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(UsbLockSettingsTestTags.option(UsbLockMode.MTP)))
    option(UsbLockMode.MTP).performClick().assertIsOn()
    option(UsbLockMode.PTP).performClick().assertIsOn()
    option(UsbLockMode.MTP).performClick().assertIsOff()
    option(UsbLockMode.PTP).assertIsOn()
  }

  @Test
  fun `USB lock shows passphrase CTA card when unconfigured and hides it once configured`() {
    var passphraseConfigured by mutableStateOf(false)
    var setupClicked = 0
    composeTestRule.setContent {
      UsbLockSettingsScreen(
        selectedModes = 0,
        passphraseConfigured = passphraseConfigured,
        onModeChanged = { _, _ -> },
        onPresetSelected = {},
        onSetupPassphraseClick = { setupClicked++ },
        onBack = {}
      )
    }

    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.PASSPHRASE_CARD))
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.PASSPHRASE_CARD).assertIsDisplayed()
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.PASSPHRASE_CTA).assertIsEnabled().performClick()
    assertThat(setupClicked).isEqualTo(1)

    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.preset(UsbLockPreset.OFF)))
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.OFF)).assertIsSelected().assertIsNotEnabled()
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.DEBUG_ONLY)).assertIsNotSelected().assertIsNotEnabled()
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.DATA_AND_DEBUG)).assertIsNotSelected().assertIsNotEnabled()
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.STRICT)).assertIsNotSelected().assertIsNotEnabled()

    composeTestRule.runOnIdle { passphraseConfigured = true }
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.PASSPHRASE_CARD).assertDoesNotExist()
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.DATA_AND_DEBUG)).assertIsEnabled()
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.STRICT)).assertIsEnabled()
  }

  @Test
  fun `USB lock presets update bitmask and custom toggles clear preset selection`() {
    var selectedModes by mutableStateOf(0)
    composeTestRule.setContent {
      UsbLockSettingsScreen(
        selectedModes = selectedModes,
        passphraseConfigured = true,
        onModeChanged = { mode, selected ->
          selectedModes = if (selected) selectedModes or mode.mask else selectedModes and mode.mask.inv()
        },
        onPresetSelected = { selectedModes = it },
        onBack = {}
      )
    }

    fun preset(preset: UsbLockPreset) = composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(preset))
    fun option(mode: UsbLockMode) = composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.option(mode))

    preset(UsbLockPreset.OFF).assertIsSelected()
    preset(UsbLockPreset.DEBUG_ONLY).performClick()
    assertThat(selectedModes).isEqualTo(UsbLockMode.ADB.mask)
    preset(UsbLockPreset.DEBUG_ONLY).assertIsSelected()
    preset(UsbLockPreset.DATA_AND_DEBUG).assertIsNotSelected()

    preset(UsbLockPreset.DATA_AND_DEBUG).performClick()
    assertThat(selectedModes).isEqualTo(
      UsbLockMode.MTP.mask or
        UsbLockMode.PTP.mask or
        UsbLockMode.ADB.mask or
        UsbLockMode.TETHERING.mask
    )
    assertThat(selectedModes and UsbLockMode.POWER.mask).isEqualTo(0)
    assertThat(selectedModes and UsbLockMode.ACCESSORY.mask).isEqualTo(0)
    preset(UsbLockPreset.DATA_AND_DEBUG).assertIsSelected()
    preset(UsbLockPreset.OFF).assertIsNotSelected()
    preset(UsbLockPreset.DEBUG_ONLY).assertIsNotSelected()
    preset(UsbLockPreset.STRICT).assertIsNotSelected()

    preset(UsbLockPreset.STRICT).performClick()
    assertThat(selectedModes).isEqualTo(UsbLockMode.entries.fold(0) { acc, mode -> acc or mode.mask })
    preset(UsbLockPreset.STRICT).assertIsSelected()

    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.option(UsbLockMode.MTP)))
    option(UsbLockMode.MTP).performClick().assertIsOff()

    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.PRESETS_ROW))
    preset(UsbLockPreset.OFF).assertIsNotSelected()
    preset(UsbLockPreset.DEBUG_ONLY).assertIsNotSelected()
    preset(UsbLockPreset.DATA_AND_DEBUG).assertIsNotSelected()
    preset(UsbLockPreset.STRICT).assertIsNotSelected()
    val context = ApplicationProvider.getApplicationContext<Application>()
    composeTestRule.onNodeWithText(context.getString(R.string.UsbLockSettings__preset_custom)).assertIsDisplayed()

    preset(UsbLockPreset.OFF).performClick()
    assertThat(selectedModes).isEqualTo(0)
    preset(UsbLockPreset.OFF).assertIsSelected()
    composeTestRule.onNodeWithText(context.getString(R.string.UsbLockSettings__preset_custom)).assertDoesNotExist()
  }

  @Test
  fun `USB lock displays plain-language subtitles and allows clearing legacy modes without passphrase`() {
    var selectedModes by mutableStateOf(UsbLockMode.MTP.mask)
    val context = ApplicationProvider.getApplicationContext<Application>()
    composeTestRule.setContent {
      UsbLockSettingsScreen(
        selectedModes = selectedModes,
        passphraseConfigured = false,
        onModeChanged = { mode, selected ->
          selectedModes = if (selected) selectedModes or mode.mask else selectedModes and mode.mask.inv()
        },
        onPresetSelected = { selectedModes = it },
        onBack = {}
      )
    }

    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.PRESETS_ROW))
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.OFF)).assertIsEnabled()
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.DATA_AND_DEBUG)).assertIsNotEnabled()
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.STRICT)).assertIsNotEnabled()

    val disabledReason = context.getString(R.string.UsbLockSettings__requires_passphrase)
    val dataDebugNode = composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.DATA_AND_DEBUG)).fetchSemanticsNode()
    assertThat(dataDebugNode.config[SemanticsProperties.StateDescription]).isEqualTo(disabledReason)

    val expectedSubtitles = listOf(
      UsbLockMode.MTP to R.string.UsbLockSettings__mtp_description,
      UsbLockMode.PTP to R.string.UsbLockSettings__ptp_description,
      UsbLockMode.TETHERING to R.string.UsbLockSettings__tethering_description,
      UsbLockMode.ACCESSORY to R.string.UsbLockSettings__accessory_description
    )
    expectedSubtitles.forEach { (mode, descRes) ->
      composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
        .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.option(mode)))
      composeTestRule.onNodeWithText(context.getString(descRes)).assertIsDisplayed()
    }

    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(UsbLockSettingsTestTags.PRESETS_ROW))
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.OFF)).performClick()
    assertThat(selectedModes).isEqualTo(0)
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.preset(UsbLockPreset.OFF)).assertIsSelected().assertIsNotEnabled()
  }

  @Test
  fun `clicking back emits NavigateBackClicked`() {
    setContent(LabsSettingsState())
    val description = ApplicationProvider.getApplicationContext<Application>().getString(R.string.AppSettingsScreen__go_back)

    composeTestRule.onNodeWithContentDescription(description).performClick()

    assertThat(events).containsExactly(LabsSettingsEvent.NavigateBackClicked)
  }

  @Test
  fun `App updates is hidden when disabled`() {
    setContent(LabsSettingsState())
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_APP_UPDATES).assertDoesNotExist()
  }

  @Test
  fun `App updates invokes its destination callback when enabled`() {
    var clicked = false
    setContent(LabsSettingsState(), showAppUpdates = true) { clicked = true }
    val tag = CollieSettingsTestTags.ROW_APP_UPDATES
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(tag))
    composeTestRule.onNodeWithTag(tag).assertIsDisplayed().performClick()

    assertThat(clicked).isTrue()
  }

  @Test
  fun `group privacy is hidden when feature entry point is disabled`() {
    composeTestRule.setContent {
      CollieSettingsScreen(state = LabsSettingsState(), onEvent = {}, showGroupPrivacy = false)
    }

    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_GROUP_PRIVACY).assertDoesNotExist()
  }

  @Test
  fun `group privacy appears after app updates and before Hardening and Labs when enabled`() {
    var opened = false
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showSwipeToReplyDirection = true,
        showSwipeToArchive = true,
        onTextFiltersClick = {},
        showVoiceNoteAudioFocus = true,
        showAppUpdates = true,
        showGroupPrivacy = true,
        showHardening = true,
        onGroupPrivacyClicked = { opened = true }
      )
    }

    scrollTo(CollieSettingsTestTags.ROW_APP_UPDATES)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_APP_UPDATES).assertIsDisplayed()
    val updatesPos = positionOf(CollieSettingsTestTags.ROW_APP_UPDATES)

    scrollTo(CollieSettingsTestTags.SECTION_CHATS)
    val chatsPos = positionOf(CollieSettingsTestTags.SECTION_CHATS)

    scrollTo(CollieSettingsTestTags.ROW_SWIPE_TO_REPLY)
    val swipeToReplyPos = positionOf(CollieSettingsTestTags.ROW_SWIPE_TO_REPLY)

    scrollTo(CollieSettingsTestTags.ROW_SWIPE_TO_ARCHIVE)
    val swipeToArchivePos = positionOf(CollieSettingsTestTags.ROW_SWIPE_TO_ARCHIVE)

    scrollTo(CollieSettingsTestTags.ROW_TEXT_FILTERS)
    val textFiltersPos = positionOf(CollieSettingsTestTags.ROW_TEXT_FILTERS)

    scrollTo(CollieSettingsTestTags.ROW_VOICE_NOTE_AUDIO_FOCUS)
    val audioFocusPos = positionOf(CollieSettingsTestTags.ROW_VOICE_NOTE_AUDIO_FOCUS)

    scrollTo(CollieSettingsTestTags.ROW_GROUP_PRIVACY)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_GROUP_PRIVACY).assertIsDisplayed()
    val privacyPos = positionOf(CollieSettingsTestTags.ROW_GROUP_PRIVACY)

    scrollTo(CollieSettingsTestTags.SECTION_HARDENING)
    composeTestRule.onNodeWithText("Hardening").assertIsDisplayed()
    val hardeningPos = positionOf(CollieSettingsTestTags.SECTION_HARDENING)

    scrollTo(CollieSettingsTestTags.SECTION_LABS)
    composeTestRule.onNodeWithText("Labs").assertIsDisplayed()
    val labsPos = positionOf(CollieSettingsTestTags.SECTION_LABS)

    assertOrdered(updatesPos, chatsPos)
    assertOrdered(chatsPos, swipeToReplyPos)
    assertOrdered(swipeToReplyPos, swipeToArchivePos)
    assertOrdered(swipeToArchivePos, textFiltersPos)
    assertOrdered(textFiltersPos, audioFocusPos)
    assertOrdered(audioFocusPos, privacyPos)
    assertOrdered(privacyPos, hardeningPos)
    assertOrdered(hardeningPos, labsPos)

    scrollTo(CollieSettingsTestTags.ROW_GROUP_PRIVACY)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_GROUP_PRIVACY)
      .assertIsDisplayed()
      .performSemanticsAction(SemanticsActions.OnClick)
    composeTestRule.runOnIdle { assertThat(opened).isTrue() }
  }

  @Test
  fun `privacy section header wraps calls when group privacy is hidden`() {
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showGroupPrivacy = false,
        showCalls = true
      )
    }

    scrollTo(CollieSettingsTestTags.SECTION_PRIVACY)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_PRIVACY).assertIsDisplayed()
    val sectionPos = positionOf(CollieSettingsTestTags.SECTION_PRIVACY)
    scrollTo(CollieSettingsTestTags.ROW_CALLS)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_CALLS).assertIsDisplayed()
    val callsPos = positionOf(CollieSettingsTestTags.ROW_CALLS)

    assertOrdered(sectionPos, callsPos)
  }

  @Test
  fun `privacy section header is hidden when both group privacy and calls are hidden`() {
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showGroupPrivacy = false,
        showCalls = false
      )
    }

    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_PRIVACY).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_GROUP_PRIVACY).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_CALLS).assertDoesNotExist()
  }

  @Test
  fun `text filters row renders with summary and invokes its callback`() {
    var clicked = false
    var activeCount by mutableStateOf(0)
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        onTextFiltersClick = { clicked = true },
        textFiltersActiveCount = activeCount
      )
    }

    val tag = CollieSettingsTestTags.ROW_TEXT_FILTERS
    scrollTo(tag)
    composeTestRule.onNodeWithTag(tag).assertIsDisplayed().performClick()
    composeTestRule.onNodeWithText("Collapse messages matching words or phrases you choose.").assertIsDisplayed()
    composeTestRule.onNodeWithText("Off").assertIsDisplayed()
    assertThat(clicked).isTrue()

    composeTestRule.runOnIdle { activeCount = 1 }
    composeTestRule.onNodeWithText("1 filter").assertIsDisplayed()

    composeTestRule.runOnIdle { activeCount = 3 }
    composeTestRule.onNodeWithText("3 filters").assertIsDisplayed()
  }

  @Test
  fun `keep music playing while recording is off by default and can be enabled`() {
    var enabled = false
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showVoiceNoteAudioFocus = true,
        keepMusicPlayingWhileRecording = false,
        onKeepMusicPlayingWhileRecordingChanged = { enabled = it }
      )
    }

    val tag = CollieSettingsTestTags.ROW_VOICE_NOTE_AUDIO_FOCUS
    scrollTo(tag)
    switchIn(tag).assertIsOff()
    composeTestRule.onNodeWithTag(tag).performClick()
    assertThat(enabled).isTrue()
  }

  @Test
  fun `enabled keep music playing setting can be disabled`() {
    var enabled = true
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = {},
        showVoiceNoteAudioFocus = true,
        keepMusicPlayingWhileRecording = true,
        onKeepMusicPlayingWhileRecordingChanged = { enabled = it }
      )
    }

    val tag = CollieSettingsTestTags.ROW_VOICE_NOTE_AUDIO_FOCUS
    scrollTo(tag)
    switchIn(tag).assertIsOn()
    composeTestRule.onNodeWithTag(tag).performClick()
    assertThat(enabled).isFalse()
  }

  @Test
  fun `the three public features emit their enable events`() {
    setContent(LabsSettingsState())

    val expected = mapOf(
      CollieSettingsTestTags.ROW_STORY_ARCHIVE to LabsSettingsEvent.StoryArchiveToggled(true),
      CollieSettingsTestTags.ROW_BETTER_SEARCH to LabsSettingsEvent.BetterSearchToggled(true),
      CollieSettingsTestTags.ROW_STARRED_MESSAGES to LabsSettingsEvent.StarredMessagesToggled(true)
    )

    expected.forEach { (tag, event) ->
      events.clear()
      scrollTo(tag)
      switchIn(tag).assertIsOff()
      composeTestRule.onNodeWithTag(tag).performClick()

      assertThat(events).containsExactly(event)
    }
  }

  @Test
  fun `enabled public features render as on and can be disabled`() {
    setContent(LabsSettingsState(storyArchive = true, betterSearch = true, starredMessages = true))

    val expected = mapOf(
      CollieSettingsTestTags.ROW_STORY_ARCHIVE to LabsSettingsEvent.StoryArchiveToggled(false),
      CollieSettingsTestTags.ROW_BETTER_SEARCH to LabsSettingsEvent.BetterSearchToggled(false),
      CollieSettingsTestTags.ROW_STARRED_MESSAGES to LabsSettingsEvent.StarredMessagesToggled(false)
    )

    expected.forEach { (tag, event) ->
      events.clear()
      scrollTo(tag)
      switchIn(tag).assertIsOn()
      composeTestRule.onNodeWithTag(tag).performClick()

      assertThat(events).containsExactly(event)
    }
  }

  @Test
  fun `internal experiments are not offered even when their flags are enabled`() {
    setContent(
      LabsSettingsState(
        individualChatPlaintextExport = true,
        incognito = true,
        improvedMessageDeletion = true
      )
    )

    val publicRows = listOf(
      CollieSettingsTestTags.ROW_STORY_ARCHIVE,
      CollieSettingsTestTags.ROW_BETTER_SEARCH,
      CollieSettingsTestTags.ROW_STARRED_MESSAGES
    )
    publicRows.forEach { tag ->
      scrollTo(tag)
      composeTestRule.onNodeWithTag(tag).assertIsDisplayed()
      composeTestRule.onNodeWithTag(LabsSettingsTestTags.ROW_INDIVIDUAL_CHAT_PLAINTEXT_EXPORT).assertDoesNotExist()
      composeTestRule.onNodeWithTag(LabsSettingsTestTags.ROW_INCOGNITO).assertDoesNotExist()
      composeTestRule.onNodeWithTag(LabsSettingsTestTags.ROW_IMPROVED_MESSAGE_DELETION).assertDoesNotExist()
    }
  }

  @Test
  fun `Offline translation row appears in Chats section with live status and handles clicks`() {
    var clicked = false
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = LabsSettingsState(),
        onEvent = { events += it },
        offlineTranslationStatus = "Needs access",
        onOfflineTranslationClick = { clicked = true }
      )
    }

    scrollTo(CollieSettingsTestTags.ROW_OFFLINE_TRANSLATION)
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SECTION_CHATS).assertIsDisplayed()
    composeTestRule.onNodeWithText("Offline translation").assertIsDisplayed()
    composeTestRule.onNodeWithText("Needs access").assertIsDisplayed()
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSLATION).performClick()
    assertThat(clicked).isTrue()
  }

  private fun switchIn(rowTag: String) = composeTestRule.onNode(isToggleable() and hasAnyAncestor(hasTestTag(rowTag)))

  private fun setContent(state: LabsSettingsState, showAppUpdates: Boolean = false, showBluetoothVoiceNoteInput: Boolean = false, onAppUpdatesClick: () -> Unit = {}) {
    composeTestRule.setContent {
      CollieSettingsScreen(
        state = state,
        onEvent = { events += it },
        showAppUpdates = showAppUpdates,
        onAppUpdatesClick = onAppUpdatesClick,
        showBluetoothVoiceNoteInput = showBluetoothVoiceNoteInput
      )
    }
  }

  private fun scrollTo(testTag: String) {
    composeTestRule.onNodeWithTag(CollieSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(testTag))
  }

  private fun scrollPosition(): Float = composeTestRule.onNodeWithTag(CollieSettingsTestTags.SCROLLER)
    .fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

  private fun positionOf(testTag: String): Pair<Float, Float> =
    scrollPosition() to composeTestRule.onNodeWithTag(testTag).fetchSemanticsNode().boundsInRoot.top

  private fun assertOrdered(first: Pair<Float, Float>, second: Pair<Float, Float>) {
    if (first.first == second.first) {
      assertThat(first.second).isLessThanOrEqualTo(second.second)
    } else {
      assertThat(first.first).isLessThanOrEqualTo(second.first)
    }
  }
}
