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
import org.signal.core.util.logging.Log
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
    var whileLocking = {}
    val actions = mutableListOf<String>()
    override var pairing: RemoteErasePairing? = null

    override fun now() = time
    override fun isUnlocked() = unlocked
    override fun accountId() = account
    override fun isPassphraseReady(context: Context) = passphrase
    override fun register(context: Context): Boolean = true.also { actions += "register" }
    override fun unregister(context: Context) { actions += "unregister" }
    override fun sendOffer() { actions += "offer" }
    override fun lockApp(context: Context) { actions += "lock"; whileLocking() }
    override fun eraseApp(context: Context): Boolean = eraseWorks.also { actions += "erase" }
    override fun removeOldVersion(context: Context) { actions += "remove-v1" }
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
    RemoteErase.host = phone
    RemoteErase.sealer = TestSealer
  }

  @After
  fun tearDown() = unmockkObject(CollieFlags)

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
  fun `damaged record refuses commands and is renewed at the next unlock`() {
    pairWith(erase = true)
    val before = command(RemoteRecoveryProtocol.Action.ERASE)
    RemoteEraseRecord.file(context).writeBytes(byteArrayOf(1, 2, 3))
    assertEquals("record_unavailable", RemoteErase.onCommand(context, before))
    RemoteErase.onUnlocked(context)
    assertEquals("installation_mismatch", RemoteErase.onCommand(context, before))
    assertFalse(phone.pairing!!.isConfirmed)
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
    RemoteErase.retryPendingErase(context)
    assertEquals(listOf("erase", "lock"), phone.actions)

    phone.actions.clear()
    phone.time += 120
    RemoteErase.retryPendingErase(context)
    assertEquals(emptyList<String>(), phone.actions)
    assertNull(RemoteEraseRecord.read(context, TestSealer)!!.pendingEraseId)

    // The owner did not cancel, so the computer sends the same erase again.
    phone.eraseWorks = true
    assertEquals("erased", RemoteErase.onCommand(context, command(RemoteRecoveryProtocol.Action.ERASE, id, untilCancelled = true)))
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
    RemoteErase.onOfferSent(farewell)
    assertNull(phone.pairing)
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
