package im.molly.unifiedpush.enrollment

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import okhttp3.HttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Base64

class PairingSignalTransportTest {
  private val vector = ObjectMapper().readTree(
    checkNotNull(javaClass.getResourceAsStream("/colliesocket-pairing-v1/fixtures/sealed-vectors.json")).use { it.readBytes() },
  )[0]
  private val offerJson = vector["offer"].toString()
  private val receiverOfferJson = ObjectMapper().readTree(offerJson).deepCopy<ObjectNode>().put("intent", "add_receiver").toString()
  private val now = 1_799_999_999L
  private val accountId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
  // The example address in colliesocket's Signal pairing transport interface.
  private val address = "q-_9Zz0aB1cD2eF3gH4iJw=="
  private val request = """{"pairing_version":1,"ciphertext":"sealed"}"""

  private val bridgeScan = PairingTransport.parse(
    """{"collie_pairing_transport":2,"signal_provisioning_uuid":"$address","offer":$offerJson}""", now,
  )
  private val receiverScan = PairingTransport.parse(
    """{"collie_pairing_transport":2,"bridge_device_id":2,"signal_bridge_submit":true,"offer":$receiverOfferJson}""", now,
  )

  private class FakeNetwork(
    private val status: Int = 204,
    private val putFailure: Exception? = null,
    private val sendFailure: Exception? = null,
  ) : PairingSignalTransport.Network {
    val puts = mutableListOf<Pair<String, String>>()
    val sends = mutableListOf<Triple<String, Pair<Int, Int>, ByteArray>>()

    override fun putProvisioningMessage(path: String, body: String): Int {
      puts += path to body
      putFailure?.let { throw it }
      return status
    }

    override fun sendToOwnDevice(accountId: String, localDeviceId: Int, bridgeDeviceId: Int, frame: ByteArray) {
      sends += Triple(accountId, localDeviceId to bridgeDeviceId, frame)
      sendFailure?.let { throw it }
    }
  }

