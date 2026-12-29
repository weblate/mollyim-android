/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.usernameedit

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isLessThanOrEqualTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UsernameEditScreenTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private val events = mutableListOf<UsernameEditEvent>()

  private val reserved = UsernameEditState(
    nickname = "spider",
    discriminator = "42",
    showDiscriminator = true,
    username = "spider.42",
    button = UsernameEditState.Button.SUBMIT
  )

  @Test
  fun givenNoGenerateNickname_whenIDisplayScreen_thenIExpectNoGenerateButtonOrAnnouncement() {
    setContent(UsernameEditState(canGenerateNickname = false, generatedNickname = "Abcdef123456"))

    composeTestRule.onNodeWithText("Generate nickname").assertDoesNotExist()
    composeTestRule.onNodeWithTag(UsernameEditTestTags.GENERATE_NICKNAME_BUTTON).assertDoesNotExist()
    composeTestRule.onNodeWithTag(UsernameEditTestTags.GENERATE_MEMORABLE_NICKNAME_BUTTON).assertDoesNotExist()
    composeTestRule.onNodeWithTag(UsernameEditTestTags.GENERATED_NICKNAME_ANNOUNCEMENT).assertDoesNotExist()
  }

  @Test
  fun givenCanGenerateNickname_whenIClickGenerate_thenIExpectGenerateNicknameClickedEvent() {
    setContent(UsernameEditState(canGenerateNickname = true))

    composeTestRule.onNodeWithContentDescription("Generate nickname, Random characters")
      .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Text))
      .performClick()
    composeTestRule.onNodeWithContentDescription("Generate nickname, Words and digits")
      .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Text))
      .performClick()

    assertThat(events).containsExactly(
      UsernameEditEvent.GenerateNicknameClicked.RANDOM_CHARACTERS,
      UsernameEditEvent.GenerateNicknameClicked.WORDS_AND_DIGITS
    )
  }

  @Test
  fun givenCanGenerateNickname_whenIDisplayScreen_thenGenerateButtonIsPlacedAboveNicknameField() {
    setContent(UsernameEditState(canGenerateNickname = true))

    val generateBounds = composeTestRule.onNodeWithTag(UsernameEditTestTags.GENERATE_NICKNAME_BUTTON)
      .assertIsDisplayed()
      .assertIsEnabled()
      .getUnclippedBoundsInRoot()
    val memorableBounds = composeTestRule.onNodeWithTag(UsernameEditTestTags.GENERATE_MEMORABLE_NICKNAME_BUTTON)
      .assertIsDisplayed()
      .assertIsEnabled()
      .getUnclippedBoundsInRoot()
    val fieldBounds = composeTestRule.onNodeWithTag(UsernameEditTestTags.NICKNAME_INPUT)
      .assertIsDisplayed()
      .getUnclippedBoundsInRoot()

    assertThat(generateBounds.bottom).isLessThanOrEqualTo(fieldBounds.top)
    assertThat(memorableBounds.bottom).isLessThanOrEqualTo(fieldBounds.top)
  }

  @Test
  fun givenGeneratedNickname_whenIDisplayScreen_thenPoliteLiveRegionAnnouncesIt() {
    setContent(UsernameEditState(canGenerateNickname = true, nickname = "Abcdef123456", generatedNickname = "Abcdef123456"))

    composeTestRule.onNodeWithTag(UsernameEditTestTags.GENERATED_NICKNAME_ANNOUNCEMENT)
      .assertExists()
      .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
      .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Generated nickname Abcdef123456")))
  }

  @Test
  fun givenGeneratedNickname_whenCleared_thenPoliteLiveRegionClearsAnnouncement() {
    var state by mutableStateOf(
      UsernameEditState(canGenerateNickname = true, nickname = "Abcdef123456", generatedNickname = "Abcdef123456")
    )
    composeTestRule.setContent {
      UsernameEditScreen(state = state, onEvent = { events += it })
    }

    composeTestRule.onNodeWithContentDescription("Generated nickname Abcdef123456").assertExists()

    state = state.copy(nickname = "custom", generatedNickname = null)
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithContentDescription("Generated nickname Abcdef123456").assertDoesNotExist()
    composeTestRule.onNodeWithTag(UsernameEditTestTags.GENERATED_NICKNAME_ANNOUNCEMENT)
      .assertExists()
      .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
      .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
  }

  @Test
  fun whenITypeANickname_thenIExpectNicknameChangedEvent() {
    setContent(UsernameEditState())

    nicknameInput().performTextReplacement("spider")
    composeTestRule.waitForIdle()

    assertThat(events).contains(UsernameEditEvent.NicknameChanged("spider"))
  }

  @Test
  fun givenStateThatLagsBehindTyping_whenAnOlderNicknameComesBack_thenIExpectTheFieldToKeepWhatWasTyped() {
    var state by mutableStateOf(UsernameEditState())
    composeTestRule.setContent {
      UsernameEditScreen(state = state, onEvent = { events += it })
    }

    nicknameInput().performTextReplacement("sp")
    composeTestRule.waitForIdle()
    nicknameInput().performTextReplacement("spider")
    composeTestRule.waitForIdle()

    state = UsernameEditState(nickname = "sp")
    composeTestRule.waitForIdle()

    nicknameInput().assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("spider")))
  }

  @Test
  fun givenANicknameTheViewModelSets_whenIDisplayIt_thenIExpectTheFieldToShowIt() {
    var state by mutableStateOf(UsernameEditState())
    composeTestRule.setContent {
      UsernameEditScreen(state = state, onEvent = { events += it })
    }

    state = UsernameEditState(nickname = "venom")
    composeTestRule.waitForIdle()

    nicknameInput().assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("venom")))
  }

  @Test
  fun whenITypeADiscriminator_thenIExpectDiscriminatorChangedEvent() {
    setContent(reserved)

    composeTestRule.onNodeWithTag(UsernameEditTestTags.DISCRIMINATOR_INPUT).performTextReplacement("77")

    assertThat(events).contains(UsernameEditEvent.DiscriminatorChanged("77"))
  }

  @Test
  fun givenNoDiscriminator_whenIDisplayScreen_thenIExpectNoDiscriminatorField() {
    setContent(UsernameEditState(nickname = "spider"))

    composeTestRule.onNodeWithTag(UsernameEditTestTags.DISCRIMINATOR_INPUT).assertDoesNotExist()
  }

  @Test
  fun givenAReservation_whenIDisplayScreen_thenIExpectTheReservedUsername() {
    setContent(reserved)

    composeTestRule.onNodeWithTag(UsernameEditTestTags.USERNAME).assertTextEquals("spider.42")
  }

  @Test
  fun givenNoUsername_whenIDisplayScreen_thenIExpectAPromptToChooseOne() {
    setContent(UsernameEditState())

    composeTestRule.onNodeWithTag(UsernameEditTestTags.USERNAME).assertTextEquals("Choose your username")
  }

  @Test
  fun givenAReservationInFlight_whenIDisplayScreen_thenIExpectASpinner() {
    setContent(UsernameEditState(nickname = "spider", reserving = true))

    composeTestRule.onNodeWithTag(UsernameEditTestTags.RESERVING).assertExists()
  }

  @Test
  fun givenAnError_whenIDisplayScreen_thenIExpectItBelowTheField() {
    setContent(UsernameEditState(nickname = "1spider", error = UsernameEditState.UsernameError.CANNOT_START_WITH_NUMBER))

    composeTestRule.onNodeWithTag(UsernameEditTestTags.ERROR, useUnmergedTree = true).assertTextEquals("Usernames cannot begin with a number.")
  }

  @Test
  fun givenAReservation_whenIClickSave_thenIExpectSubmitClickedEvent() {
    setContent(reserved)

    composeTestRule.onNodeWithTag(UsernameEditTestTags.BUTTON_SUBMIT)
      .assertIsEnabled()
      .performClick()

    assertThat(events).contains(UsernameEditEvent.SubmitClicked)
  }

  @Test
  fun givenNoReservation_whenIDisplayScreen_thenIExpectSaveDisabled() {
    setContent(UsernameEditState(nickname = "spider"))

    composeTestRule.onNodeWithTag(UsernameEditTestTags.BUTTON_SUBMIT).assertIsNotEnabled()
  }

  @Test
  fun givenAClearedUsername_whenIClickDelete_thenIExpectDeleteClickedEvent() {
    setContent(UsernameEditState(discriminator = "42", showDiscriminator = true, button = UsernameEditState.Button.DELETE))

    composeTestRule.onNodeWithTag(UsernameEditTestTags.BUTTON_SUBMIT).assertDoesNotExist()
    composeTestRule.onNodeWithTag(UsernameEditTestTags.BUTTON_DELETE).performClick()

    assertThat(events).contains(UsernameEditEvent.DeleteClicked)
  }

  @Test
  fun givenASaveInFlight_whenIDisplayScreen_thenIExpectTheFieldsDisabled() {
    setContent(reserved.copy(button = UsernameEditState.Button.SUBMIT_LOADING, canGenerateNickname = true))

    composeTestRule.onNodeWithTag(UsernameEditTestTags.GENERATE_NICKNAME_BUTTON).assertIsNotEnabled()
    composeTestRule.onNodeWithTag(UsernameEditTestTags.GENERATE_MEMORABLE_NICKNAME_BUTTON).assertIsNotEnabled()
    nicknameInput().assertIsNotEnabled()
    composeTestRule.onNodeWithTag(UsernameEditTestTags.DISCRIMINATOR_INPUT).assertIsNotEnabled()
    composeTestRule.onNodeWithTag(UsernameEditTestTags.BUTTON_SUBMIT).assertIsNotEnabled()
  }

  @Test
  fun givenTheResetConfirmation_whenIContinue_thenIExpectResetConfirmedEvent() {
    setContent(reserved.copy(dialog = UsernameEditState.Dialog.ConfirmReset))

    composeTestRule.onNodeWithText("Continue").performClick()

    assertThat(events).contains(UsernameEditEvent.ResetConfirmed)
  }

  @Test
  fun givenTheResetConfirmation_whenICancel_thenIExpectDialogDismissedEvent() {
    setContent(reserved.copy(dialog = UsernameEditState.Dialog.ConfirmReset))

    composeTestRule.onNodeWithText("Cancel").performClick()

    assertThat(events).contains(UsernameEditEvent.DialogDismissed)
  }

  @Test
  fun givenTheRecoveryConfirmation_whenIConfirm_thenIExpectSameUsernameRecoveryConfirmedEvent() {
    setContent(reserved.copy(dialog = UsernameEditState.Dialog.ConfirmSameUsernameRecovery))

    composeTestRule.onNodeWithText("OK").performClick()

    assertThat(events).contains(UsernameEditEvent.SameUsernameRecoveryConfirmed)
  }

  /** The editable node inside the nickname field; the tag sits on the field's decoration around it. */
  private fun nicknameInput(): SemanticsNodeInteraction {
    return composeTestRule.onNode(
      SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText) and
        (hasTestTag(UsernameEditTestTags.NICKNAME_INPUT) or hasAnyAncestor(hasTestTag(UsernameEditTestTags.NICKNAME_INPUT))) and
        !hasTestTag(UsernameEditTestTags.DISCRIMINATOR_INPUT)
    )
  }

  private fun setContent(state: UsernameEditState) {
    composeTestRule.setContent {
      UsernameEditScreen(
        state = state,
        onEvent = { events += it }
      )
    }
  }
}
