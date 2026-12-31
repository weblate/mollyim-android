/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import androidx.activity.ComponentActivity
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.main.MainNavigationEvents
import org.thoughtcrime.securesms.main.MainNavigationViewModel
import org.thoughtcrime.securesms.main.MainToolbarViewModel
import org.thoughtcrime.securesms.megaphone.DeclinedReminders
import org.thoughtcrime.securesms.megaphone.Megaphone

/**
 * Connects [SetupStatusRepository] and [SetupActions] to the main activity shell without spreading setup logic across
 * upstream callbacks and lifecycle methods.
 */
object SetupMainActivityHooks {

  /**
   * Registers setup status observation and foreground refresh on [activity].
   * Call synchronously from [ComponentActivity.onCreate] so the observer is registered before the first `ON_RESUME`.
   */
  fun bind(
    activity: ComponentActivity,
    toolbarViewModel: MainToolbarViewModel,
    mainNavigationViewModel: MainNavigationViewModel
  ) {
    if (!CollieFlags.setupChecklist) return

    activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
      override fun onResume(owner: LifecycleOwner) {
        SetupStatusRepository.refresh()
      }
    })

    activity.lifecycleScope.launch {
      activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
        SetupStatusRepository.snapshot.collect { snapshot ->
          toolbarViewModel.setSetupStatus(snapshot.state)
          val megaphone = mainNavigationViewModel.megaphone.value
          if (megaphone != Megaphone.NONE && DeclinedReminders.covers(megaphone.event)) {
            mainNavigationViewModel.onEvent(MainNavigationEvents.RequestNextMegaphone)
          }
        }
      }
    }
  }

  fun onStatusLineClick(activity: FragmentActivity, toolbarViewModel: MainToolbarViewModel) {
    if (CollieFlags.setupChecklist) {
      SetupActions.onStatusLineClick(activity, toolbarViewModel.state.value.statusLine)
    }
  }

  fun onFinishSetupClick(activity: FragmentActivity) {
    if (CollieFlags.setupChecklist) {
      SetupActions.showSetup(activity)
    }
  }

  fun onWhatsNewClick(activity: FragmentActivity) {
    if (CollieFlags.setupChecklist) {
      SetupActions.showWhatsNew(activity)
    }
  }
}
