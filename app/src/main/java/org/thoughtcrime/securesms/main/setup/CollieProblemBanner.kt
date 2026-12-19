/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import org.signal.core.ui.compose.Snackbars
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.banner.Banner
import org.thoughtcrime.securesms.components.snackbars.SnackbarState
import org.thoughtcrime.securesms.main.MainNavigationViewModel
import org.thoughtcrime.securesms.main.MainSnackbarHostKey

/**
 * The one banner above the chats for problems that stop messages arriving on time, and for release notices that need
 * the person to act. It replaces the battery reminder; setup steps never show here.
 */
class CollieProblemBanner(private val activity: FragmentActivity) : Banner<Problem>() {

  override val enabled: Boolean
    get() = SetupStatusRepository.snapshot.value.bannerProblem != null

  override val dataFlow: Flow<Problem>
    get() = SetupStatusRepository.snapshot.map { it.bannerProblem }.filterNotNull().distinctUntilChanged()

  override val stateUpdates: Flow<Unit>
    get() = SetupStatusRepository.snapshot.map { it.bannerProblem }.distinctUntilChanged().map { }

  @Composable
  override fun DisplayBanner(model: Problem, contentPadding: PaddingValues) {
    ProblemBanner(
      problem = model,
      onFix = { SetupActions.fixProblem(activity, model) },
      onDecline = model.declinableItem?.let { item -> { decline(item) } },
      onDismiss = {
        SetupStatusRepository.snoozeBanner(model)
        if (model != Problem.RELEASE_ACTION) showSnackbar(R.string.CollieProblem__hidden_for_3_days)
      },
      contentPadding = contentPadding
    )
  }

  private fun decline(item: SetupItem) {
    val previous = SetupStatusRepository.decline(item)
    val message = if (item == SetupItem.NOTIFICATIONS) R.string.CollieProblem__notifications_declined else R.string.CollieProblem__battery_declined
    showSnackbar(message) { SetupStatusRepository.setChoice(item, previous) }
  }

  private fun showSnackbar(message: Int, onUndo: (() -> Unit)? = null) {
    val navigation = ViewModelProvider(activity, MainNavigationViewModel.Factory())[MainNavigationViewModel::class.java]
    navigation.snackbarRegistry.emit(
      SnackbarState(
        message = activity.getString(message),
        actionState = onUndo?.let {
          SnackbarState.ActionState(activity.getString(R.string.ConversationListFragment_undo), R.color.amber_500, it)
        },
        duration = Snackbars.Duration.LONG,
        hostKey = MainSnackbarHostKey.MainChrome
      )
    )
  }
}
