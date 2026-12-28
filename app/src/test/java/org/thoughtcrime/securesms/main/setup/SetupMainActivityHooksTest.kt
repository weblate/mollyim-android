/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import android.app.Application
import android.os.Looper
import androidx.fragment.app.FragmentActivity
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.main.MainNavigationEvents
import org.thoughtcrime.securesms.main.MainNavigationViewModel
import org.thoughtcrime.securesms.main.MainToolbarState
import org.thoughtcrime.securesms.main.MainToolbarViewModel
import org.thoughtcrime.securesms.megaphone.DeclinedReminders
import org.thoughtcrime.securesms.megaphone.Megaphone
import org.thoughtcrime.securesms.megaphone.Megaphones

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SetupMainActivityHooksTest {

  private lateinit var snapshotFlow: MutableStateFlow<SetupStatusRepository.Snapshot>
  private lateinit var megaphoneFlow: MutableStateFlow<Megaphone>
  private lateinit var toolbarStateFlow: MutableStateFlow<MainToolbarState>
  private lateinit var toolbarViewModel: MainToolbarViewModel
  private lateinit var mainNavigationViewModel: MainNavigationViewModel

  @Before
  fun setUp() {
    snapshotFlow = MutableStateFlow(SetupStatusRepository.Snapshot())
    megaphoneFlow = MutableStateFlow(Megaphone.NONE)
    toolbarStateFlow = MutableStateFlow(MainToolbarState())

    toolbarViewModel = mockk(relaxed = true) {
      every { state } returns toolbarStateFlow
    }
    mainNavigationViewModel = mockk(relaxed = true) {
      every { megaphone } returns megaphoneFlow
    }

    mockkObject(CollieFlags, SetupStatusRepository, SetupActions)
    mockkStatic(DeclinedReminders::class)
    every { CollieFlags.setupChecklist } returns true
    every { SetupStatusRepository.snapshot } returns snapshotFlow
    every { SetupStatusRepository.refresh() } returns Unit
    every { DeclinedReminders.covers(any()) } returns false
    every { SetupActions.onStatusLineClick(any(), any()) } returns Unit
    every { SetupActions.showSetup(any()) } returns Unit
    every { SetupActions.showWhatsNew(any()) } returns Unit
  }

  @After
  fun tearDown() {
    unmockkStatic(DeclinedReminders::class)
    unmockkObject(CollieFlags, SetupStatusRepository, SetupActions)
  }

  @Test
  fun `bind forwards snapshot updates after STARTED and refreshes repository on ON_RESUME`() {
    val controller = Robolectric.buildActivity(FragmentActivity::class.java)
    val activity = controller.create().get()
    val updatedState = SetupState(statusLine = StatusLine.Updated)
    val stoppedState = SetupState(statusLine = StatusLine.Setup(1))
    val restartedState = SetupState(statusLine = StatusLine.Setup(2))
    val destroyedState = SetupState(statusLine = StatusLine.BackupsFailing)

    try {
      SetupMainActivityHooks.bind(activity, toolbarViewModel, mainNavigationViewModel)
      shadowOf(Looper.getMainLooper()).idle()

      verify(exactly = 0) { toolbarViewModel.setSetupStatus(any()) }
      verify(exactly = 0) { SetupStatusRepository.refresh() }

      controller.start()
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 1) { toolbarViewModel.setSetupStatus(SetupState()) }
      verify(exactly = 0) { SetupStatusRepository.refresh() }

      controller.resume()
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 1) { SetupStatusRepository.refresh() }

      snapshotFlow.value = SetupStatusRepository.Snapshot(state = updatedState)
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 1) { toolbarViewModel.setSetupStatus(updatedState) }

      controller.pause().resume()
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 2) { SetupStatusRepository.refresh() }

      controller.pause().stop()
      snapshotFlow.value = SetupStatusRepository.Snapshot(state = stoppedState)
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 0) { toolbarViewModel.setSetupStatus(stoppedState) }

      controller.start()
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 1) { toolbarViewModel.setSetupStatus(stoppedState) }

      snapshotFlow.value = SetupStatusRepository.Snapshot(state = restartedState)
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 1) { toolbarViewModel.setSetupStatus(restartedState) }
    } finally {
      controller.destroy()
    }

    snapshotFlow.value = SetupStatusRepository.Snapshot(state = destroyedState)
    shadowOf(Looper.getMainLooper()).idle()
    verify(exactly = 0) { toolbarViewModel.setSetupStatus(destroyedState) }
  }

  @Test
  fun `bind requests next megaphone only when active megaphone is declined`() {
    val controller = Robolectric.buildActivity(FragmentActivity::class.java)
    val activity = controller.create().get()
    val notificationsMegaphone = Megaphone.Builder(Megaphones.Event.NOTIFICATIONS, Megaphone.Style.BASIC).build()

    try {
      SetupMainActivityHooks.bind(activity, toolbarViewModel, mainNavigationViewModel)
      controller.start()
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 0) { mainNavigationViewModel.onEvent(MainNavigationEvents.RequestNextMegaphone) }

      megaphoneFlow.value = notificationsMegaphone
      every { DeclinedReminders.covers(Megaphones.Event.NOTIFICATIONS) } returns false
      snapshotFlow.value = SetupStatusRepository.Snapshot(state = SetupState(statusLine = StatusLine.Setup(1)))
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 0) { mainNavigationViewModel.onEvent(MainNavigationEvents.RequestNextMegaphone) }

      every { DeclinedReminders.covers(Megaphones.Event.NOTIFICATIONS) } returns true
      snapshotFlow.value = SetupStatusRepository.Snapshot(state = SetupState(statusLine = StatusLine.Setup(2)))
      shadowOf(Looper.getMainLooper()).idle()
      verify(exactly = 1) { mainNavigationViewModel.onEvent(MainNavigationEvents.RequestNextMegaphone) }
    } finally {
      controller.pause().stop().destroy()
    }
  }

  @Test
  fun `bind is a no-op when setupChecklist flag is disabled`() {
    every { CollieFlags.setupChecklist } returns false
    val controller = Robolectric.buildActivity(FragmentActivity::class.java)
    val activity = controller.create().get()

    try {
      SetupMainActivityHooks.bind(activity, toolbarViewModel, mainNavigationViewModel)
      controller.start().resume()
      shadowOf(Looper.getMainLooper()).idle()

      verify(exactly = 0) { toolbarViewModel.setSetupStatus(any()) }
      verify(exactly = 0) { SetupStatusRepository.refresh() }
      verify(exactly = 0) { mainNavigationViewModel.onEvent(any()) }
    } finally {
      controller.pause().stop().destroy()
    }
  }

  @Test
  fun `click dispatchers delegate to SetupActions only when setupChecklist is enabled`() {
    val controller = Robolectric.buildActivity(FragmentActivity::class.java)
    val activity = controller.create().get()
    toolbarStateFlow.value = MainToolbarState(statusLine = StatusLine.BackupsFailing)

    try {
      SetupMainActivityHooks.onStatusLineClick(activity, toolbarViewModel)
      SetupMainActivityHooks.onFinishSetupClick(activity)
      SetupMainActivityHooks.onWhatsNewClick(activity)

      verify(exactly = 1) { SetupActions.onStatusLineClick(activity, StatusLine.BackupsFailing) }
      verify(exactly = 1) { SetupActions.showSetup(activity) }
      verify(exactly = 1) { SetupActions.showWhatsNew(activity) }

      every { CollieFlags.setupChecklist } returns false
      SetupMainActivityHooks.onStatusLineClick(activity, toolbarViewModel)
      SetupMainActivityHooks.onFinishSetupClick(activity)
      SetupMainActivityHooks.onWhatsNewClick(activity)

      verify(exactly = 1) { SetupActions.onStatusLineClick(any(), any()) }
      verify(exactly = 1) { SetupActions.showSetup(any()) }
      verify(exactly = 1) { SetupActions.showWhatsNew(any()) }
    } finally {
      controller.destroy()
    }
  }
}
