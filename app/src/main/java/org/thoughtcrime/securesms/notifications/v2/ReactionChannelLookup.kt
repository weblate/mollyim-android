/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.v2

import android.app.NotificationChannel
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.reactions.ReactionDeliveryTier

/** One snapshot per notification pass. A missing silent channel must never fall back to an audible one. */
internal class ReactionChannelLookup(lookup: (String) -> NotificationChannel?) {
  private val noisy by lazy { lookup(NotificationChannels.REACTIONS) }
  private val silent by lazy { lookup(NotificationChannels.REACTIONS_SILENT) }

  operator fun get(tier: ReactionDeliveryTier): NotificationChannel? = when (tier) {
    ReactionDeliveryTier.NOISY -> noisy
    ReactionDeliveryTier.SILENT -> silent
    ReactionDeliveryTier.OFF -> null
  }
}
