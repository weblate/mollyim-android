/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.reactions

import android.app.Application
import android.view.View
import android.widget.LinearLayout
import androidx.constraintlayout.widget.ConstraintLayout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.flags.CollieFlags

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ExpandedReactionLayoutTest {
  @Test
  fun relativeMarginsAndBoundedWidthAreBetaOnly() {
    val context = RuntimeEnvironment.getApplication()
    val view = ReactionsConversationView(context)
    val params = ConstraintLayout.LayoutParams(-2, -2)
    view.layoutParams = params
    view.configureExpandedReactions(bodyId = 42, incoming = true)
    assertEquals(CollieFlags.expandedMessageReactions, params.constrainedWidth)
    view.addView(View(context), LinearLayout.LayoutParams(40, 20))
    view.setBubbleWidth(300)
    assertEquals(CollieFlags.expandedMessageReactions, params.isMarginRelative)
  }
}
