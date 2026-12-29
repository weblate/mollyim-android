/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SpeechDogSetupDialogTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @get:Rule
  val coreUiDependenciesRule = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  private val context: Application
    get() = ApplicationProvider.getApplicationContext()

  private val sampleSigner = "391eb53010c70306c918f54d98df3a239680ab6b564ef7d2ada450334ef74962"
  private val expectedFormattedSigner =
    "391E B530 10C7 0306 C918 F54D 98DF 3A23 9680 AB6B 564E F7D2 ADA4 5033 4EF7 4962"

  @Test
  fun `formatSpeechDogSignerFingerprint groups 64 hex chars into uppercase 4-char blocks`() {
    assertEquals(expectedFormattedSigner, formatSpeechDogSignerFingerprint(sampleSigner))
    assertEquals(
      "391E B530 10C7 0306",
      formatSpeechDogSignerFingerprint("39:1e:b5:30 10:c7:03:06")
    )
    assertEquals("", formatSpeechDogSignerFingerprint("   "))
    assertEquals(sampleSigner, canonicalSpeechDogSignerFingerprint("39:1E B5:30\n10C70306c918f54d98df3a239680ab6b564ef7d2ada450334ef74962"))
  }

  @Test
  fun `speechDogStatusLabel maps every install state to a concise row label`() {
    val labels = mutableListOf<String>()
    composeTestRule.setContent {
      SignalTheme {
        labels += speechDogStatusLabel(null)
        labels += speechDogStatusLabel(SpeechDogInstallStatus.NotInstalled)
        labels += speechDogStatusLabel(SpeechDogInstallStatus.UpdateRequired(installedVersion = 10, minimumVersion = 24))
        labels += speechDogStatusLabel(SpeechDogInstallStatus.WrongKey(SpeechDogIdentity.PACKAGE, sampleSigner, 1_000L, revoked = false))
        labels += speechDogStatusLabel(SpeechDogInstallStatus.Verified(ComponentName(SpeechDogIdentity.PACKAGE, "Svc"), 10_042))
      }
    }

    assertEquals(
      listOf(
        context.getString(R.string.CollieVoiceTranscription__status_checking),
        context.getString(R.string.CollieVoiceTranscription__status_not_installed),
        context.getString(R.string.CollieVoiceTranscription__status_update_required),
        context.getString(R.string.CollieVoiceTranscription__status_wrong_key),
        context.getString(R.string.CollieVoiceTranscription__status_ready)
      ),
      labels
    )
  }

  @Test
  fun `NotInstalled dialog shows expected fingerprint, copies canonical hex, and opens releases`() {
    var copiedValue: String? = null
    var releasesOpened = false
    var dismissed = false

    composeTestRule.setContent {
      SignalTheme {
        SpeechDogSetupDialog(
          status = SpeechDogInstallStatus.NotInstalled,
          expectedSignerSha256 = sampleSigner,
          onOpenSpeechDog = {},
          onOpenReleases = { releasesOpened = true },
          onDismiss = { dismissed = true },
          onCopyFingerprint = {
            copiedValue = it
            true
          }
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__setup_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__not_installed_title)).assertIsDisplayed()
    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.SIGNER_FINGERPRINT).performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithText(expectedFormattedSigner).assertIsDisplayed()
    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.OPEN_BUTTON).assertDoesNotExist()

    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.COPY_FINGERPRINT_BUTTON).performScrollTo().performClick()
    assertEquals(sampleSigner, copiedValue)
    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__copied)).assertIsDisplayed()

    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.RELEASES_LINK).performScrollTo().performClick()
    assertTrue(releasesOpened)

    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.CLOSE_BUTTON).performClick()
    assertTrue(dismissed)
  }

  @Test
  fun `UpdateRequired dialog explains required version and shows fingerprint and releases link`() {
    var releasesOpened = false

    composeTestRule.setContent {
      SignalTheme {
        SpeechDogSetupDialog(
          status = SpeechDogInstallStatus.UpdateRequired(installedVersion = 12L, minimumVersion = 24L),
          expectedSignerSha256 = sampleSigner,
          onOpenSpeechDog = {},
          onOpenReleases = { releasesOpened = true },
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__update_required_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__update_required_body, 12L, 24L)).assertIsDisplayed()
    composeTestRule.onNodeWithText(expectedFormattedSigner).performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.OPEN_BUTTON).assertDoesNotExist()

    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.RELEASES_LINK).performScrollTo().performClick()
    assertTrue(releasesOpened)
  }

  @Test
  fun `WrongKey dialog distinguishes unrevoked and blocked keys and shows expected fingerprint`() {
    composeTestRule.setContent {
      SignalTheme {
        SpeechDogSetupDialog(
          status = SpeechDogInstallStatus.WrongKey(
            packageName = SpeechDogIdentity.PACKAGE,
            certificateSha256 = "a".repeat(64),
            firstInstallTime = 1_000L,
            revoked = false
          ),
          expectedSignerSha256 = sampleSigner,
          onOpenSpeechDog = {},
          onOpenReleases = {},
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__wrong_key_setup_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__wrong_key_setup_body)).assertIsDisplayed()
    composeTestRule.onNodeWithText(expectedFormattedSigner).performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.RELEASES_LINK).performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.OPEN_BUTTON).assertDoesNotExist()
  }

  @Test
  fun `WrongKey revoked dialog explains key is blocked`() {
    composeTestRule.setContent {
      SignalTheme {
        SpeechDogSetupDialog(
          status = SpeechDogInstallStatus.WrongKey(
            packageName = SpeechDogIdentity.PACKAGE,
            certificateSha256 = "a".repeat(64),
            firstInstallTime = 1_000L,
            revoked = true
          ),
          expectedSignerSha256 = sampleSigner,
          onOpenSpeechDog = {},
          onOpenReleases = {},
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__wrong_key_blocked_title)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__wrong_key_blocked_body)).assertIsDisplayed()
    composeTestRule.onNodeWithText(expectedFormattedSigner).performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.OPEN_BUTTON).assertDoesNotExist()
  }

  @Test
  fun `Verified dialog offers Open SpeechDog action and hides setup fingerprint`() {
    var opened = false
    var dismissed = false

    composeTestRule.setContent {
      SignalTheme {
        SpeechDogSetupDialog(
          status = SpeechDogInstallStatus.Verified(
            component = ComponentName(SpeechDogIdentity.PACKAGE, "${SpeechDogIdentity.PACKAGE}.ipc.TranscriptionService"),
            uid = 10_042,
            unofficialAllowed = false
          ),
          expectedSignerSha256 = sampleSigner,
          onOpenSpeechDog = { opened = true },
          onOpenReleases = {},
          onDismiss = { dismissed = true }
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__setup_ready_title)).assertIsDisplayed()
    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.SIGNER_FINGERPRINT).assertDoesNotExist()
    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.RELEASES_LINK).assertDoesNotExist()

    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.OPEN_BUTTON).assertIsDisplayed().performClick()
    assertTrue(opened)

    composeTestRule.onNodeWithTag(SpeechDogSetupDialogTestTags.CLOSE_BUTTON).assertIsDisplayed().performClick()
    assertTrue(dismissed)
  }

  @Test
  fun `openSpeechDogIntent safely handles null intent and startActivity exceptions`() {
    val nonActivityContext = mockk<Context>(relaxed = true)
    assertFalse(openSpeechDogIntent(nonActivityContext, null))
    verify(exactly = 0) { nonActivityContext.startActivity(any()) }

    val startedIntent = slot<Intent>()
    every { nonActivityContext.startActivity(capture(startedIntent)) } returns Unit
    assertTrue(openSpeechDogIntent(nonActivityContext, Intent(Intent.ACTION_MAIN).setPackage(SpeechDogIdentity.PACKAGE)))
    assertTrue(startedIntent.captured.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)

    every { nonActivityContext.startActivity(any()) } throws ActivityNotFoundException("missing")
    assertFalse(openSpeechDogIntent(nonActivityContext, Intent(Intent.ACTION_MAIN).setPackage(SpeechDogIdentity.PACKAGE)))

    every { nonActivityContext.startActivity(any()) } throws SecurityException("denied")
    assertFalse(openSpeechDogIntent(nonActivityContext, Intent(Intent.ACTION_MAIN).setPackage(SpeechDogIdentity.PACKAGE)))
  }

  @Test
  fun `rememberSpeechDogStatus refreshes when lifecycle resumes`() {
    var currentStatus: SpeechDogInstallStatus = SpeechDogInstallStatus.NotInstalled
    val identity = object : SpeechDogIdentity(context, SpeechDogPolicy(sampleSigner)) {
      override fun status(): SpeechDogInstallStatus = currentStatus
    }
    val lifecycleOwner = object : LifecycleOwner {
      val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
      override val lifecycle: Lifecycle get() = registry
    }

    composeTestRule.setContent {
      CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
        SignalTheme {
          val status = rememberSpeechDogStatus(identity, refresh = 0)
          Text(speechDogStatusLabel(status))
        }
      }
    }

    composeTestRule.waitUntil(5_000) {
      runCatching {
        composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__status_not_installed)).assertIsDisplayed()
      }.isSuccess
    }

    currentStatus = SpeechDogInstallStatus.Verified(
      component = ComponentName(SpeechDogIdentity.PACKAGE, "${SpeechDogIdentity.PACKAGE}.ipc.TranscriptionService"),
      uid = 10_042
    )
    composeTestRule.runOnIdle {
      lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
      lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
      lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
      lifecycleOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    composeTestRule.waitUntil(5_000) {
      runCatching {
        composeTestRule.onNodeWithText(context.getString(R.string.CollieVoiceTranscription__status_ready)).assertIsDisplayed()
      }.isSuccess
    }
  }
}
