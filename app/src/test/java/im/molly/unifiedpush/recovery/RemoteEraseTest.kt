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
import com.fasterxml.jackson.databind.node.ObjectNode
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.unifiedpush.android.connector.data.PublicKeySet
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [33])
class RemoteEraseTest {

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
    var whileLocking = {}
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
    override fun lockApp(context: Context) { actions += "lock"; whileLocking() }
    override fun eraseApp(context: Context): Boolean = eraseWorks.also { actions += "erase" }
    override fun removeOldVersion(context: Context): Boolean = true.also { actions += "remove-v1" }
  }

  private object TestSealer : RemoteEraseRecord.Sealer {
    override fun seal(plaintext: ByteArray) = byteArrayOf(7) + plaintext
    override fun unseal(sealed: ByteArray) = sealed.also { require(it[0] == 7.toByte()) }.drop(1).toByteArray()
    override fun destroyKey() = Unit
  }

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    mockkObject(CollieFlags)
    every { CollieFlags.remoteRecovery } returns true
    RemoteEraseRecord.file(context).delete()
    RemoteEraseReceipt.clear(context)
    RemoteErase.resetStateForTest()
    InstallationRecovery.resetForTest(context)
    RemoteErase.host = phone
    RemoteErase.sealer = TestSealer
  }

  @After
  fun tearDown() {
    unmockkObject(CollieFlags)
    InstallationRecovery.resetForTest(context)
    RemoteErase.resetStateForTest()
  }

  // Shared vectors: the bytes must equal what CollieSocket and Collie Pack produce.

  @Test
  fun `offer and digests match the shared vectors`() {
    val v = vectors["offer"]
    val offer = RemoteEraseProtocol.Offer(
      v["account_id"].asText(), v["product"].asText(), v["installation_id"].asText(), v["generation"].asLong(), v["sequence"].asLong(),
      v["label"].asText(), v["controller_public_key"].asText(), v["device_public_key"].asText(), v["pairing_secret"].asText(),
      v["lock_allowed"].asBoolean(), v["erase_allowed"].asBoolean(), v["endpoint"].asText(), v["p256dh"].asText(), v["auth"].asText(),
    )
    assertEquals(vectors["offer_transcript_hex"].asText(), offer.transcript().hex())
    val signature = RemoteRecoveryProtocol.signEd25519WithSeed(ByteArray(32) { 2 }, offer.transcript())
    assertEquals(v, mapper.readTree(offer.toJson(signature)))
    assertEquals(vectors["lock_commitment_hex"].asText(), vectorDigest(RemoteRecoveryProtocol.Action.LOCK).hex())
    assertEquals(vectors["erase_commitment_hex"].asText(), vectorDigest(RemoteRecoveryProtocol.Action.ERASE).hex())
    assertEquals(
      RemoteEraseProtocol.Confirmation(3, 7, v["pairing_secret"].asText()),
      RemoteEraseProtocol.parseConfirmation(mapper.writeValueAsBytes(vectors["confirmation"])),
    )
  }

  @Test
  fun `shared vectors are accepted and rejected as specified`() {
    val accepted = vectors["accept"].associateBy { it["name"].asText() }
    assertTrue(accepted.isNotEmpty() && vectors["reject"].size() > 0)
    accepted.forEach { (name, case) ->
      assertTrue(name, verifyVector(case["delivery"], case["now"].asLong()) is RemoteEraseProtocol.Decision.Accepted)
    }
    vectors["reject"].forEach { case ->
      val base = accepted.getValue(case["base"].asText())
      val delivery = base["delivery"].deepCopy<ObjectNode>()
      case["replace"]?.let { delivery.setAll<ObjectNode>(it as ObjectNode) }
      assertEquals(
        case.toString(),
        RemoteEraseProtocol.Decision.Rejected(case["error"].asText()),
        verifyVector(delivery, (case["now"] ?: base["now"]).asLong()),
      )
    }
  }

  @Test
  fun `sealed offer opens only with its header`() {
    val receiver = UUID.randomUUID().toString()
    val key = ByteArray(32) { 4 }
    val frame = RemoteEraseProtocol.sealOffer("{}", ACCOUNT, 5, receiver, RemoteRecoveryProtocol.encodeCanonicalBase64Url(key))
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, frame, 54, 12))
    cipher.updateAAD(frame, 0, 54)
    assertEquals("{}", String(cipher.doFinal(frame, 66, frame.size - 66)))
    assertEquals("COLLIESOCKET-RCTL\u0002", String(frame, 0, 18))
  }

  // What stays outside the encrypted database.

  @Test
  fun `record looks the same whether or not a phone is paired`() {
    RemoteErase.onUnlocked(context)
    val unused = RemoteEraseRecord.file(context).readBytes()
    pairWith(lock = true, erase = true)
    val paired = RemoteEraseRecord.file(context).readBytes()
    assertEquals(unused.size, paired.size)
    val text = String(paired, Charsets.ISO_8859_1)
    val pairing = phone.pairing!!
    listOf(ACCOUNT, pairing.installationId, ownerKey, pairing.pairingSecret, ENDPOINT).forEach { assertFalse(text.contains(it)) }
    listOf(ownerKey, pairing.pairingSecret).map { Base64.getUrlDecoder().decode(it) }.forEach { raw ->
      assertFalse(text.contains(String(raw, Charsets.ISO_8859_1)))
    }
  }

  @Test
  fun `missing record refuses commands and is renewed at the next unlock`() {
    pairWith(erase = true)
    val before = command(RemoteRecoveryProtocol.Action.ERASE)
    assertTrue(RemoteEraseRecord.file(context).delete())
    assertEquals("record_unavailable", RemoteErase.onCommand(context, before))
    RemoteErase.onUnlocked(context)
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, before))
    assertFalse(phone.pairing!!.isConfirmed)
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
  }

  @Test
  fun `damaged record refuses commands until authenticated removal and a new pairing`() {
    pairWith(erase = true)
    val before = command(RemoteRecoveryProtocol.Action.ERASE)
    val damaged = byteArrayOf(1, 2, 3)
    RemoteEraseRecord.file(context).writeBytes(damaged)
    RemoteErase.onUnlocked(context)
    assertEquals("record_unavailable", RemoteErase.onCommand(context, before))
    assertTrue(damaged.contentEquals(RemoteEraseRecord.file(context).readBytes()))
    assertEquals(RemoteRecoveryStatus.REPAIR_REQUIRED, loadRemoteRecoverySettings(context).status)
    assertTrue(InstallationRecovery.removeAfterAuthentication(context))
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, before))
    pairWith(erase = true)
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
  }

  // Commands.

  @Test
  fun `lock and erase work while the database is locked and Signal is unlinked`() {
    pairWith(lock = true, erase = true)
    phone.unlocked = false
    phone.account = null
    phone.actions.clear()
    push(command(RemoteRecoveryProtocol.Action.LOCK))
    push(command(RemoteRecoveryProtocol.Action.ERASE))
    assertEquals(listOf("lock", "erase"), phone.actions)
  }

  @Test
  fun `unreadable admission refuses v2 lock and retry without consuming either`() {
    pairWith(lock = true, erase = true)
    val revision = java.io.File(context.noBackupFilesDir, InstallationRecovery.REVISION_FILE_NAME)
    val paired = revision.readBytes()
    val lock = command(RemoteRecoveryProtocol.Action.LOCK)
    phone.actions.clear()
    revision.writeText("{")
    assertEquals("not_saved", RemoteErase.onCommand(context, lock))
    assertTrue(phone.actions.isEmpty())
    revision.writeBytes(paired)
    assertEquals("locked", RemoteErase.onCommand(context, lock))
    val record = checkNotNull(RemoteEraseRecord.read(context, TestSealer))
    val digest = InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.INSPECT) {
      it.currentRevision(InstallationRecovery.Source.V2)?.recordDigestHex
    }
    assertEquals(RemoteEraseRecord.contentHashHex(record), digest)

    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    val pending = revision.readBytes()
    phone.actions.clear()
    revision.writeText("{")
    assertEquals(RemoteErase.RetryResult.Unresolved("recovery_unavailable"), RemoteErase.retryPendingErase(context))
    assertTrue(phone.actions.isEmpty())
    assertFalse(InstallationRecovery.isEraseInFlight())
    revision.writeBytes(pending)
    phone.eraseWorks = true
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
  }

  @Test
  fun `an older readable record cannot roll back a published lock or pending erase`() {
    pairWith(lock = true, erase = true)
    val file = RemoteEraseRecord.file(context)
    val original = file.readBytes()
    val lock = command(RemoteRecoveryProtocol.Action.LOCK)
    assertEquals("locked", RemoteErase.onCommand(context, lock))
    val latest = file.readBytes()
    phone.actions.clear()
    file.writeBytes(original)
    assertEquals("not_saved", RemoteErase.onCommand(context, lock))
    assertTrue(phone.actions.isEmpty())

    file.writeBytes(latest)
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    val pending = checkNotNull(RemoteEraseRecord.read(context, TestSealer))
    phone.actions.clear()
    assertTrue(RemoteEraseRecord.write(context, pending.copy(clockHighWater = 0), TestSealer))
    assertTrue(RemoteErase.retryPendingErase(context) is RemoteErase.RetryResult.Unresolved)
    assertTrue(phone.actions.isEmpty())
  }

  @Test
  fun `same command acts once even after a restart`() {
    pairWith(lock = true)
    val body = command(RemoteRecoveryProtocol.Action.LOCK)
    assertEquals("locked", RemoteErase.onCommand(context, body))
    assertEquals("replay", RemoteErase.onCommand(context, body))
  }

  @Test
  fun `each permission only allows its own action`() {
    pairWith(lock = true)
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    val lock = command(RemoteRecoveryProtocol.Action.LOCK)
    assertTrue(RemoteErase.setAllowed(context, lock = false, erase = true))
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, lock))
    assertTrue(RemoteErase.setAllowed(context, lock = false, erase = false))
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
  }

  @Test
  fun `another owner key is refused`() {
    pairWith(erase = true)
    val body = command(RemoteRecoveryProtocol.Action.ERASE, seed = ByteArray(32) { 9 })
    assertEquals("invalid_signature", RemoteErase.onCommand(context, body))
  }

  @Test
  fun `unencrypted push is ignored`() {
    pairWith(erase = true)
    phone.actions.clear()
    RemoteErase.onMessage(context, PushMessage(command(RemoteRecoveryProtocol.Action.ERASE), false))
    assertEquals(emptyList<String>(), phone.actions)
  }

  @Test
  fun `erase without a deadline is refused once its push is old`() {
    pairWith(erase = true)
    val body = command(RemoteRecoveryProtocol.Action.ERASE, untilCancelled = true)
    phone.time += RemoteEraseProtocol.FRESH_SECONDS + 61
    assertEquals("expired", RemoteErase.onCommand(context, body))
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, untilCancelled = true)))
  }

  @Test
  fun `turning the clock back does not revive a command`() {
    pairWith(lock = true, erase = true)
    val old = command(RemoteRecoveryProtocol.Action.ERASE, untilCancelled = true)
    phone.time += 24 * 3600
    assertEquals("locked", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
    phone.time -= 24 * 3600
    assertEquals("clock_rollback", RemoteErase.onCommand(context, old))
  }

  @Test
  fun `failed erase locks the app and is tried again when repeated`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    phone.actions.clear()
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    assertEquals(id, RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)
    phone.eraseWorks = true
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    assertEquals(listOf("erase", "lock", "erase"), phone.actions)
  }

  @Test
  fun `refused erase is tried again at start-up only while its push is still fresh`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true))
    phone.actions.clear()

    phone.time += RemoteEraseProtocol.FRESH_SECONDS - 60
    assertEquals(RemoteErase.RetryResult.EraseFailed, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase", "lock"), phone.actions)

    phone.actions.clear()
    phone.time += 120
    assertEquals(RemoteErase.RetryResult.ExpiredCleared, RemoteErase.retryPendingErase(context))
    assertEquals(emptyList<String>(), phone.actions)
    assertNull(RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)
    assertFalse(RemoteEraseReceipt.exists(context))

    // The owner did not cancel, so the computer sends the same erase again.
    phone.eraseWorks = true
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
  }

  @Test
  fun `a verified expired erase permits fresh commands without restarting`() {
    pairWith(lock = true, erase = true)
    phone.eraseWorks = false
    val first = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, first, untilCancelled = true)))
    val original = checkNotNull(phone.pairing)
    assertEquals(RemoteRecoveryStatus.PENDING, loadRemoteRecoverySettings(context).status)
    endpoint("$ENDPOINT-refreshed")
    assertNull(RemoteErase.reconciledPairingForCopy(context))
    assertNull(RemoteErase.offerToSend(context))
    assertFalse(RemoteErase.isOfferStillCurrent(context, original))
    confirm(original)
    assertFalse(checkNotNull(phone.pairing).isConfirmed)
    assertEquals(original.generation, phone.pairing?.generation)
    phone.time += RemoteEraseProtocol.FRESH_SECONDS + 1
    phone.actions.clear()

    assertEquals("locked", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
    assertEquals(first, RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)
    val next = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, next)))
    assertEquals(next, RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)
    assertEquals(listOf("lock", "erase", "lock"), phone.actions)
  }

  @Test
  fun `address received while pending becomes sendable on unlock after verified expiry`() {
    pairWith(erase = true)
    confirm(checkNotNull(phone.pairing))
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    phone.actions.clear()
    endpoint("$ENDPOINT-deferred")
    assertNull(RemoteErase.offerToSend(context))
    assertTrue(phone.actions.isEmpty())
    phone.time = RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil + 1
    RemoteErase.onUnlocked(context)
    assertEquals("$ENDPOINT-deferred", RemoteErase.offerToSend(context)?.endpoint)
    assertEquals(listOf("register", "offer"), phone.actions)
    assertFalse(RemoteEraseReceipt.exists(context))
  }

  @Test
  fun `address received after verified expiry can be offered without executing the erase`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    phone.time = RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil + 1
    phone.actions.clear()
    endpoint("$ENDPOINT-replaced")
    val offer = RemoteErase.offerToSend(context)
    assertEquals("$ENDPOINT-replaced", offer?.endpoint)
    assertTrue(RemoteErase.isOfferStillCurrent(context, checkNotNull(offer)))
    assertEquals(listOf("offer"), phone.actions)
    assertFalse(RemoteEraseReceipt.exists(context))
  }

  @Test
  fun `refused erase can be sent again after a newer one replaced it`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val first = UUID.randomUUID().toString()
    RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, first, untilCancelled = true))
    RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE))
    phone.eraseWorks = true
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, first, untilCancelled = true)))
  }

  private fun interruptPublication(afterCommit: Boolean, restart: Boolean = true, expectWrite: Boolean = true, block: () -> Unit) {
    val original = InstallationRecovery.admission
    var reached = false
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = original.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean {
                reached = true
                if (afterCommit) assertTrue(inner.publishRecovery(revision))
                return false
              }
            },
          )
        }
      },
    )
    try {
      block()
      assertEquals(expectWrite, reached)
    } finally {
      InstallationRecovery.setAdmissionForTest(original)
      if (restart) RemoteErase.resetStateForTest()
    }
  }

  @Test
  fun `first unpublished command on pre-revision pairing recovers only after storage is readable`() {
    checkFirstUnpublishedCommand(restart = true)
  }

  @Test
  fun `first unpublished command recovers while locked without restarting`() {
    checkFirstUnpublishedCommand(restart = false)
  }

  private fun checkFirstUnpublishedCommand(restart: Boolean) {
    pairWith(erase = true)
    val revision = java.io.File(context.noBackupFilesDir, InstallationRecovery.REVISION_FILE_NAME)
    assertTrue(revision.delete())
    val body = command(RemoteRecoveryProtocol.Action.ERASE)
    phone.actions.clear()
    phone.unlocked = false
    interruptPublication(afterCommit = false, restart = restart) {
      assertEquals("not_saved", RemoteErase.onCommand(context, body))
    }
    if (!restart) assertTrue(RemoteErase.needsReconciliation)
    revision.writeText("{")
    assertEquals(RemoteErase.RetryResult.Unresolved("recovery_unavailable"), RemoteErase.retryPendingErase(context))
    assertTrue(RemoteEraseRecord.stagingFile(context).exists())
    assertTrue(RemoteEraseReceipt.stagingFile(context).exists())
    assertTrue(revision.delete())
    assertEquals(RemoteErase.RetryResult.NoPending, RemoteErase.retryPendingErase(context))
    assertFalse(RemoteEraseRecord.stagingFile(context).exists())
    assertFalse(RemoteEraseReceipt.exists(context))
    assertTrue(phone.actions.isEmpty())
    assertEquals("erased", RemoteErase.onCommand(context, body))
    assertFalse(RemoteErase.needsReconciliation)
  }

  @Test
  fun `fresh delivery reconciles an unpublished first command against the existing pairing`() {
    pairWith(erase = true)
    val body = command(RemoteRecoveryProtocol.Action.ERASE)
    phone.unlocked = false
    phone.actions.clear()
    interruptPublication(afterCommit = false, restart = false) {
      assertEquals("not_saved", RemoteErase.onCommand(context, body))
    }
    assertTrue(RemoteErase.needsReconciliation)
    assertTrue(phone.actions.isEmpty())
    assertEquals("erased", RemoteErase.onCommand(context, body))
    assertFalse(RemoteErase.needsReconciliation)
    assertEquals(listOf("erase"), phone.actions)
  }

  @Test
  fun `expiry before publication retains the accepted record and receipt for restart`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id)))
    val saved = RemoteEraseRecord.read(context, TestSealer)!!
    phone.time = saved.pendingEraseUntil + 1
    phone.actions.clear()
    interruptPublication(afterCommit = false) {
      assertEquals(RemoteErase.RetryResult.PersistenceFailed, RemoteErase.retryPendingErase(context))
    }
    assertEquals(id, RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)
    assertTrue(RemoteEraseReceipt.exists(context))
    assertEquals(RemoteErase.RetryResult.ExpiredCleared, RemoteErase.retryPendingErase(context))
    assertFalse(RemoteEraseReceipt.exists(context))
    assertTrue(phone.actions.isEmpty())
  }

  @Test
  fun `published expiry resumes promotion and cleanup at either crash boundary`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    for ((promote, restart) in listOf(false to true, true to true, false to false)) {
      assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
      phone.time = RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil + 1
      phone.actions.clear()
      interruptPublication(afterCommit = true, restart = restart) {
        assertEquals(RemoteErase.RetryResult.PersistenceFailed, RemoteErase.retryPendingErase(context))
      }
      if (promote) assertTrue(RemoteEraseRecord.promoteStaged(context))
      assertTrue(RemoteEraseReceipt.exists(context))
      assertEquals(RemoteErase.RetryResult.NoPending, RemoteErase.retryPendingErase(context))
      assertNull(RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)
      assertFalse(RemoteEraseReceipt.exists(context))
      assertTrue(phone.actions.isEmpty())
    }
    phone.eraseWorks = true
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
  }

  @Test
  fun `repeated retry failures after published expiry still recover without unlock`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    phone.time = RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil + 1
    phone.unlocked = false
    phone.actions.clear()

    // First expiry cleanup publishes the revision, then fails promotion/cleanup, setting Repair.COMMAND.
    interruptPublication(afterCommit = true, restart = false) {
      assertEquals(RemoteErase.RetryResult.PersistenceFailed, RemoteErase.retryPendingErase(context))
    }
    assertTrue(RemoteErase.needsReconciliation)

    // A second retry fails record staging reconciliation transiently (must NOT escalate to Repair.PAIRING).
    RemoteErase.sealer = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun unseal(ciphertext: ByteArray): ByteArray = throw java.io.IOException("transient staging failure")
    }
    assertEquals(RemoteErase.RetryResult.Unresolved("record_staging_failed"), RemoteErase.retryPendingErase(context))
    assertTrue(RemoteErase.needsReconciliation)

    // Promote the committed record, then fail reading the committed record transiently (must NOT escalate to Repair.PAIRING).
    RemoteErase.sealer = TestSealer
    assertTrue(RemoteEraseRecord.promoteStaged(context))
    RemoteErase.sealer = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun unseal(ciphertext: ByteArray): ByteArray = throw java.io.IOException("transient record read failure")
    }
    assertEquals(RemoteErase.RetryResult.Unresolved("record_unreadable"), RemoteErase.retryPendingErase(context))
    assertTrue(RemoteErase.needsReconciliation)

    // Then fail receipt cleanup transiently on a fourth retry.
    RemoteErase.sealer = object : RemoteEraseRecord.Sealer by TestSealer {
      var calls = 0
      override fun unseal(ciphertext: ByteArray): ByteArray {
        calls++
        if (calls == 2) throw java.io.IOException("transient receipt failure")
        return TestSealer.unseal(ciphertext)
      }
    }
    assertEquals(RemoteErase.RetryResult.Unresolved("receipt_unreadable"), RemoteErase.retryPendingErase(context))
    assertTrue(RemoteErase.needsReconciliation)

    // Once storage recovers, retry clears Repair.COMMAND and a fresh command succeeds while locked.
    RemoteErase.sealer = TestSealer
    assertEquals(RemoteErase.RetryResult.NoPending, RemoteErase.retryPendingErase(context))
    assertFalse(RemoteErase.needsReconciliation)
    assertFalse(RemoteEraseReceipt.exists(context))
    phone.eraseWorks = true
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
  }

  @Test
  fun `endpoint refresh after expiry preserves an unreadable staged record`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    phone.time = RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil + 1
    val unreadableStage = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
    RemoteEraseRecord.stagingFile(context).writeBytes(unreadableStage)
    phone.actions.clear()

    endpoint("$ENDPOINT-blocked-by-stage")
    assertTrue(RemoteErase.needsReconciliation)
    assertNull(RemoteErase.offerToSend(context))
    assertTrue(phone.actions.isEmpty())
    assertTrue(RemoteEraseRecord.stagingFile(context).readBytes().contentEquals(unreadableStage))
    assertNotNull(RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)
  }

  @Test
  fun `failed endpoint save during pending erase does not block commands`() {
    pairWith(lock = true, erase = true)
    confirm(checkNotNull(phone.pairing))
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    phone.actions.clear()

    // Failing to persist the new push address during an active pending erase must not poison command authority.
    phone.savePairingWorks = false
    endpoint("$ENDPOINT-save-failed")
    assertFalse(RemoteErase.needsReconciliation)
    assertEquals(ENDPOINT, phone.pairing?.endpoint)

    // A later registration can retry saving the address, and a fresh command still runs while locked after expiry.
    phone.savePairingWorks = true
    endpoint("$ENDPOINT-save-recovered")
    assertEquals("$ENDPOINT-save-recovered", phone.pairing?.endpoint)
    assertFalse(RemoteErase.needsReconciliation)

    phone.time = RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil + 1
    phone.unlocked = false
    assertEquals("locked", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
    phone.unlocked = true
    RemoteErase.onUnlocked(context)
    assertEquals("$ENDPOINT-save-recovered", RemoteErase.offerToSend(context)?.endpoint)
  }

  @Test
  fun `pre-receipt pending work accepts only fresh matching delivery and its new deadline`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    val record = RemoteEraseRecord.read(context, TestSealer)!!
    val longDeadline = phone.time + 100_000
    val legacy = record.copy(
      pendingEraseId = id,
      pendingEraseUntil = longDeadline,
      handled = listOf(RemoteEraseRecord.Handled(id, longDeadline + 60)),
    )
    assertTrue(RemoteEraseRecord.write(context, legacy, TestSealer))
    InstallationRecovery.resetForTest(context)
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Unresolved("revision_not_pending"), RemoteErase.retryPendingErase(context))
    RemoteErase.resetStateForTest()
    assertEquals("reconciliation_required", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    assertTrue(phone.actions.isEmpty())
    interruptPublication(afterCommit = false) {
      assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    }
    assertTrue(RemoteEraseReceipt.stagingFile(context).exists())
    assertEquals(id, RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)
    assertEquals(longDeadline, RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil)
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    assertFalse(RemoteEraseReceipt.stagingFile(context).exists())
    assertEquals(phone.time + RemoteEraseProtocol.FRESH_SECONDS, RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil)
    assertTrue(RemoteEraseReceipt.exists(context))
  }

  @Test
  fun `a different command cannot replace damaged pending evidence before startup retry`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id)))
    val receipt = (RemoteEraseReceipt.readResult(context, TestSealer) as RemoteEraseReceipt.ReadResult.Loaded).receipt
    val record = RemoteEraseRecord.file(context).readBytes()
    val pairing = phone.pairing
    phone.actions.clear()
    val file = RemoteEraseReceipt.file(context)
    for (malformed in listOf(false, true)) {
      if (malformed) {
        file.writeText("damaged")
      } else {
        assertTrue(RemoteEraseReceipt.write(context, receipt.copy(protectedRevision = "another"), TestSealer))
      }
      val evidence = file.readBytes()
      if (malformed) phone.time = receipt.usableUntil + 1
      RemoteErase.resetStateForTest()
      endpoint("$ENDPOINT-refreshed")
      assertTrue(RemoteErase.needsReconciliation)
      assertEquals(pairing, phone.pairing)
      assertNull(RemoteErase.offerToSend(context))
      assertEquals("reconciliation_required", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
      assertTrue(record.contentEquals(RemoteEraseRecord.file(context).readBytes()))
      assertTrue(evidence.contentEquals(file.readBytes()))
      assertTrue(phone.actions.isEmpty())
    }
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id)))
  }

  @Test
  fun `interrupted authenticated removal denies automatic repair until the owner retries`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    phone.actions.clear()
    val before = RemoteEraseRecord.file(context).readBytes()
    interruptPublication(afterCommit = false) { assertFalse(RemoteErase.remove(context)) }
    assertTrue(before.contentEquals(RemoteEraseRecord.file(context).readBytes()))
    assertTrue(RemoteEraseReceipt.exists(context))
    interruptPublication(afterCommit = true) { assertFalse(RemoteErase.remove(context)) }
    assertEquals(RemoteRecoveryStatus.REPAIR_REQUIRED, loadRemoteRecoverySettings(context).status)
    RemoteErase.onUnlocked(context)
    assertEquals(RemoteErase.RetryResult.Unresolved("recovery_unavailable"), RemoteErase.retryPendingErase(context))
    assertTrue(phone.actions.isEmpty())
    assertTrue(RemoteErase.remove(context))
    assertEquals(RemoteRecoveryStatus.NOT_PAIRED, loadRemoteRecoverySettings(context).status)
    assertFalse(RemoteEraseReceipt.exists(context))
    assertEquals(RemoteErase.RetryResult.NoPending, RemoteErase.retryPendingErase(context))
  }

  @Test
  fun `failed removal keeps the pairing so it can be tried again`() {
    pairWith(erase = true)
    val file = RemoteEraseRecord.file(context)
    file.delete()
    assertTrue(java.io.File(file, "blocker").mkdirs())
    assertFalse(RemoteErase.remove(context))
    assertNotNull(RemoteErase.pairing())
    file.deleteRecursively()
    assertTrue(RemoteErase.remove(context))
    assertNull(RemoteErase.pairing())
  }

  @Test
  fun `push distributor is kept while the database is locked`() {
    assertFalse(RemoteErase.needsDistributor())
    phone.unlocked = false
    assertTrue(RemoteErase.needsDistributor())
    every { CollieFlags.remoteRecovery } returns false
    assertFalse(RemoteErase.needsDistributor())
  }

  @Test(timeout = 20_000)
  fun `removing the distributor waits for a command that locks the app`() {
    pairWith(lock = true)
    var removals = 0
    val removal = thread(start = false) { RemoteErase.ifDistributorUnneeded { removals++ } }
    // Locking the app takes the push lock. With the order reversed, both threads would wait here for each other.
    phone.whileLocking = {
      removal.start()
      while (removal.state != Thread.State.BLOCKED) Thread.sleep(1)
      synchronized(UnifiedPushLifecycle.monitor) {}
    }
    assertEquals("locked", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
    removal.join()
    assertEquals("the pairing still needs the distributor", 0, removals)
  }

  @Test
  fun `record that cannot be replaced is reported as not saved`() {
    pairWith(erase = true)
    val file = RemoteEraseRecord.file(context)
    file.delete()
    // A directory with content cannot be replaced by the new file.
    assertTrue(java.io.File(file, "blocker").mkdirs())
    try {
      assertFalse(RemoteEraseRecord.write(context, RemoteEraseRecord.unused(), TestSealer))
    } finally {
      file.deleteRecursively()
    }
  }

  // Pairing.

  @Test
  fun `changing one permission keeps the stored value of the other`() {
    pairWith(lock = true, erase = true)
    assertTrue(RemoteErase.setAllowed(context, erase = false))
    assertTrue(phone.pairing!!.lockAllowed)
    assertTrue(RemoteErase.setAllowed(context, lock = false))
    assertFalse(phone.pairing!!.eraseAllowed)
  }

  @Test
  fun `earlier pairing is removed again at unlock if the first attempt was interrupted`() {
    pairWith(erase = true)
    phone.actions.clear()
    RemoteErase.onUnlocked(context)
    assertFalse("remove-v1" in phone.actions)
    confirm(phone.pairing!!)
    phone.actions.clear()
    RemoteErase.onUnlocked(context)
    assertTrue("remove-v1" in phone.actions)
  }

  @Test
  fun `offer is sent when something is allowed and an address exists, and again until confirmed`() {
    assertEquals(RemoteErase.PairResult.INVALID_KEY, RemoteErase.pair(context, "nonsense"))
    assertEquals(RemoteErase.PairResult.PAIRED, RemoteErase.pair(context, ownerKey))
    endpoint(ENDPOINT)
    assertFalse("offer" in phone.actions)
    RemoteErase.setAllowed(context, lock = false, erase = true)
    assertTrue("offer" in phone.actions)

    val sent = RemoteErase.offerToSend()!!
    assertNotNull(sent.signedOffer())
    RemoteErase.onOfferSent(sent)
    phone.actions.clear()
    RemoteErase.onUnlocked(context)
    assertEquals(listOf("register"), phone.actions)
    phone.time += 13 * 3600
    RemoteErase.onUnlocked(context)
    assertTrue("offer" in phone.actions)

    confirm(sent.copy(pairingSecret = "wrong"))
    assertFalse(phone.pairing!!.isConfirmed)
    confirm(sent)
    assertTrue(phone.pairing!!.isConfirmed)
    assertTrue("remove-v1" in phone.actions)
    assertNull(RemoteErase.offerToSend())
  }

  @Test
  fun `new address keeps commands valid and is offered`() {
    pairWith(erase = true)
    confirm(phone.pairing!!)
    phone.actions.clear()
    endpoint(ENDPOINT)
    assertEquals(emptyList<String>(), phone.actions)
    endpoint("$ENDPOINT-2")
    assertEquals(listOf("offer"), phone.actions)
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
  }

  @Test
  fun `turning off the passphrase turns off remote lock but not remote erase`() {
    pairWith(lock = true, erase = true)
    phone.passphrase = false
    RemoteErase.onUnlocked(context)
    assertFalse(phone.pairing!!.lockAllowed)
    assertTrue(phone.pairing!!.eraseAllowed)
    assertFalse(RemoteErase.setAllowed(context, lock = true, erase = true))
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
  }

  @Test
  fun `relinking keeps the pairing and another account removes it`() {
    pairWith(erase = true)
    val body = command(RemoteRecoveryProtocol.Action.ERASE)
    phone.account = null
    RemoteErase.onUnlocked(context)
    phone.account = ACCOUNT
    RemoteErase.onUnlocked(context)
    assertNotNull(RemoteErase.pairing())
    phone.account = UUID.randomUUID().toString()
    RemoteErase.onUnlocked(context)
    assertNull(phone.pairing)
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, body))
  }

  @Test
  fun `removing stops commands at once and tells the computer when it knew the phone`() {
    pairWith(erase = true)
    val body = command(RemoteRecoveryProtocol.Action.ERASE)
    RemoteErase.onOfferSent(phone.pairing!!)
    assertTrue(RemoteErase.remove(context))
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, body))
    assertNull(RemoteErase.pairing())
    val farewell = RemoteErase.offerToSend()!!
    assertFalse(farewell.lockAllowed || farewell.eraseAllowed)
    RemoteErase.onUnlocked(context)
    assertEquals(RemoteRecoveryStatus.NOT_PAIRED, loadRemoteRecoverySettings(context).status)
    RemoteErase.onOfferSent(farewell)
    assertNull(phone.pairing)
    assertEquals(RemoteRecoveryStatus.NOT_PAIRED, loadRemoteRecoverySettings(context).status)
  }

  @Test
  fun `change interrupted between the two writes never leaves an old permission active`() {
    pairWith(lock = true, erase = true)
    val lock = command(RemoteRecoveryProtocol.Action.LOCK)
    val erase = command(RemoteRecoveryProtocol.Action.ERASE)
    for ((stillLock, body) in listOf(true to erase, false to lock, false to erase)) {
      // The database was saved, the record was not.
      phone.pairing = phone.pairing!!.withPermissions(stillLock, false)
      RemoteErase.onUnlocked(context)
      assertEquals("installation_mismatch", RemoteErase.onCommand(context, body))
    }
    phone.pairing = null
    RemoteErase.onUnlocked(context)
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, lock))
  }

  @Test
  fun `pairing survives storage and hides its secrets in logs`() {
    pairWith(lock = true, erase = true)
    val pairing = phone.pairing!!
    assertEquals(pairing, RemoteErasePairing.parse(pairing.serialize()))
    assertFalse(pairing.toString().contains(pairing.pairingSecret))
    assertNotEquals(pairing.pairingSecret, pairing.withPermissions(lock = true, erase = true).pairingSecret)
    assertArrayEquals(pairing.digest(RemoteRecoveryProtocol.Action.LOCK), pairing.digest(RemoteRecoveryProtocol.Action.LOCK))
  }

  @Test
  fun `seal failure on initial and repeated erase fails closed without erasing or locking`() {
    pairWith(erase = true)
    phone.eraseWorks = true
    val failSeal = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun seal(plaintext: ByteArray): ByteArray = throw java.io.IOException("seal failed")
    }
    RemoteErase.sealer = failSeal
    phone.actions.clear()

    val id = UUID.randomUUID().toString()
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    assertEquals(emptyList<String>(), phone.actions)
    assertTrue(RemoteErase.needsReconciliation)

    // Reconcile on unlock, seed a real pending erase, then inject seal failure on the repeated erase delivery.
    RemoteErase.sealer = TestSealer
    RemoteErase.onUnlocked(context)
    assertFalse(RemoteErase.needsReconciliation)
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    phone.actions.clear()
    phone.eraseWorks = true
    RemoteErase.sealer = failSeal
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    assertEquals(emptyList<String>(), phone.actions)
  }

  @Test
  fun `failed permission publication suppresses offers, offerToSend, and late endpoint callbacks`() {
    assertEquals(RemoteErase.PairResult.PAIRED, RemoteErase.pair(context, ownerKey))
    endpoint(ENDPOINT)
    phone.actions.clear()

    val failSeal = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun seal(plaintext: ByteArray): ByteArray = throw java.io.IOException("seal failed")
    }
    RemoteErase.sealer = failSeal
    assertFalse(RemoteErase.setAllowed(context, lock = false, erase = true))
    assertEquals(emptyList<String>(), phone.actions)
    assertNull(RemoteErase.offerToSend(context))

    endpoint("$ENDPOINT-late")
    assertEquals(emptyList<String>(), phone.actions)
    assertNull(RemoteErase.reconciledPairingForCopy(context))

    RemoteErase.sealer = TestSealer
    phone.unlocked = false
    assertEquals(RemoteErase.RetryResult.NoPending, RemoteErase.retryPendingErase(context))
    assertTrue(RemoteErase.needsReconciliation)
    assertTrue(phone.actions.isEmpty())
  }

  @Test
  fun `unreadable legacy pending record survives automatic repair when sealing still works`() {
    pairWith(erase = true)
    val pairing = phone.pairing
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    assertTrue(RemoteEraseReceipt.clear(context))
    InstallationRecovery.resetForTest(context)
    val original = RemoteEraseRecord.file(context).readBytes()
    phone.actions.clear()
    RemoteErase.sealer = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun unseal(sealed: ByteArray): ByteArray = throw java.io.IOException()
    }
    RemoteErase.onUnlocked(context)
    assertTrue(original.contentEquals(RemoteEraseRecord.file(context).readBytes()))
    assertEquals(pairing, phone.pairing)
    assertTrue(phone.actions.isEmpty())
    assertTrue(RemoteErase.needsReconciliation)
  }

  @Test
  fun `unlock with an unchanged pairing does not republish the verified revision`() {
    pairWith(erase = true)
    phone.actions.clear()
    interruptPublication(afterCommit = false, restart = false, expectWrite = false) {
      RemoteErase.onUnlocked(context)
    }
    assertFalse(RemoteErase.needsReconciliation)
    assertEquals(listOf("register", "offer"), phone.actions)
  }

  @Test
  fun `failed unused-record write, repair, and forget fail closed without stale publication`() {
    val failSeal = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun seal(plaintext: ByteArray): ByteArray = throw java.io.IOException("seal failed")
    }

    // Unused-record write failure flags needsReconciliation.
    RemoteErase.sealer = failSeal
    RemoteErase.onUnlocked(context)
    assertTrue(RemoteErase.needsReconciliation)

    // Recover and pair, then corrupt record and fail repair during onUnlocked.
    RemoteErase.sealer = TestSealer
    RemoteErase.onUnlocked(context)
    assertFalse(RemoteErase.needsReconciliation)
    pairWith(erase = true)
    confirm(phone.pairing!!)
    val original = RemoteEraseRecord.file(context).readBytes()
    RemoteEraseRecord.file(context).writeBytes(byteArrayOf(1, 2, 3))
    phone.actions.clear()
    RemoteErase.sealer = failSeal
    RemoteErase.onUnlocked(context)
    assertTrue(RemoteErase.needsReconciliation)
    assertEquals(emptyList<String>(), phone.actions)

    // Account change fails closed when encrypted pairing save fails during forget.
    RemoteEraseRecord.file(context).writeBytes(original)
    RemoteErase.sealer = TestSealer
    RemoteErase.onUnlocked(context)
    assertFalse(RemoteErase.needsReconciliation)
    phone.savePairingWorks = false
    assertFalse(InstallationRecovery.onAccountChanging(context, null, UUID.randomUUID().toString()))
    assertTrue(RemoteErase.needsReconciliation)
    assertNotNull(phone.pairing)
  }

  @Test
  fun `retry rejects missing receipt, missing replay membership, changed commitment, clock rollback, and failed cleanup`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    assertTrue(RemoteEraseReceipt.exists(context))
    phone.actions.clear()

    // 1. Missing receipt (legacy pending record without verification receipt) -> Unresolved.
    assertTrue(RemoteEraseReceipt.clear(context))
    val missingReceipt = RemoteErase.retryPendingErase(context)
    assertTrue(missingReceipt is RemoteErase.RetryResult.Unresolved)
    assertEquals(emptyList<String>(), phone.actions)

    // Re-accept to restore receipt, then remove replay membership from record.
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    phone.actions.clear()
    val savedRec = RemoteEraseRecord.read(context, TestSealer)!!
    assertTrue(RemoteEraseRecord.write(context, savedRec.copy(handled = emptyList()), TestSealer))
    val missingReplay = RemoteErase.retryPendingErase(context)
    assertTrue(missingReplay is RemoteErase.RetryResult.Unresolved)
    assertEquals(emptyList<String>(), phone.actions)

    // Restore valid record, then change commitment digest -> Unresolved.
    assertTrue(RemoteEraseRecord.write(context, savedRec.copy(eraseDigest = RemoteEraseRecord.randomDigest()), TestSealer))
    val mismatch = RemoteErase.retryPendingErase(context)
    assertTrue(mismatch is RemoteErase.RetryResult.Unresolved)
    assertEquals(emptyList<String>(), phone.actions)

    // Restore valid record, then change active protected revision -> Unresolved.
    assertTrue(RemoteEraseRecord.write(context, savedRec, TestSealer))
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = block(
          object : InstallationRecovery.Transaction {
            override val revisionsReadable: Boolean = true
            override val legacyPairingAllowed: Boolean = true
            override fun currentRevision(source: InstallationRecovery.Source): InstallationRecovery.ProtectedRevision =
              InstallationRecovery.ProtectedRevision(source, "v2:different-revision", InstallationRecovery.RecoveryStatus.PENDING, pendingRef = id)
            override fun authorizesCommand(source: InstallationRecovery.Source, expected: InstallationRecovery.ProtectedRevision?) = true
            override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean = true
          },
        )
      },
    )
    assertEquals(RemoteErase.RetryResult.Unresolved("revision_mismatch"), RemoteErase.retryPendingErase(context))
    assertEquals(emptyList<String>(), phone.actions)
    // Simulate restart back to durable SingleInstallationAdmission (reloads persisted revision from disk).
    InstallationRecovery.setAdmissionForTest(null)
    // Re-accept to clear needsReconciliation before clock/expiry checks.
    RemoteErase.resetStateForTest()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    phone.actions.clear()

    // Restore valid record, then roll back clock -> Unresolved (must not clear as expired).
    assertTrue(RemoteEraseRecord.write(context, savedRec, TestSealer))
    phone.time = savedRec.clockHighWater - RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS - 10
    val rollback = RemoteErase.retryPendingErase(context)
    assertEquals(RemoteErase.RetryResult.Unresolved("clock_rollback"), rollback)
    assertEquals(id, RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)

    // Expire deadline, then fail cleanup write -> PersistenceFailed.
    phone.time = savedRec.pendingEraseUntil + 10
    val failSeal = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun seal(plaintext: ByteArray): ByteArray = throw java.io.IOException("disk full")
    }
    RemoteErase.sealer = failSeal
    assertEquals(RemoteErase.RetryResult.PersistenceFailed, RemoteErase.retryPendingErase(context))
    assertTrue(RemoteErase.needsReconciliation)
  }

  @Test
  fun `replay saturation of all 32 entries fails closed and preserves pending membership`() {
    pairWith(lock = true, erase = true)
    phone.eraseWorks = false
    // Fill the replay list through the normal publication path so the pending receipt
    // and revision still authenticate the complete record.
    repeat(RemoteEraseRecord.MAX_HANDLED - 1) {
      assertEquals("locked", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
    }
    val pendingId = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, pendingId, untilCancelled = true)))
    assertEquals(RemoteEraseRecord.MAX_HANDLED, RemoteEraseRecord.read(context, TestSealer)!!.handled.size)

    // All 32 entries are live: new lock command must fail closed without evicting pendingId.
    assertEquals("replay_capacity", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
    val after = RemoteEraseRecord.read(context, TestSealer)!!
    assertTrue(after.handled.any { it.commandId == pendingId })

    // Repeating the pending erase itself refreshes retention without failing capacity.
    phone.eraseWorks = true
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, pendingId, untilCancelled = true)))
  }

  @Test
  fun `record plaintext stays 865 bytes and rejects malformed unused slots, negative timestamps, and duplicates`() {
    val encoded = RemoteEraseRecord.unused().encode()
    assertEquals(865, RemoteEraseRecord.SIZE)
    assertEquals(865, encoded.size)
    assertEquals(RemoteEraseRecord.ReadResult.Loaded::class.java, RemoteEraseRecord.readResult(context, TestSealer).let {
      RemoteEraseRecord.write(context, RemoteEraseRecord.unused(), TestSealer)
      RemoteEraseRecord.readResult(context, TestSealer)
    }::class.java)

    // Negative highWater -> rejected as Unreadable.
    val badHighWater = encoded.copyOf()
    java.nio.ByteBuffer.wrap(badHighWater, 1 + 64, 8).putLong(-1L)
    RemoteEraseRecord.file(context).writeBytes(TestSealer.seal(badHighWater))
    assertEquals(RemoteEraseRecord.ReadResult.Unreadable, RemoteEraseRecord.readResult(context, TestSealer))

    // Malformed unused slot (zero UUID with non-zero timestamp) -> rejected as Unreadable.
    val badUnused = encoded.copyOf()
    java.nio.ByteBuffer.wrap(badUnused, 1 + 64 + 8 + 24 + 16, 8).putLong(12345L)
    RemoteEraseRecord.file(context).writeBytes(TestSealer.seal(badUnused))
    assertEquals(RemoteEraseRecord.ReadResult.Unreadable, RemoteEraseRecord.readResult(context, TestSealer))

    // Duplicate replay IDs -> rejected as Unreadable.
    val dupId = UUID.randomUUID().toString()
    val dupRec = RemoteEraseRecord.unused().copy(
      handled = listOf(RemoteEraseRecord.Handled(dupId, 100L), RemoteEraseRecord.Handled(dupId, 200L)),
    )
    RemoteEraseRecord.file(context).writeBytes(TestSealer.seal(dupRec.encode()))
    assertEquals(RemoteEraseRecord.ReadResult.Unreadable, RemoteEraseRecord.readResult(context, TestSealer))
  }

  @Test
  fun `v2 startup retry survives process restart and unrelated v1 writes without reaccepting`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    // Unrelated v1 write updates V1 revision only, leaving V2 revision intact.
    val v1Sealer = object : RemoteRecoveryStore.Sealer {
      override fun seal(plaintext: ByteArray): String = "v1:" + Base64.getEncoder().encodeToString(plaintext)
      override fun unseal(serialized: String): ByteArray = Base64.getDecoder().decode(serialized.removePrefix("v1:"))
    }
    assertTrue(RemoteRecoveryStore.pairControllerKey(context, ownerKey, "Laptop", sealer = v1Sealer) is RemoteRecoveryStore.MutationResult.Updated)

    // Simulate process restart: fresh SingleInstallationAdmission with empty RAM, disk files intact.
    InstallationRecovery.setAdmissionForTest(null)
    phone.actions.clear()
    phone.eraseWorks = true
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
  }

  @Test
  fun `failed replacement record write preserves previously committed v2 receipt and pending authority`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val firstId = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, firstId, untilCancelled = true)))

    // Block replacing collie-aux-state on the second erase command while receipt staging succeeds.
    val secondId = UUID.randomUUID().toString()
    var sealCalls = 0
    val failOnRecordWrite = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun seal(plaintext: ByteArray): ByteArray {
        sealCalls++
        // First seal call stages the replacement receipt; second seal call writes collie-aux-state.
        if (sealCalls == 2) throw java.io.IOException("record write failed")
        return TestSealer.seal(plaintext)
      }
    }
    RemoteErase.sealer = failOnRecordWrite
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, secondId, untilCancelled = true)))

    // Previous committed receipt and pending record for firstId must still be valid and retryable.
    RemoteErase.sealer = TestSealer
    assertFalse(RemoteEraseReceipt.stagingFile(context).exists())
    assertEquals(firstId, RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
  }


  @Test
  fun `permission changes and fresh commands fence properly around pending erase and reconciliation`() {
    pairWith(lock = true, erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    // Permission changes and passphrase disable must be fenced while pending erase exists.
    assertFalse(RemoteErase.setAllowed(context, lock = false))
    assertFalse(RemoteErase.onPassphraseDisabled(context))

    // Reconcile-authority-only never enqueues offers or registers push (safe before AppDependencies init).
    phone.actions.clear()
    RemoteErase.reconcileAuthorityOnly(context)
    assertEquals(emptyList<String>(), phone.actions)

    // When needsReconciliation is true, fresh command handling fails closed and isOfferStillCurrent is false.
    RemoteErase.sealer = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun seal(plaintext: ByteArray): ByteArray = throw java.io.IOException("disk full")
    }
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    assertTrue(RemoteErase.needsReconciliation)
    RemoteErase.sealer = TestSealer
    assertEquals("reconciliation_required", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
    assertFalse(RemoteErase.isOfferStillCurrent(context, phone.pairing!!))
  }

  @Test
  fun `erase releases recovery monitors before invoking platform clear and claims single-flight lock`() {
    pairWith(erase = true)
    var heldLifecycleMonitor = true
    var executionClaimed = false
    RemoteErase.host = object : RemoteErase.Host by phone {
      override fun eraseApp(context: Context): Boolean {
        heldLifecycleMonitor = Thread.holdsLock(UnifiedPushLifecycle.monitor)
        executionClaimed = InstallationRecovery.isEraseInFlight()
        return true
      }
    }
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    assertFalse("UnifiedPushLifecycle.monitor must not be held during OS clear", heldLifecycleMonitor)
    assertTrue("Installation-wide execution claim must be held during OS clear", executionClaimed)
    assertFalse("Execution claim must be released after OS clear returns", InstallationRecovery.isEraseInFlight())
  }

  @Test
  fun `failed revision publication does not authorize v2 startup retry after restart`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    // Reject revision publication while record and receipt writes succeed.
    val originalAdmission = InstallationRecovery.admission
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = originalAdmission.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean = false
            },
          )
        }
      },
    )
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    // Simulate process restart with real durable admission: rollback restored non-pending state so retry does nothing.
    InstallationRecovery.setAdmissionForTest(null)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.NoPending, RemoteErase.retryPendingErase(context))
    assertEquals(emptyList<String>(), phone.actions)

    // Also simulate a crash after writing the pending record before revision publication (no rollback):
    // the old PAIRED revision must still refuse to authorize startup retry.
    val loaded = (RemoteEraseRecord.readResult(context, TestSealer) as RemoteEraseRecord.ReadResult.Loaded).record
    val until = phone.time + 3600
    assertTrue(
      RemoteEraseRecord.write(
        context,
        loaded.copy(
          pendingEraseId = id,
          pendingEraseUntil = until,
          handled = listOf(RemoteEraseRecord.Handled(id, until + 600)),
        ),
        TestSealer,
      ),
    )
    assertEquals(RemoteErase.RetryResult.Unresolved("revision_not_pending"), RemoteErase.retryPendingErase(context))
    assertEquals(emptyList<String>(), phone.actions)
  }

  @Test
  fun `crashed extended-deadline staging preserves original valid committed v2 receipt`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    // Advance time so a repeated erase stages an extended usableUntil, then fail writing collie-aux-state.
    phone.time += 600
    var sealCount = 0
    RemoteErase.sealer = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun seal(plaintext: ByteArray): ByteArray {
        sealCount++
        if (sealCount == 2) throw java.io.IOException("simulated crash after staging extended receipt")
        return TestSealer.seal(plaintext)
      }
    }
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    // Also simulate a crash leaving the extended staging file still on disk before discard.
    RemoteErase.sealer = TestSealer
    val committedReceipt = (RemoteEraseReceipt.readResult(context, TestSealer, id) as RemoteEraseReceipt.ReadResult.Loaded).receipt
    assertTrue(RemoteEraseReceipt.stage(context, committedReceipt.copy(usableUntil = committedReceipt.usableUntil + 600), TestSealer))

    // Restart retry must NOT promote the mismatched extended staging receipt; it must keep and use the original valid one.
    InstallationRecovery.setAdmissionForTest(null)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
  }


  @Test
  fun `same-deadline staged receipt with unpublished revision does not overwrite valid committed receipt`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    val committedReceipt = (RemoteEraseReceipt.readResult(context, TestSealer, id) as RemoteEraseReceipt.ReadResult.Loaded).receipt
    // Simulate a crash after staging a repeated same-deadline receipt with a fresh unpublished revision UUID.
    assertTrue(
      RemoteEraseReceipt.stage(
        context,
        committedReceipt.copy(protectedRevision = "v2:pending:$id:${committedReceipt.usableUntil}:unpublished"),
        TestSealer,
      ),
    )

    // Restart retry must reject/discard the unpublished staging receipt and keep the original committed one valid.
    InstallationRecovery.setAdmissionForTest(null)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)

    // Also verify failed publishRecovery during a repeated erase AFTER extending the deadline
    // preserves the previous record and committed receipt together so startup retry still succeeds.
    phone.eraseWorks = false
    phone.time += 600
    val originalAdmission = InstallationRecovery.admission
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = originalAdmission.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean = false
            },
          )
        }
      },
    )
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    InstallationRecovery.setAdmissionForTest(null)
    val recordAfterFailure = (RemoteEraseRecord.readResult(context, TestSealer) as RemoteEraseRecord.ReadResult.Loaded).record
    assertEquals(committedReceipt.usableUntil, recordAfterFailure.pendingEraseUntil)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
  }


  @Test
  fun `repeated erase promotes previously published staged receipt before reusing staging`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    // Simulate a previous promotion failure: move the committed receipt back to staging so staging holds the only valid copy.
    val committedFile = RemoteEraseReceipt.file(context)
    val stagingFile = RemoteEraseReceipt.stagingFile(context)
    assertTrue(committedFile.renameTo(stagingFile))
    assertFalse(committedFile.exists())
    assertTrue(stagingFile.exists())

    // Repeated erase fails publishRecovery: original published staged receipt must be promoted first and survive rollback.
    phone.time += 600
    val originalAdmission = InstallationRecovery.admission
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = originalAdmission.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean = false
            },
          )
        }
      },
    )
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    InstallationRecovery.setAdmissionForTest(null)
    assertTrue(committedFile.exists())

    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
    assertFalse(stagingFile.exists())
  }


  @Test
  fun `transient unseal failure on published staged receipt refuses reuse and preserves receipt for retry`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    // Move committed receipt back to staging so staging holds the only valid copy.
    val committedFile = RemoteEraseReceipt.file(context)
    val stagingFile = RemoteEraseReceipt.stagingFile(context)
    assertTrue(committedFile.renameTo(stagingFile))
    assertFalse(committedFile.exists())
    assertTrue(stagingFile.exists())

    // Fail only the second unseal call (first reads RemoteEraseRecord, second reads staged receipt).
    var unsealCount = 0
    RemoteErase.sealer = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun unseal(ciphertext: ByteArray): ByteArray {
        unsealCount++
        if (unsealCount == 2) throw java.io.IOException("transient keystore unseal failure")
        return TestSealer.unseal(ciphertext)
      }
    }
    phone.time += 600
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    assertTrue(stagingFile.exists())

    // Restore working sealer: staged receipt is intact and startup retry promotes and executes it.
    RemoteErase.sealer = TestSealer
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
  }

  @Test
  fun `transient unseal failure during retry preserves both old committed and published staged receipts`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val firstId = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, firstId, untilCancelled = true)))
    val oldCommittedBytes = RemoteEraseReceipt.file(context).readBytes()

    // Publish a replacement erase, then simulate a crash right after publish before promoteStaged:
    // staging holds the active replacement receipt while committed still holds the older receipt.
    phone.time += 600
    val secondId = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, secondId, untilCancelled = true)))
    val committedFile = RemoteEraseReceipt.file(context)
    val stagingFile = RemoteEraseReceipt.stagingFile(context)
    assertTrue(committedFile.renameTo(stagingFile))
    committedFile.writeBytes(oldCommittedBytes)
    assertTrue(committedFile.exists())
    assertTrue(stagingFile.exists())

    // Fail the second unseal call (first reads RemoteEraseRecord, second reads staged receipt).
    var unsealCount = 0
    RemoteErase.sealer = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun unseal(ciphertext: ByteArray): ByteArray {
        unsealCount++
        if (unsealCount == 2) throw java.io.IOException("transient keystore unseal failure")
        return TestSealer.unseal(ciphertext)
      }
    }
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Unresolved("receipt_unreadable"), RemoteErase.retryPendingErase(context))
    assertEquals(emptyList<String>(), phone.actions)
    assertTrue(committedFile.exists())
    assertTrue(stagingFile.exists())

    // Restore working sealer: retry promotes the preserved active staged receipt and executes the erase.
    RemoteErase.sealer = TestSealer
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
  }

  @Test
  fun `crash between staging extended erase and revision publication preserves original retry`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    val originalRecord = (RemoteEraseRecord.readResult(context, TestSealer) as RemoteEraseRecord.ReadResult.Loaded).record
    val originalReceipt = (RemoteEraseReceipt.readResult(context, TestSealer, id) as RemoteEraseReceipt.ReadResult.Loaded).receipt

    // Simulate process death after staging BOTH extended record and extended receipt, BEFORE publishRecovery runs:
    // committed files and published revision still hold original t1, while staging files hold t2.
    val extendedUntil = originalRecord.pendingEraseUntil + 600
    assertTrue(RemoteEraseRecord.stage(context, originalRecord.copy(pendingEraseUntil = extendedUntil), TestSealer))
    assertTrue(
      RemoteEraseReceipt.stage(
        context,
        originalReceipt.copy(usableUntil = extendedUntil, protectedRevision = "v2:pending:$id:$extendedUntil:unpublished"),
        TestSealer,
      ),
    )

    // Restart retry must discard the unpublished staged files and execute the original committed erase before t1.
    InstallationRecovery.setAdmissionForTest(null)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
    assertFalse(RemoteEraseRecord.stagingFile(context).exists())
    assertFalse(RemoteEraseReceipt.stagingFile(context).exists())
  }

  @Test
  fun `crash after publication before promoting staged record and receipt promotes both on startup retry`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val firstId = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, firstId, untilCancelled = true)))
    val oldRecordBytes = RemoteEraseRecord.file(context).readBytes()
    val oldReceiptBytes = RemoteEraseReceipt.file(context).readBytes()

    // Publish a replacement erase, then simulate a crash right after publishRecovery before EITHER staging file promoted.
    phone.time += 600
    val secondId = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, secondId, untilCancelled = true)))
    assertTrue(RemoteEraseRecord.file(context).renameTo(RemoteEraseRecord.stagingFile(context)))
    RemoteEraseRecord.file(context).writeBytes(oldRecordBytes)
    assertTrue(RemoteEraseReceipt.file(context).renameTo(RemoteEraseReceipt.stagingFile(context)))
    RemoteEraseReceipt.file(context).writeBytes(oldReceiptBytes)

    InstallationRecovery.setAdmissionForTest(null)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
    assertFalse(RemoteEraseRecord.stagingFile(context).exists())
    assertFalse(RemoteEraseReceipt.stagingFile(context).exists())
    val promoted = (RemoteEraseRecord.readResult(context, TestSealer) as RemoteEraseRecord.ReadResult.Loaded).record
    assertEquals(secondId, promoted.pendingEraseId)
  }

  @Test
  fun `crash after staging first erase before publication recovers pairing on unlock`() {
    pairWith(erase = true)
    val pairedRecord = (RemoteEraseRecord.readResult(context, TestSealer) as RemoteEraseRecord.ReadResult.Loaded).record
    val cmdId = UUID.randomUUID().toString()
    val until = phone.time + 3600

    // Simulate process death right after staging first erase's record and receipt, before publishRecovery.
    val stagedRecord = pairedRecord.copy(
      pendingEraseId = cmdId,
      pendingEraseUntil = until,
      handled = listOf(RemoteEraseRecord.Handled(cmdId, until + 600)),
    )
    assertTrue(RemoteEraseRecord.stage(context, stagedRecord, TestSealer))
    val stagedReceipt = RemoteEraseReceipt(
      version = RemoteEraseReceipt.VERSION,
      commitmentHex = RemoteEraseReceipt.encodeHex(stagedRecord.digest(RemoteRecoveryProtocol.Action.ERASE)),
      product = RemoteRecoveryProtocol.expectedProduct(),
      installationId = phone.pairing!!.installationId,
      enrollmentGeneration = phone.pairing!!.generation,
      commandId = cmdId,
      action = RemoteRecoveryProtocol.Action.ERASE,
      deliveryMode = RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT,
      controllerPublicKey = ownerKey,
      commandFrame = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(96) { 0x42 }),
      usableUntil = until,
      protectedRevision = "v2:pending:$cmdId:$until:unpublished",
    )
    assertTrue(RemoteEraseReceipt.stage(context, stagedReceipt, TestSealer))

    // Unlock reconciliation discards the uncommitted staging files and restores normal pairing operation.
    RemoteErase.onUnlocked(context)
    assertFalse(RemoteErase.needsReconciliation)
    assertFalse(RemoteEraseRecord.stagingFile(context).exists())
    assertFalse(RemoteEraseReceipt.stagingFile(context).exists())
    assertNotNull(RemoteErase.offerToSend(context))
  }

  @Test
  fun `successful retry validation clears reconciliation flag so replacement erase can proceed`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val firstId = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, firstId, untilCancelled = true)))

    // Transient unreadable receipt sets needsReconciliation = true.
    var unsealCount = 0
    RemoteErase.sealer = object : RemoteEraseRecord.Sealer by TestSealer {
      override fun unseal(ciphertext: ByteArray): ByteArray {
        unsealCount++
        if (unsealCount == 2) throw java.io.IOException("transient keystore failure")
        return TestSealer.unseal(ciphertext)
      }
    }
    assertEquals(RemoteErase.RetryResult.Unresolved("receipt_unreadable"), RemoteErase.retryPendingErase(context))
    assertTrue(RemoteErase.needsReconciliation)

    // Subsequent retry validates cleanly (even though Android still refuses the erase) and clears needsReconciliation.
    RemoteErase.sealer = TestSealer
    assertEquals(RemoteErase.RetryResult.EraseFailed, RemoteErase.retryPendingErase(context))
    assertFalse(RemoteErase.needsReconciliation)

    // A replacement authenticated erase must now be accepted instead of failing with reconciliation_required.
    phone.time += 600
    phone.eraseWorks = true
    phone.actions.clear()
    val secondId = UUID.randomUUID().toString()
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, secondId, untilCancelled = true)))
    assertEquals(listOf("erase"), phone.actions)
  }

  @Test
  fun `endpoint update with both permissions disabled keeps offer deliverable`() {
    pairWith(erase = true)
    RemoteErase.onOfferSent(RemoteErase.offerToSend(context)!!)
    assertTrue(RemoteErase.setAllowed(context, erase = false))
    phone.actions.clear()

    val newEndpoint = "https://push.example/new-endpoint"
    endpoint(newEndpoint)
    assertFalse(RemoteErase.needsReconciliation)
    assertTrue(phone.actions.contains("offer"))
    val offer = RemoteErase.offerToSend(context)
    assertNotNull(offer)
    assertEquals(newEndpoint, offer!!.endpoint)
    assertTrue(RemoteErase.isOfferStillCurrent(context, offer))
  }

  @Test
  fun `uncertain revision publication that committed on disk preserves staging and succeeds on retry`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val firstId = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, firstId, untilCancelled = true)))

    // Replacement erase: revision publication writes to disk (commits) but reports false (e.g. verification read error).
    phone.time += 600
    val secondId = UUID.randomUUID().toString()
    val originalAdmission = InstallationRecovery.admission
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = originalAdmission.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean {
                assertTrue(inner.publishRecovery(revision))
                return false
              }
            },
          )
        }
      },
    )
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, secondId, untilCancelled = true)))
    // Staging files must remain preserved until reconciliation against the readable revision.
    assertTrue(RemoteEraseRecord.stagingFile(context).exists())
    assertTrue(RemoteEraseReceipt.stagingFile(context).exists())

    InstallationRecovery.setAdmissionForTest(null)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
    assertFalse(RemoteEraseRecord.stagingFile(context).exists())
    assertFalse(RemoteEraseReceipt.stagingFile(context).exists())
    val promoted = (RemoteEraseRecord.readResult(context, TestSealer) as RemoteEraseRecord.ReadResult.Loaded).record
    assertEquals(secondId, promoted.pendingEraseId)
  }

  @Test
  fun `transient unreadable revision refuses staged receipt reuse and preserves receipt for recovery`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val id = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))

    // Simulate crash between record promotion and receipt promotion: only staged receipt exists.
    val committedReceipt = RemoteEraseReceipt.file(context)
    val stagedReceipt = RemoteEraseReceipt.stagingFile(context)
    assertTrue(committedReceipt.renameTo(stagedReceipt))
    assertFalse(committedReceipt.exists())
    assertTrue(stagedReceipt.exists())

    // Simulate transient unreadable revision state (currentRevision returns null, publishRecovery returns false).
    val revFile = java.io.File(context.noBackupFilesDir, InstallationRecovery.REVISION_FILE_NAME)
    val savedRevBytes = revFile.readBytes()
    revFile.writeBytes("{transient-corrupt".toByteArray())

    phone.time += 600
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
    assertTrue(stagedReceipt.exists())

    // Restore readable revision state: preserved staged receipt promotes and executes cleanly on retry.
    revFile.writeBytes(savedRevBytes)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
  }

  @Test
  fun `legacy pending revision without recordDigestHex recovers after failed replacement publication`() {
    pairWith(erase = true)
    phone.eraseWorks = false
    val firstId = UUID.randomUUID().toString()
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, firstId, untilCancelled = true)))

    // Rewrite the stored revision to a legacy format with record_digest_hex = null.
    val committedReceipt = (RemoteEraseReceipt.readResult(context, TestSealer, firstId) as RemoteEraseReceipt.ReadResult.Loaded).receipt
    assertTrue(
      InstallationRecovery.admission.transact(context, InstallationRecovery.Operation.RECONCILE) { tx ->
        tx.publishRecovery(
          InstallationRecovery.ProtectedRevision(
            source = InstallationRecovery.Source.V2,
            id = committedReceipt.protectedRevision!!,
            status = InstallationRecovery.RecoveryStatus.PENDING,
            pendingRef = firstId,
            recordDigestHex = null,
          ),
        )
      },
    )

    // Replacement erase stages both files and fails publication without committing.
    phone.time += 600
    val secondId = UUID.randomUUID().toString()
    val originalAdmission = InstallationRecovery.admission
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = originalAdmission.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean = false
            },
          )
        }
      },
    )
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, secondId, untilCancelled = true)))
    assertTrue(RemoteEraseRecord.stagingFile(context).exists())

    // Restart retry must discard the uncommitted replacement staging and execute the original legacy erase.
    InstallationRecovery.setAdmissionForTest(null)
    phone.eraseWorks = true
    phone.actions.clear()
    assertEquals(RemoteErase.RetryResult.Erased, RemoteErase.retryPendingErase(context))
    assertEquals(listOf("erase"), phone.actions)
    assertFalse(RemoteEraseRecord.stagingFile(context).exists())
    assertFalse(RemoteEraseReceipt.stagingFile(context).exists())
  }

  @Test
  fun `interrupted permission grant before revision write recovers on unlock by rotating generation`() {
    pairWith(lock = true, erase = false)
    val originalAdmission = InstallationRecovery.admission
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = originalAdmission.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean = false
            },
          )
        }
      },
    )

    // Granting erase saves the updated pairing and record, then fails before publishing the revision.
    assertFalse(RemoteErase.setAllowed(context, lock = true, erase = true))
    assertTrue(RemoteErase.needsReconciliation)
    val interruptedGeneration = phone.pairing!!.generation
    val staleErase = command(RemoteRecoveryProtocol.Action.ERASE)

    // Restore normal admission and simulate restart: unlock reconciliation must rotate generation and recover.
    RemoteErase.resetStateForTest()
    InstallationRecovery.setAdmissionForTest(null)
    phone.actions.clear()
    RemoteErase.onUnlocked(context)

    assertFalse(RemoteErase.needsReconciliation)
    assertTrue(phone.pairing!!.eraseAllowed)
    assertTrue(phone.pairing!!.generation > interruptedGeneration)
    assertNotNull(RemoteErase.offerToSend(context))
    assertEquals(InstallationRecovery.RecoveryStatus.PAIRED, InstallationRecovery.inspect(context, v2Sealer = TestSealer).status)
    // Commands signed for the interrupted generation must be rejected, while commands for the rotated generation succeed.
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, staleErase))
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
  }

  @Test
  fun `interrupted automatic repair of missing record before revision write recovers on unlock`() {
    pairWith(erase = true)
    assertTrue(RemoteEraseRecord.file(context).delete())

    val originalAdmission = InstallationRecovery.admission
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = originalAdmission.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean = false
            },
          )
        }
      },
    )

    // First unlock writes the rotated pairing and replacement record, then fails before publishing the revision.
    RemoteErase.onUnlocked(context)
    assertTrue(RemoteErase.needsReconciliation)
    val interruptedGeneration = phone.pairing!!.generation
    val staleErase = command(RemoteRecoveryProtocol.Action.ERASE)

    // Next unlock after restart must recover by rotating generation again instead of staying stuck in REPAIR_REQUIRED.
    RemoteErase.resetStateForTest()
    InstallationRecovery.setAdmissionForTest(null)
    phone.actions.clear()
    RemoteErase.onUnlocked(context)

    assertFalse(RemoteErase.needsReconciliation)
    assertTrue(phone.pairing!!.eraseAllowed)
    assertTrue(phone.pairing!!.generation > interruptedGeneration)
    assertNotNull(RemoteErase.offerToSend(context))
    assertEquals(InstallationRecovery.RecoveryStatus.PAIRED, InstallationRecovery.inspect(context, v2Sealer = TestSealer).status)
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, staleErase))
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
  }

  @Test
  fun `interrupted revocation with rolled-back record does not restore revoked permission on unlock`() {
    pairWith(lock = false, erase = true)
    val stalePairing = checkNotNull(phone.pairing)
    val staleRecordBytes = RemoteEraseRecord.file(context).readBytes()
    val staleErase = command(RemoteRecoveryProtocol.Action.ERASE)

    // Publish the revocation revision, then fail saving the encrypted pairing so the older pairing remains on disk.
    phone.savePairingWorks = false
    assertFalse(RemoteErase.setAllowed(context, erase = false))
    assertTrue(RemoteErase.needsReconciliation)

    // Roll back the sealed record so the stale pairing and stale record still match each other,
    // while the published revision holds the newer revocation generation and digest.
    RemoteEraseRecord.file(context).writeBytes(staleRecordBytes)

    // Unlock must refuse automatic repair rather than rotating and republishing the revoked erase permission.
    RemoteErase.resetStateForTest()
    InstallationRecovery.setAdmissionForTest(null)
    phone.savePairingWorks = true
    phone.actions.clear()
    RemoteErase.onUnlocked(context)

    assertTrue(RemoteErase.needsReconciliation)
    assertEquals(stalePairing, phone.pairing)
    assertNull(RemoteErase.offerToSend(context))
    assertTrue(phone.actions.isEmpty())
    assertEquals("not_saved", RemoteErase.onCommand(context, staleErase))
    assertTrue(RemoteErase.remove(context))
  }

  @Test
  fun `passphrase loss on unlock does not let stale pairing overwrite newer erase revocation`() {
    pairWith(lock = true, erase = true)
    val stalePairing = checkNotNull(phone.pairing)
    val staleRecordBytes = RemoteEraseRecord.file(context).readBytes()
    val staleErase = command(RemoteRecoveryProtocol.Action.ERASE)

    // Publish the erase revocation revision, then fail saving the encrypted pairing so lock+erase remains stale.
    phone.savePairingWorks = false
    assertFalse(RemoteErase.setAllowed(context, erase = false))
    assertTrue(RemoteErase.needsReconciliation)
    val publishedRevAfterRevoke = InstallationRecovery.inspect(context, v2Sealer = TestSealer)
    val revokedRecordBytes = RemoteEraseRecord.file(context).readBytes()
    RemoteEraseRecord.file(context).writeBytes(staleRecordBytes)

    // Unlock without a passphrase: setAllowedLocked(lock = false) must refuse before writing either store.
    RemoteErase.resetStateForTest()
    InstallationRecovery.setAdmissionForTest(null)
    phone.savePairingWorks = true
    phone.passphrase = false
    phone.actions.clear()
    RemoteErase.onUnlocked(context)

    assertTrue(RemoteErase.needsReconciliation)
    assertEquals(stalePairing, phone.pairing)
    assertTrue(RemoteEraseRecord.file(context).readBytes().contentEquals(staleRecordBytes))
    assertEquals(publishedRevAfterRevoke.status, InstallationRecovery.inspect(context, v2Sealer = TestSealer).status)
    assertFalse(revokedRecordBytes.contentEquals(staleRecordBytes))
    assertNull(RemoteErase.offerToSend(context))
    assertEquals("not_saved", RemoteErase.onCommand(context, staleErase))
    assertTrue(RemoteErase.remove(context))
  }

  @Test
  fun `expired pending revision blocks unlock repair when pairing and record rolled back before revocation`() {
    pairWith(lock = true, erase = true)
    val stalePairing = checkNotNull(phone.pairing)
    val staleRecordBytes = RemoteEraseRecord.file(context).readBytes()

    // Revoke lock, accept an erase on the newer generation, and clear it after expiry so a v2:pending: PAIRED revision survives.
    assertTrue(RemoteErase.setAllowed(context, lock = false))
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    phone.time = RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil + 1
    assertEquals(RemoteErase.RetryResult.ExpiredCleared, RemoteErase.retryPendingErase(context))
    assertFalse(RemoteEraseReceipt.exists(context))

    // Roll back both the encrypted pairing and sealed record to the pre-revocation lock+erase state.
    phone.pairing = stalePairing
    RemoteEraseRecord.file(context).writeBytes(staleRecordBytes)

    // Unlock must refuse automatic repair because the expired revision digest does not match the rolled-back record.
    RemoteErase.resetStateForTest()
    InstallationRecovery.setAdmissionForTest(null)
    phone.actions.clear()
    RemoteErase.onUnlocked(context)

    assertTrue(RemoteErase.needsReconciliation)
    assertEquals(stalePairing, phone.pairing)
    assertNull(RemoteErase.offerToSend(context))
    assertTrue(phone.actions.isEmpty())
    assertEquals("not_saved", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
    assertTrue(RemoteErase.remove(context))
  }

  @Test
  fun `interrupted grant after verified expiry recovers on unlock`() {
    pairWith(lock = false, erase = true)
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    phone.time = RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil + 1
    assertEquals(RemoteErase.RetryResult.ExpiredCleared, RemoteErase.retryPendingErase(context))
    assertFalse(RemoteEraseReceipt.exists(context))

    // Fail the second publishRecovery (the updated grant) after anchoring the current pairing revision.
    val originalAdmission = InstallationRecovery.admission
    var publishCount = 0
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = originalAdmission.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean {
                publishCount++
                return if (publishCount == 2) false else inner.publishRecovery(revision)
              }
            },
          )
        }
      },
    )
    assertFalse(RemoteErase.setAllowed(context, lock = true))
    assertEquals(2, publishCount)
    assertTrue(RemoteErase.needsReconciliation)
    val interruptedGeneration = checkNotNull(phone.pairing).generation
    val staleLock = command(RemoteRecoveryProtocol.Action.LOCK)

    // After restart, unlock rotates generation cleanly instead of leaving recovery fenced.
    RemoteErase.resetStateForTest()
    InstallationRecovery.setAdmissionForTest(null)
    phone.actions.clear()
    RemoteErase.onUnlocked(context)

    assertFalse(RemoteErase.needsReconciliation)
    assertTrue(checkNotNull(phone.pairing).lockAllowed)
    assertTrue(checkNotNull(phone.pairing).generation > interruptedGeneration)
    assertNotNull(RemoteErase.offerToSend(context))
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, staleLock))
    assertEquals("locked", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.LOCK)))
  }

  @Test
  fun `interrupted revocation after verified expiry stays fenced on unlock`() {
    pairWith(lock = false, erase = true)
    val stalePairing = checkNotNull(phone.pairing)
    phone.eraseWorks = false
    assertEquals("erase_failed", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    phone.time = RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseUntil + 1
    assertEquals(RemoteErase.RetryResult.ExpiredCleared, RemoteErase.retryPendingErase(context))
    assertFalse(RemoteEraseReceipt.exists(context))

    // Revoke erase: record is replaced with revoked digests, then revision publication fails.
    val originalAdmission = InstallationRecovery.admission
    var publishAttempts = 0
    InstallationRecovery.setAdmissionForTest(
      object : InstallationRecovery.InstallationAdmission {
        override fun <T> transact(
          context: Context,
          operation: InstallationRecovery.Operation,
          block: (InstallationRecovery.Transaction) -> T,
        ): T = originalAdmission.transact(context, operation) { inner ->
          block(
            object : InstallationRecovery.Transaction by inner {
              override fun publishRecovery(revision: InstallationRecovery.ProtectedRevision): Boolean {
                publishAttempts++
                return false
              }
            },
          )
        }
      },
    )
    assertFalse(RemoteErase.setAllowed(context, erase = false))
    assertEquals(1, publishAttempts)
    assertTrue(RemoteErase.needsReconciliation)
    assertEquals(stalePairing, phone.pairing)

    // Unlock must stay fenced rather than republishing the revoked erase permission.
    RemoteErase.resetStateForTest()
    InstallationRecovery.setAdmissionForTest(null)
    phone.actions.clear()
    RemoteErase.onUnlocked(context)

    assertTrue(RemoteErase.needsReconciliation)
    assertEquals(stalePairing, phone.pairing)
    assertNull(RemoteErase.offerToSend(context))
    assertTrue(phone.actions.isEmpty())
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE)))
    assertTrue(RemoteErase.remove(context))
  }

  @Test
  fun `revoking v2 erase invalidates locked-phone record before encrypted pairing save`() {
    pairWith(erase = true)
    val oldErase = command(RemoteRecoveryProtocol.Action.ERASE)
    // Fail the encrypted DB pairing save when disabling erase: the locked-phone record must ALREADY be invalidated.
    phone.savePairingWorks = false
    assertFalse(RemoteErase.setAllowed(context, erase = false))
    assertTrue(RemoteErase.needsReconciliation)

    // Simulate restart before unlock reconciliation: old erase commitment must already be rejected on disk.
    RemoteErase.resetStateForTest()
    InstallationRecovery.setAdmissionForTest(null)
    phone.unlocked = false
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, oldErase))
  }

  private fun pairWith(lock: Boolean = false, erase: Boolean = false) {
    assertEquals(RemoteErase.PairResult.PAIRED, RemoteErase.pair(context, ownerKey))
    endpoint(ENDPOINT)
    assertTrue(RemoteErase.setAllowed(context, lock, erase))
  }

  private fun endpoint(url: String) {
    val keys = vectors["offer"]
    RemoteErase.onNewEndpoint(context, PushEndpoint(url, PublicKeySet(keys["p256dh"].asText(), keys["auth"].asText()), false))
  }

  private fun push(body: ByteArray) = RemoteErase.onMessage(context, PushMessage(body, true))

  private fun confirm(pairing: RemoteErasePairing) = push(
    mapper.writeValueAsBytes(
      mapOf(
        "protocol" to RemoteEraseProtocol.PROTOCOL,
        "confirmed_generation" to pairing.generation,
        "confirmed_sequence" to pairing.sequence,
        "pairing_secret" to pairing.pairingSecret,
      ),
    ),
  )

  private fun command(
    action: RemoteRecoveryProtocol.Action,
    id: String = UUID.randomUUID().toString(),
    untilCancelled: Boolean = false,
    seed: ByteArray = ownerSeed,
  ): ByteArray {
    val pairing = phone.pairing!!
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
        "command" to RemoteRecoveryProtocol.encodeCanonicalBase64Url(transcript + RemoteRecoveryProtocol.signEd25519WithSeed(seed, transcript)),
        "controller_public_key" to pairing.controllerPublicKey,
        "pairing_secret" to pairing.pairingSecret,
        "sent_at" to phone.time,
      ),
    )
  }

  private fun vectorDigest(action: RemoteRecoveryProtocol.Action): ByteArray {
    val v = vectors["offer"]
    return RemoteEraseProtocol.commitment(
      Base64.getUrlDecoder().decode(v["pairing_secret"].asText()), action, v["product"].asText(), v["installation_id"].asText(),
      v["generation"].asLong(), Base64.getUrlDecoder().decode(v["controller_public_key"].asText()),
    )
  }

  private fun verifyVector(delivery: JsonNode, now: Long) = RemoteEraseProtocol.verify(mapper.writeValueAsBytes(delivery), ::vectorDigest, now)

  private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

  private companion object {
    const val ACCOUNT = "aaaaaaaa-bbbb-1ccc-8ddd-eeeeeeeeeeee"
    const val ENDPOINT = "https://push.example.org/up/synthetic"
  }
}
