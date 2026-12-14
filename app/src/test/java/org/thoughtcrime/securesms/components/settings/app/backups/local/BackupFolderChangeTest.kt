/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEqualTo
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.AccountEntropyPool
import org.signal.core.ui.CoreUiDependenciesRule
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.components.settings.app.collie.BackupKeyAuthentication
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.BackupValues
import org.thoughtcrime.securesms.keyvalue.protos.LocalBackupCreationProgress
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BackupFolderChangeTest {

  companion object {
    private val OLD_FOLDER = Uri.parse("content://documents/tree/primary%3AOld")
    private val NEW_FOLDER = Uri.parse("content://documents/tree/primary%3ANew")
    private val AEP = AccountEntropyPool("uy38jh2778hjjhj8lk19ga61s672jsj089r023s6a57809bap92j2yh5t326vv7t")
    private val IDLE = LocalBackupCreationProgress(idle = LocalBackupCreationProgress.Idle())
  }

  @get:Rule
  val composeTestRule = createComposeRule()

  @get:Rule
  val coreUiDependencies = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  @get:Rule
  val appDependencies = MockAppDependenciesRule()

  @get:Rule
  val signalStore = MockSignalStoreRule(relaxed = setOf(BackupValues::class))

  private val resolver = mockk<ContentResolver>(relaxed = true)
  private val context = mockk<Context> { every { contentResolver } returns resolver }

  @Before
  fun setUp() {
    every { signalStore.account.accountEntropyPool } returns AEP
    every { signalStore.backup.newLocalBackupsDirectory } returns OLD_FOLDER.toString()
    every { signalStore.backup.newLocalBackupsEnabledFlow } returns emptyFlow()
    every { signalStore.backup.newLocalBackupsDirectoryFlow } returns emptyFlow()
    every { signalStore.backup.newLocalBackupsLastBackupTimeFlow } returns emptyFlow()
    mockkObject(ArchiveFileSystem)
    every { ArchiveFileSystem.fromUri(any(), any()) } returns mockk()
  }

  @After
  fun tearDown() {
    unmockkAll()
  }

  @Test
  fun `a writable folder becomes the backup folder and backups stay on`() {
    assertThat(change(NEW_FOLDER)).isEqualTo(BackupFolderChangeResult.CHANGED)

    verify { resolver.takePersistableUriPermission(NEW_FOLDER, any()) }
    verify { signalStore.backup.newLocalBackupsDirectory = NEW_FOLDER.toString() }
    verify(exactly = 0) { signalStore.backup.newLocalBackupsEnabled = any() }
  }

  @Test
  fun `a folder that can't be written to leaves the current folder in place`() {
    every { ArchiveFileSystem.fromUri(any(), NEW_FOLDER) } returns null

    assertThat(change(NEW_FOLDER)).isEqualTo(BackupFolderChangeResult.FAILED)

    verify { resolver.releasePersistableUriPermission(NEW_FOLDER, any()) }
    verify(exactly = 0) { signalStore.backup.newLocalBackupsDirectory = any() }
  }

  @Test
  fun `a folder whose access can't be kept leaves the current folder in place`() {
    every { resolver.takePersistableUriPermission(NEW_FOLDER, any()) } throws SecurityException()

    assertThat(change(NEW_FOLDER)).isEqualTo(BackupFolderChangeResult.FAILED)

    verify(exactly = 0) { signalStore.backup.newLocalBackupsDirectory = any() }
  }

  @Test
  fun `the folder picked last wins when an earlier one is slow to open`() = runBlocking {
    val slowFolder = Uri.parse("content://documents/tree/cloud%3ASlow")
    val slowFolderOpened = CountDownLatch(1)
    every { ArchiveFileSystem.fromUri(any(), slowFolder) } answers {
      slowFolderOpened.await(5, TimeUnit.SECONDS)
      mockk()
    }
    val viewModel = LocalBackupsViewModel()

    val changes = listOf(slowFolder, NEW_FOLDER).map { launch { viewModel.changeBackupDirectory(context, it) } }
    delay(200)
    slowFolderOpened.countDown()
    changes.joinAll()

    verifyOrder {
      signalStore.backup.newLocalBackupsDirectory = slowFolder.toString()
      signalStore.backup.newLocalBackupsDirectory = NEW_FOLDER.toString()
    }
  }

  @Test
  fun `choosing the current folder again changes nothing`() {
    assertThat(change(OLD_FOLDER)).isEqualTo(BackupFolderChangeResult.UNCHANGED)

    verify(exactly = 0) { signalStore.backup.newLocalBackupsDirectory = any() }
  }

  @Test
  fun `tapping the folder row opens the picker`() {
    assertThat(folderPickerRequests(available = true, IDLE)).isEqualTo(1)
  }

  @Test
  fun `the folder row can't be tapped where the feature is off`() {
    assertThat(folderPickerRequests(available = false, IDLE)).isEqualTo(0)
  }

  @Test
  fun `the folder row can't be tapped while a backup is being created`() {
    val exporting = LocalBackupCreationProgress.Exporting(phase = LocalBackupCreationProgress.ExportPhase.MESSAGE)
    assertThat(folderPickerRequests(available = true, LocalBackupCreationProgress(exporting = exporting))).isEqualTo(0)
  }

  private fun change(uri: Uri): BackupFolderChangeResult = runBlocking {
    LocalBackupsViewModel().changeBackupDirectory(context, uri)
  }

  private fun folderPickerRequests(available: Boolean, progress: LocalBackupCreationProgress): Int {
    mockkObject(BackupKeyAuthentication)
    every { BackupKeyAuthentication.shouldAuthenticateAtSource(any()) } returns false
    mockkObject(CollieFlags)
    every { CollieFlags.backupFolderChange } returns available
    var requests = 0
    val callback = LocalBackupsSettingsCallback.Empty
    mockkObject(callback)
    every { callback.onChangeBackupFolderClick() } answers { requests++ }

    composeTestRule.setContent {
      SignalTheme {
        LocalBackupsSettingsScreen(
          state = LocalBackupsSettingsState(backupsEnabled = true, folderDisplayName = "Old", progress = progress),
          callback = callback,
          snackbarHostState = SnackbarHostState()
        )
      }
    }

    val title = ApplicationProvider.getApplicationContext<Context>().getString(R.string.BackupsPreferenceFragment__backup_folder)
    composeTestRule.onNodeWithText(title).assertIsDisplayed().performClick()
    composeTestRule.waitForIdle()
    return requests
  }
}
