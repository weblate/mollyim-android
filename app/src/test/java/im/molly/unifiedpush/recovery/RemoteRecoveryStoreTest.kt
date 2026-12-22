/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testutil.EmptyLogger
import im.molly.unifiedpush.receiver.UnifiedPushReceiver
import org.unifiedpush.android.connector.data.PushMessage
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [33])
class RemoteRecoveryStoreTest {

  private lateinit var context: Context
  private val mapper = ObjectMapper()
  private val vectors by lazy {
    val stream = checkNotNull(javaClass.getResourceAsStream("/colliesocket-remote-control-v1/fixtures/vectors.json"))
    stream.use { mapper.readTree(it) }
  }

  private val testSealer = object : RemoteRecoveryStore.Sealer {
    override fun seal(plaintext: ByteArray): String =
      "test-sealed:" + Base64.getEncoder().encodeToString(plaintext)

    override fun unseal(serialized: String): ByteArray {
      require(serialized.startsWith("test-sealed:")) { "Corrupt test seal" }
      return Base64.getDecoder().decode(serialized.removePrefix("test-sealed:"))
    }
  }

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    context = ApplicationProvider.getApplicationContext()
    context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    KeyCachingService.clearMasterSecret()
  }

  @After
  fun tearDown() {
    unmockkObject(CollieFlags)
    KeyCachingService.clearMasterSecret()
  }

  private fun seedVectorState(
    actionLock: Boolean = true,
    actionErase: Boolean = false,
    product: String = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER,
    installationId: String = "11111111-2222-4333-8444-555555555555",
    generation: Long = 1L,
    publicKeyB64Url: String = vectors["owner_pubkey_b64url"].asText(),
    clockHighWater: Long = 0L,
    replayIds: List<RemoteRecoveryStore.ReplayEntry> = emptyList(),
    eraseAfterUnlinkConsented: Boolean = false,
  ) {
    val state = RemoteRecoveryStore.State(
      lockEnabled = actionLock,
      eraseEnabled = actionErase,
      product = product,
      installationId = installationId,
      enrollmentGeneration = generation,
      controllerPublicKey = publicKeyB64Url,
      controllerLabel = "Controller",
      replayIds = replayIds,
      clockHighWater = clockHighWater,
      pendingErase = null,
      everEnrolled = true,
      eraseAfterUnlinkConsented = eraseAfterUnlinkConsented,
    )
    assertTrue(RemoteRecoveryStore.overwriteStateForTest(context, state, testSealer))
  }

  private fun generateEd25519KeyPair(): Pair<String, PrivateKey> {
    val kpg = KeyPairGenerator.getInstance("Ed25519")
    val kp = kpg.generateKeyPair()
    val x509 = kp.public.encoded
    val raw32 = x509.copyOfRange(x509.size - 32, x509.size)
    return RemoteRecoveryProtocol.encodeCanonicalBase64Url(raw32) to kp.private
  }

  private fun signPayload(
    privateKey: PrivateKey,
    action: RemoteRecoveryProtocol.Action,
    deliveryMode: RemoteRecoveryProtocol.DeliveryMode = RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL,
    product: String,
    installationId: String,
    generation: Long,
    commandId: String = RemoteRecoveryProtocol.newUuidV4(),
    issuedAt: Long,
    expiresAt: Long,
  ): ByteArray {
    val cmd = RemoteRecoveryProtocol.Command(
      version = 1,
      purpose = RemoteRecoveryProtocol.PURPOSE,
      action = action,
      deliveryMode = deliveryMode,
      product = product,
      installationId = installationId,
      enrollmentGeneration = generation,
      commandId = commandId,
      issuedAt = issuedAt,
      expiresAt = expiresAt,
    )
    val transcript = RemoteRecoveryProtocol.encodeTranscriptForTest(cmd)
    val sig = Signature.getInstance("Ed25519").run {
      initSign(privateKey)
      update(transcript)
      sign()
    }
    val frameB64 = RemoteRecoveryProtocol.encodeCanonicalBase64Url(transcript + sig)
    return """{"protocol":"remote-control/v1","command":"$frameB64"}""".toByteArray(Charsets.UTF_8)
  }

  @Test
  fun `replay protection persists across store reloads and rejects duplicate command_id`() {
    val vec = vectors["positive"][0]
    val now = vec["now"].asLong()
    val product = vec["expected_product"].asText()
    val payload = vec["payload"].toString().toByteArray(Charsets.UTF_8)
    seedVectorState(actionLock = true, product = product, generation = vec["expected_generation"].asLong())

    val first = RemoteRecoveryStore.evaluateAndCommitCommand(
      context = context,
      payloadBytes = payload,
      now = now,
      passphraseReady = true,
      expectedProduct = product,
      sealer = testSealer,
    )
    assertTrue(first is RemoteRecoveryStore.CommandDecision.ExecuteLock)

    // Reload from SharedPreferences (simulating process restart) and replay the same command.
    val reloaded = RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded
    assertEquals(1, reloaded.state.replayIds.size)
    assertEquals(now, reloaded.state.clockHighWater)

    val second = RemoteRecoveryStore.evaluateAndCommitCommand(
      context = context,
      payloadBytes = payload,
      now = now + 5,
      passphraseReady = true,
      expectedProduct = product,
      sealer = testSealer,
    )
    assertEquals(RemoteRecoveryStore.CommandDecision.Rejected("replay"), second)
  }

  @Test
  fun `replay capacity exhaustion fails closed until expired entries can be evicted`() {
    val (pubB64, priv) = generateEd25519KeyPair()
    val now = 1_766_300_000L
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val installId = "11111111-2222-4333-8444-555555555555"
    val fullReplay = (0 until RemoteRecoveryStore.MAX_REPLAY_RECORDS).map { idx ->
      val cmdId = UUID(0x9999999988884777uL.toLong(), (0x8666000000000000uL.toLong() or idx.toLong())).toString()
      RemoteRecoveryStore.ReplayEntry(cmdId, expiresAt = now + 1000L)
    }
    seedVectorState(
      actionLock = true,
      product = product,
      installationId = installId,
      generation = 1L,
      publicKeyB64Url = pubB64,
      clockHighWater = now,
      replayIds = fullReplay,
    )

    val nextCmd = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.LOCK,
      product = product,
      installationId = installId,
      generation = 1L,
      issuedAt = now,
      expiresAt = now + 3600L,
    )

    // Still within live window + 60s grace: all 512 entries retained -> fail closed.
    val fullDecision = RemoteRecoveryStore.evaluateAndCommitCommand(
      context = context,
      payloadBytes = nextCmd,
      now = now + 1059L,
      passphraseReady = true,
      expectedProduct = product,
      sealer = testSealer,
    )
    assertEquals(RemoteRecoveryStore.CommandDecision.Rejected("replay_capacity"), fullDecision)

    // Advance past expiresAt + 60s grace: old entries evict, allowing the new valid command.
    val afterEviction = RemoteRecoveryStore.evaluateAndCommitCommand(
      context = context,
      payloadBytes = nextCmd,
      now = now + 1060L,
      passphraseReady = true,
      expectedProduct = product,
      sealer = testSealer,
    )
    assertTrue(afterEviction is RemoteRecoveryStore.CommandDecision.ExecuteLock)
    val updated = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertEquals(1, updated.replayIds.size)
  }

  @Test
  fun `clock rollback over 60 seconds fails closed`() {
    val (pubB64, priv) = generateEd25519KeyPair()
    val highWater = 1_766_300_500L
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val installId = "11111111-2222-4333-8444-555555555555"
    seedVectorState(
      actionLock = true,
      product = product,
      installationId = installId,
      generation = 1L,
      publicKeyB64Url = pubB64,
      clockHighWater = highWater,
    )

    val cmd = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.LOCK,
      product = product,
      installationId = installId,
      generation = 1L,
      issuedAt = highWater - 120L,
      expiresAt = highWater + 3600L,
    )

    // Rollback by 61s (> 60s tolerance) fails closed.
    val rollbackRejected = RemoteRecoveryStore.evaluateAndCommitCommand(
      context = context,
      payloadBytes = cmd,
      now = highWater - 61L,
      passphraseReady = true,
      expectedProduct = product,
      sealer = testSealer,
    )
    assertEquals(RemoteRecoveryStore.CommandDecision.Rejected("clock_rollback"), rollbackRejected)

    // Rollback by 60s (within tolerance) is accepted without lowering clockHighWater.
    val withinTolerance = RemoteRecoveryStore.evaluateAndCommitCommand(
      context = context,
      payloadBytes = cmd,
      now = highWater - 60L,
      passphraseReady = true,
      expectedProduct = product,
      sealer = testSealer,
    )
    assertTrue(withinTolerance is RemoteRecoveryStore.CommandDecision.ExecuteLock)
    val state = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertEquals(highWater, state.clockHighWater)
  }

  @Test
  fun `pendingErase persists before execution and revalidates strictly`() {
    val eraseVec = vectors["positive"][2] // valid_erase_trailblazer, generation 2
    val now = eraseVec["now"].asLong()
    val product = eraseVec["expected_product"].asText()
    val installId = eraseVec["expected_installation_id"].asText()
    val gen = eraseVec["expected_generation"].asLong()
    val payload = eraseVec["payload"].toString().toByteArray(Charsets.UTF_8)

    seedVectorState(actionLock = false, actionErase = true, product = product, installationId = installId, generation = gen)

    var eraseCalledAfterPersist = false
    val decision = RemoteRecoveryHandler.handleDecryptedPayload(
      context = context,
      payloadBytes = payload,
      nowProvider = { now },
      passphraseReady = false,
      expectedProduct = product,
      sealer = testSealer,
      executeLock = {},
      executeErase = {
        val snap = RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded
        assertNotNull("pendingErase must be persisted BEFORE OS wipe is invoked", snap.state.pendingErase)
        eraseCalledAfterPersist = true
        true
      },
    )
    assertTrue(decision is RemoteRecoveryStore.CommandDecision.ExecuteErase)
    assertTrue(eraseCalledAfterPersist)

    // Crash-recovery revalidation passes while still valid.
    val validPending = RemoteRecoveryStore.revalidatePendingErase(context, now + 10, product, testSealer)
    assertNotNull(validPending)

    // Expiry fails revalidation and clears pendingErase.
    val expiresAt = eraseVec["command"]["expires_at"].asLong()
    assertNull(RemoteRecoveryStore.revalidatePendingErase(context, expiresAt, product, testSealer))
    val afterClear = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertNull(afterClear.pendingErase)

    // Stale generation (e.g. after disabling/re-enabling erase) fails revalidation.
    val (pubB64, priv) = generateEd25519KeyPair()
    val freshPayload = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.ERASE,
      product = product,
      installationId = installId,
      generation = 1L,
      issuedAt = now,
      expiresAt = now + 3600L,
    )
    seedVectorState(actionLock = false, actionErase = true, product = product, installationId = installId, generation = 1L, publicKeyB64Url = pubB64)
    val staged = RemoteRecoveryStore.evaluateAndCommitCommand(context, freshPayload, now, false, product, testSealer)
    assertTrue(staged is RemoteRecoveryStore.CommandDecision.ExecuteErase)
    // Bump generation (disable + enable erase -> gen 3).
    assertTrue(RemoteRecoveryStore.setEraseEnabled(context, false, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseEnabled(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    // Note setEraseEnabled(false) cleared pendingErase, so also test a manually planted stale-gen pendingErase:
    val loaded = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    val stalePending = RemoteRecoveryStore.PendingErase(
      envelopeJson = String(freshPayload, Charsets.UTF_8),
      commandId = (staged as RemoteRecoveryStore.CommandDecision.ExecuteErase).command.commandId,
      installationId = installId,
      enrollmentGeneration = 1L,
      expiresAt = now + 3600L,
    )
    RemoteRecoveryStore.overwriteStateForTest(context, loaded.copy(pendingErase = stalePending), testSealer)
    assertNull(RemoteRecoveryStore.revalidatePendingErase(context, now + 1, product, testSealer))

    // Bare boolean flag in JSON (no valid envelope) is rejected as Corrupt and never erases.
    val bareFlagJson = """{"version":1,"enabled":true,"lock_enabled":false,"erase_enabled":true,"product":"$product","installation_id":"$installId","enrollment_generation":1,"controller_public_key":"$pubB64","controller_label":null,"clock_high_water":0,"ever_enrolled":true,"replay_ids":[],"pending_erase":true}"""
    RemoteRecoveryStore.overwriteRawSealedJsonForTest(context, bareFlagJson, testSealer)
    assertTrue(RemoteRecoveryStore.snapshot(context, testSealer) is RemoteRecoveryStore.Snapshot.Corrupt)
    assertNull(RemoteRecoveryStore.revalidatePendingErase(context, now, product, testSealer))
  }

  @Test
  fun `enrollmentGeneration starts at 1 and monotonically increases on enable, disable, rotate, revoke, passphrase-disable, and reset`() {
    val (pub1, _) = generateEd25519KeyPair()
    val (pub2, _) = generateEd25519KeyPair()
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER

    val init = (RemoteRecoveryStore.ensureInitialized(context, product, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertEquals(1L, init.enrollmentGeneration)

    val paired = (RemoteRecoveryStore.pairControllerKey(context, pub1, "Laptop", product, testSealer) as RemoteRecoveryStore.MutationResult.Updated).state
    assertEquals(1L, paired.enrollmentGeneration)

    val lockEnabled = (RemoteRecoveryStore.setLockEnabled(context, true, passphraseReady = true, product, testSealer) as RemoteRecoveryStore.MutationResult.Updated).state
    assertEquals(2L, lockEnabled.enrollmentGeneration)

    val rotated = (RemoteRecoveryStore.pairControllerKey(context, pub2, "NewLaptop", product, testSealer) as RemoteRecoveryStore.MutationResult.Updated).state
    assertEquals(3L, rotated.enrollmentGeneration)

    val eraseEnabled = (RemoteRecoveryStore.setEraseEnabled(context, true, product, testSealer) as RemoteRecoveryStore.MutationResult.Updated).state
    assertEquals(4L, eraseEnabled.enrollmentGeneration)

    // Passphrase lock disabled revokes Lock grant and bumps generation.
    assertTrue(RemoteRecoveryStore.onPassphraseLockDisabled(context, product, testSealer))
    val afterPassphraseOff = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertFalse(afterPassphraseOff.lockEnabled)
    assertEquals(5L, afterPassphraseOff.enrollmentGeneration)

    // Account or receiver reset revokes remaining grants and bumps generation.
    assertTrue(RemoteRecoveryStore.onAccountOrReceiverReset(context, product, testSealer))
    val afterReset = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertFalse(afterReset.enabled)
    assertNull(afterReset.controllerPublicKey)
    assertEquals(6L, afterReset.enrollmentGeneration)

    // Re-enroll bumps generation again.
    val reEnrolled = (RemoteRecoveryStore.pairControllerKey(context, pub1, null, product, testSealer) as RemoteRecoveryStore.MutationResult.Updated).state
    assertEquals(7L, reEnrolled.enrollmentGeneration)

    val revoked = (RemoteRecoveryStore.revokeGrants(context, product, testSealer) as RemoteRecoveryStore.MutationResult.Updated).state
    assertEquals(8L, revoked.enrollmentGeneration)
  }

  @Test
  fun `Direct Boot locked fails closed and app lock with passphrase executes lock`() {
    val userManager = context.getSystemService(UserManager::class.java)
    shadowOf(userManager).setUserUnlocked(false)
    assertTrue(RemoteRecoveryHandler.isDirectBootLocked(context))

    shadowOf(userManager).setUserUnlocked(true)
    assertFalse(RemoteRecoveryHandler.isDirectBootLocked(context))

    val vec = vectors["positive"][0]
    val now = vec["now"].asLong()
    val product = vec["expected_product"].asText()
    val payload = vec["payload"].toString().toByteArray(Charsets.UTF_8)
    seedVectorState(actionLock = true, product = product, generation = vec["expected_generation"].asLong())

    var locked = false
    val lockDecision = RemoteRecoveryHandler.handleDecryptedPayload(
      context = context,
      payloadBytes = payload,
      nowProvider = { now },
      passphraseReady = true,
      expectedProduct = product,
      sealer = testSealer,
      executeLock = { locked = true },
      executeErase = { true },
    )
    assertTrue(lockDecision is RemoteRecoveryStore.CommandDecision.ExecuteLock)
    assertTrue(locked)

    // When passphrase lock is disabled, Lock command is rejected and dependent Lock grant is revoked.
    val (pubB64, priv) = generateEd25519KeyPair()
    val installId = "11111111-2222-4333-8444-555555555555"
    seedVectorState(actionLock = true, product = product, installationId = installId, generation = 1L, publicKeyB64Url = pubB64)
    val cmd2 = signPayload(priv, RemoteRecoveryProtocol.Action.LOCK, product = product, installationId = installId, generation = 1L, issuedAt = now, expiresAt = now + 3600L)
    var lockedWithoutPassphrase = false
    val rejected = RemoteRecoveryHandler.handleDecryptedPayload(
      context = context,
      payloadBytes = cmd2,
      nowProvider = { now },
      passphraseReady = false,
      expectedProduct = product,
      sealer = testSealer,
      executeLock = { lockedWithoutPassphrase = true },
      executeErase = { true },
    )
    assertEquals(RemoteRecoveryStore.CommandDecision.Rejected("passphrase_lock_disabled"), rejected)
    assertFalse(lockedWithoutPassphrase)
    val state = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertFalse(state.lockEnabled)
    assertEquals(2L, state.enrollmentGeneration)
  }

  @Test
  fun `erase requires eraseEnabled opt-in and corrupt seal fails closed`() {
    val eraseVec = vectors["positive"][2]
    val now = eraseVec["now"].asLong()
    val product = eraseVec["expected_product"].asText()
    val installId = eraseVec["expected_installation_id"].asText()
    val gen = eraseVec["expected_generation"].asLong()
    val payload = eraseVec["payload"].toString().toByteArray(Charsets.UTF_8)

    // eraseEnabled = false -> rejected
    seedVectorState(actionLock = true, actionErase = false, product = product, installationId = installId, generation = gen)
    val denied = RemoteRecoveryStore.evaluateAndCommitCommand(context, payload, now, true, product, testSealer)
    assertEquals(RemoteRecoveryStore.CommandDecision.Rejected("erase_not_enabled"), denied)

    // Corrupt seal fails closed
    val badSealer = mockk<RemoteRecoveryStore.Sealer>()
    every { badSealer.unseal(any()) } throws SecurityException("Keystore mismatch")
    assertTrue(RemoteRecoveryStore.snapshot(context, badSealer) is RemoteRecoveryStore.Snapshot.Corrupt)
    assertEquals(
      RemoteRecoveryStore.CommandDecision.Rejected("corrupt_state"),
      RemoteRecoveryStore.evaluateAndCommitCommand(context, payload, now, true, product, badSealer),
    )
  }

  @Test
  fun `UnifiedPushReceiver onMessage gates remote-control v1 behind CollieFlags remoteRecovery`() {
    val vec = vectors["positive"][0]
    val payload = vec["payload"].toString().toByteArray(Charsets.UTF_8)

    // When CollieFlags.remoteRecovery is false, handleIncomingMessage returns false (gated off).
    mockkObject(CollieFlags)
    every { CollieFlags.remoteRecovery } returns false
    assertFalse(RemoteRecoveryHandler.handleIncomingMessage(context, PushMessage(payload, true)))

    // When CollieFlags.remoteRecovery is true and Direct Boot is locked, UnifiedPushReceiver.onMessage
    // intercepts remote-control/v1 BEFORE the locked-state drop gate and fails closed without crashing.
    every { CollieFlags.remoteRecovery } returns true
    val userManager = context.getSystemService(UserManager::class.java)
    shadowOf(userManager).setUserUnlocked(false)
    assertTrue(KeyCachingService.isLocked())
    UnifiedPushReceiver().onMessage(context, PushMessage(payload, true), "default")
    // Also verify unencrypted remote-control/v1 is consumed & rejected fail-closed.
    shadowOf(userManager).setUserUnlocked(true)
    assertTrue(RemoteRecoveryHandler.handleIncomingMessage(context, PushMessage(payload, false)))
  }

  @Test
  fun `consented erase survives unlink as erase-only and rejects lock`() {
    val (pubB64, priv) = generateEd25519KeyPair()
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val now = 1_766_300_000L

    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pubB64, "Controller", product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setLockEnabled(context, true, passphraseReady = true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseEnabled(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseAfterUnlinkConsented(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)

    val beforeUnlink = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertTrue(beforeUnlink.lockEnabled)
    assertTrue(beforeUnlink.eraseEnabled)
    assertTrue(beforeUnlink.eraseAfterUnlinkConsented)
    assertFalse(beforeUnlink.unlinkedEraseOnly)

    // Ordinary unlink transitions to unlinkedEraseOnly = true, lockEnabled = false, keeping controller key, install ID, generation.
    assertTrue(RemoteRecoveryStore.onAccountUnlinked(context, now, product, testSealer))
    val afterUnlink = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertFalse(afterUnlink.lockEnabled)
    assertTrue(afterUnlink.eraseEnabled)
    assertTrue(afterUnlink.eraseAfterUnlinkConsented)
    assertTrue(afterUnlink.unlinkedEraseOnly)
    assertEquals(beforeUnlink.controllerPublicKey, afterUnlink.controllerPublicKey)
    assertEquals(beforeUnlink.installationId, afterUnlink.installationId)
    assertEquals(beforeUnlink.enrollmentGeneration, afterUnlink.enrollmentGeneration)

    // Enabling lock while unlinked is rejected.
    assertEquals(
      RemoteRecoveryStore.MutationResult.Failed("unlinked_erase_only"),
      RemoteRecoveryStore.setLockEnabled(context, true, passphraseReady = true, product, testSealer),
    )

    // Lock command is rejected after unlink.
    val lockCmd = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.LOCK,
      product = product,
      installationId = afterUnlink.installationId,
      generation = afterUnlink.enrollmentGeneration,
      issuedAt = now,
      expiresAt = now + 3600L,
    )
    assertEquals(
      RemoteRecoveryStore.CommandDecision.Rejected("unlinked_erase_only"),
      RemoteRecoveryStore.evaluateAndCommitCommand(context, lockCmd, now, passphraseReady = true, product, testSealer),
    )

    // Erase command (until_reconnect) still succeeds and persists pendingErase across unlink.
    val eraseCmd = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.ERASE,
      deliveryMode = RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT,
      product = product,
      installationId = afterUnlink.installationId,
      generation = afterUnlink.enrollmentGeneration,
      issuedAt = now,
      expiresAt = 0L,
    )
    val decision = RemoteRecoveryStore.evaluateAndCommitCommand(context, eraseCmd, now, passphraseReady = false, product, testSealer)
    assertTrue(decision is RemoteRecoveryStore.CommandDecision.ExecuteErase)
    // Calling onAccountUnlinked again retains the valid pendingErase.
    assertTrue(RemoteRecoveryStore.onAccountUnlinked(context, now + 100L, product, testSealer))
    assertNotNull(RemoteRecoveryStore.revalidatePendingErase(context, now + 200_000L, product, testSealer))

    // Explicit reset/relink revokes everything including pendingErase and bumps generation.
    assertTrue(RemoteRecoveryStore.onAccountOrReceiverReset(context, product, testSealer))
    val afterReset = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertFalse(afterReset.enabled)
    assertFalse(afterReset.unlinkedEraseOnly)
    assertFalse(afterReset.eraseAfterUnlinkConsented)
    assertNull(afterReset.controllerPublicKey)
    assertNull(afterReset.pendingErase)
    assertEquals(beforeUnlink.enrollmentGeneration + 1L, afterReset.enrollmentGeneration)
  }

  @Test
  fun `lock-only is revoked on unlink and never upgraded`() {
    val (pubB64, priv) = generateEd25519KeyPair()
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val now = 1_766_300_000L

    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pubB64, "Controller", product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setLockEnabled(context, true, passphraseReady = true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    val beforeUnlink = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertTrue(beforeUnlink.lockEnabled)
    assertFalse(beforeUnlink.eraseEnabled)

    // Unlink revokes lock-only completely and never upgrades to erase.
    assertTrue(RemoteRecoveryStore.onAccountUnlinked(context, now, product, testSealer))
    val afterUnlink = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertFalse(afterUnlink.lockEnabled)
    assertFalse(afterUnlink.eraseEnabled)
    assertFalse(afterUnlink.unlinkedEraseOnly)
    assertFalse(afterUnlink.eraseAfterUnlinkConsented)
    assertNull(afterUnlink.controllerPublicKey)
    assertEquals(beforeUnlink.enrollmentGeneration + 1L, afterUnlink.enrollmentGeneration)

    val eraseCmd = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.ERASE,
      product = product,
      installationId = beforeUnlink.installationId,
      generation = beforeUnlink.enrollmentGeneration,
      issuedAt = now,
      expiresAt = now + 3600L,
    )
    assertEquals(
      RemoteRecoveryStore.CommandDecision.Rejected("not_enrolled"),
      RemoteRecoveryStore.evaluateAndCommitCommand(context, eraseCmd, now, passphraseReady = true, product, testSealer),
    )

    // Erase enabled WITHOUT post-unlink consent is also revoked on unlink.
    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pubB64, "Controller", product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseEnabled(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.onAccountUnlinked(context, now, product, testSealer))
    val afterUnconsentedUnlink = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertFalse(afterUnconsentedUnlink.eraseEnabled)
    assertNull(afterUnconsentedUnlink.controllerPublicKey)
  }

  @Test
  fun `until_reconnect erase is rejected when ordinary erase is enabled without post-unlink consent`() {
    val (pubB64, priv) = generateEd25519KeyPair()
    val installId = "11111111-2222-4333-8444-555555555555"
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val now = 1_766_300_000L
    seedVectorState(
      actionLock = false,
      actionErase = true,
      product = product,
      installationId = installId,
      generation = 1L,
      publicKeyB64Url = pubB64,
      eraseAfterUnlinkConsented = false,
    )

    val payload = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.ERASE,
      deliveryMode = RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT,
      product = product,
      installationId = installId,
      generation = 1L,
      issuedAt = now,
      expiresAt = 0L,
    )
    val decision = RemoteRecoveryStore.evaluateAndCommitCommand(
      context = context,
      payloadBytes = payload,
      now = now,
      passphraseReady = false,
      expectedProduct = product,
      sealer = testSealer,
    )
    assertTrue(decision is RemoteRecoveryStore.CommandDecision.Rejected)
    assertEquals("until_reconnect_requires_consent", (decision as RemoteRecoveryStore.CommandDecision.Rejected).reason)
  }

  @Test
  fun `delayed until_reconnect push is treated as hint only and never commits or executes directly`() {
    val (pubB64, priv) = generateEd25519KeyPair()
    val installId = "11111111-2222-4333-8444-555555555555"
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val now = 1_766_300_000L
    seedVectorState(
      actionLock = false,
      actionErase = true,
      product = product,
      installationId = installId,
      generation = 1L,
      publicKeyB64Url = pubB64,
      eraseAfterUnlinkConsented = true,
    )

    val payload = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.ERASE,
      deliveryMode = RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT,
      product = product,
      installationId = installId,
      generation = 1L,
      issuedAt = now,
      expiresAt = 0L,
    )
    var hintCalls = 0
    var eraseCalls = 0
    val decision = RemoteRecoveryHandler.handleDecryptedPayload(
      context = context,
      payloadBytes = payload,
      nowProvider = { now },
      passphraseReady = false,
      expectedProduct = product,
      sealer = testSealer,
      scopeValidator = { _, _ -> true },
      executeLock = {},
      executeErase = {
        eraseCalls++
        true
      },
      onUntilReconnectHint = { hintCalls++ },
    )
    assertTrue(decision is RemoteRecoveryStore.CommandDecision.Rejected)
    assertEquals("until_reconnect_hint_only", (decision as RemoteRecoveryStore.CommandDecision.Rejected).reason)
    assertEquals(1, hintCalls)
    assertEquals(0, eraseCalls)
    val state = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertNull(state.pendingErase)
  }

  @Test
  fun `deviceIdentity round-trips sealed state, survives consented unlink, clears on revoke, and exports public receipt`() {
    val (pubB64, _priv) = generateEd25519KeyPair()
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val acct = "11111111-1111-4111-8111-111111111111"
    val recv = "22222222-2222-4222-8222-222222222222"
    val origin = "https://recovery.example.org"

    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pubB64, "Desk", product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseEnabled(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseAfterUnlinkConsented(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)

    val enrolled = RemoteRecoveryStore.enrollDeviceIdentity(context, acct, recv, origin, product, testSealer)
    assertNotNull(enrolled)
    val (identity, enrolledState) = enrolled!!
    assertEquals(acct, identity.accountId)
    assertEquals(recv, identity.receiverId)
    assertEquals(origin, identity.origin)

    val receiptJson = RemoteRecoveryStore.exportSignedReceipt(context, product, testSealer)
    assertNotNull(receiptJson)
    assertFalse(receiptJson!!.contains("private_key"))
    val parsedReceipt = mapper.readTree(receiptJson)
    assertEquals("remote-control/v1", parsedReceipt["protocol"].asText())
    assertEquals(enrolledState.installationId, parsedReceipt["installation_id"].asText())
    assertEquals(true, parsedReceipt["erase_allowed"].asBoolean())
    assertEquals(true, parsedReceipt["erase_after_unlink_consented"].asBoolean())
    assertEquals("unreachable", parsedReceipt["reachability"].asText())

    // Ordinary consented unlink preserves deviceIdentity.
    assertTrue(RemoteRecoveryStore.onAccountUnlinked(context, 1_766_300_000L, product, testSealer))
    val unlinked = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertTrue(unlinked.unlinkedEraseOnly)
    assertNotNull(RemoteRecoveryStore.restoreDeviceIdentity(unlinked))
    assertEquals(identity.fingerprint, RemoteRecoveryStore.restoreDeviceIdentity(unlinked)?.fingerprint)

    // Explicit revoke clears deviceIdentity.
    assertTrue(RemoteRecoveryStore.revokeGrants(context, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    val revoked = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertNull(revoked.deviceIdentity)
  }

  @Test
  fun `reconnect check distinguishes transient failure, not-eligible after revoke, and same-account relink reset`() {
    val (pubB64, _priv) = generateEd25519KeyPair()
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val acct = "11111111-1111-4111-8111-111111111111"
    val recv = "22222222-2222-4222-8222-222222222222"
    val origin = "https://recovery.example.org"

    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pubB64, "Desk", product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseEnabled(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseAfterUnlinkConsented(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertNotNull(RemoteRecoveryStore.enrollDeviceIdentity(context, acct, recv, origin, product, testSealer))

    // Transient connectivity failure returns Failed so RemoteRecoveryReconnectJob reschedules with backoff.
    val failingOutcome = RemoteRecoveryHandler.checkPendingReconnectDetailed(
      context = context,
      nowProvider = { 1_766_300_000L },
      expectedProduct = product,
      sealer = testSealer,
      transportFactory = { id, inst, gen ->
        RemoteRecoveryTransport("https://127.0.0.1:1", id.accountId, id.receiverId, inst, gen) { ByteArray(64) }
      },
    )
    assertTrue(failingOutcome is RemoteRecoveryHandler.ReconnectCheckOutcome.Failed)

    // Same-account reset clears deviceIdentity and generation bumps, returning NotEligible.
    assertTrue(RemoteRecoveryStore.onAccountOrReceiverReset(context, product, testSealer))
    val afterReset = RemoteRecoveryHandler.checkPendingReconnectDetailed(
      context = context,
      nowProvider = { 1_766_300_010L },
      expectedProduct = product,
      sealer = testSealer,
    )
    assertTrue(afterReset is RemoteRecoveryHandler.ReconnectCheckOutcome.NotEligible)
  }

  @Test
  fun `failed persistence on reset still invalidates stored recovery authority fail-closed`() {
    val (pubB64, _priv) = generateEd25519KeyPair()
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val acct = "11111111-1111-4111-8111-111111111111"
    val recv = "22222222-2222-4222-8222-222222222222"
    val origin = "https://recovery.example.org"

    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pubB64, "Desk", product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseEnabled(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseAfterUnlinkConsented(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertNotNull(RemoteRecoveryStore.enrollDeviceIdentity(context, acct, recv, origin, product, testSealer))

    val failingSealer = object : RemoteRecoveryStore.Sealer {
      override fun seal(plaintext: ByteArray): String = throw java.io.IOException("simulated keystore failure")
      override fun unseal(sealed: String): ByteArray = testSealer.unseal(sealed)
    }

    assertFalse(RemoteRecoveryStore.onAccountOrReceiverReset(context, product, failingSealer))
    assertFalse(RemoteRecoveryStore.hasSealedState(context))
    val after = RemoteRecoveryHandler.checkPendingReconnectDetailed(
      context = context,
      nowProvider = { 1_766_300_020L },
      expectedProduct = product,
      sealer = testSealer,
    )
    assertTrue(after is RemoteRecoveryHandler.ReconnectCheckOutcome.NotEligible)
  }

  @Test
  fun `replaced enrollment that cannot be read is deleted, not reported as absent`() {
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val key = "iojj3XQJ8ZX9UtstPLpdcspnCb8dlBIb83SIAbQPb1w"
    assertTrue(RemoteRecoveryStore.pairControllerKey(context, key, null, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    val unreadable = object : RemoteRecoveryStore.Sealer by testSealer {
      override fun unseal(serialized: String): ByteArray = error("keystore unavailable")
    }
    assertTrue(RemoteRecoveryStore.removeAfterReplacement(context, unreadable))
    // Readable again: nothing of the old enrollment may come back.
    assertTrue(RemoteRecoveryStore.snapshot(context, testSealer).let { (it as? RemoteRecoveryStore.Snapshot.Loaded)?.state?.controllerPublicKey == null })
  }

  @Test
  fun `temporary corrupt keystore read on reset still clears sealed recovery prefs fail-closed`() {
    val (pubB64, _priv) = generateEd25519KeyPair()
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val acct = "11111111-1111-4111-8111-111111111111"
    val recv = "22222222-2222-4222-8222-222222222222"
    val origin = "https://recovery.example.org"

    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pubB64, "Desk", product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseEnabled(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertTrue(RemoteRecoveryStore.setEraseAfterUnlinkConsented(context, true, product, testSealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertNotNull(RemoteRecoveryStore.enrollDeviceIdentity(context, acct, recv, origin, product, testSealer))

    val tempCorruptSealer = object : RemoteRecoveryStore.Sealer {
      override fun seal(plaintext: ByteArray): String = testSealer.seal(plaintext)
      override fun unseal(sealed: String): ByteArray = throw java.io.IOException("temporary keystore read error")
    }

    assertFalse(RemoteRecoveryStore.onAccountOrReceiverReset(context, product, tempCorruptSealer))
    assertFalse(RemoteRecoveryStore.hasSealedState(context))
    val after = RemoteRecoveryHandler.checkPendingReconnectDetailed(
      context = context,
      nowProvider = { 1_766_300_030L },
      expectedProduct = product,
      sealer = testSealer,
    )
    assertTrue(after is RemoteRecoveryHandler.ReconnectCheckOutcome.NotEligible)
  }

  @Test
  fun `failed OS clear retries up to MAX_ERASE_ATTEMPTS then locks fail-closed without restart loop`() {
    val (pubB64, priv) = generateEd25519KeyPair()
    val product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER
    val installId = "11111111-2222-4333-8444-555555555555"
    val now = 1_766_300_000L
    seedVectorState(
      actionLock = false,
      actionErase = true,
      product = product,
      installationId = installId,
      generation = 1L,
      publicKeyB64Url = pubB64,
      eraseAfterUnlinkConsented = true,
    )

    val payload = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.ERASE,
      deliveryMode = RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL,
      product = product,
      installationId = installId,
      generation = 1L,
      issuedAt = now,
      expiresAt = now + 3600L,
    )

    var eraseCalls = 0
    var failedLockCallbacks = 0

    // Attempt 1 via incoming delivery fails OS clear.
    val decision = RemoteRecoveryHandler.handleDecryptedPayload(
      context = context,
      payloadBytes = payload,
      nowProvider = { now },
      passphraseReady = false,
      expectedProduct = product,
      sealer = testSealer,
      executeLock = {},
      executeErase = {
        eraseCalls++
        false
      },
      onEraseAttemptFailed = { failedLockCallbacks++ },
    )
    assertTrue(decision is RemoteRecoveryStore.CommandDecision.ExecuteErase)
    assertEquals(1, eraseCalls)
    assertEquals(1, failedLockCallbacks)
    var state = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertEquals(1, state.pendingErase?.attempts)
    assertFalse(state.eraseFailedLocked)

    // Attempt 2 via startup resume fails OS clear.
    assertFalse(
      RemoteRecoveryHandler.resumePendingEraseIfAuthorized(
        context = context,
        nowProvider = { now + 10L },
        expectedProduct = product,
        sealer = testSealer,
        executeErase = {
          eraseCalls++
          false
        },
        onEraseAttemptFailed = { failedLockCallbacks++ },
      ),
    )
    assertEquals(2, eraseCalls)
    assertEquals(2, failedLockCallbacks)
    state = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertEquals(2, state.pendingErase?.attempts)
    assertFalse(state.eraseFailedLocked)

    // Attempt 3 (MAX_ERASE_ATTEMPTS) fails OS clear -> transitions to locked fail-closed state.
    assertFalse(
      RemoteRecoveryHandler.resumePendingEraseIfAuthorized(
        context = context,
        nowProvider = { now + 20L },
        expectedProduct = product,
        sealer = testSealer,
        executeErase = {
          eraseCalls++
          false
        },
        onEraseAttemptFailed = { failedLockCallbacks++ },
      ),
    )
    assertEquals(RemoteRecoveryHandler.MAX_ERASE_ATTEMPTS, eraseCalls)
    assertEquals(3, failedLockCallbacks)
    state = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertTrue(state.eraseFailedLocked)
    assertNull(state.pendingErase)

    // Attempt 4 does NOT invoke executeErase again.
    assertFalse(
      RemoteRecoveryHandler.resumePendingEraseIfAuthorized(
        context = context,
        nowProvider = { now + 30L },
        expectedProduct = product,
        sealer = testSealer,
        executeErase = {
          eraseCalls++
          true
        },
        onEraseAttemptFailed = { failedLockCallbacks++ },
      ),
    )
    assertEquals(RemoteRecoveryHandler.MAX_ERASE_ATTEMPTS, eraseCalls)

    // Subsequent commands are rejected fail-closed while eraseFailedLocked is true.
    val nextPayload = signPayload(
      privateKey = priv,
      action = RemoteRecoveryProtocol.Action.ERASE,
      product = product,
      installationId = installId,
      generation = 1L,
      issuedAt = now + 30L,
      expiresAt = now + 3600L,
    )
    assertEquals(
      RemoteRecoveryStore.CommandDecision.Rejected("erase_failed_locked"),
      RemoteRecoveryStore.evaluateAndCommitCommand(context, nextPayload, now + 30L, false, product, testSealer),
    )
  }

  @Test
  fun `delivery and startup bind scope and fail closed on mismatch`() {
    val vec = vectors["positive"][0]
    val now = vec["now"].asLong()
    val product = vec["expected_product"].asText()
    val payload = vec["payload"].toString().toByteArray(Charsets.UTF_8)
    seedVectorState(actionLock = true, product = product, generation = vec["expected_generation"].asLong())

    var lockExecuted = false
    val rejected = RemoteRecoveryHandler.handleDecryptedPayload(
      context = context,
      payloadBytes = payload,
      nowProvider = { now },
      instance = "wrong-instance",
      passphraseReady = true,
      expectedProduct = product,
      sealer = testSealer,
      scopeValidator = { _, inst -> inst == "expected-instance" },
      executeLock = { lockExecuted = true },
      executeErase = { true },
    )
    assertEquals(RemoteRecoveryStore.CommandDecision.Rejected("scope_mismatch"), rejected)
    assertFalse(lockExecuted)
    val state = (RemoteRecoveryStore.snapshot(context, testSealer) as RemoteRecoveryStore.Snapshot.Loaded).state
    assertTrue(state.replayIds.isEmpty())
  }
}
