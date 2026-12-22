package im.molly.unifiedpush.enrollment

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CompactPairingOfferTest {
  private val mapper = ObjectMapper()
  private val vector = mapper.readTree(
    checkNotNull(javaClass.getResourceAsStream("/colliesocket-pairing-v1/fixtures/sealed-vectors.json")).use { it.readBytes() },
  )[0]
  private val baseOffer: ObjectNode = vector["offer"].deepCopy()
  private val now = 1_799_999_999L
  private val prov = "q-_9Zz0aB1cD2eF3gH4iJw=="

  @Test
  fun `round-trips pair_bridge with and without optional urls and shrinks payload`() {
    val withUrls = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"$prov","submit_url":"https://relay.example.com/pairing/v1/submit","offer":$baseOffer}"""
    val scanWithUrls = PairingTransport.parse(withUrls, now)
    val compactWithUrls = CompactPairingOffer.encodeFromScan(scanWithUrls)

    assertTrue(compactWithUrls.startsWith(CompactPairingOffer.PREFIX))
    assertTrue("Expected compact offer (${compactWithUrls.length}) to be shorter than JSON (${withUrls.length})", compactWithUrls.length < withUrls.length)
    assertEquals(scanWithUrls, PairingTransport.parse(CompactPairingOffer.decodeToTransportJson(compactWithUrls), now))

    val minimalOffer = baseOffer.deepCopy().apply { remove("provider_origin") }
    val minimal = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"$prov","offer":$minimalOffer}"""
    val scanMinimal = PairingTransport.parse(minimal, now)
    val compactMinimal = CompactPairingOffer.encodeFromScan(scanMinimal)
    assertEquals(scanMinimal, PairingTransport.parse(CompactPairingOffer.decodeToTransportJson(compactMinimal), now))
  }

  @Test
  fun `round-trips add_receiver`() {
    val receiverOffer = baseOffer.deepCopy().put("intent", "add_receiver")
    val json = """{"collie_pairing_transport":2,"bridge_device_id":2,"signal_bridge_submit":true,"offer":$receiverOffer}"""
    val scan = PairingTransport.parse(json, now)
    val compact = CompactPairingOffer.encodeFromScan(scan)

    assertEquals(scan, PairingTransport.parse(CompactPairingOffer.decodeToTransportJson(compact), now))
  }

  @Test
  fun `rejects wrong version, reserved flags, add_receiver submit url, padding, trailing bytes, and bad prefix`() {
    val json = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"$prov","offer":$baseOffer}"""
    val compact = CompactPairingOffer.encodeFromScan(PairingTransport.parse(json, now))
    val raw = Base64.getUrlDecoder().decode(compact.removePrefix(CompactPairingOffer.PREFIX))
    val enc = Base64.getUrlEncoder().withoutPadding()

    fun assertInvalid(candidate: String) {
      assertThrows(EnrollmentFile.Invalid::class.java) { CompactPairingOffer.decodeToTransportJson(candidate) }
    }

    assertInvalid("collie-pair-1:" + enc.encodeToString(raw))
    assertInvalid("$compact=")
    assertInvalid(CompactPairingOffer.PREFIX + enc.encodeToString(raw + byteArrayOf(0)))
    assertInvalid(CompactPairingOffer.PREFIX + enc.encodeToString(raw.copyOf(raw.size - 1)))
    assertInvalid(CompactPairingOffer.PREFIX + enc.encodeToString(raw.clone().apply { this[0] = 1 }))
    assertInvalid(CompactPairingOffer.PREFIX + enc.encodeToString(raw.clone().apply { this[1] = 0x08 }))
    assertInvalid(CompactPairingOffer.PREFIX + enc.encodeToString(raw.clone().apply { this[1] = 0x05 }))
    assertInvalid("\uFEFF$compact")
  }

  @Test
  fun `round-trips collie-pair-3 add_receiver and decodes collie-pair-3 pair_bridge`() {
    val receiverOffer = baseOffer.deepCopy().put("intent", "add_receiver")
    val tag = "2syt7TY6fhvqjNQC3i-gcQ"
    val json = """{"collie_pairing_transport":3,"bridge_device_id":2,"signal_bridge_submit":true,"account_tag":"$tag","offer":$receiverOffer}"""
    val scan = PairingTransport.parse(json, now)
    val compact = CompactPairingOffer.encodeFromScan(scan)

    assertTrue(compact.startsWith(CompactPairingOffer.PREFIX_V3))
    assertTrue(CompactPairingOffer.isCompactOffer(compact))
    val decodedJson = CompactPairingOffer.decodeToTransportJson(compact)
    assertEquals(scan, PairingTransport.parse(decodedJson, now))

    // Construct a collie-pair-3 pair_bridge payload (version byte 3, no account_tag bytes).
    val pairV2Json = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"$prov","offer":$baseOffer}"""
    val pairV2Bytes = Base64.getUrlDecoder().decode(
      CompactPairingOffer.encodeFromScan(PairingTransport.parse(pairV2Json, now)).removePrefix(CompactPairingOffer.PREFIX),
    )
    val enc = Base64.getUrlEncoder().withoutPadding()
    val pairV3Compact = CompactPairingOffer.PREFIX_V3 + enc.encodeToString(pairV2Bytes.clone().apply { this[0] = 3 })
    assertTrue(CompactPairingOffer.isCompactOffer(pairV3Compact))
    val parsedPairV3 = PairingTransport.parse(CompactPairingOffer.decodeToTransportJson(pairV3Compact), now)
    assertEquals(prov, parsedPairV3.signalProvisioningAddress)
    assertEquals(null, parsedPairV3.accountTag)

    // Legacy collie-pair-2 remains collie-pair-2 when accountTag is null.
    val legacyReceiver = """{"collie_pairing_transport":2,"bridge_device_id":2,"signal_bridge_submit":true,"offer":$receiverOffer}"""
    assertTrue(CompactPairingOffer.encodeFromScan(PairingTransport.parse(legacyReceiver, now)).startsWith(CompactPairingOffer.PREFIX))
  }

  @Test
  fun `rejects collie-pair-3 truncated account_tag and prefix version mismatches`() {
    val receiverOffer = baseOffer.deepCopy().put("intent", "add_receiver")
    val tag = "2syt7TY6fhvqjNQC3i-gcQ"
    val json = """{"collie_pairing_transport":3,"bridge_device_id":2,"signal_bridge_submit":true,"account_tag":"$tag","offer":$receiverOffer}"""
    val compactV3 = CompactPairingOffer.encodeFromScan(PairingTransport.parse(json, now))
    val rawV3 = Base64.getUrlDecoder().decode(compactV3.removePrefix(CompactPairingOffer.PREFIX_V3))
    val enc = Base64.getUrlEncoder().withoutPadding()

    val legacyV2Json = """{"collie_pairing_transport":2,"bridge_device_id":2,"signal_bridge_submit":true,"offer":$receiverOffer}"""
    val compactV2 = CompactPairingOffer.encodeFromScan(PairingTransport.parse(legacyV2Json, now))
    val rawV2 = Base64.getUrlDecoder().decode(compactV2.removePrefix(CompactPairingOffer.PREFIX))

    fun assertInvalid(candidate: String) {
      assertThrows(EnrollmentFile.Invalid::class.java) { CompactPairingOffer.decodeToTransportJson(candidate) }
    }

    // Prefix/version mismatches: collie-pair-2 with version byte 3, collie-pair-3 with version byte 2.
    assertInvalid(CompactPairingOffer.PREFIX + enc.encodeToString(rawV3))
    assertInvalid(CompactPairingOffer.PREFIX_V3 + enc.encodeToString(rawV2))
    assertInvalid(CompactPairingOffer.PREFIX + enc.encodeToString(rawV2.clone().apply { this[0] = 3 }))
    assertInvalid(CompactPairingOffer.PREFIX_V3 + enc.encodeToString(rawV3.clone().apply { this[0] = 2 }))

    // Truncated account_tag / trailing bytes in collie-pair-3.
    assertInvalid(CompactPairingOffer.PREFIX_V3 + enc.encodeToString(rawV3.copyOf(rawV3.size - 1)))
    assertInvalid(CompactPairingOffer.PREFIX_V3 + enc.encodeToString(rawV3.copyOf(rawV3.size - 16)))
    assertInvalid(CompactPairingOffer.PREFIX_V3 + enc.encodeToString(rawV3 + byteArrayOf(0)))
  }
}
