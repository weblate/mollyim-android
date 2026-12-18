/*
 * Copyright 2026 Collie Messenger
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2

import java.io.File

/**
 * Copies a database file together with its write-ahead log, so that commits a failed checkpoint left in the log are part
 * of the copy. SQLite replays the copied log when the copy is first opened.
 *
 * Call this while holding a write transaction on the source. The main file goes first: if a checkpoint moves pages into
 * it during the copy, the log copied afterwards still holds those pages.
 */
internal fun File.copyDatabaseTo(target: File) {
  copyTo(target, overwrite = true)

  val log = File("$path-wal")
  if (log.length() > 0) {
    log.copyTo(File("${target.path}-wal"), overwrite = true)
  }
}
