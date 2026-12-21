/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.textonly

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.R

/**
 * Confirmation guards for manual media download/open actions in text-only chats.
 */
object ChatTextOnlyModeDialogs {

  @JvmStatic
  fun confirmDownloadIfNeeded(context: Context, recipientId: RecipientId?, onConfirmed: Runnable) {
    if (!ChatTextOnlyMode.isEnabled(recipientId)) {
      onConfirmed.run()
      return
    }

    MaterialAlertDialogBuilder(context)
      .setTitle(R.string.ChatTextOnlyMode__confirm_download_title)
      .setMessage(R.string.ChatTextOnlyMode__confirm_download_message)
      .setPositiveButton(R.string.ChatTextOnlyMode__confirm_download_action) { _, _ -> onConfirmed.run() }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }

  @JvmStatic
  fun confirmOpenIfNeeded(context: Context, recipientId: RecipientId?, onConfirmed: Runnable) {
    if (!ChatTextOnlyMode.isEnabled(recipientId)) {
      onConfirmed.run()
      return
    }

    MaterialAlertDialogBuilder(context)
      .setTitle(R.string.ChatTextOnlyMode__confirm_open_title)
      .setMessage(R.string.ChatTextOnlyMode__confirm_open_message)
      .setPositiveButton(R.string.ChatTextOnlyMode__confirm_open_action) { _, _ -> onConfirmed.run() }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }
}
