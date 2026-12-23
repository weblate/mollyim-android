/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentManager
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.ComposeDialogFragment
import org.thoughtcrime.securesms.flags.CollieFlags

/** Hosts the in-chat local translation direction chooser dialog from the conversation options menu. */
class InlineTranslationDialogFragment : ComposeDialogFragment() {

  override fun onStart() {
    super.onStart()
    dialog?.window?.setBackgroundDrawableResource(android.R.color.transparent)
    dialog?.window?.setDimAmount(0f)
  }

  @Composable
  override fun DialogContent() {
    if (!CollieFlags.inlineTranslation || !CollieglotIdentity.configured) {
      LaunchedEffect(Unit) { dismissAllowingStateLoss() }
      return
    }

    val recipientId = arguments?.getString(ARG_RECIPIENT_ID)?.let { serializedId ->
      runCatching { RecipientId.from(serializedId) }.getOrNull()
    }
    if (recipientId == null) {
      LaunchedEffect(Unit) { dismissAllowingStateLoss() }
      return
    }

    InlineTranslationPickerDialog(
      recipientId = recipientId,
      startEnabled = true,
      onDismiss = { dismissAllowingStateLoss() }
    )
  }

  companion object {
    private const val FRAGMENT_TAG = "InlineTranslationDialogFragment"
    private const val ARG_RECIPIENT_ID = "recipient_id"

    fun show(fragmentManager: FragmentManager, recipientId: RecipientId) {
      if (!CollieFlags.inlineTranslation || !CollieglotIdentity.configured) return
      if (fragmentManager.isStateSaved) return
      if (fragmentManager.findFragmentByTag(FRAGMENT_TAG) != null) return

      InlineTranslationDialogFragment().apply {
        arguments = bundleOf(ARG_RECIPIENT_ID to recipientId.serialize())
      }.show(fragmentManager, FRAGMENT_TAG)
    }
  }
}
