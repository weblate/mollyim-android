/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.appsettings.collie.RemoteRecoveryStatus
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.components.settings.app.collie.loadRemoteRecoverySettings
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.testutil.EmptyLogger
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [33])
class InstallationRecoveryTest {

  private lateinit var context: Context
  private lateinit var phone: StubPhone

  private val v1Sealer = object : RemoteRecoveryStore.Sealer {
    override fun seal(plaintext: ByteArray): String =
      "v1:" + Base64.getEncoder().encodeToString(plaintext)

    override fun unseal(serialized: String): ByteArray {
      require(serialized.startsWith("v1:"))
      return Base64.getDecoder().decode(serialized.removePrefix("v1:"))
    }
  }

  private val v2Sealer = object : RemoteEraseRecord.Sealer {
    override fun seal(plaintext: ByteArray): ByteArray = byteArrayOf(9) + plaintext
    override fun unseal(sealed: ByteArray): ByteArray {
      require(sealed.isNotEmpty() && sealed[0] == 9.toByte())
      return sealed.drop(1).toByteArray()
    }
    override fun destroyKey() = Unit
  }

  private class StubPhone : RemoteErase.Host {
    var time = 1_766_300_000L
    var unlocked = true
    var account: String? = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    var passphrase = true
    var rawOverride: String? = null
    var useRawOverride = false
    override var pairing: RemoteErasePairing? = null

