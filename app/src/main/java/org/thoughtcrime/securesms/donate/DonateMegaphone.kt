/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.donate

import android.content.Context
import androidx.annotation.WorkerThread
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.main.setup.ProjectLogRepository
import org.thoughtcrime.securesms.megaphone.Megaphone
import org.thoughtcrime.securesms.megaphone.Megaphones

/** The existing donation reminder, on its existing schedule, opening the donate screen instead of one service. */
object DonateMegaphone {
  private val internalDonated = MutableStateFlow(false)

  /**
   * Emits when [showing] holds the donation reminder after the person said they donated. That covers a
   * reminder already on screen and one that was still being looked up when they said so.
   */
  fun remindersToDrop(showing: Flow<Megaphone>): Flow<Megaphones.Event> {
    return combine(internalDonated, showing) { donated, megaphone ->
      Megaphones.Event.DONATE_MOLLY.takeIf { donated && megaphone != Megaphone.NONE && megaphone.event == it }
    }.filterNotNull()
  }

  fun onDonated() {
    AppDependencies.megaphoneRepository.markFinished(Megaphones.Event.DONATE_MOLLY)
    internalDonated.value = true
  }

  @JvmStatic
  @WorkerThread
  fun build(context: Context): Megaphone {
    val locale = context.resources.configuration.locales[0]
    val title = DonateProgress.from(ProjectLogRepository.load(context))?.let {
      context.resources.getQuantityString(R.plurals.CollieDonate__reminder_title, it.improvements, it.improvements, it.sinceLabel(locale))
    } ?: context.getString(R.string.DonateMegaphone__support_collie)

    return Megaphone.Builder(Megaphones.Event.DONATE_MOLLY, Megaphone.Style.BASIC)
      .setTitle(title)
      .setBody(context.getString(R.string.CollieDonate__reminder_body, DonateOptions.formatUsd(DonateOptions.TOOLS_USD_PER_DAY, locale)))
      .setImage(R.drawable.ic_donate_megaphone)
      .setActionButton(R.string.ConversationUpdateItem_donate) { megaphone, controller ->
        controller.onMegaphoneDialogFragmentRequested(DonateDialogFragment())
        controller.onMegaphoneCompleted(megaphone.event)
      }
      .setSecondaryButton(R.string.RatingManager_no_thanks) { megaphone, controller -> controller.onMegaphoneCompleted(megaphone.event) }
      .build()
  }
}
