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
  private val address = "0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e"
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
    val largestFrame = PairingSignalTransport.MAX_FRAME_BYTES - PairingSignalTransport.FRAME_PREFIX.size
    assertEquals(PairingSignalTransport.MAX_FRAME_BYTES, PairingSignalTransport.frame("x".repeat(largestFrame))?.size)
    assertNull(PairingSignalTransport.frame("x".repeat(largestFrame + 1)))
    assertNull(PairingSignalTransport.frame("x".repeat(PairingSignalTransport.MAX_REQUEST_BYTES)))
    assertNull(PairingSignalTransport.frame("x".repeat(PairingSignalTransport.MAX_REQUEST_BYTES + 1)))
    assertNull(PairingSignalTransport.frame(""))
    // A multi-byte character counts by its UTF-8 bytes.
    assertNull(PairingSignalTransport.frame("é".repeat(largestFrame / 2 + 1)))
  }

  @Test
  fun `pair bridge puts the base64 request to the url encoded provisioning address and awaits the push`() {
    for (status in listOf(200, 204)) {
      val network = FakeNetwork(status = status)
      assertEquals(PairingTransport.Result.AwaitingPush, PairingSignalTransport.deliver(bridgeScan, request, accountId, 1, network))
      val (path, body) = network.puts.single()
      assertEquals("/v1/provisioning/$address", path)
      assertArrayEquals(request.toByteArray(Charsets.UTF_8), Base64.getDecoder().decode(body))
      assertTrue(network.sends.isEmpty())
    }
    val signalForm = "+/8AAQIDBAUGBwgJCgsMDQ=="
    val scan = bridgeScan.copy(signalProvisioningAddress = signalForm)
    val network = FakeNetwork()
    assertEquals(PairingTransport.Result.AwaitingPush, PairingSignalTransport.deliver(scan, request, accountId, 1, network))
    assertEquals("/v1/provisioning/%2B%2F8AAQIDBAUGBwgJCgsMDQ%3D%3D", network.puts.single().first)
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
    val unsafe = FakeNetwork()
    assertEquals(PairingTransport.Result.Offline, PairingSignalTransport.deliver(bridgeScan.copy(signalProvisioningAddress = "../messages"), request, accountId, 1, unsafe))
    assertTrue(unsafe.puts.isEmpty())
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
    refused(receiverScan, json = "x".repeat(PairingSignalTransport.MAX_FRAME_BYTES))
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
}
