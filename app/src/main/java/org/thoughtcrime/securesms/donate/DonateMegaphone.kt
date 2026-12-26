/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.donate

import android.content.Context
import androidx.annotation.WorkerThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.main.setup.ProjectLogRepository
import org.thoughtcrime.securesms.megaphone.Megaphone
import org.thoughtcrime.securesms.megaphone.Megaphones

/** The existing donation reminder, on its existing schedule, opening the donate screen instead of one service. */
object DonateMegaphone {
  private var finished by mutableStateOf(false)

  // Filter at display time. A queued completion could clear a different reminder that replaced this one.
  fun visibleReminder(current: Megaphone): Megaphone {
    return if (current != Megaphone.NONE && current.event == Megaphones.Event.DONATE_MOLLY && finished) Megaphone.NONE else current
  }

  fun finishReminder() {
    if (finished) return
    AppDependencies.megaphoneRepository.markFinished(Megaphones.Event.DONATE_MOLLY)
    finished = true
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
      .setActionButton(R.string.ConversationUpdateItem_donate) { _, controller ->
        controller.onMegaphoneDialogFragmentRequested(DonateDialogFragment())
        finishReminder()
      }
      .setSecondaryButton(R.string.RatingManager_no_thanks) { _, _ -> finishReminder() }
      .build()
  }
}
