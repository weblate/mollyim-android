/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import android.graphics.Bitmap
import android.view.WindowManager
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.backup.v2.local.SnapshotFileSystem
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.components.settings.app.AppSettingsNavigationActivity
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.jobs.LocalBackupJob
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.util.BackupUtil
import java.io.File

class BarkupSettingsDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)
  @get:Rule val compose = createComposeRule()

  @Test
  fun onDeviceBackupShowsMediaChoicesAndCanBeCanceled() {
    val context = harness.context
    val enabled = SignalStore.backup.newLocalBackupsEnabled
    mockkStatic(BackupUtil::class)
    try {
      every { BackupUtil.canUserAccessUnifiedBackupDirectory(any()) } returns true
      SignalStore.backup.newLocalBackupsEnabled = true
      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.backups(context)).use { scenario ->
        val create = context.getString(R.string.BackupsPreferenceFragment__create_backup)
        val picker = context.getString(R.string.BackupMediaSelection__title)
        await(create)
        withScreenSecurityTemporarilyDisabled(scenario) {
          capture("on-device-backup-before-media-selection")
          compose.onNodeWithText(create).performClick()
          if (!org.thoughtcrime.securesms.flags.CollieFlags.backupMediaSelection) {
            compose.onNodeWithText(picker).assertDoesNotExist()
            return
          }
          await(picker)
          capture("on-device-backup-all-media")
          compose.onNodeWithText(context.getString(R.string.BackupMediaSelection__videos)).performClick()
          capture("on-device-backup-videos-excluded")
          for (category in listOf(R.string.BackupMediaSelection__photos, R.string.BackupMediaSelection__audio, R.string.BackupMediaSelection__files)) {
            compose.onNodeWithText(context.getString(category)).performClick()
          }
          await(context.getString(R.string.BackupMediaSelection__none_selected))
          capture("on-device-backup-all-listed-categories-excluded")
          compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
          compose.onNodeWithText(picker).assertDoesNotExist()
        }
      }
    } finally {
      SignalStore.backup.newLocalBackupsEnabled = enabled
      unmockkStatic(BackupUtil::class)
    }
  }

  @Test
  fun unavailableEnrollmentReportsWhyTheSelectedBackupDidNotStart() {
    if (!BuildConfig.TRAILBLAZER_BETA) return
    val context = harness.context
    val account = checkNotNull(CollieRemoteArchiveJob.account())
    val attempt = SignalStore.collieBarkup.beginPairing(account)
    assertTrue(SignalStore.collieBarkup.enable(attempt, barkupApi("https://backup.example"), BarkupCredentials("0123456789Ab", "test-device-token")) { account })
    try {
      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.backups(context)).use { scenario ->
        val title = context.getString(R.string.BarkupSettings__title)
        await(title)
        withScreenSecurityTemporarilyDisabled(scenario) {
          compose.onNodeWithText(title).performClick()
          compose.onNodeWithText(context.getString(R.string.BarkupSettings__backup_now)).performClick()
          val picker = context.getString(R.string.BackupMediaSelection__title)
          val create = context.getString(R.string.BackupsPreferenceFragment__create_backup)
          val videos = compose.onNodeWithText(context.getString(R.string.BackupMediaSelection__videos))
          await(picker)
          videos.performClick()

          val barrier = CollieRemoteArchiveJob.beginKeyRotationBarrier()
          try {
            compose.onNodeWithText(create).performClick()
            await(context.getString(R.string.BackupMediaSelection__rotation_in_progress))
            compose.onNodeWithText(picker).assertIsDisplayed()
            videos.assertIsOff()
            capture("trailblazer-barkup-rotation-in-progress")
          } finally {
            CollieRemoteArchiveJob.endKeyRotationBarrier(barrier)
          }

          SignalStore.collieBarkup.disable()
          assertNull(SignalStore.collieBarkup.enrollment(account))
          compose.onNodeWithText(create).assertIsEnabled().performClick()
          try {
            await(context.getString(R.string.BackupMediaSelection__connection_changed))
          } catch (failure: ComposeTimeoutException) {
            capture("trailblazer-barkup-connection-error")
            throw failure
          }
          compose.onNodeWithText(create).assertIsNotEnabled()
          capture("trailblazer-barkup-connection-changed")
          compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
          await(context.getString(R.string.BarkupSettings__not_connected))
        }
      }
    } finally {
      CollieRemoteArchiveJob.disconnect()
    }
  }

  @Test
  fun backupEntryAndQueuedJobRespectEdition() {
    val context = harness.context
    val title = context.getString(R.string.BarkupSettings__title)
    val onDevice = context.getString(R.string.RemoteBackupsSettingsFragment__on_device_backups)

    ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.backups(context)).use { scenario ->
      await(onDevice)
      withScreenSecurityTemporarilyDisabled(scenario) {
        if (!BuildConfig.TRAILBLAZER_BETA) {
          compose.onNodeWithText(title).assertDoesNotExist()
          assertFalse(CollieRemoteArchiveJob.isEnabled())
          val factory = CollieRemoteArchiveJob.Factory()
          val export = factory.create(Job.Parameters.Builder().setQueue(LocalBackupJob.QUEUE).build(), "Eold-enrollment".toByteArray())
          val upload = factory.create(Job.Parameters.Builder().setQueue(CollieRemoteArchiveJob.TRANSFER_QUEUE).build(), "Told-enrollment".toByteArray())
          assertTrue(export.run().isSuccess)
          assertTrue(upload.run().isSuccess)
          capture("stable-on-device-backups")
          return
        }

        await(title)
        capture("trailblazer-on-device-backups")
        compose.onNodeWithText(title).performClick()
        val offer = context.getString(R.string.BarkupSettings__pairing_offer)
        await(offer)
        capture("trailblazer-barkup-pairing")
        compose.onNodeWithText(offer).performTextInput("invalid")
        compose.onNodeWithText(context.getString(R.string.BarkupSettings__invalid_offer)).assertIsDisplayed()
        // Public test certificate only. No private key or working pairing credential exists.
        val cert = "MIIBpDCCAUqgAwIBAgIUBGku0/moHMR6h5kfD4F/k7yZcpEwCgYIKoZIzj0EAwIwGTEXMBUGA1UEAwwOYmFya3VwLmludmFsaWQwIBcNMjYxMjIwMjI0NDQ3WhgPMjEyNjExMjYyMjQ0NDdaMBkxFzAVBgNVBAMMDmJhcmt1cC5pbnZhbGlkMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEDQcofyzTChOn5tTP5K7TF6wVKHDhF/7qzX/Ty4yASJBIIO+XZbgiDieV582tn1Kof+gYc2kwMnKq/F+IlxIns6NuMGwwHQYDVR0OBBYEFDy90zzTWTAIXHtQDn+71G9tghyRMB8GA1UdIwQYMBaAFDy90zzTWTAIXHtQDn+71G9tghyRMA8GA1UdEwEB/wQFMAMBAf8wGQYDVR0RBBIwEIIOYmFya3VwLmludmFsaWQwCgYIKoZIzj0EAwIDSAAwRQIhAMcnvmQtBXhYmKDIdOl9s/me2pMIkZ4rVlpgl7BmSsqUAiBXVKiQjYGbheVwE+DCn8tjyupY2pKlVl3+FuG3pWCAgQ=="
        val address = "https://192.168.1.20:18083"
        val remote = """{"collie_barkup_pairing":1,"url":"$address","token":"fixture","expires_at":"2099-01-01T00:00:00Z","routes":["$address"],"certificate":"$cert","tunnel":"https://push.example.org"}"""
        compose.onNodeWithText(offer).performTextReplacement(remote)
        val route = context.getString(R.string.BarkupQr__tunnel, "push.example.org")
        compose.onNodeWithText(route).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.BarkupSettings__pair_and_enable)).assertIsEnabled()
        capture("trailblazer-barkup-remote")
        compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
      }
    }

    val stage = File(context.noBackupFilesDir, "barkup-test")
    val archive = BarkupArchive(stage)
    try {
      archive.prepare("device-proof", "test-enrollment", emptyMap()) {}
      val snapshot = SnapshotFileSystem(context, DocumentFile.fromFile(File(stage, "pending")))
      assertTrue(LocalArchiver.canDecryptMainArchive(snapshot, SignalStore.backup.messageBackupKey))
    } finally {
      archive.clear()
    }

    val account = checkNotNull(CollieRemoteArchiveJob.account())
    val attempt = SignalStore.collieBarkup.beginPairing(account)
    assertTrue(SignalStore.collieBarkup.enable(attempt, barkupApi("https://backup.example"), BarkupCredentials("0123456789Ab", "test-device-token")) { account })
    try {
      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.backups(context)).use { scenario ->
        await(title)
        withScreenSecurityTemporarilyDisabled(scenario) {
          compose.onNodeWithText(title).performClick()
          await(context.getString(R.string.BarkupSettings__backup_now))
          compose.onAllNodesWithText("backup.example")[1].assertIsDisplayed()
          capture("trailblazer-barkup-connected")
          val paired = checkNotNull(SignalStore.collieBarkup.enrollment(account))
          val reminder = context.getString(R.string.MessageBackupsKeyEducationScreen__store_your_recovery)
          await(reminder)
          SignalStore.collieBarkup.setStatus(paired, CollieBarkupValues.Status.READY, System.currentTimeMillis())
          compose.waitUntil(15_000) {
            compose.onAllNodesWithText(reminder).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
          }
          compose.onNodeWithText(context.getString(R.string.UnifiedOnDeviceBackupsSettingsScreen__view_recovery_key)).performScrollTo().assertIsDisplayed()
          capture("trailblazer-barkup-recovery-after-success")
          SignalStore.collieBarkup.setStatus(paired, CollieBarkupValues.Status.WORKING)
          try {
            BarkupProgress.latest.value = BarkupProgress(paired.id, "192.168.1.20", 19_000_000_000L, 1_000_000_000, 600_000_000)
            val sent = android.text.format.Formatter.formatShortFileSize(context, 600_000_000)
            val total = android.text.format.Formatter.formatShortFileSize(context, 1_000_000_000)
            await(context.getString(R.string.BarkupProgress__increment, sent, total))
            capture("trailblazer-barkup-incremental")
          } finally {
            BarkupProgress.latest.value = null
            SignalStore.collieBarkup.setStatus(paired, CollieBarkupValues.Status.READY)
          }
          compose.onNodeWithText(context.getString(R.string.BarkupSchedule__chip_hours)).performScrollTo().performClick()
          compose.onNodeWithText(context.getString(R.string.BarkupSchedule__advanced)).performScrollTo().performClick()
          await(context.getString(R.string.BarkupSchedule__vpn))
          capture("trailblazer-barkup-schedule")
          compose.onNodeWithText(context.getString(R.string.BarkupSettings__backup_now)).performScrollTo().performClick()
          await(context.getString(R.string.BackupMediaSelection__title))
          capture("trailblazer-barkup-media-selection")
          compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
          compose.onNodeWithText(title).performClick()
          await(context.getString(R.string.BarkupSettings__backup_now))
          compose.onNodeWithText(context.getString(R.string.BarkupSettings__disconnect)).performScrollTo().performClick()
          await(context.getString(R.string.BarkupSettings__disconnect_title))
          compose.onAllNodesWithText(context.getString(R.string.BarkupSettings__disconnect))[1].performClick()
          await(context.getString(R.string.BarkupSettings__not_connected))
          assertNull(SignalStore.collieBarkup.enrollment(account))
        }
      }
    } finally {
      CollieRemoteArchiveJob.disconnect()
    }
  }

  private fun await(text: String) {
    compose.waitUntil(15_000) {
      compose.onAllNodesWithText(text).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }
  }

  private inline fun withScreenSecurityTemporarilyDisabled(scenario: ActivityScenario<AppSettingsNavigationActivity>, block: () -> Unit) {
    val previousFlags = java.util.concurrent.atomic.AtomicInteger()
    scenario.onActivity {
      previousFlags.set(it.window.attributes.flags)
      it.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
      it.window.decorView.postInvalidateOnAnimation()
    }
    try {
      block()
    } finally {
      if (previousFlags.get() and WindowManager.LayoutParams.FLAG_SECURE != 0) {
        scenario.onActivity { it.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
      }
    }
  }

  private fun capture(name: String) {
    compose.waitForIdle()
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    automation.waitForIdle(500, 5000)
    val image = checkNotNull(automation.takeScreenshot())
    try {
      val folder = File(checkNotNull(harness.context.getExternalFilesDir(null)), "barkup-settings")
      folder.mkdirs()
      File(folder, "$name.png").outputStream().use {
        assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
      }
    } finally {
      image.recycle()
    }
  }
}
