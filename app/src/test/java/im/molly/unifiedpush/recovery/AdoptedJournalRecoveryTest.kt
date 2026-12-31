/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.recovery.InstallationRecovery.Operation
import im.molly.unifiedpush.recovery.InstallationRecovery.RecoveryStatus
import im.molly.unifiedpush.recovery.InstallationRecovery.Source
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.account.AccountLifecycleJournal
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.testutil.EmptyLogger
import org.unifiedpush.android.connector.data.PushMessage
import java.util.Base64
import java.util.UUID

/** End-to-end integration tests exercising real V1 and V2 recovery callers on [AccountLifecycleJournal]. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [33])
class AdoptedJournalRecoveryTest {

  private val context: Context = ApplicationProvider.getApplicationContext()
  private val mapper = ObjectMapper()
  private val vectors: JsonNode by lazy {
    checkNotNull(javaClass.getResourceAsStream("/colliesocket-remote-control-v2/vectors.json")).use(mapper::readTree)
  }
  private val ownerSeed = ByteArray(32) { 1 }
  private val ownerKey: String get() = vectors["offer"]["controller_public_key"].asText()
  private val phone = Phone()

  private class Phone : RemoteErase.Host {
    var time = 1_766_300_000L
    var unlocked = true
    var account: String? = ACCOUNT
    var passphrase = true
    var eraseWorks = true
    var savePairingWorks = true
    val actions = mutableListOf<String>()
    override var pairing: RemoteErasePairing? = null

    override fun now() = time
    override fun isUnlocked() = unlocked
    override fun accountId() = account
    override fun savePairing(value: RemoteErasePairing?): Boolean {
      if (!savePairingWorks) return false
      pairing = value
      return true
    }

    override fun isPassphraseReady(context: Context) = passphrase
    override fun register(context: Context): Boolean = true.also { actions += "register" }
    override fun unregister(context: Context) { actions += "unregister" }
    override fun sendOffer() { actions += "offer" }
    override fun lockApp(context: Context) { actions += "lock" }
    override fun eraseApp(context: Context): Boolean = eraseWorks.also { actions += "erase" }
    override fun removeOldVersion(context: Context): Boolean = true.also { actions += "remove-v1" }
  }

  private object TestV2Sealer : RemoteEraseRecord.Sealer {
    override fun seal(plaintext: ByteArray) = byteArrayOf(7) + plaintext
    override fun unseal(sealed: ByteArray) = sealed.also { require(it[0] == 7.toByte()) }.drop(1).toByteArray()
    override fun destroyKey() = Unit
  }

  private object TestV1Sealer : RemoteRecoveryStore.Sealer {
    override fun seal(plaintext: ByteArray): String = Base64.getEncoder().encodeToString(plaintext)
    override fun unseal(serialized: String): ByteArray = Base64.getDecoder().decode(serialized)
  }

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    mockkObject(CollieFlags)
    every { CollieFlags.remoteRecovery } returns true
    RemoteEraseRecord.file(context).delete()
    RemoteEraseRecord.stagingFile(context).delete()
    RemoteEraseReceipt.clear(context)
    RemoteErase.resetStateForTest()
    RemoteRecoveryStore.resetStateForTest()
    context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    InstallationRecovery.resetForTest(context)
    RemoteErase.host = phone
    RemoteErase.sealer = TestV2Sealer
  }

  @After
  fun tearDown() {
    unmockkObject(CollieFlags)
    InstallationRecovery.resetForTest(context)
    RemoteErase.resetStateForTest()
    RemoteRecoveryStore.resetStateForTest()
    context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    RemoteEraseRecord.file(context).delete()
    RemoteEraseRecord.stagingFile(context).delete()
    RemoteEraseReceipt.clear(context)
  }

  private fun pushV2(body: ByteArray) = RemoteErase.onMessage(context, PushMessage(body, true))

  private fun v2Command(
    action: RemoteRecoveryProtocol.Action,
    id: String = UUID.randomUUID().toString(),
    untilCancelled: Boolean = false,
  ): ByteArray {
    val pairing = checkNotNull(phone.pairing)
    val transcript = RemoteRecoveryProtocol.encodeTranscriptForTest(
      RemoteRecoveryProtocol.Command(
        version = RemoteRecoveryProtocol.VERSION,
        purpose = RemoteRecoveryProtocol.PURPOSE,
        action = action,
        deliveryMode = if (untilCancelled) RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT else RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL,
        product = pairing.product,
        installationId = pairing.installationId,
        enrollmentGeneration = pairing.generation,
        commandId = id,
        issuedAt = phone.time,
        expiresAt = if (untilCancelled) 0 else phone.time + 600,
      ),
    )
    return mapper.writeValueAsBytes(
      mapOf(
        "protocol" to RemoteEraseProtocol.PROTOCOL,
        "command" to RemoteRecoveryProtocol.encodeCanonicalBase64Url(
          transcript + RemoteRecoveryProtocol.signEd25519WithSeed(ownerSeed, transcript),
        ),
        "controller_public_key" to pairing.controllerPublicKey,
        "pairing_secret" to pairing.pairingSecret,
        "sent_at" to phone.time,
      ),
    )
  }

  private fun v1Command(
    state: RemoteRecoveryStore.State,
    action: RemoteRecoveryProtocol.Action,
    commandId: String = UUID.randomUUID().toString(),
    now: Long = phone.time,
    expiresAt: Long = now + 600,
  ): ByteArray {
    val cmd = RemoteRecoveryProtocol.Command(
      version = RemoteRecoveryProtocol.VERSION,
      purpose = RemoteRecoveryProtocol.PURPOSE,
      action = action,
      deliveryMode = RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL,
      product = state.product,
      installationId = state.installationId,
      enrollmentGeneration = state.enrollmentGeneration,
      commandId = commandId,
      issuedAt = now,
      expiresAt = expiresAt,
    )
    val transcript = RemoteRecoveryProtocol.encodeTranscriptForTest(cmd)
    val sig = RemoteRecoveryProtocol.signEd25519WithSeed(ownerSeed, transcript)
    val frameB64 = RemoteRecoveryProtocol.encodeCanonicalBase64Url(transcript + sig)
    return """{"protocol":"remote-control/v1","command":"$frameB64"}""".toByteArray(Charsets.UTF_8)
  }

  private fun pairV2(lock: Boolean = true, erase: Boolean = true) {
    assertEquals(RemoteErase.PairResult.PAIRED, RemoteErase.pair(context, ownerKey))
    assertTrue(RemoteErase.setAllowed(context, lock = lock, erase = erase))
  }

  @Test
  fun v2ExplicitRemovalClearsPendingEraseAndRecoversFromInterruptedRemovalFence() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      pairV2(lock = false, erase = true)
      phone.eraseWorks = false
      val cmdId = UUID.randomUUID().toString()
      pushV2(v2Command(RemoteRecoveryProtocol.Action.ERASE, id = cmdId))

      assertEquals(RecoveryStatus.PENDING, journal.installationState().recoveryState)
      assertEquals(cmdId, journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2)?.pendingRef })
      assertThrows(IllegalStateException::class.java) { journal.admit(0L) }

      // Simulate restart + reconcileRecovery with the real inspector while V2 is pending.
      val reopened = openAdoptedJournal(context, journal.directory, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer)
      InstallationRecovery.setAdmissionForTest(reopened)
      assertEquals(RecoveryStatus.PENDING, reopened.reconcileRecovery())

      // Interrupt removal after the removal fence is committed and local record is reset, before saving farewell.
      phone.savePairingWorks = false
      assertFalse(RemoteErase.remove(context))
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, reopened.installationState().recoveryState)
      assertEquals(
        InstallationRecovery.removalFence(Source.V2),
        reopened.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2) },
      )
      assertEquals(RemoteErase.RetryResult.Unresolved("recovery_unavailable"), RemoteErase.retryPendingErase(context))
      assertThrows(IllegalStateException::class.java) { reopened.admit(0L) }

      // Retrying authenticated local removal clears the fence and releases PENDING immediately without another reconcile.
      phone.savePairingWorks = true
      assertTrue(RemoteErase.remove(context))
      assertEquals(
        RecoveryStatus.CLEAR,
        reopened.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2)?.status },
      )
      assertEquals(RecoveryStatus.CLEAR, reopened.installationState().recoveryState)
      assertNotNull(reopened.admit(0L))
    }

  @Test
  fun v2ExpiredPendingEraseClearsThroughJournalAndRecoversAfterRealPromotionFailure() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      pairV2(lock = true, erase = true)
      phone.eraseWorks = false
      val cmdId = UUID.randomUUID().toString()
      pushV2(v2Command(RemoteRecoveryProtocol.Action.ERASE, id = cmdId))
      assertEquals(RecoveryStatus.PENDING, journal.installationState().recoveryState)

      // Reopen journal and reconcile with the real inspector while the erase is pending.
      val reopened = openAdoptedJournal(context, journal.directory, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer)
      InstallationRecovery.setAdmissionForTest(reopened)
      assertEquals(RecoveryStatus.PENDING, reopened.reconcileRecovery())

      // Advance past expiry and inject a real promotion failure AFTER the journal publishes PAIRED,
      // leaving RemoteErase in Repair.COMMAND with staged expired record still on disk.
      phone.time += 700
      mockkObject(RemoteEraseRecord)
      try {
        every { RemoteEraseRecord.promoteStaged(any()) } returns false
        assertEquals(RemoteErase.RetryResult.PersistenceFailed, RemoteErase.retryPendingErase(context))
      } finally {
        unmockkObject(RemoteEraseRecord)
      }
      assertEquals(RecoveryStatus.PAIRED, reopened.installationState().recoveryState)
      assertTrue(RemoteEraseRecord.stagingFile(context).exists())

      // Reconciling while Repair.COMMAND is active persists transient RECOVERY_REQUIRED, which must
      // not block retryPendingErase from promoting the staged record and verifying the exact revision.
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, reopened.reconcileRecovery())
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, reopened.installationState().recoveryState)

      // Next retry reconciles the staged expired record, validates the published PAIRED revision
      // under Repair.COMMAND (RemoteErase.kt:555), clears Repair.COMMAND, and returns NoPending.
      assertEquals(RemoteErase.RetryResult.NoPending, RemoteErase.retryPendingErase(context))
      assertFalse(RemoteEraseReceipt.exists(context))
      assertEquals(RecoveryStatus.PAIRED, reopened.reconcileRecovery())
      assertEquals(RecoveryStatus.PAIRED, reopened.installationState().recoveryState)

      // Subsequent LOCK command verifies against the post-expiry record digest and executes.
      phone.actions.clear()
      pushV2(v2Command(RemoteRecoveryProtocol.Action.LOCK, id = UUID.randomUUID().toString()))
      assertEquals(listOf("lock"), phone.actions)
    }

  @Test
  fun v2PendingErasePromotionFailureReconcilesAndStillRetriesWhenStorageRecovers() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      pairV2(lock = true, erase = true)
      phone.eraseWorks = true
      val cmdId = UUID.randomUUID().toString()

      // Fail staging promotion after the journal commits PENDING so RemoteErase sets Repair.COMMAND.
      mockkObject(RemoteEraseRecord)
      try {
        every { RemoteEraseRecord.promoteStaged(any()) } returns false
        pushV2(v2Command(RemoteRecoveryProtocol.Action.ERASE, id = cmdId))
      } finally {
        unmockkObject(RemoteEraseRecord)
      }
      assertTrue(phone.actions.none { it == "erase" })
      assertTrue(RemoteEraseRecord.stagingFile(context).exists())
      assertEquals(RecoveryStatus.PENDING, journal.installationState().recoveryState)

      // An inspection while Repair.COMMAND is active persists transient RECOVERY_REQUIRED.
      val reopened = openAdoptedJournal(context, journal.directory, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer)
      InstallationRecovery.setAdmissionForTest(reopened)
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, reopened.reconcileRecovery())
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, reopened.installationState().recoveryState)

      // Once storage recovers, retry promotes the staged record, authorizes the exact published
      // PENDING revision, verifies the receipt, and executes the accepted erase.
      phone.actions.clear()
      assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
      assertEquals(listOf("erase"), phone.actions)
    }

  @Test
  fun v2PostExpiryGrantCommitsGenerationAnchorBeforePairingChanges() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      pairV2(lock = false, erase = true)
      val anchoredGeneration = checkNotNull(phone.pairing).generation
      phone.eraseWorks = false
      val cmdId = UUID.randomUUID().toString()
      pushV2(v2Command(RemoteRecoveryProtocol.Action.ERASE, id = cmdId))
      assertEquals(RecoveryStatus.PENDING, journal.installationState().recoveryState)

      phone.time += 700
      assertEquals(RemoteErase.RetryResult.ExpiredCleared, RemoteErase.retryPendingErase(context))
      val postExpiryRev = journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2) }
      assertTrue("Expected post-expiry v2:pending revision, got $postExpiryRev", postExpiryRev?.id?.startsWith("v2:pending:") == true)

      // Crash/abort after the generation anchor is published and the updated pairing is saved,
      // before the updated record and second revision publish finish.
      mockkObject(RemoteEraseRecord)
      try {
        every { RemoteEraseRecord.write(any(), any(), any()) } throws RuntimeException("Simulated process death after pairing save")
        assertThrows(RuntimeException::class.java) {
          RemoteErase.setAllowed(context, lock = true, erase = true)
        }
      } finally {
        unmockkObject(RemoteEraseRecord)
      }
      assertTrue(checkNotNull(phone.pairing).lockAllowed)
      assertTrue(checkNotNull(phone.pairing).generation > anchoredGeneration)

      // Reopen the journal as after process death: the generation anchor must already be durable,
      // allowing unlock repair to accept and reconcile the updated pairing.
      val reopened = openAdoptedJournal(context, journal.directory, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer)
      InstallationRecovery.setAdmissionForTest(reopened)
      val durableAnchor = reopened.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2) }
      assertNotNull(durableAnchor)
      assertFalse("Generation anchor was rolled back: $durableAnchor", durableAnchor!!.id.startsWith("v2:pending:"))
      assertTrue("Expected anchor for generation $anchoredGeneration, got ${durableAnchor.id}", durableAnchor.id.endsWith(":$anchoredGeneration"))

      RemoteErase.onUnlocked(context)
      assertEquals(RecoveryStatus.PAIRED, reopened.reconcileRecovery())
      assertEquals(RecoveryStatus.PAIRED, reopened.installationState().recoveryState)
    }

  @Test
  fun v2AuthenticatedReplacementEraseReplacesPendingWhileV1RetainsSingleEnvelope() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      // V2 replacement: an authenticated second erase replaces a refused first erase.
      pairV2(lock = false, erase = true)
      phone.eraseWorks = false
      val firstV2 = UUID.randomUUID().toString()
      val secondV2 = UUID.randomUUID().toString()
      pushV2(v2Command(RemoteRecoveryProtocol.Action.ERASE, id = firstV2))
      assertEquals(firstV2, journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2)?.pendingRef })

      phone.time += 10
      pushV2(v2Command(RemoteRecoveryProtocol.Action.ERASE, id = secondV2))
      assertEquals(secondV2, journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2)?.pendingRef })

      phone.eraseWorks = true
      phone.actions.clear()
      assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
      assertEquals(listOf("erase"), phone.actions)
      assertTrue(RemoteErase.remove(context))
      assertEquals(RecoveryStatus.CLEAR, journal.reconcileRecovery())

      // V1 single-envelope rule: a second erase is rejected while the first is pending,
      // and explicit fenced resolution clears the pending V1 state cleanly.
      val paired = RemoteRecoveryStore.pairControllerKey(context, ownerKey, "desktop", sealer = TestV1Sealer)
      assertTrue(paired is RemoteRecoveryStore.MutationResult.Updated)
      val enabled = RemoteRecoveryStore.setEraseEnabled(context, true, sealer = TestV1Sealer)
      assertTrue(enabled is RemoteRecoveryStore.MutationResult.Updated)
      val v1State = (enabled as RemoteRecoveryStore.MutationResult.Updated).state

      val firstV1 = UUID.randomUUID().toString()
      val decision1 = RemoteRecoveryStore.evaluateAndCommitCommand(
        context = context,
        payloadBytes = v1Command(v1State, RemoteRecoveryProtocol.Action.ERASE, commandId = firstV1),
        now = phone.time,
        passphraseReady = true,
        sealer = TestV1Sealer,
      )
      assertTrue(decision1 is RemoteRecoveryStore.CommandDecision.ExecuteErase)
      assertEquals(firstV1, journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V1)?.pendingRef })
      assertEquals(RecoveryStatus.PENDING, journal.installationState().recoveryState)

      val decision2 = RemoteRecoveryStore.evaluateAndCommitCommand(
        context = context,
        payloadBytes = v1Command(v1State, RemoteRecoveryProtocol.Action.ERASE, commandId = UUID.randomUUID().toString()),
        now = phone.time + 5,
        passphraseReady = true,
        sealer = TestV1Sealer,
      )
      assertEquals(RemoteRecoveryStore.CommandDecision.Rejected("pending_erase_active"), decision2)
      assertEquals(firstV1, journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V1)?.pendingRef })

      val resolved = RemoteRecoveryStore.resolveFencedRecovery(context, sealer = TestV1Sealer)
      assertTrue(resolved is RemoteRecoveryStore.MutationResult.Updated)
      assertEquals(RecoveryStatus.CLEAR, journal.installationState().recoveryState)
      assertNotNull(journal.admit(0L))
    }

  @Test
  fun v2UnreadableSnapshotFailsClosedForLiveCommandsAndRetries() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      pairV2(lock = true, erase = true)
      phone.eraseWorks = false
      pushV2(v2Command(RemoteRecoveryProtocol.Action.ERASE, id = UUID.randomUUID().toString()))
      assertEquals(RecoveryStatus.PENDING, journal.installationState().recoveryState)

      phone.eraseWorks = true
      phone.actions.clear()
      journal.withUnreadableSnapshot {
        assertEquals(RemoteErase.RetryResult.Unresolved("recovery_unavailable"), RemoteErase.retryPendingErase(context))
        pushV2(v2Command(RemoteRecoveryProtocol.Action.LOCK, id = UUID.randomUUID().toString()))
        assertTrue(phone.actions.isEmpty())
      }

      // Once the snapshot is readable again, startup retry executes the pending erase.
      assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
      assertEquals(listOf("erase"), phone.actions)
    }

  @Test
  fun lockedReconcileDoesNotOverwriteHealthyPairingOrDisableLockedCommands() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      pairV2(lock = true, erase = false)
      assertEquals(RecoveryStatus.PAIRED, journal.installationState().recoveryState)

      // Locking the phone makes encrypted pairing unreadable; reconcileRecovery must fail closed
      // for its caller without downgrading the persisted snapshot.
      phone.unlocked = false
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.reconcileRecovery())
      assertEquals(RecoveryStatus.PAIRED, journal.installationState().recoveryState)

      phone.actions.clear()
      pushV2(v2Command(RemoteRecoveryProtocol.Action.LOCK, id = UUID.randomUUID().toString()))
      assertEquals(listOf("lock"), phone.actions)
    }

  @Test
  fun v1ReductionsSucceedWhileV2PendingAndExhaustedV1RefusesUnlinkWipe() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      // Pair V2 first (while V1 is uninitialized), then pair V1 (lock + erase).
      pairV2(lock = false, erase = true)
      assertTrue(RemoteRecoveryStore.pairControllerKey(context, ownerKey, "desktop", sealer = TestV1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
      assertTrue(RemoteRecoveryStore.setLockEnabled(context, true, passphraseReady = true, sealer = TestV1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
      assertTrue(RemoteRecoveryStore.setEraseEnabled(context, true, sealer = TestV1Sealer) is RemoteRecoveryStore.MutationResult.Updated)

      // Make V2 pending, then disable passphrase lock: V1 must still publish its reduced grant cleanly.
      phone.eraseWorks = false
      pushV2(v2Command(RemoteRecoveryProtocol.Action.ERASE, id = UUID.randomUUID().toString()))
      assertEquals(RecoveryStatus.PENDING, journal.installationState().recoveryState)
      val reduced = synchronized(UnifiedPushLifecycle.monitor) {
        RemoteRecoveryStore.onPassphraseLockDisabledOutcomeLocked(context, sealer = TestV1Sealer)
      }
      assertEquals(RemoteRecoveryStore.HookOutcome.Updated, reduced)
      assertFalse(RemoteRecoveryStore.isPersistenceUncertain())

      // Resolve V2, then exhaust V1 erase and confirm unlink refuses to wipe local V1 state.
      assertTrue(RemoteErase.remove(context))
      val v1State = (RemoteRecoveryStore.snapshot(context, TestV1Sealer) as RemoteRecoveryStore.Snapshot.Loaded).state
      val v1Erase = RemoteRecoveryStore.evaluateAndCommitCommand(
        context = context,
        payloadBytes = v1Command(v1State, RemoteRecoveryProtocol.Action.ERASE, commandId = UUID.randomUUID().toString()),
        now = phone.time + 20,
        passphraseReady = false,
        sealer = TestV1Sealer,
      )
      assertTrue(v1Erase is RemoteRecoveryStore.CommandDecision.ExecuteErase)
      val exhausted = (v1Erase as RemoteRecoveryStore.CommandDecision.ExecuteErase).state.copy(
        pendingErase = null,
        eraseFailedLocked = true,
      )
      synchronized(UnifiedPushLifecycle.monitor) {
        val prefs = context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE)
        val raw = checkNotNull(prefs.getString("sealed_state", null))
        val root = mapper.readTree(TestV1Sealer.unseal(raw)) as com.fasterxml.jackson.databind.node.ObjectNode
        root.putNull("pending_erase")
        root.put("erase_failed_locked", true)
        assertTrue(prefs.edit().putString("sealed_state", TestV1Sealer.seal(mapper.writeValueAsBytes(root))).commit())
        RemoteRecoveryStore.resetStateForTest()
      }
      val unlinkOutcome = synchronized(UnifiedPushLifecycle.monitor) {
        RemoteRecoveryStore.onAccountUnlinkedOutcomeLocked(context, phone.time + 30, sealer = TestV1Sealer)
      }
      assertEquals(RemoteRecoveryStore.HookOutcome.Failed("erase_failed_locked"), unlinkOutcome)
      val afterUnlink = (RemoteRecoveryStore.snapshot(context, TestV1Sealer) as RemoteRecoveryStore.Snapshot.Loaded).state
      assertTrue(afterUnlink.eraseFailedLocked)
      assertEquals(exhausted.controllerPublicKey, afterUnlink.controllerPublicKey)
    }

  @Test
  fun v2DigestMismatchAndTransientV1FailureRecoverOnUnlockAndSingleReconcile() {
    var failV1Read = false
    val flakyV1Sealer = object : RemoteRecoveryStore.Sealer {
      override fun seal(plaintext: ByteArray): String = TestV1Sealer.seal(plaintext)
      override fun unseal(serialized: String): ByteArray {
        if (failV1Read) throw java.io.IOException("transient keystore failure")
        return TestV1Sealer.unseal(serialized)
      }
    }
    withAdoptedJournal(context, v1Sealer = flakyV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      // 1. V2 digest mismatch (e.g. interrupted permission grant before revision publish):
      // reconcileRecovery observes RECOVERY_REQUIRED, onUnlocked rotates/heals it, and the next
      // reconcileRecovery returns PAIRED.
      pairV2(lock = true, erase = false)
      val currentPairing = checkNotNull(phone.pairing)
      val mutatedRecord = (RemoteEraseRecord.readResult(context, TestV2Sealer) as RemoteEraseRecord.ReadResult.Loaded)
        .record
        .copy(clockHighWater = phone.time + 1)
      assertTrue(RemoteEraseRecord.write(context, mutatedRecord, TestV2Sealer))

      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.reconcileRecovery())
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.installationState().recoveryState)

      RemoteErase.onUnlocked(context)
      assertNotNull(phone.pairing)
      assertTrue(checkNotNull(phone.pairing).generation > currentPairing.generation)
      assertEquals(RecoveryStatus.PAIRED, journal.reconcileRecovery())
      assertEquals(RecoveryStatus.PAIRED, journal.installationState().recoveryState)

      // 2. Transient V1 Keystore read failure clears on the FIRST healthy reconcileRecovery.
      assertTrue(RemoteRecoveryStore.pairControllerKey(context, ownerKey, "desktop", sealer = flakyV1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
      assertEquals(RecoveryStatus.PAIRED, journal.reconcileRecovery())

      failV1Read = true
      RemoteRecoveryStore.resetStateForTest()
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.reconcileRecovery())

      failV1Read = false
      RemoteRecoveryStore.resetStateForTest()
      assertEquals(RecoveryStatus.PAIRED, journal.reconcileRecovery())
      assertEquals(RecoveryStatus.PAIRED, journal.installationState().recoveryState)
    }
  }

  @Test
  fun v1LegacyPendingEraseImportsIntoJournalOnStartupAndBlocksAdmission() {
    // Seed a pre-revision V1 pending erase before adopting the journal.
    val paired = RemoteRecoveryStore.pairControllerKey(context, ownerKey, "desktop", sealer = TestV1Sealer)
    assertTrue(paired is RemoteRecoveryStore.MutationResult.Updated)
    val enabled = RemoteRecoveryStore.setEraseEnabled(context, true, sealer = TestV1Sealer)
    assertTrue(enabled is RemoteRecoveryStore.MutationResult.Updated)
    val v1State = (enabled as RemoteRecoveryStore.MutationResult.Updated).state
    val legacyId = UUID.randomUUID().toString()
    val decision = RemoteRecoveryStore.evaluateAndCommitCommand(
      context = context,
      payloadBytes = v1Command(v1State, RemoteRecoveryProtocol.Action.ERASE, commandId = legacyId),
      now = phone.time,
      passphraseReady = true,
      sealer = TestV1Sealer,
    )
    assertTrue(decision is RemoteRecoveryStore.CommandDecision.ExecuteErase)

    // Strip the single-installation revision file and clear pending_erase.requires_revision
    // to represent an upgrade from a pre-revision installation.
    InstallationRecovery.resetForTest(context)
    synchronized(UnifiedPushLifecycle.monitor) {
      val prefs = context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE)
      val raw = checkNotNull(prefs.getString("sealed_state", null))
      val root = mapper.readTree(TestV1Sealer.unseal(raw)) as com.fasterxml.jackson.databind.node.ObjectNode
      val pendingNode = root["pending_erase"] as com.fasterxml.jackson.databind.node.ObjectNode
      pendingNode.remove("requires_revision")
      assertTrue(prefs.edit().putString("sealed_state", TestV1Sealer.seal(mapper.writeValueAsBytes(root))).commit())
      RemoteRecoveryStore.resetStateForTest()
    }

    val dir = java.io.File(context.noBackupFilesDir, "adopted-v1-import-${UUID.randomUUID()}")
    val journal = openAdoptedJournal(context, dir, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer)
    try {
      InstallationRecovery.setAdmissionForTest(journal)
      assertEquals(RecoveryStatus.PENDING, journal.reconcileRecovery())
      assertThrows(IllegalStateException::class.java) { journal.admit(0L) }

      val revalidation = synchronized(UnifiedPushLifecycle.monitor) {
        InstallationRecovery.admission.transact(context, Operation.RETRY_PENDING) { tx ->
          assertTrue(tx.canImportLegacyV1)
          RemoteRecoveryStore.revalidatePendingEraseResultLocked(
            context = context,
            now = phone.time + 5,
            sealer = TestV1Sealer,
            tx = tx,
            importOnStartup = true,
          )
        }
      }
      assertTrue("Expected legacy V1 import to validate, got $revalidation", revalidation is RemoteRecoveryStore.RevalidationResult.Valid)
      val importedRev = journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V1) }
      assertEquals(RecoveryStatus.PENDING, importedRev?.status)
      assertEquals(legacyId, importedRev?.pendingRef)
      assertThrows(IllegalStateException::class.java) { journal.admit(0L) }

      assertTrue(RemoteRecoveryStore.resolveFencedRecovery(context, sealer = TestV1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
      assertEquals(RecoveryStatus.CLEAR, journal.installationState().recoveryState)
      assertNotNull(journal.admit(0L))
    } finally {
      InstallationRecovery.resetForTest(context)
      dir.deleteRecursively()
    }
  }

  @Test
  fun v1InterruptedRemovalAfterLocalClearReconcilesWithoutBlockingRetryRelease() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      assertTrue(RemoteRecoveryStore.pairControllerKey(context, ownerKey, "desktop", sealer = TestV1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
      assertEquals(RecoveryStatus.PAIRED, journal.installationState().recoveryState)

      // Simulate V1 removal stopping after publishing its removal fence and clearing local V1
      // state, before publishing CLEAR.
      assertTrue(
        journal.transact(context, Operation.RESOLVE_FENCED) { tx ->
          tx.publishRecovery(InstallationRecovery.removalFence(Source.V1))
        },
      )
      context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
      RemoteRecoveryStore.resetStateForTest()

      // Intervening reconcile sees both live sources CLEAR while the published fence keeps overall
      // status RECOVERY_REQUIRED; it must not duplicate that fence into snapshot.inspected.
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.reconcileRecovery())
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.installationState().recoveryState)
      assertThrows(IllegalStateException::class.java) { journal.admit(0L) }

      // Completing fenced removal immediately clears admission without requiring another reconcile.
      assertTrue(RemoteRecoveryStore.resolveFencedRecovery(context, sealer = TestV1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
      assertEquals(RecoveryStatus.CLEAR, journal.installationState().recoveryState)
      assertNotNull(journal.admit(0L))
    }

  @Test
  fun v2RemovalFenceClearDoesNotMaskUnresolvedV1PendingMismatch() =
    withAdoptedJournal(context, v1Sealer = TestV1Sealer, v2Sealer = TestV2Sealer) { journal ->
      // Establish a published V1 PENDING revision and then lose local V1 state.
      assertTrue(RemoteRecoveryStore.pairControllerKey(context, ownerKey, "desktop", sealer = TestV1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
      val enabled = RemoteRecoveryStore.setEraseEnabled(context, true, sealer = TestV1Sealer)
      assertTrue(enabled is RemoteRecoveryStore.MutationResult.Updated)
      val v1State = (enabled as RemoteRecoveryStore.MutationResult.Updated).state
      val v1Decision = RemoteRecoveryStore.evaluateAndCommitCommand(
        context = context,
        payloadBytes = v1Command(v1State, RemoteRecoveryProtocol.Action.ERASE, commandId = UUID.randomUUID().toString()),
        now = phone.time,
        passphraseReady = true,
        sealer = TestV1Sealer,
      )
      assertTrue(v1Decision is RemoteRecoveryStore.CommandDecision.ExecuteErase)
      assertEquals(RecoveryStatus.PENDING, journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V1)?.status })
      context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
      RemoteRecoveryStore.resetStateForTest()

      // Simultaneously publish a V2 removal fence while local V2 state is clear.
      assertTrue(
        journal.transact(context, Operation.RESOLVE_FENCED) { tx ->
          tx.publishRecovery(InstallationRecovery.removalFence(Source.V2))
        },
      )

      // Reconcile must record the V1 pending mismatch independently of the V2 removal fence.
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.reconcileRecovery())
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.installationState().recoveryState)

      // Clearing V2's removal fence must NOT downgrade the journal to PENDING while V1 still needs repair.
      assertTrue(RemoteErase.remove(context))
      assertEquals(RecoveryStatus.CLEAR, journal.transact(context, Operation.INSPECT) { it.currentRevision(Source.V2)?.status })
      assertEquals(RecoveryStatus.RECOVERY_REQUIRED, journal.installationState().recoveryState)
      assertThrows(IllegalStateException::class.java) { journal.admit(0L) }

      // Resolving V1 fenced recovery clears both the V1 revision and its recorded repair status.
      assertTrue(RemoteRecoveryStore.resolveFencedRecovery(context, sealer = TestV1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
      assertEquals(RecoveryStatus.CLEAR, journal.installationState().recoveryState)
      assertNotNull(journal.admit(0L))
    }

  private companion object {
    const val ACCOUNT = "aaaaaaaa-bbbb-1ccc-8ddd-eeeeeeeeeeee"
  }
}