  @Test
  fun `frame is the pinned prefix followed by the exact request bytes`() {
    val prefix = "COLLIESOCKET-PAIR".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 1)
    assertArrayEquals(prefix, PairingSignalTransport.FRAME_PREFIX)
    assertEquals(19, PairingSignalTransport.FRAME_PREFIX.size)
    assertArrayEquals(prefix + request.toByteArray(Charsets.UTF_8), PairingSignalTransport.frame(request))
    val nonAscii = """{"label":"Bürø"}"""
    assertArrayEquals(prefix + nonAscii.toByteArray(Charsets.UTF_8), PairingSignalTransport.frame(nonAscii))
  }

  @Test
  fun `frame enforces both the request limit and the total frame limit`() {
    assertEquals(11_264, PairingSignalTransport.MAX_REQUEST_BYTES)
    assertEquals(11_283, PairingSignalTransport.MAX_FRAME_BYTES)
    // The largest pairing/v1 request fits: 19 prefix bytes plus 11,264 request bytes.
    assertEquals(11_283, PairingSignalTransport.frame("x".repeat(11_264))?.size)
    assertNull(PairingSignalTransport.frame("x".repeat(11_265)))
    assertNull(PairingSignalTransport.frame(""))
    // A multi-byte character counts by its UTF-8 bytes.
    assertEquals(11_283, PairingSignalTransport.frame("é".repeat(5_632))?.size)
    assertNull(PairingSignalTransport.frame("é".repeat(5_632) + "x"))
  }

  @Test
  fun `pair bridge puts the base64 request to the url encoded provisioning address and awaits the push`() {
    for (status in listOf(200, 204)) {
      val network = FakeNetwork(status = status)
      assertEquals(PairingTransport.Result.AwaitingPush, PairingSignalTransport.deliver(bridgeScan, request, accountId, 1, network))
      val (path, body) = network.puts.single()
      // Only `=` needs percent-encoding in the address alphabet.
      assertEquals("/v1/provisioning/q-_9Zz0aB1cD2eF3gH4iJw%3D%3D", path)
      assertArrayEquals(request.toByteArray(Charsets.UTF_8), Base64.getDecoder().decode(body))
      // Standard padded base64, as Signal decodes the provisioning message body.
      assertEquals(Base64.getEncoder().encodeToString(request.toByteArray(Charsets.UTF_8)), body)
      assertTrue(network.sends.isEmpty())
    }
    for (other in listOf("0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e", "a", "Z".repeat(64))) {
      val network = FakeNetwork()
      assertEquals(PairingTransport.Result.AwaitingPush, PairingSignalTransport.deliver(bridgeScan.copy(signalProvisioningAddress = other), request, accountId, 1, network))
      assertEquals("/v1/provisioning/$other", network.puts.single().first)
    }
    val largest = FakeNetwork()
    val largestRequest = "x".repeat(PairingSignalTransport.MAX_REQUEST_BYTES)
    assertEquals(PairingTransport.Result.AwaitingPush, PairingSignalTransport.deliver(bridgeScan, largestRequest, accountId, 1, largest))
    assertEquals(largestRequest, String(Base64.getDecoder().decode(largest.puts.single().second), Charsets.UTF_8))
  }

  @Test
  fun `pair bridge failures fall back offline`() {
    for (status in listOf(201, 400, 401, 403, 404, 409, 410, 413, 429, 500, 503)) {
      assertEquals(status.toString(), PairingTransport.Result.Offline, PairingSignalTransport.deliver(bridgeScan, request, accountId, 1, FakeNetwork(status = status)))
    }
    for (failure in listOf(IOException("offline"), IllegalStateException("socket"), RuntimeException("unexpected"))) {
      assertEquals(PairingTransport.Result.Offline, PairingSignalTransport.deliver(bridgeScan, request, accountId, 1, FakeNetwork(putFailure = failure)))
    }
    val oversized = FakeNetwork()
    assertEquals(PairingTransport.Result.Offline, PairingSignalTransport.deliver(bridgeScan, "x".repeat(PairingSignalTransport.MAX_REQUEST_BYTES + 1), accountId, 1, oversized))
    assertTrue(oversized.puts.isEmpty())
    for (unsafeAddress in listOf("../messages", "", "+/8AAQIDBAUGBwgJCgsMDQ==", "a%3D", "a b", "a.b", "Z".repeat(65))) {
      val unsafe = FakeNetwork()
      assertEquals(unsafeAddress, PairingTransport.Result.Offline, PairingSignalTransport.deliver(bridgeScan.copy(signalProvisioningAddress = unsafeAddress), request, accountId, 1, unsafe))
      assertTrue(unsafe.puts.isEmpty())
    }
  }

  @Test
  fun `add receiver sends the frame only to its own bridge device and awaits the push`() {
    val network = FakeNetwork()
    assertEquals(PairingTransport.Result.AwaitingPush, PairingSignalTransport.deliver(receiverScan, request, accountId, 3, network))
    val (sentAccount, devices, frame) = network.sends.single()
    assertEquals(accountId, sentAccount)
    assertEquals(3 to 2, devices)
    assertArrayEquals(PairingSignalTransport.FRAME_PREFIX + request.toByteArray(Charsets.UTF_8), frame)
    assertTrue(network.puts.isEmpty())

    val largest = FakeNetwork()
    assertEquals(PairingTransport.Result.AwaitingPush, PairingSignalTransport.deliver(receiverScan, "x".repeat(PairingSignalTransport.MAX_REQUEST_BYTES), accountId, 3, largest))
    assertEquals(PairingSignalTransport.MAX_FRAME_BYTES, largest.sends.single().third.size)
  }

  @Test
  fun `add receiver failures and unsafe destinations fall back offline without sending`() {
    for (failure in listOf(IOException("offline"), RuntimeException("no session"))) {
      assertEquals(PairingTransport.Result.Offline, PairingSignalTransport.deliver(receiverScan, request, accountId, 3, FakeNetwork(sendFailure = failure)))
    }
    fun refused(scan: PairingTransport.Scan, json: String = request, account: String = accountId, local: Int = 3) {
      val network = FakeNetwork()
      assertEquals(PairingTransport.Result.Offline, PairingSignalTransport.deliver(scan, json, account, local, network))
      assertTrue(network.sends.isEmpty())
      assertTrue(network.puts.isEmpty())
    }
    refused(receiverScan, local = 2)
    refused(receiverScan.copy(bridgeDeviceId = 1))
    refused(receiverScan.copy(bridgeDeviceId = null))
    refused(receiverScan, account = "not-an-account")
    refused(receiverScan, json = "x".repeat(PairingSignalTransport.MAX_REQUEST_BYTES + 1))
    refused(receiverScan.copy(signalBridgeSubmit = false))
    refused(receiverScan.copy(signalProvisioningAddress = address))
  }

  @Test
  fun `a route that does not match the offer intent is never used`() {
    val network = FakeNetwork()
    val mixed = listOf(
      bridgeScan.copy(signalBridgeSubmit = true),
      bridgeScan.copy(bridgeDeviceId = 2),
      receiverScan.copy(offer = bridgeScan.offer),
      bridgeScan.copy(offer = receiverScan.offer, bridgeDeviceId = null),
      PairingTransport.parse(offerJson, now),
    )
    for (scan in mixed) assertEquals(PairingTransport.Result.Offline, PairingSignalTransport.deliver(scan, request, accountId, 3, network))
    assertTrue(network.puts.isEmpty())
    assertTrue(network.sends.isEmpty())
  }

  @Test
  fun `fallback tries signal then the secondary submit url then offline`() {
    val submitUrl = PairingTransport.parseSubmitUrl("https://relay.example/submit")
    val withUrl = bridgeScan.copy(submitUrl = submitUrl)
    val httpCalls = mutableListOf<HttpUrl>()
    val http: (HttpUrl) -> PairingTransport.Result = { httpCalls += it; PairingTransport.Result.Accepted }

    assertEquals(PairingTransport.Result.AwaitingPush, PairingSignalTransport.deliverWithFallback(withUrl, request, accountId, 1, FakeNetwork(), http))
    assertTrue(httpCalls.isEmpty())

    assertEquals(PairingTransport.Result.Accepted, PairingSignalTransport.deliverWithFallback(withUrl, request, accountId, 1, FakeNetwork(status = 404), http))
    assertEquals(listOf(submitUrl), httpCalls)

    assertEquals(PairingTransport.Result.Offline, PairingSignalTransport.deliverWithFallback(bridgeScan, request, accountId, 1, FakeNetwork(status = 429), http))
    assertEquals(PairingTransport.Result.Offline, PairingSignalTransport.deliverWithFallback(receiverScan, request, accountId, 3, FakeNetwork(sendFailure = IOException()), http))
    assertEquals(1, httpCalls.size)

    // Transport 1 scans keep the HTTP path and never touch Signal.
    val network = FakeNetwork()
    val legacy = PairingTransport.parse("""{"collie_pairing_transport":1,"submit_url":"$submitUrl","offer":$offerJson}""", now)
    assertEquals(PairingTransport.Result.Accepted, PairingSignalTransport.deliverWithFallback(legacy, request, accountId, 1, network, http))
    assertEquals(PairingTransport.Result.Offline, PairingSignalTransport.deliverWithFallback(PairingTransport.parse(offerJson, now), request, accountId, 1, network, http))
    assertTrue(network.puts.isEmpty() && network.sends.isEmpty())
  }

  @Test
  fun `transport 3 add_receiver sends for matching Account A and refuses Account B without calling network`() {
    val accountA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    val accountB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    val tagForA = "2syt7TY6fhvqjNQC3i-gcQ"
    val v3ReceiverJson = """{"collie_pairing_transport":3,"bridge_device_id":2,"signal_bridge_submit":true,"account_tag":"$tagForA","offer":$receiverOfferJson}"""
    val v3Scan = PairingTransport.parse(v3ReceiverJson, now)

    // Account B shares bridge_device_id 2 on its own account (e.g. localDeviceId = 2 or 3): refused before send.
    for (localDeviceId in listOf(2, 3)) {
      val networkB = FakeNetwork()
      assertEquals(
        PairingTransport.Result.Rejected("wrong_account"),
        PairingSignalTransport.deliver(v3Scan, request, accountB, localDeviceId, networkB),
      )
      assertTrue(networkB.sends.isEmpty())
      assertTrue(networkB.puts.isEmpty())
    }

    // deliverWithFallback does not swallow wrong_account or fall back to HTTP.
    val httpCalls = mutableListOf<HttpUrl>()
    val submitUrl = PairingTransport.parseSubmitUrl("https://relay.example/submit")
    val networkFallback = FakeNetwork()
    assertEquals(
      PairingTransport.Result.Rejected("wrong_account"),
      PairingSignalTransport.deliverWithFallback(v3Scan.copy(submitUrl = submitUrl), request, accountB, 3, networkFallback) {
        httpCalls += it
        PairingTransport.Result.Accepted
      },
    )
    assertTrue(networkFallback.sends.isEmpty())
    assertTrue(httpCalls.isEmpty())

    // Account A accepts and sends the COLLIESOCKET-PAIR control message.
    val networkA = FakeNetwork()
    assertEquals(
      PairingTransport.Result.AwaitingPush,
      PairingSignalTransport.deliver(v3Scan, request, accountA, 3, networkA),
    )
    val (sentAccount, devices, frame) = networkA.sends.single()
    assertEquals(accountA, sentAccount)
    assertEquals(3 to 2, devices)
    assertArrayEquals(PairingSignalTransport.FRAME_PREFIX + request.toByteArray(Charsets.UTF_8), frame)

    // Legacy transport 2 compact and JSON offers still send cleanly.
    val v2Compact = CompactPairingOffer.encodeFromScan(receiverScan)
    val v2FromCompact = PairingTransport.parse(CompactPairingOffer.decodeToTransportJson(v2Compact), now)
    val legacyNetwork = FakeNetwork()
    assertEquals(
      PairingTransport.Result.AwaitingPush,
      PairingSignalTransport.deliver(v2FromCompact, request, accountB, 3, legacyNetwork),
    )
    assertEquals(1, legacyNetwork.sends.size)
  }
}
