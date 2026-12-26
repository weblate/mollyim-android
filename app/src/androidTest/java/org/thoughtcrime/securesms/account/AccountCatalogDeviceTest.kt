package org.thoughtcrime.securesms.account

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import im.molly.unifiedpush.recovery.InstallationRecovery.Operation
import im.molly.unifiedpush.recovery.InstallationRecovery.ProtectedRevision
import im.molly.unifiedpush.recovery.InstallationRecovery.RecoveryStatus
import im.molly.unifiedpush.recovery.InstallationRecovery.Source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.storage.keyvalue.KeyValueDataSet
import org.thoughtcrime.securesms.database.DraftTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.jobmanager.AccountJobFixture
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AccountCatalogDeviceTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val arguments = InstrumentationRegistry.getArguments()
  private val fixture = arguments.getString("catalogFixture")?.let(UUID::fromString) ?: UUID.randomUUID()
  private val directory = File(context.noBackupFilesDir, "catalog-test-$fixture")
  private val catalog = AccountCatalog.forTesting(context, fixture)

  @Test fun applicationFactoryStillRefusesSecondaryStorage() {
    assertThrows(IllegalStateException::class.java) { AccountCatalog.forApplication(context) }
  }

  @Test fun rejectsRedirectedDatabaseBeforeOpeningIt() {
    val record = catalog.create()
    val data = File(directory, "${record.id}/${record.incarnation}")
    check(data.mkdirs())
    val target = File(directory, "redirected.db")
    val link = File(data, org.signal.storage.keyvalue.KeyValueDatabase.DATABASE_NAME)
    Files.createSymbolicLink(link.toPath(), target.toPath())
    assertThrows(IllegalStateException::class.java) { catalog.open(record) }
    check(!target.exists())
    Files.delete(link.toPath())
    catalog.open(record).drain()
    directory.deleteRecursively()
  }

  @Test fun missingCatalogDoesNotStrandAnExistingOwner() {
    catalog.open(catalog.create()).drain()
    val file = File(directory, "catalog.db")
    check(file.delete())
    assertThrows(IllegalStateException::class.java) { catalog.records() }
    file.createNewFile()
    assertThrows(IllegalStateException::class.java) { catalog.create() }
    SQLiteDatabase.openOrCreateDatabase(file, null).use { it.execSQL("CREATE TABLE unrelated (id INTEGER)") }
    assertThrows(IllegalStateException::class.java) { catalog.records() }
    // A replacement schema must remain untouched, even if it is an otherwise valid SQLite file.
    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
      assertEquals(0, db.version)
      assertTrue(db.rawQuery("SELECT COUNT(*) FROM unrelated", null).use { it.moveToFirst() })
    }
    directory.deleteRecursively()
  }

  @Test fun mismatchedRecordCannotOpenAnotherAccountsDatabase() {
    val first = catalog.create()
    val second = catalog.create()
    assertThrows(IllegalStateException::class.java) { catalog.open(first.copy(incarnation = second.incarnation)) }
    SQLiteDatabase.openDatabase(File(directory, "catalog.db").path, null, SQLiteDatabase.OPEN_READWRITE).use {
      it.execSQL("UPDATE accounts SET sealed = (SELECT sealed FROM accounts WHERE id = ?) WHERE id = ?", arrayOf(second.id.toString(), first.id.toString()))
    }
    assertThrows(IllegalStateException::class.java) { catalog.open(first) }
    catalog.open(second).drain()
    directory.deleteRecursively()
  }

  @Test fun encryptedAttachmentSurvivesReopenInItsIncarnation() {
    val record = catalog.create()
    val parts = File(directory, "${record.id}/${record.incarnation}/parts")
    val bytes = "account attachment".toByteArray()
    val owner = catalog.open(record)
    try {
      owner.withMessagesForTest { messages ->
        val table = messages.attachmentTable
        val id = table.insertWallpaper(bytes.inputStream())
        val file = File(checkNotNull(table.getDataFilePath(id)))
        assertEquals(parts.canonicalFile, file.canonicalFile.parentFile)
        assertFalse(bytes.contentEquals(file.readBytes()))
      }
    } finally {
      owner.drain()
    }

    val reopened = catalog.open(record)
    try {
      reopened.withMessagesForTest { messages ->
        val table = messages.attachmentTable
        val id = table.getAllWallpapers().single()
        assertArrayEquals(bytes, table.getAttachmentStream(id, 0).use { it.readBytes() })
      }
    } finally {
      reopened.drain()
    }
    directory.deleteRecursively()
  }

  @Test fun attachmentKeyLossCannotCreateAReplacement() {
    val record = catalog.create()
    catalog.open(record).drain()
    SQLiteDatabase.openDatabase(File(directory, "catalog.db").path, null, SQLiteDatabase.OPEN_READWRITE).use {
      it.execSQL("DELETE FROM attachment_keys")
    }
    assertThrows(IllegalStateException::class.java) { catalog.open(record) }
    directory.deleteRecursively()
  }

  @Test fun isolatedValuesSurviveReopen() {
    val legacy = SignalDatabase.instance
    val application = context.applicationContext as Application
    var staleCompletion: (() -> Unit)? = null
    val phase = arguments.getString("catalogPhase")
    if (phase != null) {
      require(arguments.containsKey("catalogFixture") && phase in setOf("interrupt", "interruptMessages", "recover"))
    }
    if (phase == "recover") {
      assertNotEquals(Process.myPid(), File(directory, "interrupted").readText().toInt())
    } else {
      check(catalog.records().isEmpty())
      val first = catalog.create()
      val second = catalog.create()
      val b = catalog.open(second)
      try {
        val a = catalog.open(first)
        try {
          a.writeDataSet(value("first"), emptyList())
          b.writeDataSet(value("second"), emptyList())
          seedMessages(a, first, "first")
          seedMessages(b, second, "second")
          a.withMessagesForTest { it.searchTable.fullyResetTables() }
          assertEquals(listOf(42L), a.search(77, "first"))
          assertEquals(emptyList<Long>(), a.search(77, "second"))
          assertSame(a, catalog.open(first))
          val jobsA = AccountJobFixture(application, a)
          val jobsB = AccountJobFixture(application, b)
          jobsA.enqueue()
          jobsB.enqueue()
          val firstAttempt = jobsA.dispatch("first", 0)
          jobsA.retry(firstAttempt)
          val running = jobsB.dispatch("second", 0)
          staleCompletion = {
            assertThrows(IllegalStateException::class.java) { running.run() }
            assertThrows(IllegalStateException::class.java) { jobsB.finish(running) }
          }
          if (phase == "interrupt") a.withKeyValueForTest { interruptWrite(it.writableDatabase, "key_value") }
          if (phase == "interruptMessages") a.withMessagesForTest { interruptWrite(it.rawWritableDatabase, "message") }
        } finally {
          a.drain()
        }
        assertThrows(IllegalStateException::class.java) { a.getDataSet() }
        assertThrows(IllegalStateException::class.java) { a.messageCount(77) }
        assertThrows(IllegalStateException::class.java) { a.jobs.getJobSpec("same-job") }
        assertEquals(1, b.messageCount(77))
        assertEquals("second", b.getDataSet().getString("shared", null))
      } finally {
        b.drain()
      }
    }
    val reopened = AccountCatalog.forTesting(context, fixture)
    val records = reopened.records()
    assertEquals(2, records.size)
    records.zip(listOf("first", "second")).forEach { (record, expected) ->
      val owner = reopened.open(record)
      try {
        val controller = AccountJobFixture(application, owner)
        if (expected == "second") {
          staleCompletion?.invoke()
        }
        val job = controller.dispatch(expected, if (expected == "first") 1 else 0)
        controller.finish(job)
        controller.assertEmpty()
        assertEquals(1, owner.messageCount(77))
        assertEquals(listOf(42L), owner.search(77, expected))
        assertEquals(expected, owner.drafts(77).single().value)
        assertEquals(expected, owner.getDataSet().getString("shared", null))
      } finally {
        owner.drain()
      }
    }
    assertSame(legacy, SignalDatabase.instance)
    directory.deleteRecursively()
  }

  @Test fun authenticVersionZeroFixtureUpgradesAndPreservesSealedData() {
    val v0Fixture = UUID.randomUUID()
    val v0Dir = File(context.noBackupFilesDir, "catalog-test-$v0Fixture")
    check(v0Dir.mkdirs())
    val record = AccountCatalog.Record(UUID.randomUUID(), UUID.randomUUID())

    // Build an authentic v0 catalog (accounts + attachment_keys only, user_version = 0) with real Keystore sealing.
    val helperCatalog = AccountCatalog.forTesting(context, v0Fixture)
    val sealedKey = helperCatalog.journal.sealFreshAccountKey(record)
    SQLiteDatabase.openOrCreateDatabase(File(v0Dir, AccountLifecycleJournal.CATALOG_FILE_NAME), null).use { db ->
      db.execSQL("CREATE TABLE accounts (id TEXT PRIMARY KEY NOT NULL, incarnation TEXT UNIQUE NOT NULL, sealed TEXT NOT NULL)")
      db.execSQL("INSERT INTO accounts VALUES (?, ?, ?)", arrayOf(record.id.toString(), record.incarnation.toString(), sealedKey))
      db.execSQL("PRAGMA user_version = 0")
    }

    val upgraded = AccountCatalog.forTesting(context, v0Fixture)
    assertEquals(RecoveryStatus.RECOVERY_REQUIRED, upgraded.journal.installationState().recoveryState)
    assertEquals(1L, upgraded.journal.installationState().membershipRevision)
    assertEquals(AccountLifecycleJournal.AccountState.ACTIVE, upgraded.journal.lifecycleRow(record.id)?.state)
    assertThrows(IllegalStateException::class.java) { upgraded.open(record) }
    assertThrows(IllegalStateException::class.java) { upgraded.journal.admit(1L) }

    assertEquals(RecoveryStatus.CLEAR, upgraded.journal.reconcileRecovery())
    val runtime = upgraded.open(record)
    try {
      runtime.writeDataSet(value("from-v0"), emptyList())
    } finally {
      runtime.drain()
    }

    val reopened = AccountCatalog.forTesting(context, v0Fixture)
    val secondOpen = reopened.open(record)
    try {
      assertEquals("from-v0", secondOpen.getDataSet().getString("shared", null))
    } finally {
      secondOpen.drain()
    }
    v0Dir.deleteRecursively()
  }

  @Test fun realSqliteSerializationAcrossTwoCatalogInstances() {
    val sharedFixture = UUID.randomUUID()
    val sharedDir = File(context.noBackupFilesDir, "catalog-test-$sharedFixture")
    val firstCatalog = AccountCatalog.forTesting(context, sharedFixture)
    val secondCatalog = AccountCatalog.forTesting(context, sharedFixture)
    assertEquals(RecoveryStatus.CLEAR, firstCatalog.journal.reconcileRecovery())

    val pool = Executors.newFixedThreadPool(2)
    try {
      val ready = CountDownLatch(2)
      val go = CountDownLatch(1)
      val f1 = pool.submit<Result<AccountCatalog.Record>> {
        ready.countDown()
        assertTrue(go.await(10, TimeUnit.SECONDS))
        runCatching { firstCatalog.journal.admit(0L) }
      }
      val f2 = pool.submit<Result<AccountCatalog.Record>> {
        ready.countDown()
        assertTrue(go.await(10, TimeUnit.SECONDS))
        runCatching { secondCatalog.journal.admit(0L) }
      }
      assertTrue(ready.await(10, TimeUnit.SECONDS))
      go.countDown()
      val r1 = f1.get(10, TimeUnit.SECONDS)
      val r2 = f2.get(10, TimeUnit.SECONDS)
      assertEquals(1, listOf(r1.isSuccess, r2.isSuccess).count { it })
      assertEquals(1, firstCatalog.records().size)
      assertEquals(1L, secondCatalog.journal.installationState().membershipRevision)
    } finally {
      pool.shutdownNow()
      sharedDir.deleteRecursively()
    }
  }

  @Test fun partialRecoveryWritesCannotReleaseAnInspectedFenceOnAnOpenRuntime() {
    var inspected = RecoveryStatus.CLEAR
    val current = AccountCatalog.forTesting(context, fixture, recoveryInspector = { inspected })
    val record = current.create()
    val runtime = current.open(record)
    try {
      runtime.writeDataSet(value("held"), emptyList())
      for (fence in listOf(RecoveryStatus.PENDING, RecoveryStatus.RECOVERY_REQUIRED)) {
        inspected = fence
        assertEquals(fence, current.journal.reconcileRecovery())
        assertTrue(current.journal.transact(context, Operation.RECONCILE) {
          it.publishRecovery(ProtectedRevision(Source.V2, "v2-clear", RecoveryStatus.CLEAR))
        })
        val reopened = AccountCatalog.forTesting(context, fixture, recoveryInspector = { inspected })
        assertEquals(fence, reopened.journal.installationState().recoveryState)
        assertThrows(IllegalStateException::class.java) { runtime.getDataSet() }
        assertThrows(IllegalStateException::class.java) { reopened.open(record) }
        inspected = RecoveryStatus.CLEAR
        assertEquals(RecoveryStatus.CLEAR, reopened.journal.reconcileRecovery())
        assertEquals("held", runtime.getDataSet().getString("shared", null))
      }
    } finally {
      runtime.drain()
      directory.deleteRecursively()
    }
  }

  @Test fun recoveryFixtureStatesControlAdmissionAndAccess() {
    val scenarios = listOf("v1_only", "v2_only", "both", "unpaired", "corrupt", "unavailable", "pending", "revoked")
    for (label in scenarios) {
      val f = UUID.randomUUID()
      val dir = File(context.noBackupFilesDir, "catalog-test-$f")
      try {
        val inspectorStatus = when (label) {
          "corrupt", "unavailable" -> RecoveryStatus.RECOVERY_REQUIRED
          else -> RecoveryStatus.CLEAR
        }
        val cat = AccountCatalog.forTesting(
          context = context,
          fixture = f,
          legacyAccountPresent = { true },
          recoveryInspector = { inspectorStatus },
        )
        cat.journal.reconcileRecovery()
        when (label) {
          "v1_only" -> assertTrue(
            cat.journal.transact(context, Operation.PAIR) { tx ->
              tx.publishRecovery(ProtectedRevision(Source.V1, "v1-pair", RecoveryStatus.PAIRED))
            },
          )
          "v2_only" -> assertTrue(
            cat.journal.transact(context, Operation.PAIR) { tx ->
              tx.publishRecovery(ProtectedRevision(Source.V2, "v2-pair", RecoveryStatus.PAIRED))
            },
          )
          "both" -> {
            assertTrue(
              cat.journal.transact(context, Operation.PAIR) { tx ->
                tx.publishRecovery(ProtectedRevision(Source.V1, "v1-pair", RecoveryStatus.PAIRED))
              },
            )
            assertTrue(
              cat.journal.transact(context, Operation.PAIR) { tx ->
                tx.publishRecovery(ProtectedRevision(Source.V2, "v2-pair", RecoveryStatus.PAIRED))
              },
            )
          }
          "pending" -> {
            assertTrue(
              cat.journal.transact(context, Operation.PAIR) { tx ->
                tx.publishRecovery(ProtectedRevision(Source.V2, "v2-pair", RecoveryStatus.PAIRED))
              },
            )
            assertTrue(
              cat.journal.transact(context, Operation.ACCEPT_COMMAND) { tx ->
                tx.authorizesCommand(Source.V2, tx.currentRevision(Source.V2)) &&
                  tx.publishRecovery(ProtectedRevision(Source.V2, "v2-pending", RecoveryStatus.PENDING, pendingRef = "cmd-1"))
              },
            )
          }
          "revoked" -> {
            assertTrue(
              cat.journal.transact(context, Operation.PAIR) { tx ->
                tx.publishRecovery(ProtectedRevision(Source.V2, "v2-pair", RecoveryStatus.PAIRED))
              },
            )
            assertTrue(
              cat.journal.transact(context, Operation.REVOKE) { tx ->
                tx.publishRecovery(ProtectedRevision(Source.V2, "v2-revoked", RecoveryStatus.CLEAR))
              },
            )
          }
        }
        val state = cat.journal.installationState().recoveryState
        if (label == "unpaired" || label == "revoked") {
          assertEquals("Expected CLEAR for $label", RecoveryStatus.CLEAR, state)
          val rec = cat.journal.admit(0L)
          cat.open(rec).drain()
        } else {
          assertNotEquals("Expected non-CLEAR for $label", RecoveryStatus.CLEAR, state)
          assertThrows(IllegalStateException::class.java) { cat.journal.admit(0L) }
        }
      } finally {
        dir.deleteRecursively()
      }
    }
  }

  @Test fun lifecycleProcessDeathRecovery() {
    val phase = arguments.getString("catalogPhase")
    val lifecyclePhases = setOf(
      "interruptAdmitBeforeCommit",
      "interruptAdmitAfterCommit",
      "interruptMigrationBeforeCommit",
      "interruptMigrationAfterCommit",
      "interruptRemovalAfterFence",
      "recoverLifecycle",
    )
    if (phase == null || phase !in lifecyclePhases) {
      // Inline non-killing verification when run as part of normal suite.
      val rec = catalog.create()
      val rev1 = catalog.journal.installationState().membershipRevision
      val migOp = catalog.journal.beginMigration(rec, rev1)
      assertThrows(IllegalStateException::class.java) { catalog.open(rec) }
      val migrated = catalog.journal.publishMigration(rec, migOp)
      assertThrows(IllegalStateException::class.java) { catalog.open(rec) }
      val runtime = catalog.open(migrated)
      val remOp = catalog.journal.beginRemoval(migrated, catalog.journal.installationState().membershipRevision)
      assertThrows(IllegalStateException::class.java) { runtime.getDataSet() }
      runtime.drain()
      File(directory, "${migrated.id}/${migrated.incarnation}").deleteRecursively()
      catalog.journal.finishRemoval(migrated, remOp)
      assertEquals(AccountLifecycleJournal.AccountState.TOMBSTONED, catalog.journal.lifecycleRow(migrated.id)?.state)
      assertThrows(IllegalStateException::class.java) { catalog.open(migrated) }
      directory.deleteRecursively()
      return
    }

    require(arguments.containsKey("catalogFixture"))
    val marker = File(directory, "lifecycle-phase")
    if (phase == "recoverLifecycle") {
      val lines = marker.readLines()
      val prevPhase = lines[0]
      val prevPid = lines[1].toInt()
      assertNotEquals(Process.myPid(), prevPid)
      val reopened = AccountCatalog.forTesting(context, fixture)
      when (prevPhase) {
        "interruptAdmitBeforeCommit" -> {
          assertTrue(reopened.records().isEmpty())
          assertEquals(0L, reopened.journal.installationState().membershipRevision)
        }
        "interruptAdmitAfterCommit" -> {
          assertEquals(1, reopened.records().size)
          reopened.open(reopened.records().single()).drain()
        }
        "interruptMigrationBeforeCommit" -> {
          val rec = reopened.records().single()
          assertEquals(AccountLifecycleJournal.AccountState.MIGRATING, reopened.journal.lifecycleRow(rec.id)?.state)
          assertThrows(IllegalStateException::class.java) { reopened.open(rec) }
          val opId = checkNotNull(reopened.journal.lifecycleRow(rec.id)?.operationId)
          reopened.journal.abortMigration(rec, opId)
          reopened.open(rec).drain()
        }
        "interruptMigrationAfterCommit" -> {
          val oldInc = UUID.fromString(lines[2])
          val rec = reopened.records().single()
          assertNotEquals(oldInc, rec.incarnation)
          assertThrows(IllegalStateException::class.java) { reopened.open(rec.copy(incarnation = oldInc)) }
          reopened.open(rec).drain()
        }
        "interruptRemovalAfterFence" -> {
          val rec = reopened.records().single()
          assertEquals(AccountLifecycleJournal.AccountState.REMOVING, reopened.journal.lifecycleRow(rec.id)?.state)
          assertThrows(IllegalStateException::class.java) { reopened.open(rec) }
          val opId = checkNotNull(reopened.journal.lifecycleRow(rec.id)?.operationId)
          File(directory, "${rec.id}/${rec.incarnation}").deleteRecursively()
          reopened.journal.finishRemoval(rec, opId)
          assertEquals(AccountLifecycleJournal.AccountState.TOMBSTONED, reopened.journal.lifecycleRow(rec.id)?.state)
          assertThrows(IllegalStateException::class.java) { reopened.open(rec) }
        }
        else -> error("Unknown lifecycle recovery phase: $prevPhase")
      }
      directory.deleteRecursively()
      return
    }

    fun interrupt(old: UUID? = null): Nothing {
      marker.writeText("$phase\n${Process.myPid()}\n${old?.toString().orEmpty()}")
      Process.killProcess(Process.myPid())
      error("Process survived kill")
    }

    assertEquals(RecoveryStatus.CLEAR, catalog.journal.reconcileRecovery())
    val interrupted = AccountLifecycleJournal.forTesting(context, directory, beforeCommit = { interrupt() })
    when (phase) {
      "interruptAdmitBeforeCommit" -> interrupted.admit(0L)
      "interruptAdmitAfterCommit" -> {
        catalog.journal.admit(0L)
        interrupt()
      }
      "interruptMigrationBeforeCommit", "interruptMigrationAfterCommit" -> {
        val rec = catalog.journal.admit(0L)
        val op = catalog.journal.beginMigration(rec, 1L)
        if (phase == "interruptMigrationBeforeCommit") {
          interrupted.publishMigration(rec, op)
        } else {
          catalog.journal.publishMigration(rec, op)
          interrupt(rec.incarnation)
        }
      }
      "interruptRemovalAfterFence" -> {
        val rec = catalog.journal.admit(0L)
        catalog.open(rec).drain()
        catalog.journal.beginRemoval(rec, 1L)
        interrupt()
      }
    }
    error("Expected process interruption")
  }

  private fun seedMessages(owner: AccountStorageBroker.Runtime, record: AccountCatalog.Record, body: String) {
    owner.withMessagesForTest { helper ->
      val expected = File(directory, "${record.id}/${record.incarnation}/${SignalDatabase.DATABASE_NAME}")
      assertEquals(expected.canonicalFile, File(checkNotNull(helper.rawWritableDatabase.path)).canonicalFile)
      helper.withTransaction { db ->
        db.execSQL("INSERT INTO recipient (_id) VALUES (99)")
        db.execSQL("INSERT INTO thread (_id, recipient_id) VALUES (77, 99)")
        db.execSQL(
          "INSERT INTO message (_id, date_sent, date_received, thread_id, from_recipient_id, to_recipient_id, type, body) VALUES (42, 1, 1, 77, 99, 99, 1, ?)",
          arrayOf(body)
        )
      }
    }
    owner.replaceDrafts(77, listOf(DraftTable.Draft(DraftTable.Draft.TEXT, body)))
  }

  private fun interruptWrite(database: net.zetetic.database.sqlcipher.SQLiteDatabase, table: String) {
    database.beginTransaction()
    try {
      database.execSQL("DELETE FROM $table")
      File(directory, "interrupted").writeText(Process.myPid().toString())
      Process.killProcess(Process.myPid())
      error("Process survived kill")
    } finally {
      database.endTransaction()
    }
  }

  private fun value(text: String) = KeyValueDataSet().apply { putString("shared", text) }
}
