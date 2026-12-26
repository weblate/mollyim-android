/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.account

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import im.molly.unifiedpush.recovery.InstallationRecovery
import im.molly.unifiedpush.recovery.InstallationRecovery.Operation
import im.molly.unifiedpush.recovery.InstallationRecovery.ProtectedRevision
import im.molly.unifiedpush.recovery.InstallationRecovery.RecoveryStatus
import im.molly.unifiedpush.recovery.InstallationRecovery.Source
import im.molly.unifiedpush.recovery.RemoteRecoveryProtocol
import im.molly.unifiedpush.recovery.RemoteRecoveryStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.signal.storage.database.DatabaseSecretSealer
import org.thoughtcrime.securesms.testutil.EmptyLogger
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [33])
class AccountLifecycleJournalTest {

  @get:Rule
  val folder = TemporaryFolder()

  private val context: Context = ApplicationProvider.getApplicationContext()
  private val pool = Executors.newCachedThreadPool()

  private val testSealer = object : DatabaseSecretSealer {
    override fun seal(secret: ByteArray): String = Base64.getEncoder().encodeToString(secret)
    override fun unseal(sealed: String): ByteArray = Base64.getDecoder().decode(sealed)
  }

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
  }

  @After
  fun tearDown() {
    pool.shutdownNow()
    InstallationRecovery.resetForTest(context)
  }

  private fun newJournal(
    dir: File = folder.newFolder(),
    legacyPresent: () -> Boolean = { true },
    inspector: (Context) -> RecoveryStatus = { RecoveryStatus.CLEAR },
  ): AccountLifecycleJournal = AccountLifecycleJournal.forTesting(
    context = context,
    directory = dir,
    sealer = testSealer,
    legacyAccountPresent = legacyPresent,
    recoveryInspector = inspector,
  )

  private fun seedPairedGrant(journal: AccountLifecycleJournal, source: Source = Source.V2, revId: String = "grant-1") {
    assertEquals(RecoveryStatus.CLEAR, journal.reconcileRecovery())
    val ok = journal.transact(context, Operation.PAIR) { tx ->
      assertTrue(tx.legacyPairingAllowed)
      tx.publishRecovery(ProtectedRevision(source, revId, RecoveryStatus.PAIRED))
    }
    assertTrue(ok)
    assertEquals(RecoveryStatus.PAIRED, journal.installationState().recoveryState)
  }

  // ---- 1. Port of all 180 x 4 = 720 admission-model schedules + early-check negative control ----

  private enum class ModelOutcome { SAFE, OVERLAP, STALE }

  private fun runEarlyCheckControl(order: List<String>, failure: String?): ModelOutcome {
    var grant = true
    var pending = false
    var enrolled = false
    val observed = mutableMapOf<String, Boolean>()
    for (step in order) {
      when (step) {
        "restart" -> observed.clear()
        "revoke" -> if (failure != step && !pending) grant = false
        else -> {
          val (action, phase) = step.split(".")
          val allowed = if (action == "erase") (grant && !enrolled) else (!grant && !pending)
          if (phase == "check") {
            observed[action] = allowed
          } else if (observed[action] == true && failure != step) {
            if (action == "erase") pending = true else enrolled = true
          }
        }
      }
      if (enrolled && pending) return ModelOutcome.OVERLAP
    }
    return if (pending && !grant) ModelOutcome.STALE else ModelOutcome.SAFE
  }

  private fun runJournalSchedule(order: List<String>, failure: String?): ModelOutcome {
    val dir = folder.newFolder()
    var journal = newJournal(dir = dir, legacyPresent = { true }, inspector = { RecoveryStatus.CLEAR })
    seedPairedGrant(journal, Source.V2, "grant-1")
    val initialRev = journal.installationState().membershipRevision

    val observed = mutableMapOf<String, Boolean>()
    var observedMembershipRev = initialRev
    // Independent history survives restart even if a stale publication overwrites the grant.
    var revoked = false

    for (step in order) {
      when (step) {
        "restart" -> {
          observed.clear()
          // Reopen the durable catalog with a new journal instance.
          journal = newJournal(dir = dir, legacyPresent = { true }, inspector = { RecoveryStatus.CLEAR })
        }
        "revoke" -> {
          if (failure != step) {
            revoked = journal.transact(context, Operation.REVOKE) { tx ->
              tx.publishRecovery(ProtectedRevision(Source.V2, "revoked-1", RecoveryStatus.CLEAR))
            }
          }
        }
        "erase.check" -> {
          val paired = journal.transact(context, Operation.INSPECT) { tx ->
            tx.currentRevision(Source.V2)?.status == RecoveryStatus.PAIRED
          }
          observed["erase"] = paired && journal.records().isEmpty()
        }
        "erase.commit" -> {
          if (observed["erase"] == true && failure != step) {
            val accepted = journal.transact(context, Operation.ACCEPT_COMMAND) { tx ->
              tx.authorizesCommand(Source.V2, ProtectedRevision(Source.V2, "grant-1", RecoveryStatus.PAIRED)) &&
                tx.publishRecovery(ProtectedRevision(Source.V2, "pending-1", RecoveryStatus.PENDING, pendingRef = "cmd-1"))
            }
            if (accepted && revoked) return ModelOutcome.STALE
          }
        }
        "add.check" -> {
          val state = journal.installationState()
          observedMembershipRev = state.membershipRevision
          observed["add"] = (state.recoveryState == RecoveryStatus.CLEAR && state.pendingRef == null)
        }
        "add.commit" -> {
          if (observed["add"] == true && failure != step) {
            runCatching { journal.admit(observedMembershipRev) }
          }
        }
      }

      val state = journal.installationState()
      val enrolled = journal.records().isNotEmpty()
      val pending = state.recoveryState == RecoveryStatus.PENDING
      if (enrolled && pending) return ModelOutcome.OVERLAP
      if (pending && revoked) return ModelOutcome.STALE
    }
    return ModelOutcome.SAFE
  }

  private fun permutations(items: List<String>): List<List<String>> {
    if (items.size <= 1) return listOf(items)
    val result = mutableListOf<List<String>>()
    for (i in items.indices) {
      val rest = items.filterIndexed { idx, _ -> idx != i }
      for (perm in permutations(rest)) {
        result.add(listOf(items[i]) + perm)
      }
    }
    return result
  }

  @Test
  fun all720AdmissionModelSchedulesHaveZeroViolationsWhileEarlyCheckFails() {
    val steps = listOf("erase.check", "erase.commit", "revoke", "add.check", "add.commit", "restart")
    val validSchedules = permutations(steps).filter { order ->
      order.indexOf("erase.check") < order.indexOf("erase.commit") &&
        order.indexOf("add.check") < order.indexOf("add.commit")
    }
    assertEquals(180, validSchedules.size)

    val failures = listOf<String?>(null, "revoke", "erase.commit", "add.commit")
    for (failure in failures) {
      var earlyOverlaps = 0
      var journalViolations = 0
      for (schedule in validSchedules) {
        when (runEarlyCheckControl(schedule, failure)) {
          ModelOutcome.OVERLAP -> earlyOverlaps++
          ModelOutcome.STALE, ModelOutcome.SAFE -> Unit
        }
        if (runJournalSchedule(schedule, failure) != ModelOutcome.SAFE) {
          journalViolations++
        }
      }
      assertEquals("Transactional journal must have zero violations for failure=$failure", 0, journalViolations)
      if (failure == null) {
        assertTrue("Early-check negative control must exhibit overlap violations", earlyOverlaps > 0)
      }
    }

    // Explicitly verify the canonical race trace where check and commit interleave with revoke and admit.
    val canonicalRace = listOf("restart", "erase.check", "revoke", "add.check", "add.commit", "erase.commit")
    assertEquals(ModelOutcome.OVERLAP, runEarlyCheckControl(canonicalRace, null))
    assertEquals(ModelOutcome.SAFE, runJournalSchedule(canonicalRace, null))
  }

  // ---- 2. All 5 restart placements around issue, revoke, re-pair, receive ----

  @Test
  fun allFiveRestartPlacementsAroundRepairRejectDelayedOldGrantCommand() {
    val baseOrder = listOf("issue", "revoke", "pair", "receive")
    val orders = (0..baseOrder.size).map { idx ->
      baseOrder.toMutableList().apply { add(idx, "restart") }
    }
    assertEquals(5, orders.size)

    for (order in orders) {
      val dir = folder.newFolder()
      var journal = newJournal(dir = dir, legacyPresent = { true })
      seedPairedGrant(journal, Source.V2, "grant-1")
      var signedGrantRevision: ProtectedRevision? = null
      var presenceCheckAccepted = false
      var exactIdentityAccepted = false

      for (step in order) {
        when (step) {
          "issue" -> {
            signedGrantRevision = journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2) }
            assertEquals("grant-1", signedGrantRevision?.id)
          }
          "revoke" -> {
            assertTrue(
              journal.transact(context, Operation.REVOKE) { tx ->
                tx.publishRecovery(ProtectedRevision(Source.V2, "revoked-1", RecoveryStatus.CLEAR))
              },
            )
          }
          "pair" -> {
            assertTrue(
              journal.transact(context, Operation.PAIR) { tx ->
                tx.publishRecovery(ProtectedRevision(Source.V2, "grant-2", RecoveryStatus.PAIRED))
              },
            )
          }
          "restart" -> {
            journal = newJournal(dir = dir, legacyPresent = { true })
          }
          "receive" -> {
            journal.transact(context, Operation.ACCEPT_COMMAND) { tx ->
              val active = tx.currentRevision(Source.V2)
              presenceCheckAccepted = active?.status == RecoveryStatus.PAIRED
              exactIdentityAccepted = tx.authorizesCommand(Source.V2, signedGrantRevision)
              assertTrue(tx.authorizesCommand(Source.V2, active))
            }
          }
        }
      }
      assertTrue("Presence-only check would have accepted under pairing 2 for $order", presenceCheckAccepted)
      assertFalse("Exact grant identity must reject delayed command from pairing 1 for $order", exactIdentityAccepted)
      assertEquals(RecoveryStatus.PAIRED, journal.installationState().recoveryState)
    }
  }

  // ---- 3. Lifecycle state machine, conditional updates, legacy count, schema validation ----

  @Test
  fun lifecycleStateMachineEnforcesRevisionsIncarnationsOperationsAndTombstones() {
    val journal = newJournal(legacyPresent = { false })

    // Fresh catalog starts in RECOVERY_REQUIRED and blocks admission until reconciled.
    assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.installationState().recoveryState)
    assertThrows(IllegalStateException::class.java) { journal.admit(0L) }

    assertEquals(RecoveryStatus.CLEAR, journal.reconcileRecovery())

    // Stale revision rejected.
    assertThrows(IllegalStateException::class.java) { journal.admit(99L) }

    val record = journal.admit(0L)
    assertEquals(1L, journal.installationState().membershipRevision)
    journal.requireActive(record)

    // Migration lifecycle: begin -> competing ops rejected -> abort -> begin -> publish new incarnation.
    val op1 = journal.beginMigration(record, expectedRevision = 1L)
    assertEquals(AccountLifecycleJournal.AccountState.MIGRATING, journal.lifecycleRow(record.id)?.state)
    assertThrows(IllegalStateException::class.java) { journal.requireActive(record) }
    assertThrows(IllegalStateException::class.java) { journal.admit(2L) }
    assertThrows(IllegalStateException::class.java) { journal.beginMigration(record, 2L) }
    assertThrows(IllegalStateException::class.java) { journal.abortMigration(record, UUID.randomUUID()) }

    journal.abortMigration(record, op1)
    assertEquals(AccountLifecycleJournal.AccountState.ACTIVE, journal.lifecycleRow(record.id)?.state)
    journal.requireActive(record)

    val revBeforeMig = journal.installationState().membershipRevision
    val op2 = journal.beginMigration(record, revBeforeMig)
    assertThrows(IllegalStateException::class.java) { journal.publishMigration(record, UUID.randomUUID()) }
    val migrated = journal.publishMigration(record, op2)
    assertEquals(record.id, migrated.id)
    assertNotEquals(record.incarnation, migrated.incarnation)
    assertThrows(IllegalStateException::class.java) { journal.requireActive(record) }
    journal.requireActive(migrated)

    // Removal lifecycle: beginRemoval fences immediately, finishRemoval tombstones permanently and deletes keys.
    val revBeforeRem = journal.installationState().membershipRevision
    assertThrows(IllegalStateException::class.java) { journal.beginRemoval(record, revBeforeRem) }
    val remOp = journal.beginRemoval(migrated, revBeforeRem)
    assertEquals(AccountLifecycleJournal.AccountState.REMOVING, journal.lifecycleRow(migrated.id)?.state)
    assertThrows(IllegalStateException::class.java) { journal.requireActive(migrated) }
    assertThrows(IllegalStateException::class.java) { journal.finishRemoval(migrated, UUID.randomUUID()) }

    journal.finishRemoval(migrated, remOp)
    val tombstone = journal.lifecycleRow(migrated.id)
    assertNotNull(tombstone)
    assertEquals(AccountLifecycleJournal.AccountState.TOMBSTONED, tombstone!!.state)
    assertNull(tombstone.operationId)
    assertTrue(journal.records().isEmpty())
    assertThrows(IllegalStateException::class.java) { journal.requireActive(migrated) }
    assertThrows(IllegalStateException::class.java) { journal.beginRemoval(migrated, journal.installationState().membershipRevision) }
  }

  @Test
  fun legacyAccountCountBlocksLegacyPairingOnceFirstCatalogAccountIsAdmitted() {
    val journal = newJournal(legacyPresent = { true })
    assertEquals(RecoveryStatus.CLEAR, journal.reconcileRecovery())

    // With legacy present and 0 catalog rows, total accounts == 1 -> legacyPairingAllowed == true.
    assertTrue(journal.transact(context, Operation.INSPECT) { it.legacyPairingAllowed })

    // Admitting 1 catalog account brings total live accounts to 2 -> legacyPairingAllowed == false.
    journal.admit(0L)
    assertFalse(journal.transact(context, Operation.INSPECT) { it.legacyPairingAllowed })
    assertFalse(
      journal.transact(context, Operation.PAIR) { tx ->
        tx.publishRecovery(ProtectedRevision(Source.V2, "late-pair", RecoveryStatus.PAIRED))
      },
    )
  }

  @Test
  fun unsupportedSchemaVersionCorruptAndMissingCatalogFailClosed() {
    // 1. Unsupported newer user_version > 1 rejected.
    val futureDir = folder.newFolder()
    SQLiteDatabase.openOrCreateDatabase(File(futureDir, AccountLifecycleJournal.CATALOG_FILE_NAME), null).use { db ->
      db.execSQL("PRAGMA user_version = 2")
    }
    assertThrows(IllegalStateException::class.java) { newJournal(dir = futureDir).installationState() }

    // 2. Existing owner directory with missing catalog.db rejected.
    val missingDir = folder.newFolder()
    assertTrue(File(missingDir, UUID.randomUUID().toString()).mkdirs())
    assertThrows(IllegalStateException::class.java) { newJournal(dir = missingDir).records() }

    // 3. Existing owner directory with unrelated table throws SQLiteException.
    val unrelatedDir = folder.newFolder()
    assertTrue(File(unrelatedDir, UUID.randomUUID().toString()).mkdirs())
    SQLiteDatabase.openOrCreateDatabase(File(unrelatedDir, AccountLifecycleJournal.CATALOG_FILE_NAME), null).use { db ->
      db.execSQL("CREATE TABLE unrelated (id INTEGER)")
    }
    assertThrows(SQLiteException::class.java) { newJournal(dir = unrelatedDir).records() }

    // 4. Version 0 authentic catalog migrates cleanly to version 1 with RECOVERY_REQUIRED.
    val v0Dir = folder.newFolder()
    val existingId = UUID.randomUUID()
    val existingInc = UUID.randomUUID()
    val existingRec = AccountCatalog.Record(existingId, existingInc)
    val sealedKey = newJournal(dir = folder.newFolder()).sealFreshAccountKey(existingRec)
    SQLiteDatabase.openOrCreateDatabase(File(v0Dir, AccountLifecycleJournal.CATALOG_FILE_NAME), null).use { db ->
      db.execSQL("CREATE TABLE accounts (id TEXT PRIMARY KEY NOT NULL, incarnation TEXT UNIQUE NOT NULL, sealed TEXT NOT NULL)")
      db.execSQL("INSERT INTO accounts VALUES (?, ?, ?)", arrayOf(existingId.toString(), existingInc.toString(), sealedKey))
      db.execSQL("PRAGMA user_version = 0")
    }
    val upgraded = newJournal(dir = v0Dir, legacyPresent = { false })
    assertEquals(RecoveryStatus.RECOVERY_REQUIRED, upgraded.installationState().recoveryState)
    assertEquals(1L, upgraded.installationState().membershipRevision)
    assertEquals(AccountLifecycleJournal.AccountState.ACTIVE, upgraded.lifecycleRow(existingId)?.state)
    assertThrows(IllegalStateException::class.java) { upgraded.requireActive(existingRec) }
    assertEquals(RecoveryStatus.CLEAR, upgraded.reconcileRecovery())
    upgraded.requireActive(existingRec)
  }

  @Test
  fun emptyUnversionedMembershipCannotReplaceExistingOwnerStorage() {
    val dir = folder.newFolder()
    val dbFile = File(dir, AccountLifecycleJournal.CATALOG_FILE_NAME)
    val owner = File(dir, UUID.randomUUID().toString())
    assertTrue(owner.mkdir())
    SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
      db.execSQL("CREATE TABLE accounts (id TEXT PRIMARY KEY NOT NULL, incarnation TEXT UNIQUE NOT NULL, sealed TEXT NOT NULL)")
    }
    assertThrows(IllegalStateException::class.java) { newJournal(dir).records() }
    SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db -> assertEquals(0, db.version) }
    assertTrue(owner.isDirectory)
  }

  @Test
  fun installedJournalEnforcesTheLivePairingBoundaryAcrossReopen() {
    val dir = folder.newFolder()
    val sealer = object : RemoteRecoveryStore.Sealer {
      override fun seal(plaintext: ByteArray) = testSealer.seal(plaintext)
      override fun unseal(serialized: String) = testSealer.unseal(serialized)
    }
    val prefs = context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE)
    val journal = newJournal(dir)
    val key = RemoteRecoveryProtocol.encodeCanonicalBase64Url(ByteArray(32) { (it + 1).toByte() })
    try {
      InstallationRecovery.setAdmissionForTest(journal)
      journal.reconcileRecovery()
      assertTrue(RemoteRecoveryStore.pairControllerKey(context, key, null, sealer = sealer) is RemoteRecoveryStore.MutationResult.Updated)
      assertThrows(IllegalStateException::class.java) { journal.admit(0) }
      assertTrue(RemoteRecoveryStore.revokeGrants(context, sealer = sealer) is RemoteRecoveryStore.MutationResult.Updated)
      val reopened = newJournal(dir)
      InstallationRecovery.setAdmissionForTest(reopened)
      val record = reopened.admit(0)
      assertEquals(
        RemoteRecoveryStore.MutationResult.Failed("legacy_pairing_disallowed"),
        RemoteRecoveryStore.pairControllerKey(context, key, null, sealer = sealer),
      )
      reopened.requireActive(record)
    } finally {
      prefs.edit().clear().commit()
      RemoteRecoveryStore.resetStateForTest()
    }
  }

  @Test
  fun unreferencedAndMissingSnapshotsCannotAuthorizeEffects() {
    val journal = newJournal()
    seedPairedGrant(journal)
    val old = journal.withCatalog(write = false) { db ->
      db.rawQuery("SELECT revision_id, sealed FROM recovery_revisions", null).use {
        assertTrue(it.moveToFirst())
        it.getString(0) to it.getString(1)
      }
    }
    assertTrue(journal.transact(context, Operation.REVOKE) {
      it.publishRecovery(ProtectedRevision(Source.V2, "revoked", RecoveryStatus.CLEAR))
    })
    journal.withCatalog { db ->
      db.execSQL("INSERT INTO recovery_revisions VALUES (?, ?)", arrayOf(old.first, old.second))
    }
    assertFalse(journal.transact(context, Operation.ACCEPT_COMMAND) {
      assertEquals("revoked", it.currentRevision(Source.V2)?.id)
      it.publishRecovery(ProtectedRevision(Source.V2, "forged", RecoveryStatus.PENDING, pendingRef = "command"))
    })
    journal.withCatalog { db ->
      db.execSQL("UPDATE recovery_revisions SET sealed = ? WHERE revision_id != ?", arrayOf(old.second, old.first))
    }
    assertThrows(IllegalStateException::class.java) { journal.admit(0L) }
    assertNull(journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2) })
    journal.withCatalog { db -> db.execSQL("DELETE FROM recovery_revisions WHERE revision_id != ?", arrayOf(old.first)) }
    assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.reconcileRecovery())
    assertThrows(IllegalStateException::class.java) { journal.admit(0L) }
  }

  @Test
  fun retryCanPublishExpiredReceiptUnderTheSameRevisionIdentity() {
    val journal = newJournal()
    seedPairedGrant(journal)
    val pending = ProtectedRevision(Source.V2, "same-id", RecoveryStatus.PENDING, "command", "a".repeat(64))
    assertFalse(journal.transact(context, Operation.ACCEPT_COMMAND) { it.publishRecovery(pending) })
    assertTrue(journal.transact(context, Operation.ACCEPT_COMMAND) {
      it.authorizesCommand(Source.V2, it.currentRevision(Source.V2)) && it.publishRecovery(pending)
    })
    val updated = pending.copy(status = RecoveryStatus.PAIRED, pendingRef = null, recordDigestHex = "b".repeat(64))
    assertFalse(journal.transact(context, Operation.RETRY_PENDING) { it.publishRecovery(updated) })
    assertTrue(journal.transact(context, Operation.RETRY_PENDING) {
      it.authorizesCommand(Source.V2, pending) && it.publishRecovery(updated)
    })
    assertEquals(updated, journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2) })
    assertEquals(RecoveryStatus.PAIRED, journal.installationState().recoveryState)
  }

  @Test
  fun admissionRechecksAuthorityAndRefusesToRecreateLostJournalBeforeFirstOpen() {
    var status = RecoveryStatus.CLEAR
    val journal = newJournal(inspector = { status })
    journal.reconcileRecovery()
    status = RecoveryStatus.PAIRED
    assertThrows(IllegalStateException::class.java) { journal.admit(0L) }
    status = RecoveryStatus.CLEAR
    val record = journal.admit(0L)
    assertFalse(journal.transact(context, Operation.RECONCILE) {
      it.publishRecovery(ProtectedRevision(Source.V1, "stale", RecoveryStatus.PENDING, "command"))
    })
    assertTrue(File(journal.directory, "catalog.db").delete())
    assertThrows(IllegalStateException::class.java) { journal.requireActive(record) }
    assertThrows(IllegalStateException::class.java) { journal.records() }
  }

  @Test
  fun populatedAccountCannotBeReplacedOrTombstonedBeforeCleanup() {
    val journal = newJournal()
    journal.reconcileRecovery()
    val record = journal.admit(0L)
    val data = File(journal.directory, "${record.id}/${record.incarnation}")
    assertTrue(data.mkdirs())
    val payload = File(data, "message").apply { writeText("original") }
    val op = journal.beginMigration(record, 1L)
    assertThrows(IllegalStateException::class.java) { journal.publishMigration(record, op) }
    journal.abortMigration(record, op)
    assertEquals("original", payload.readText())
    val removal = journal.beginRemoval(record, journal.installationState().membershipRevision)
    assertThrows(IllegalStateException::class.java) { journal.finishRemoval(record, removal) }
    assertEquals(AccountLifecycleJournal.AccountState.REMOVING, journal.lifecycleRow(record.id)?.state)
    assertTrue(data.deleteRecursively())
    journal.finishRemoval(record, removal)
    assertTrue(journal.records().isEmpty())
  }

  @Test
  @Config(sdk = [27, 33])
  fun commandPublicationCommitsBeforePromotionAndNeverReturnsSuccessOnCommitFailure() {
    val dir = folder.newFolder()
    var refuseCommit = false
    val journal = AccountLifecycleJournal.forTesting(
      context, dir, testSealer, legacyAccountPresent = { true }, recoveryInspector = { RecoveryStatus.CLEAR },
      beforeCommit = { if (refuseCommit) throw java.io.IOException("commit failed") },
    )
    seedPairedGrant(journal)
    val paired = journal.installationState()
    val pending = ProtectedRevision(Source.V2, "pending", RecoveryStatus.PENDING, "command", "a".repeat(64))

    fun publish(expectPublished: Boolean): Unit = journal.transact(context, Operation.ACCEPT_COMMAND) {
      assertTrue(it.authorizesCommand(Source.V2, it.currentRevision(Source.V2)))
      assertEquals(expectPublished, it.publishRecovery(pending))
      if (expectPublished) {
        // Stop after publication but before the recovery caller promotes its staged files.
        throw InterruptedException()
      }
    }

    refuseCommit = true
    publish(expectPublished = false)
    assertEquals(paired, journal.installationState())
    refuseCommit = false
    assertThrows(InterruptedException::class.java) { publish(expectPublished = true) }
    val reopened = newJournal(dir)
    assertEquals(RecoveryStatus.PENDING, reopened.installationState().recoveryState)
    assertEquals(pending, reopened.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2) })

    // Verify a sealing failure during a non-immediate publishRecovery rolls back its savepoint and returns false.
    var failSeal = false
    val flakySealer = object : DatabaseSecretSealer {
      override fun seal(secret: ByteArray): String {
        if (failSeal) throw java.io.IOException("keystore unavailable")
        return testSealer.seal(secret)
      }

      override fun unseal(sealed: String): ByteArray = testSealer.unseal(sealed)
    }
    val flakyDir = folder.newFolder()
    val flaky = AccountLifecycleJournal.forTesting(context, flakyDir, flakySealer, legacyAccountPresent = { true })
    seedPairedGrant(flaky)
    val beforeFlaky = flaky.installationState()
    failSeal = true
    assertFalse(
      flaky.transact(context, Operation.REVOKE) { tx ->
        tx.publishRecovery(ProtectedRevision(Source.V2, "failed-revoke", RecoveryStatus.CLEAR))
      },
    )
    failSeal = false
    assertEquals(beforeFlaky, flaky.installationState())
  }

  @Test
  fun abandonedTransactionAndEscapedCallbacksCannotChangeAuthority() {
    val journal = newJournal()
    seedPairedGrant(journal)
    val old = journal.installationState()
    lateinit var escaped: InstallationRecovery.Transaction
    assertThrows(IllegalStateException::class.java) {
      journal.transact(context, Operation.REVOKE) {
        escaped = it
        assertTrue(it.publishRecovery(ProtectedRevision(Source.V2, "unused", RecoveryStatus.CLEAR)))
        error("abort before commit")
      }
    }
    assertEquals(old, journal.installationState())
    assertThrows(IllegalStateException::class.java) { escaped.currentRevision(Source.V2) }
    assertThrows(IllegalStateException::class.java) { journal.admit(0L) }
  }

  // ---- 5. Deterministic concurrency races in both directions ----

  @Test
  fun concurrentAdmissionAndEraseRaceSerializesWithZeroOverlapInBothDirections() {
    repeat(20) { iteration ->
      val dir = folder.newFolder()
      val journal = newJournal(dir = dir, legacyPresent = { true })
      seedPairedGrant(journal, Source.V2, "grant-$iteration")

      val ready = CountDownLatch(2)
      val go = CountDownLatch(1)
      val eraseResult = AtomicReference<Boolean>(false)
      val admitResult = AtomicReference<Boolean>(false)

      val eraseTask = pool.submit {
        ready.countDown()
        assertTrue(go.await(10, TimeUnit.SECONDS))
        val ok = journal.transact(context, Operation.ACCEPT_COMMAND) { tx ->
          tx.authorizesCommand(Source.V2, ProtectedRevision(Source.V2, "grant-$iteration", RecoveryStatus.PAIRED)) &&
            tx.publishRecovery(ProtectedRevision(Source.V2, "pending-$iteration", RecoveryStatus.PENDING, pendingRef = "cmd-$iteration"))
        }
        eraseResult.set(ok)
      }

      val revokeAndAdmitTask = pool.submit {
        ready.countDown()
        assertTrue(go.await(10, TimeUnit.SECONDS))
        val revoked = journal.transact(context, Operation.REVOKE) { tx ->
          tx.publishRecovery(ProtectedRevision(Source.V2, "revoked-$iteration", RecoveryStatus.CLEAR))
        }
        if (revoked) {
          val admitted = runCatching {
            journal.admit(journal.installationState().membershipRevision)
            true
          }.getOrDefault(false)
          admitResult.set(admitted)
        }
      }

      assertTrue(ready.await(10, TimeUnit.SECONDS))
      go.countDown()
      eraseTask.get(10, TimeUnit.SECONDS)
      revokeAndAdmitTask.get(10, TimeUnit.SECONDS)

      val finalState = journal.installationState()
      val enrolled = journal.records().isNotEmpty()
      val pending = finalState.recoveryState == RecoveryStatus.PENDING
      assertFalse("Must never overlap enrolled account and pending erase (iter=$iteration)", enrolled && pending)
      assertTrue("At least one side must make progress (iter=$iteration)", eraseResult.get() || admitResult.get())
    }
  }

  @Test
  fun sourceUpdatesCannotReplaceAnAuthoritativeInspection() {
    val journal = newJournal(legacyPresent = { true })
    assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.installationState().recoveryState)

    // Publishing only V1 = CLEAR while V2 is unknown must keep RECOVERY_REQUIRED.
    assertTrue(
      journal.transact(context, Operation.RECONCILE) { tx ->
        tx.publishRecovery(ProtectedRevision(Source.V1, "v1-clear", RecoveryStatus.CLEAR))
      },
    )
    assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.installationState().recoveryState)
    assertThrows(IllegalStateException::class.java) { journal.admit(0L) }

    // Even two independent writes do not establish that the installation is safe.
    assertTrue(
      journal.transact(context, Operation.RECONCILE) { tx ->
        tx.publishRecovery(ProtectedRevision(Source.V2, "v2-clear", RecoveryStatus.CLEAR))
      },
    )
    assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.installationState().recoveryState)
    assertThrows(IllegalStateException::class.java) { journal.admit(0L) }
    assertEquals(RecoveryStatus.CLEAR, journal.reconcileRecovery())
    assertNotNull(journal.admit(0L))
  }
}
