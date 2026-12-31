/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.collie.translation.ipc.v1.CapabilitySnapshot
import org.collie.translation.ipc.v1.RouteCapability
import org.collie.translation.ipc.v1.TranslationContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.ui.CoreUiDependenciesRule
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class InlineTranslationSettingTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @get:Rule
  val coreUiDependenciesRule = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  private val context: Application
    get() = ApplicationProvider.getApplicationContext()

  @Test
  fun activeBannerShowsRouteAndOpensOptions() {
    var opened = false
    composeTestRule.setContent {
      SignalTheme {
        InlineTranslationBanner(route = "Spanish → English", hasWallpaper = false, onOptions = { opened = true }, modifier = Modifier.testTag("banner"))
      }
    }
    composeTestRule.onNodeWithText("Spanish → English").assertIsDisplayed()
    val options = composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__options))
    val height = options.getUnclippedBoundsInRoot().let { it.bottom - it.top }
    assertTrue(height >= 48.dp)
    composeTestRule.onNodeWithTag("banner").assertHeightIsEqualTo(height + 2.dp)
    options.performClick()
    assertTrue(opened)
  }

  @Test
  fun resolveProviderChoicesDistinguishesNotInstalledIncompatibleAndAuthorizationStates() {
    assertEquals(
      CollieglotStatus.NOT_INSTALLED,
      resolveProviderChoices(
        installState = CollieglotInstallState.NOT_INSTALLED,
        hasService = false,
        onboardingAvailable = false,
        capabilities = null
      ).status
    )

    assertEquals(
      CollieglotStatus.INCOMPATIBLE_VERSION,
      resolveProviderChoices(
        installState = CollieglotInstallState.UNAPPROVED_VERSION,
        hasService = false,
        onboardingAvailable = false,
        capabilities = null
      ).status
    )

    val authRequired = resolveProviderChoices(
      installState = CollieglotInstallState.VERIFIED,
      hasService = true,
      onboardingAvailable = true,
      capabilities = capabilitySnapshot(statusCode = TranslationContract.STATUS_GRANT_REQUIRED)
    )
    assertEquals(CollieglotStatus.AUTHORIZATION_REQUIRED, authRequired.status)
    assertTrue(authRequired.setupAvailable)
    assertTrue(authRequired.ready.isEmpty())

    val noPacks = resolveProviderChoices(
      installState = CollieglotInstallState.VERIFIED,
      hasService = true,
      onboardingAvailable = true,
      capabilities = capabilitySnapshot(statusCode = TranslationContract.STATUS_OK, routes = emptyList())
    )
    assertEquals(CollieglotStatus.NO_LANGUAGE_PACKS, noPacks.status)
    assertTrue(noPacks.setupAvailable)

    val ready = resolveProviderChoices(
      installState = CollieglotInstallState.VERIFIED,
      hasService = true,
      onboardingAvailable = true,
      capabilities = capabilitySnapshot(
        statusCode = TranslationContract.STATUS_OK,
        routes = listOf(route("es", "en"), route("de", "en"))
      )
    )
    assertEquals(CollieglotStatus.READY, ready.status)
    assertEquals(
      listOf(TranslationDirection("de", "en"), TranslationDirection("es", "en")),
      ready.ready
    )

    val denied = resolveProviderChoices(
      installState = CollieglotInstallState.VERIFIED,
      hasService = true,
      onboardingAvailable = true,
      capabilities = capabilitySnapshot(statusCode = TranslationContract.STATUS_NOT_AUTHORIZED)
    )
    assertEquals(CollieglotStatus.UNAVAILABLE, denied.status)
    assertFalse(denied.setupAvailable)
  }

  @Test
  fun pickerShowsClearAuthorizationPromptAndActionWhenGrantIsRequired() {
    var launchedOnboarding = false
    var turnedOff = false
    val saved = TranslationDirection("es", "en")

    composeTestRule.setContent {
      SignalTheme {
        InlineTranslationPickerDialogContent(
          saved = saved,
          choices = ProviderChoices(
            status = CollieglotStatus.AUTHORIZATION_REQUIRED,
            setupAvailable = true
          ),
          locale = Locale.US,
          onSave = { direction, _ -> if (direction == null) turnedOff = true },
          onLaunchOnboarding = { launchedOnboarding = true },
          onRetry = {},
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__auth_needed_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__auth_needed_body)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__selected_needs_authorization)).assertIsDisplayed()

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__authorize_action)).performClick()
    assertTrue(launchedOnboarding)

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__menu_turn_off)).performScrollTo().performClick()
    assertTrue(turnedOff)
  }

  @Test
  fun pickerDistinguishesAuthorizedWithNoPacksFromNotInstalledAndIncompatible() {
    var launchedOnboarding = false

    composeTestRule.setContent {
      SignalTheme {
        InlineTranslationPickerDialogContent(
          saved = null,
          choices = ProviderChoices(
            status = CollieglotStatus.NO_LANGUAGE_PACKS,
            setupAvailable = true
          ),
          locale = Locale.US,
          onSave = { _, _ -> },
          onLaunchOnboarding = { launchedOnboarding = true },
          onRetry = {},
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__no_packs_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__no_directions)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__open_collieglot)).performClick()
    assertTrue(launchedOnboarding)
  }

  @Test
  fun pickerKeepsChangesUntilOk() {
    val saves = mutableListOf<Pair<TranslationDirection?, Set<String>>>()
    var managed = false
    var dismissed = false
    composeTestRule.setContent {
      SignalTheme {
        InlineTranslationPickerDialogContent(
          saved = TranslationDirection("es", "en"),
          choices = readyChoices,
          locale = Locale.US,
          onSave = { direction, flags -> saves += direction to flags },
          onLaunchOnboarding = { managed = true },
          onRetry = {},
          onDismiss = { dismissed = true }
        )
      }
    }

    click(R.string.InlineTranslation__pair_from)
    composeTestRule.onNodeWithText("Spanish").assertIsSelected()
    composeTestRule.onNodeWithText("German").performClick()
    click(R.string.InlineTranslation__preview)
    assertTrue(saves.isEmpty())
    click(R.string.InlineTranslation__manage_packs)
    assertTrue(managed)
    composeTestRule.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
    assertTrue(dismissed)
    assertTrue(saves.isEmpty())

    composeTestRule.onNodeWithText(context.getString(android.R.string.ok)).performClick()
    assertEquals(listOf(TranslationDirection("de", "en") to setOf("preview")), saves)
  }

  @Test
  fun pickerDetectsEveryInstalledLanguageAndTurnsOff() {
    val saves = mutableListOf<Pair<TranslationDirection?, Set<String>>>()
    composeTestRule.setContent {
      SignalTheme {
        InlineTranslationPickerDialogContent(
          saved = TranslationDirection("es", "en"),
          choices = readyChoices,
          locale = Locale.US,
          onSave = { direction, flags -> saves += direction to flags },
          onLaunchOnboarding = {},
          onRetry = {},
          onDismiss = {}
        )
      }
    }

    click(R.string.InlineTranslation__pair_from)
    click(R.string.InlineTranslation__detect)
    composeTestRule.onNodeWithText(context.getString(android.R.string.ok)).performClick()
    click(R.string.InlineTranslation__enabled)
    composeTestRule.onNodeWithText(context.getString(android.R.string.ok)).performClick()
    assertEquals(listOf(TranslationDirection("es", "en") to setOf("auto", "source-de"), null to emptySet()), saves)
  }

  @Test
  fun draftStartsWithTheDeviceLanguageAndPivotsOnlyWhenNeeded() {
    val directions = setOf(TranslationDirection("es", "en"), TranslationDirection("en", "de"), TranslationDirection("fr", "de"), TranslationDirection("fr", "en"))
    val pivot = InlineTranslationCapabilities(1, 1, 100, 100, 100, 100, directions, englishPivot = true)
    val choices = ProviderChoices(CollieglotStatus.READY, directions.toList(), pivot = pivot)
    assertEquals(TranslationMode.VIA_ENGLISH, choices.route("es", "de")?.mode)
    assertEquals(TranslationMode.DIRECT, choices.route("fr", "de")?.mode)
    assertEquals(null, choices.route("de", "es"))

    val draft = requireNotNull(TranslationDraft.from(null, emptySet(), startEnabled = true, choices = choices, locale = Locale.GERMANY))
    assertEquals("de", draft.target)
    val auto = draft.copy(source = "fr", auto = true, sources = setOf("fr", "es"))
    assertEquals(setOf("auto", "source-es", "via-es"), auto.flags(choices))
    // Reopening the saved chat shows the same choices.
    assertEquals(auto, TranslationDraft.from(auto.direction(choices), auto.flags(choices), startEnabled = false, choices = choices, locale = Locale.GERMANY))
    // English cannot be both the source and the target.
    assertEquals(setOf("fr", "es"), auto.copy(sources = setOf("fr", "es", "en")).withTarget("en", choices).sources)
  }

  @Test
  fun setupDialogGuidesUserThroughAuthorizationAndLaunchesOnboarding() {
    var launched = false

    composeTestRule.setContent {
      SignalTheme {
        CollieglotSetupDialog(
          choices = ProviderChoices(
            status = CollieglotStatus.AUTHORIZATION_REQUIRED,
            setupAvailable = true
          ),
          onLaunchOnboarding = { launched = true },
          onRetry = {},
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__setup_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__auth_needed_title)).assertIsDisplayed()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.RELEASES_LINK).assertDoesNotExist()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__authorize_action)).performClick()
    assertTrue(launched)
  }

  @Test
  fun formatCollieglotSignerFingerprintGroupsUppercaseHexAndHandlesBlankOrNull() {
    val sampleSigner = "1bbe9d70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25"
    val expectedFormatted = "1BBE 9D70 0135 39DF A950 F604 2169 B28C 832C AD61 CD0D C547 573C BDFE 92C4 CE25"

    assertEquals(expectedFormatted, formatCollieglotSignerFingerprint(sampleSigner))
    assertEquals("1BBE 9D70 0135 39DF", formatCollieglotSignerFingerprint("1b:be:9d:70 01:35:39:df"))
    assertEquals("", formatCollieglotSignerFingerprint(null))
    assertEquals("", formatCollieglotSignerFingerprint("   "))
    assertEquals(
      sampleSigner,
      canonicalCollieglotSignerFingerprint("1B:BE 9D:70\n013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25")
    )
    assertEquals("", canonicalCollieglotSignerFingerprint(null))
  }

  @Test
  fun copyCollieglotFingerprintWritesCanonicalLowercaseHexAndRejectsBlankOrNull() {
    val sampleSigner = "1B:BE 9D70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25"
    val expectedCanonical = "1bbe9d70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25"

    assertFalse(copyCollieglotFingerprint(context, null))
    assertFalse(copyCollieglotFingerprint(context, "   "))

    assertTrue(copyCollieglotFingerprint(context, sampleSigner))
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    assertEquals(expectedCanonical, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
  }

  @Test
  fun openCollieglotReleasesHandlesNonActivityContextAndLaunchErrors() {
    val nonActivityContext = mockk<Context>(relaxed = true)
    val startedIntent = slot<Intent>()
    every { nonActivityContext.startActivity(capture(startedIntent)) } returns Unit

    assertTrue(openCollieglotReleases(nonActivityContext))
    assertEquals(Intent.ACTION_VIEW, startedIntent.captured.action)
    assertEquals(COLLIEGLOT_RELEASES_URL, startedIntent.captured.dataString)
    assertTrue(startedIntent.captured.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)

    every { nonActivityContext.startActivity(any()) } throws ActivityNotFoundException("no browser")
    assertFalse(openCollieglotReleases(nonActivityContext))

    every { nonActivityContext.startActivity(any()) } throws SecurityException("denied")
    assertFalse(openCollieglotReleases(nonActivityContext))
  }

  @Test
  fun setupDialogNotInstalledShowsFormattedFingerprintCopiesCanonicalHexAndOpensReleases() {
    val sampleSigner = "1bbe9d70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25"
    val expectedFormatted = "1BBE 9D70 0135 39DF A950 F604 2169 B28C 832C AD61 CD0D C547 573C BDFE 92C4 CE25"
    var copiedValue: String? = null
    var releasesOpened = false
    var dismissed = false

    composeTestRule.setContent {
      SignalTheme {
        CollieglotSetupDialog(
          choices = ProviderChoices(status = CollieglotStatus.NOT_INSTALLED),
          onLaunchOnboarding = {},
          onRetry = {},
          onDismiss = { dismissed = true },
          expectedSignerSha256 = sampleSigner,
          onOpenReleases = { releasesOpened = true },
          onCopyFingerprint = {
            copiedValue = it
            true
          }
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__not_installed_title)).assertIsDisplayed()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT).performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithText(expectedFormatted).assertIsDisplayed()

    val copyButton = composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.COPY_FINGERPRINT_BUTTON).performScrollTo()
    val copyHeight = copyButton.getUnclippedBoundsInRoot().let { it.bottom - it.top }
    assertTrue("Copy fingerprint touch target must be at least 48dp", copyHeight >= 48.dp)
    copyButton.performClick()
    assertEquals(sampleSigner, copiedValue)
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__copied)).assertIsDisplayed()

    val releasesLink = composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.RELEASES_LINK).performScrollTo()
    val linkHeight = releasesLink.getUnclippedBoundsInRoot().let { it.bottom - it.top }
    assertTrue("Releases link touch target must be at least 48dp", linkHeight >= 48.dp)
    releasesLink.performClick()
    assertTrue(releasesOpened)

    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.CLOSE_BUTTON).performClick()
    assertTrue(dismissed)
  }

  @Test
  fun setupDialogIncompatibleVersionShowsFingerprintAndReleasesLink() {
    val sampleSigner = "1bbe9d70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25"
    val expectedFormatted = "1BBE 9D70 0135 39DF A950 F604 2169 B28C 832C AD61 CD0D C547 573C BDFE 92C4 CE25"
    var releasesOpened = false

    composeTestRule.setContent {
      SignalTheme {
        CollieglotSetupDialog(
          choices = ProviderChoices(status = CollieglotStatus.INCOMPATIBLE_VERSION),
          onLaunchOnboarding = {},
          onRetry = {},
          onDismiss = {},
          expectedSignerSha256 = sampleSigner,
          onOpenReleases = { releasesOpened = true }
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__incompatible_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(expectedFormatted).performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.RELEASES_LINK).performScrollTo().performClick()
    assertTrue(releasesOpened)
  }

  @Test
  fun setupDialogHidesFingerprintCardWhenPinIsNullOrBlankWhileKeepingReleasesLink() {
    composeTestRule.setContent {
      SignalTheme {
        CollieglotSetupDialog(
          choices = ProviderChoices(status = CollieglotStatus.NOT_INSTALLED),
          onLaunchOnboarding = {},
          onRetry = {},
          onDismiss = {},
          expectedSignerSha256 = null,
          onOpenReleases = {}
        )
      }
    }

    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.STATUS_CARD).assertIsDisplayed()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.COPY_FINGERPRINT_BUTTON).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.RELEASES_LINK).performScrollTo().assertIsDisplayed()
  }

  @Test
  fun setupDialogReadyKeepsManageActionAndHidesSetupFingerprintAndReleasesLink() {
    val sampleSigner = "1bbe9d70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25"
    var launched = false

    composeTestRule.setContent {
      SignalTheme {
        CollieglotSetupDialog(
          choices = readyChoices,
          onLaunchOnboarding = { launched = true },
          onRetry = {},
          onDismiss = {},
          expectedSignerSha256 = sampleSigner,
          onOpenReleases = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__setup_ready_title)).assertIsDisplayed()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.RELEASES_LINK).assertDoesNotExist()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__manage_collieglot)).performClick()
    assertTrue(launched)
  }

  @Test
  fun setupDialogNoPacksHidesFingerprintAndReleasesLinkAndOpensCollieglot() {
    val sampleSigner = "1bbe9d70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25"
    var launched = false

    composeTestRule.setContent {
      SignalTheme {
        CollieglotSetupDialog(
          choices = ProviderChoices(
            status = CollieglotStatus.NO_LANGUAGE_PACKS,
            setupAvailable = true
          ),
          onLaunchOnboarding = { launched = true },
          onRetry = {},
          onDismiss = {},
          expectedSignerSha256 = sampleSigner,
          onOpenReleases = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__no_packs_title)).assertIsDisplayed()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.RELEASES_LINK).assertDoesNotExist()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__open_collieglot)).performClick()
    assertTrue(launched)
  }

  @Test
  fun setupDialogUnavailableHidesFingerprintAndReleasesLink() {
    val sampleSigner = "1bbe9d70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25"
    var retried = false

    composeTestRule.setContent {
      SignalTheme {
        CollieglotSetupDialog(
          choices = ProviderChoices(status = CollieglotStatus.UNAVAILABLE),
          onLaunchOnboarding = {},
          onRetry = { retried = true },
          onDismiss = {},
          expectedSignerSha256 = sampleSigner,
          onOpenReleases = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__unavailable_title)).assertIsDisplayed()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT).assertDoesNotExist()
    composeTestRule.onNodeWithTag(CollieglotSetupDialogTestTags.RELEASES_LINK).assertDoesNotExist()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__retry)).performClick()
    assertTrue(retried)
  }

  @Test
  fun pickerShowsNotInstalledAndIncompatibleMessagesWithoutAuthorizeAction() {
    composeTestRule.setContent {
      SignalTheme {
        InlineTranslationPickerDialogContent(
          saved = null,
          choices = ProviderChoices(status = CollieglotStatus.INCOMPATIBLE_VERSION),
          locale = Locale.US,
          onSave = { _, _ -> },
          onLaunchOnboarding = {},
          onRetry = {},
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__incompatible_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__incompatible_body)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__authorize_action)).assertDoesNotExist()
  }

  @Test
  fun pickerShowsRetryActionWhenProviderIsUnavailable() {
    var retried = false

    composeTestRule.setContent {
      SignalTheme {
        InlineTranslationPickerDialogContent(
          saved = null,
          choices = ProviderChoices(status = CollieglotStatus.UNAVAILABLE),
          locale = Locale.US,
          onSave = { _, _ -> },
          onLaunchOnboarding = {},
          onRetry = { retried = true },
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__unavailable_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.InlineTranslation__retry)).performClick()
    assertTrue(retried)
  }

  private val readyChoices = ProviderChoices(
    status = CollieglotStatus.READY,
    ready = listOf(TranslationDirection("de", "en"), TranslationDirection("es", "en")),
    setupAvailable = true
  )

  private fun click(text: Int) = composeTestRule.onNodeWithText(context.getString(text)).performScrollTo().performClick()

  private fun capabilitySnapshot(
    statusCode: Int,
    routes: List<RouteCapability> = emptyList()
  ): CapabilitySnapshot = CapabilitySnapshot().apply {
    this.statusCode = statusCode
    protocolVersion = InlineTranslationCapabilities.VERSION
    minSupportedClientVersion = InlineTranslationCapabilities.VERSION
    capabilityEpoch = 1
    grantEpoch = 1
    providerFlags = TranslationContract.FLAG_SUPPORTS_PAIR_SETUP_INTENT
    maxInputUtf16 = TranslationContract.MAX_INPUT_UTF16
    maxInputUtf8 = TranslationContract.MAX_INPUT_UTF8
    maxOutputUtf16 = TranslationContract.MAX_OUTPUT_UTF16
    maxOutputUtf8 = TranslationContract.MAX_OUTPUT_UTF8
    maxOutstandingPerCaller = 1
    this.routes = routes
  }

  private fun route(source: String, target: String): RouteCapability = RouteCapability().apply {
    sourceTag = source
    targetTag = target
    readiness = TranslationContract.READINESS_READY
    supportedDetectionModes = TranslationContract.DETECTION_FIXED_SOURCE
  }
}
