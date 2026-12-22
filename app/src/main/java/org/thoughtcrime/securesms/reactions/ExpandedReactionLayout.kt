/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.reactions

import androidx.constraintlayout.widget.ConstraintLayout.LayoutParams as ConstraintParams
import org.signal.core.util.dp
import org.thoughtcrime.securesms.flags.CollieFlags

/** Allow the reaction row to wrap within the same opposite-edge inset as a V2 bubble. */
internal fun ReactionsConversationView.configureExpandedReactions(bodyId: Int, incoming: Boolean) {
  if (!CollieFlags.expandedMessageReactions) return
  val params = layoutParams as? ConstraintParams ?: return
  params.constrainedWidth = true
  if (incoming) {
    params.startToStart = bodyId
    params.endToEnd = ConstraintParams.PARENT_ID
    params.horizontalBias = 0f
    params.marginEnd = 48.dp
  } else {
    params.startToStart = ConstraintParams.PARENT_ID
    params.endToEnd = bodyId
    params.horizontalBias = 1f
    params.marginStart = 48.dp
  }
  layoutParams = params
}
