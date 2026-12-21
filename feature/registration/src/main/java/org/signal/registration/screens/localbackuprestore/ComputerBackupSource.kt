/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.signal.registration.screens.localbackuprestore

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

/** Optional app-owned picker. Only opaque handles enter navigation and saved state. */
interface ComputerBackupSource {
  @Composable
  fun ComputerBackupPicker(onSelected: (Uri) -> Unit)

  fun releaseComputerBackup(uri: Uri)
}

val LocalComputerBackupSource = staticCompositionLocalOf<ComputerBackupSource?> { null }
