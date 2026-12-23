/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.content.Context
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.util.BackupUtil

/** Why this phone cannot turn on backups right now. */
internal enum class BackupBlocker {
  UNREGISTERED,
  UPDATE_REQUIRED;

  companion object {
    fun current(context: Context): BackupBlocker? {
      val legacyLocalBackupsEnabled = SignalStore.settings.isBackupEnabled && BackupUtil.canUserAccessBackupDirectory(context)
      return when {
        SignalStore.account.isUnauthorizedReceived || !SignalStore.account.isRegistered -> UNREGISTERED
        SignalStore.misc.isClientDeprecated && !legacyLocalBackupsEnabled -> UPDATE_REQUIRED
        else -> null
      }
    }
  }
}
