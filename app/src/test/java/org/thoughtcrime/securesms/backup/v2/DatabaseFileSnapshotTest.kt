/*
 * Copyright 2026 Collie Messenger
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

class DatabaseFileSnapshotTest {

  @get:Rule
  val folder = TemporaryFolder()

  @Test
  fun `the copy keeps a commit that a blocked checkpoint left in the log`() {
    val source = File(folder.root, "source.db")
    val target = File(folder.root, "copy.db")

    open(source).use { writer ->
      writer.query("PRAGMA journal_mode=WAL")
      writer.run("CREATE TABLE item (name TEXT)")
      writer.run("INSERT INTO item VALUES ('old')")
      assertThat(writer.query("PRAGMA wal_checkpoint(TRUNCATE)").single()).isEqualTo("0")

      open(source).use { reader ->
        reader.run("BEGIN")
        reader.query("SELECT name FROM item")
        writer.run("INSERT INTO item VALUES ('recent')")
        writer.run("PRAGMA busy_timeout=0")
        assertThat(writer.query("PRAGMA wal_checkpoint(TRUNCATE)").single(), "checkpoint is blocked").isNotEqualTo("0")

        writer.run("BEGIN EXCLUSIVE")
        source.copyDatabaseTo(target)
        writer.run("COMMIT")
      }
    }

    open(target).use { copy ->
      assertThat(copy.query("SELECT name FROM item ORDER BY rowid")).containsExactly("old", "recent")
      assertThat(copy.query("PRAGMA integrity_check")).containsExactly("ok")
    }
  }

  private fun open(file: File): Connection = DriverManager.getConnection("jdbc:sqlite:${file.path}")

  private fun Connection.run(sql: String) {
    createStatement().use { it.execute(sql) }
  }

  private fun Connection.query(sql: String): List<String> {
    return createStatement().use { statement ->
      statement.executeQuery(sql).use { rows ->
        buildList { while (rows.next()) add(rows.getString(1)) }
      }
    }
  }
}
