/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications.reactions

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.navigateBack
import org.signal.core.ui.compose.ComposeFragment
import org.signal.core.ui.viewModel as fragmentViewModel
import org.thoughtcrime.securesms.notifications.NotificationChannels

class ReactionNotificationsSettingsFragment : ComposeFragment() {

  private val viewModel: ReactionNotificationsSettingsViewModel by fragmentViewModel {
    ReactionNotificationsSettingsViewModel.Factory().create(ReactionNotificationsSettingsViewModel::class.java)
  }

  override fun onResume() {
    super.onResume()
    viewModel.refresh()
  }

  @Composable
  override fun FragmentContent() {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val activity = requireActivity()

    ReactionNotificationsSettingsScreen(
      state = state,
      onNavigationClick = { activity.onBackPressedDispatcher.onBackPressed() },
      onSelectPreset = viewModel::selectPreset,
      onOpenChannelSettings = { channelId ->
        NotificationChannels.getInstance().openChannelSettings(activity, channelId, null)
      },
      onAddEmoji = viewModel::addEmoji,
      onRemoveEmoji = viewModel::removeEmoji,
      onAddClass = viewModel::addClass,
      onRemoveClass = viewModel::removeClass,
      onSaveCustomGroup = viewModel::saveCustomGroup,
      onAssignCustomGroup = viewModel::assignCustomGroup,
      onUnassignCustomGroup = viewModel::unassignCustomGroup,
      onDeleteCustomGroup = viewModel::deleteCustomGroup,
      onSelectUnassigned = viewModel::setUnassignedTier,
      onMovedNoticeShown = viewModel::clearMovedNotice
    )
  }
}

@Composable
fun ReactionNotificationsEntry(
  parentEventEmitter: (AppSettingsNavigationEvent) -> Unit
) {
  val vm: ReactionNotificationsSettingsViewModel = viewModel(factory = ReactionNotificationsSettingsViewModel.Factory())
  val state by vm.state.collectAsStateWithLifecycle()
  val activity = LocalActivity.current

  LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
    vm.refresh()
  }

  ReactionNotificationsSettingsScreen(
    state = state,
    onNavigationClick = { parentEventEmitter.navigateBack() },
    onSelectPreset = vm::selectPreset,
    onOpenChannelSettings = { channelId ->
      if (activity != null) {
        NotificationChannels.getInstance().openChannelSettings(activity, channelId, null)
      }
    },
    onAddEmoji = vm::addEmoji,
    onRemoveEmoji = vm::removeEmoji,
    onAddClass = vm::addClass,
    onRemoveClass = vm::removeClass,
    onSaveCustomGroup = vm::saveCustomGroup,
    onAssignCustomGroup = vm::assignCustomGroup,
    onUnassignCustomGroup = vm::unassignCustomGroup,
    onDeleteCustomGroup = vm::deleteCustomGroup,
    onSelectUnassigned = vm::setUnassignedTier,
    onMovedNoticeShown = vm::clearMovedNotice
  )
}