    override fun now(): Long = time
    override fun isUnlocked(): Boolean = unlocked
    override fun accountId(): String? = account
    override fun rawPairing(): String? = if (useRawOverride) rawOverride else pairing?.serialize()
    override fun isPassphraseReady(context: Context): Boolean = passphrase
    override fun register(context: Context): Boolean = true
    override fun unregister(context: Context) = Unit
    override fun sendOffer() = Unit
    override fun lockApp(context: Context) = Unit
    override fun eraseApp(context: Context): Boolean = false
    override fun removeOldVersion(context: Context): Boolean = true
  }

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    context = ApplicationProvider.getApplicationContext()
    mockkObject(CollieFlags)
    every { CollieFlags.remoteRecovery } returns true
    context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    RemoteEraseRecord.file(context).delete()
    RemoteEraseReceipt.clear(context)
    RemoteErase.resetStateForTest()
    RemoteRecoveryStore.resetStateForTest()
    RemoteRecoveryHandler.resetStateForTest()
    InstallationRecovery.resetForTest(context)
    phone = StubPhone()
    RemoteErase.host = phone
    RemoteErase.sealer = v2Sealer
  }

  @After
  fun tearDown() {
    unmockkObject(CollieFlags)
    InstallationRecovery.resetForTest(context)
    RemoteErase.resetStateForTest()
    RemoteRecoveryStore.resetStateForTest()
  }

  private fun settingsStatus() = loadRemoteRecoverySettings(context, InstallationRecovery.inspect(context, v1Sealer)).status

  private fun generateKey(): Pair<String, PrivateKey> {
    val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val raw32 = kp.public.encoded.copyOfRange(kp.public.encoded.size - 32, kp.public.encoded.size)
    return RemoteRecoveryProtocol.encodeCanonicalBase64Url(raw32) to kp.private
  }

  private fun signV1Erase(priv: PrivateKey, state: RemoteRecoveryStore.State, now: Long): ByteArray {
    val cmd = RemoteRecoveryProtocol.Command(
      version = 1,
      purpose = RemoteRecoveryProtocol.PURPOSE,
      action = RemoteRecoveryProtocol.Action.ERASE,
      deliveryMode = RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL,
      product = state.product,
      installationId = state.installationId,
      enrollmentGeneration = state.enrollmentGeneration,
      commandId = RemoteRecoveryProtocol.newUuidV4(),
      issuedAt = now,
      expiresAt = now + 3600L,
    )
    val transcript = RemoteRecoveryProtocol.encodeTranscriptForTest(cmd)
    val sig = Signature.getInstance("Ed25519").run {
      initSign(priv)
      update(transcript)
      sign()
    }
    val frame = RemoteRecoveryProtocol.encodeCanonicalBase64Url(transcript + sig)
    return """{"protocol":"remote-control/v1","command":"$frame"}""".toByteArray(Charsets.UTF_8)
  }

  @Test
  fun `status is CLEAR when v1 uninitialized or fully revoked and v2 is authoritatively unpaired`() {
    assertEquals(InstallationRecovery.RecoveryStatus.CLEAR, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)

    // Unverified stray readable v2 record without cleared revision fails closed as RECOVERY_REQUIRED.
    assertTrue(RemoteEraseRecord.write(context, RemoteEraseRecord.unused(), v2Sealer))
    assertEquals(InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)

    // Reconciling on unlocked unpaired device publishes verified cleared revision -> CLEAR.
    RemoteErase.onUnlocked(context)
    assertEquals(InstallationRecovery.RecoveryStatus.CLEAR, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)

    // Revoked v1 state (everEnrolled=true, no controller/consent/pending/failure) is also CLEAR.
    val (pub, _) = generateKey()
    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pub, "Laptop", sealer = v1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertEquals(InstallationRecovery.RecoveryStatus.PAIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
    assertTrue(RemoteRecoveryStore.revokeGrants(context, sealer = v1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
    assertEquals(InstallationRecovery.RecoveryStatus.CLEAR, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
  }

  @Test
  fun `v2 paired with both permissions disabled still blocks admission as PAIRED`() {
    val (pub, _) = generateKey()
    assertEquals(RemoteErase.PairResult.PAIRED, RemoteErase.pair(context, pub))
    assertFalse(phone.pairing!!.lockAllowed)
    assertFalse(phone.pairing!!.eraseAllowed)
    assertEquals(InstallationRecovery.RecoveryStatus.PAIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
  }

  @Test
  fun `locked database cannot prove absence of v2 pairing even when record file is missing`() {
    phone.unlocked = false
    assertEquals(InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
    assertTrue(RemoteEraseRecord.write(context, RemoteEraseRecord.unused(), v2Sealer))
    assertEquals(InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
  }

  @Test
  fun `malformed v2 serialized pairing is distinguished from absence and reports RECOVERY_REQUIRED`() {
    phone.useRawOverride = true
    phone.rawOverride = "{not-valid-json"
    assertEquals(RemoteRecoveryStatus.UNAVAILABLE, settingsStatus())
    assertFalse(InstallationRecovery.removeAfterAuthentication(context))
    assertEquals(RemoteErasePairing.ParseResult.Malformed, RemoteErasePairing.parseResult(phone.rawOverride))
    assertEquals(InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)

    phone.rawOverride = null
    assertEquals(RemoteErasePairing.ParseResult.Absent, RemoteErasePairing.parseResult(phone.rawOverride))
    assertEquals(InstallationRecovery.RecoveryStatus.CLEAR, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
  }

  @Test
  fun `pending takes precedence over paired and corrupt takes precedence over pending`() {
    val (pub, priv) = generateKey()
    val now = 1_766_300_000L
    val product = RemoteRecoveryProtocol.expectedProduct()
    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pub, null, product, v1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
    val state = (RemoteRecoveryStore.setEraseEnabled(context, true, product, v1Sealer) as RemoteRecoveryStore.MutationResult.Updated).state
    assertTrue(RemoteRecoveryStore.evaluateAndCommitCommand(context, signV1Erase(priv, state, now), now, false, product, v1Sealer) is RemoteRecoveryStore.CommandDecision.ExecuteErase)

    assertEquals(InstallationRecovery.RecoveryStatus.PENDING, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)

    // Corrupt v2 record elevates combined status to RECOVERY_REQUIRED.
    RemoteEraseRecord.file(context).writeBytes(byteArrayOf(1, 2, 3))
    assertEquals(InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
  }

  @Test
  fun `a pending v1 request prevents account replacement before v2 is reset`() {
    val (pub, priv) = generateKey()
    val product = RemoteRecoveryProtocol.expectedProduct()
    val now = 1_766_300_000L
    assertEquals(RemoteErase.PairResult.PAIRED, RemoteErase.pair(context, pub))
    assertTrue(RemoteErase.setAllowed(context, erase = true))
    val original = phone.pairing
    val record = RemoteEraseRecord.file(context).readBytes()
    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pub, null, product, v1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
    val state = (RemoteRecoveryStore.setEraseEnabled(context, true, product, v1Sealer) as RemoteRecoveryStore.MutationResult.Updated).state
    val accepted = RemoteRecoveryStore.evaluateAndCommitCommand(context, signV1Erase(priv, state, now), now, false, product, v1Sealer)
    assertTrue(accepted is RemoteRecoveryStore.CommandDecision.ExecuteErase)
    assertFalse(InstallationRecovery.onAccountChanging(context, phone.account, UUID.randomUUID().toString(), v1Sealer))
    assertEquals(RemoteErase.PairResult.NOT_SAVED, RemoteErase.pair(context, pub))
    assertEquals(original, phone.pairing)
    assertTrue(record.contentEquals(RemoteEraseRecord.file(context).readBytes()))
    assertNotNull(RemoteRecoveryStore.revalidatePendingErase(context, now, product, v1Sealer))

    // Older builds and a failed publication can leave no revision file at all.
    InstallationRecovery.resetForTest(context)
    InstallationRecovery.withRecoveryLocked(context) {
      assertFalse(InstallationRecovery.canReplaceV1Locked(context, v1Sealer))
    }
    assertEquals(RemoteErase.PairResult.NOT_SAVED, RemoteErase.pair(context, pub))
    assertEquals(original, phone.pairing)
    assertTrue(record.contentEquals(RemoteEraseRecord.file(context).readBytes()))
  }

  @Test
  fun `interruption after removing a pending v1 pairing keeps the repair action reachable`() {
    val (pub, priv) = generateKey()
    val product = RemoteRecoveryProtocol.expectedProduct()
    val now = phone.time
    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pub, null, product, v1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
    val state = (RemoteRecoveryStore.setEraseEnabled(context, true, product, v1Sealer) as RemoteRecoveryStore.MutationResult.Updated).state
    val accepted = RemoteRecoveryStore.evaluateAndCommitCommand(context, signV1Erase(priv, state, now), now, false, product, v1Sealer)
    assertTrue(accepted is RemoteRecoveryStore.CommandDecision.ExecuteErase)
    val owner = InstallationRecovery.admission
    var interrupted = false
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = owner.transact(context, operation) { tx ->
          block(
            object : InstallationRecovery.Transaction by tx {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean {
                if (revision.source == InstallationRecovery.Source.V1 && revision.status == InstallationRecovery.RecoveryStatus.CLEAR) {
                  interrupted = true
                  return false
                }
                return tx.publishRecovery(revision)
              }
            },
          )
        }
      },
    )
    try {
      assertFalse(InstallationRecovery.removeAfterAuthentication(context, v1Sealer))
      assertTrue(interrupted)
    } finally {
      InstallationRecovery.setAdmissionForTest(null)
      RemoteRecoveryStore.resetStateForTest()
    }
    assertEquals(RemoteRecoveryStatus.REPAIR_REQUIRED, settingsStatus())
    assertFalse(InstallationRecovery.canChangeAccount(context, UUID.randomUUID().toString()))
    assertTrue(InstallationRecovery.removeAfterAuthentication(context, v1Sealer))
    assertEquals(RemoteRecoveryStatus.NOT_PAIRED, settingsStatus())
  }

  @Test
  fun `legacy pairing denied when InstallationAdmission sets legacyPairingAllowed false`() {
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = block(
          object : InstallationRecovery.Transaction {
            override val revisionsReadable: Boolean = true
            override val legacyPairingAllowed: Boolean = false
            override fun currentRevision(source: InstallationRecovery.Source): InstallationRecovery.ProtectedRevision? = null
            override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean = true
          },
        )
      },
    )

    val (pub, _) = generateKey()
    assertEquals(RemoteErase.PairResult.NOT_SAVED, RemoteErase.pair(context, pub))
    assertEquals(
      RemoteRecoveryStore.MutationResult.Failed("legacy_pairing_disallowed"),
      RemoteRecoveryStore.pairControllerKey(context, pub, "Laptop", sealer = v1Sealer),
    )
  }

  @Test
  fun `uncertain v1 persistence blocks admission as RECOVERY_REQUIRED until resolved`() {
    val (pub, _) = generateKey()
    val failingSealer = object : RemoteRecoveryStore.Sealer by v1Sealer {
      override fun seal(plaintext: ByteArray): String = throw java.io.IOException("disk full")
    }
    assertEquals(
      RemoteRecoveryStore.MutationResult.Failed("persistence_failed"),
      RemoteRecoveryStore.pairControllerKey(context, pub, "Laptop", sealer = failingSealer),
    )
    assertEquals(InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
  }

  @Test
  fun `isolated unreadable revision requires confirmed local removal even without a pairing`() {
    val file = java.io.File(context.noBackupFilesDir, InstallationRecovery.REVISION_FILE_NAME)
    file.writeText("{")
    assertEquals(InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
    assertEquals(RemoteRecoveryStatus.REPAIR_REQUIRED, settingsStatus())
    phone.unlocked = false
    assertFalse(InstallationRecovery.removeAfterAuthentication(context, v1Sealer))
    assertEquals("{", file.readText())
    phone.unlocked = true
    assertTrue(InstallationRecovery.removeAfterAuthentication(context, v1Sealer))
    assertEquals(RemoteRecoveryStatus.NOT_PAIRED, settingsStatus())
  }

  @Test
  fun `repair of unreadable revisions preserves pending v1 and v2 staging evidence`() {
    val (pub, priv) = generateKey()
    val now = 1_766_300_000L
    val product = RemoteRecoveryProtocol.expectedProduct()
    val file = java.io.File(context.noBackupFilesDir, InstallationRecovery.REVISION_FILE_NAME)
    val stage = RemoteEraseRecord.stagingFile(context)
    file.writeText("{")
    stage.writeText("interrupted")
    assertEquals(RemoteRecoveryStatus.UNAVAILABLE, settingsStatus())
    assertFalse(InstallationRecovery.removeAfterAuthentication(context, v1Sealer))
    assertEquals("interrupted", stage.readText())
    assertEquals("{", file.readText())
    assertTrue(stage.delete())
    assertTrue(file.delete())
    assertTrue(RemoteRecoveryStore.pairControllerKey(context, pub, null, product, v1Sealer) is RemoteRecoveryStore.MutationResult.Updated)
    val state = (RemoteRecoveryStore.setEraseEnabled(context, true, product, v1Sealer) as RemoteRecoveryStore.MutationResult.Updated).state
    val accepted = RemoteRecoveryStore.evaluateAndCommitCommand(context, signV1Erase(priv, state, now), now, false, product, v1Sealer)
    assertTrue(accepted is RemoteRecoveryStore.CommandDecision.ExecuteErase)
    val prefs = context.getSharedPreferences(RemoteRecoveryStore.PREFS_NAME, Context.MODE_PRIVATE)
    val sealed = prefs.getString("sealed_state", null)
    file.writeText("{")
    assertFalse(InstallationRecovery.removeAfterAuthentication(context, v1Sealer))
    assertEquals(sealed, prefs.getString("sealed_state", null))
    assertEquals("{", file.readText())
  }

  @Test
  fun `unreadable revision file rejects publication without overwriting existing state`() {
    val revFile = java.io.File(context.noBackupFilesDir, InstallationRecovery.REVISION_FILE_NAME)
    val corruptBytes = "{corrupt-revision-json".toByteArray()
    revFile.writeBytes(corruptBytes)

    val published = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
      assertEquals(null, tx.currentRevision(InstallationRecovery.Source.V1))
      assertEquals(null, tx.currentRevision(InstallationRecovery.Source.V2))
      tx.publishRecovery(
        InstallationRecovery.ProtectedRevision(
          source = InstallationRecovery.Source.V2,
          id = "v2:new",
          status = InstallationRecovery.RecoveryStatus.PAIRED,
        ),
      )
    }
    assertFalse(published)
    assertTrue(revFile.readBytes().contentEquals(corruptBytes))

    // Malformed non-null v1 entry also rejects v2 publication instead of wiping v1.
    val malformedEntryBytes = """{"version":1,"v1":{"id":123},"v2":null}""".toByteArray()
    revFile.writeBytes(malformedEntryBytes)
    val publishedMalformed = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
      tx.publishRecovery(
        InstallationRecovery.ProtectedRevision(
          source = InstallationRecovery.Source.V2,
          id = "v2:new",
          status = InstallationRecovery.RecoveryStatus.PAIRED,
        ),
      )
    }
    assertFalse(publishedMalformed)
    assertTrue(revFile.readBytes().contentEquals(malformedEntryBytes))
    // Malformed non-null optional fields (integer pending_ref, invalid record_digest_hex) also reject publication.
    val malformedPendingRef = """{"version":1,"v1":{"id":"v1:1","status":"PENDING","pending_ref":42,"record_digest_hex":null},"v2":null}""".toByteArray()
    revFile.writeBytes(malformedPendingRef)
    val publishedBadPendingRef = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
      assertEquals(null, tx.currentRevision(InstallationRecovery.Source.V1))
      tx.publishRecovery(
        InstallationRecovery.ProtectedRevision(
          source = InstallationRecovery.Source.V2,
          id = "v2:new",
          status = InstallationRecovery.RecoveryStatus.PAIRED,
        ),
      )
    }
    assertFalse(publishedBadPendingRef)
    assertTrue(revFile.readBytes().contentEquals(malformedPendingRef))

    val malformedDigest = """{"version":1,"v1":null,"v2":{"id":"v2:1","status":"PAIRED","pending_ref":null,"record_digest_hex":"not-hex"}}""".toByteArray()
    revFile.writeBytes(malformedDigest)
    val publishedBadDigest = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
      assertEquals(null, tx.currentRevision(InstallationRecovery.Source.V2))
      tx.publishRecovery(
        InstallationRecovery.ProtectedRevision(
          source = InstallationRecovery.Source.V1,
          id = "v1:new",
          status = InstallationRecovery.RecoveryStatus.PAIRED,
        ),
      )
    }
    assertFalse(publishedBadDigest)
    assertTrue(revFile.readBytes().contentEquals(malformedDigest))
  }

  @Test
  fun `unpublished v2 staged receipt reports RECOVERY_REQUIRED instead of PENDING`() {
    val (pub, _) = generateKey()
    assertEquals(RemoteErase.PairResult.PAIRED, RemoteErase.pair(context, pub))
    assertTrue(RemoteErase.setAllowed(context, erase = true))

    val loaded = (RemoteEraseRecord.readResult(context, v2Sealer) as RemoteEraseRecord.ReadResult.Loaded).record
    val cmdId = UUID.randomUUID().toString()
    val until = 1_766_400_000L
    val pendingRecord = loaded.copy(
      pendingEraseId = cmdId,
      pendingEraseUntil = until,
      handled = listOf(RemoteEraseRecord.Handled(cmdId, until + 600)),
    )
    assertTrue(RemoteEraseRecord.write(context, pendingRecord, v2Sealer))
    // Stage a receipt whose revision was never published (no committed receipt exists).
    val stagedReceipt = RemoteEraseReceipt(
      version = RemoteEraseReceipt.VERSION,
      commitmentHex = RemoteEraseReceipt.encodeHex(pendingRecord.digest(RemoteRecoveryProtocol.Action.ERASE)),
      product = RemoteRecoveryProtocol.expectedProduct(),
      installationId = UUID.randomUUID().toString(),
      enrollmentGeneration = 1L,
      commandId = cmdId,
      action = RemoteRecoveryProtocol.Action.ERASE,
      deliveryMode = RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT,
      controllerPublicKey = pub,
      commandFrame = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(96) { 0x42 }),
      usableUntil = until,
      protectedRevision = "v2:pending:$cmdId:$until:unpublished",
    )
    assertNotNull(RemoteEraseReceipt.parse(stagedReceipt.serialize()))
    assertTrue(RemoteEraseReceipt.stage(context, stagedReceipt, v2Sealer))

    assertEquals(
      InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED,
      InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status,
    )
  }

  @Test
  fun `combined passphrase disable hook turns off v2 lock without breaking v1`() {
    val (pub, _) = generateKey()
    assertEquals(RemoteErase.PairResult.PAIRED, RemoteErase.pair(context, pub))
    assertTrue(RemoteErase.setAllowed(context, lock = true, erase = true))
    assertTrue(RemoteRecoveryStore.onPassphraseLockDisabled(context))
    assertFalse(phone.pairing!!.lockAllowed)
    assertTrue(phone.pairing!!.eraseAllowed)
  }

  @Test
  fun `settings offer repair for an unreadable record even without an encrypted pairing`() {
    RemoteEraseRecord.file(context).writeText("damaged")
    assertEquals(RemoteRecoveryStatus.REPAIR_REQUIRED, settingsStatus())
    assertTrue(InstallationRecovery.removeAfterAuthentication(context))
    assertEquals(RemoteRecoveryStatus.NOT_PAIRED, settingsStatus())
  }

  @Test
  fun `orphan v2 receipt without pending record fails closed as RECOVERY_REQUIRED`() {
    assertTrue(RemoteEraseRecord.write(context, RemoteEraseRecord.unused(), v2Sealer))
    val (pub, _) = generateKey()
    val receipt = RemoteEraseReceipt(
      commitmentHex = "00".repeat(32),
      product = RemoteRecoveryProtocol.expectedProduct(),
      installationId = UUID.randomUUID().toString(),
      enrollmentGeneration = 1L,
      commandId = UUID.randomUUID().toString(),
      action = RemoteRecoveryProtocol.Action.ERASE,
      deliveryMode = RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL,
      controllerPublicKey = pub,
      commandFrame = RemoteRecoveryProtocol.encodeCanonicalBase64Url(ByteArray(80) { 1 }),
      usableUntil = phone.time + 600L,
      protectedRevision = null,
    )
    assertTrue(RemoteEraseReceipt.write(context, receipt, v2Sealer))
    assertEquals(InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED, InstallationRecovery.inspect(context, v1Sealer, v2Sealer).status)
    assertEquals(RemoteRecoveryStatus.REPAIR_REQUIRED, settingsStatus())
    assertTrue(RemoteEraseReceipt.exists(context))
    assertTrue(InstallationRecovery.removeAfterAuthentication(context))
    assertEquals(RemoteRecoveryStatus.NOT_PAIRED, settingsStatus())
  }
}
