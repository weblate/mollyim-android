package im.molly.unifiedpush.components.settings.app.notifications

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import im.molly.unifiedpush.enrollment.CompactPairingOffer
import im.molly.unifiedpush.enrollment.PairingTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MollySocketQrScanRepositoryTest {
  private val mapper = ObjectMapper()
  private val vector = mapper.readTree(
    checkNotNull(javaClass.getResourceAsStream("/colliesocket-pairing-v1/fixtures/sealed-vectors.json")).use { it.readBytes() },
  )[0]
  private val offerJson = vector["offer"].toString()
  private val now = 1_799_999_999L

  @Test
  fun `valid bare, transport v1, and transport v2 offers return Success`() {
    val v1 = """{"collie_pairing_transport":1,"submit_url":"http://192.168.1.42:18099/pairing/v1/submit","offer":$offerJson}"""
    val v2Pair = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"q-_9Zz0aB1cD2eF3gH4iJw==","offer":$offerJson}"""
    val receiverOffer = mapper.readTree(offerJson).deepCopy<ObjectNode>().put("intent", "add_receiver")
    val v2Receiver = """{"collie_pairing_transport":2,"bridge_device_id":2,"signal_bridge_submit":true,"offer":$receiverOffer}"""

    for (payload in listOf(offerJson, v1, v2Pair, v2Receiver)) {
      val result = MollySocketQrScanRepository.parsePairingOffer(payload, nowSeconds = now, allowExpiredForRouting = false)
      assertTrue("Expected Success for valid payload", result is QrScanResult.Success)
      assertEquals(payload, (result as QrScanResult.Success).data)
    }
  }

  @Test
  fun `expired offer returns ExpiredPairingOffer when expiry is enforced`() {
    val v2 = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"q-_9Zz0aB1cD2eF3gH4iJw==","offer":$offerJson}"""

    assertEquals(
      QrScanResult.ExpiredPairingOffer,
      MollySocketQrScanRepository.parsePairingOffer(v2, nowSeconds = now + 1, allowExpiredForRouting = false),
    )
    assertTrue(
      MollySocketQrScanRepository.parsePairingOffer(v2, nowSeconds = now + 1, allowExpiredForRouting = true) is QrScanResult.Success,
    )
  }

  @Test
  fun `truncated, malformed, oversized, and BOM-prefixed JSON return InvalidData`() {
    val truncated = offerJson.dropLast(12)
    val malformed = "{not json}"
    val trailing = "$offerJson{}"
    val bom = "\uFEFF$offerJson"
    val oversized = """{"pad":"${"a".repeat(5000)}"}"""

    for (invalid in listOf(truncated, malformed, trailing, bom, oversized)) {
      assertEquals(
        QrScanResult.InvalidData,
        MollySocketQrScanRepository.parsePairingOffer(invalid, nowSeconds = now, allowExpiredForRouting = false),
      )
    }
  }

  @Test
  fun `unsafe submit url returns InvalidPairingDestination`() {
    val unsafe = """{"collie_pairing_transport":1,"submit_url":"http://8.8.8.8/pairing/v1/submit","offer":$offerJson}"""
    assertEquals(
      QrScanResult.InvalidPairingDestination,
      MollySocketQrScanRepository.parsePairingOffer(unsafe, nowSeconds = now, allowExpiredForRouting = false),
    )
  }

  @Test
  fun `compact collie-pair-2 offer decodes to normalized transport v2 json and enforces expiry`() {
    val v2 = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"q-_9Zz0aB1cD2eF3gH4iJw==","offer":$offerJson}"""
    val compact = CompactPairingOffer.encodeFromScan(PairingTransport.parse(v2, now))

    val ok = MollySocketQrScanRepository.parsePairingOffer(compact, nowSeconds = now, allowExpiredForRouting = false)
    assertTrue(ok is QrScanResult.Success)
    assertEquals(
      PairingTransport.parse(v2, now),
      PairingTransport.parse((ok as QrScanResult.Success).data, now),
    )
    assertEquals(
      QrScanResult.ExpiredPairingOffer,
      MollySocketQrScanRepository.parsePairingOffer(compact, nowSeconds = now + 1, allowExpiredForRouting = false),
    )
  }

  @Test
  fun `remote control scan accepts only a public key`() {
    val key = "iojj3XQJ8ZX9UtstPLpdcspnCb8dlBIb83SIAbQPb1w"
    assertEquals(key, (MollySocketQrScanRepository.lookupRemoteControlKey(" $key\n").blockingGet() as QrScanResult.Success).data)
    for (other in listOf("", "https://example.org", key.dropLast(1), """{"pairing_version":1}""")) {
      assertEquals(QrScanResult.InvalidData, MollySocketQrScanRepository.lookupRemoteControlKey(other).blockingGet())
    }
  }

  @Test
  fun `transport v3 and compact collie-pair-3 offers decode cleanly and reject invalid tags`() {
    val receiverOffer = mapper.readTree(offerJson).deepCopy<ObjectNode>().put("intent", "add_receiver")
    val tag = "2syt7TY6fhvqjNQC3i-gcQ"
    val v3Receiver = """{"collie_pairing_transport":3,"bridge_device_id":2,"signal_bridge_submit":true,"account_tag":"$tag","offer":$receiverOffer}"""
    val v3Pair = """{"collie_pairing_transport":3,"signal_provisioning_uuid":"q-_9Zz0aB1cD2eF3gH4iJw==","offer":$offerJson}"""

    for (payload in listOf(v3Receiver, v3Pair)) {
      val ok = MollySocketQrScanRepository.parsePairingOffer(payload, nowSeconds = now, allowExpiredForRouting = false)
      assertTrue("Expected Success for transport v3 payload", ok is QrScanResult.Success)
      assertEquals(payload, (ok as QrScanResult.Success).data)
    }

    val compactV3 = CompactPairingOffer.encodeFromScan(PairingTransport.parse(v3Receiver, now))
    assertTrue(compactV3.startsWith(CompactPairingOffer.PREFIX_V3))
    val okCompact = MollySocketQrScanRepository.parsePairingOffer(compactV3, nowSeconds = now, allowExpiredForRouting = false)
    assertTrue(okCompact is QrScanResult.Success)
    assertEquals(
      PairingTransport.parse(v3Receiver, now),
      PairingTransport.parse((okCompact as QrScanResult.Success).data, now),
    )
    assertEquals(
      QrScanResult.ExpiredPairingOffer,
      MollySocketQrScanRepository.parsePairingOffer(compactV3, nowSeconds = now + 1, allowExpiredForRouting = false),
    )

    val missingTag = """{"collie_pairing_transport":3,"bridge_device_id":2,"signal_bridge_submit":true,"offer":$receiverOffer}"""
    val truncatedCompactV3 = compactV3.dropLast(4)
    for (invalid in listOf(missingTag, truncatedCompactV3)) {
      assertEquals(
        QrScanResult.InvalidData,
        MollySocketQrScanRepository.parsePairingOffer(invalid, nowSeconds = now, allowExpiredForRouting = false),
      )
    }
  }
}
