/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.signal.core.ui.R as CoreUiR
import org.signal.core.ui.compose.DropdownMenus
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags

/**
 * Renders the setup status line, backup dot suppression rule, and Chats menu entries used by the main toolbar.
 */
object SetupMainToolbarHooks {

  /** Callers guard with [CollieFlags.setupChecklist] so `MainToolbar` preserves the upstream `app_name` `Text` fallback in place. */
  @Composable
  fun Title(
    isChats: Boolean,
    statusLine: StatusLine,
    onStatusLineClick: () -> Unit
  ) {
    MainToolbarTitle(
      title = stringResource(R.string.app_name),
      statusLine = if (isChats) statusLine else StatusLine.None,
      onStatusLineClick = onStatusLineClick
    )
  }

  /** The status line already reports failing backups on Chats, so the heads-up dot would repeat it. */
  fun shouldSuppressBackupHeadsUpDot(
    isChats: Boolean,
    statusLine: StatusLine,
    hasUnreadPayments: Boolean
  ): Boolean {
    return isChats && statusLine == StatusLine.BackupsFailing && !hasUnreadPayments
  }

  @Composable
  fun ChatDropdownItems(
    hasSetupItems: Boolean,
    hasSkippedSetupItems: Boolean,
    onFinishSetupClick: () -> Unit,
    onWhatsNewClick: () -> Unit
  ) {
    if (!CollieFlags.setupChecklist) return

    if (hasSetupItems || hasSkippedSetupItems) {
      DropdownMenus.Item(
        leadingIconResId = CoreUiR.drawable.symbol_check_circle_24,
        text = { Text(text = stringResource(if (hasSetupItems) R.string.CollieMenu__finish_setup else R.string.CollieMenu__setup)) },
        onClick = onFinishSetupClick
      )
    }

    DropdownMenus.Item(
      leadingIconResId = CoreUiR.drawable.symbol_tada_24,
      text = { Text(text = stringResource(R.string.CollieMenu__whats_new)) },
      onClick = onWhatsNewClick
    )
  }
}
