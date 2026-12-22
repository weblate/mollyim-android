package im.molly.unifiedpush.enrollment

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class PairingTransportTest {
  private val vector = ObjectMapper().readTree(
    checkNotNull(javaClass.getResourceAsStream("/colliesocket-pairing-v1/fixtures/sealed-vectors.json")).use { it.readBytes() },
  )[0]
  private val offerJson = vector["offer"].toString()
  private val now = 1_799_999_999L

  @Test
  fun `transport wrappers and standalone offers keep the exact offer validation`() {
    val bare = PairingTransport.parse(offerJson, now)
    assertNull(bare.submitUrl)
    val url = "http://192.168.1.42:18099/pairing/v1/submit"
    val wrapper = """{"collie_pairing_transport":1,"submit_url":"$url","offer":$offerJson}"""
    assertEquals(bare.offer, PairingTransport.parse(wrapper, now).offer)
    assertEquals(url, PairingTransport.parse(wrapper, now).submitUrl.toString())
    assertEquals("session_expired", assertThrows(EnrollmentFile.Invalid::class.java) {
      PairingTransport.parse(wrapper, now + 1)
    }.code)
    for (invalid in listOf(
      wrapper.replace(":1,", ":1.0,"),
      wrapper.dropLast(1) + ",\"extra\":true}",
      wrapper.replace("\"offer\":", "\"submit_url\":\"$url\",\"offer\":"),
      wrapper.replace("\"pairing_version\":1", "\"pairing_version\":1,\"pairing_version\":1"),
      wrapper + "{}",
      "\uFEFF$wrapper",
    )) {
      assertThrows(EnrollmentFile.Invalid::class.java) { PairingTransport.parse(invalid, now) }
    }
  }

  @Test
  fun `add receiver wrapper requires bridge device id and keeps submit url optional`() {
    val receiverOffer = ObjectMapper().readTree(offerJson).deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().put("intent", "add_receiver")
    val wrapper = """{"collie_pairing_transport":1,"bridge_device_id":2,"offer":$receiverOffer}"""
    val parsed = PairingTransport.parse(wrapper, now)
    assertEquals("add_receiver", parsed.offer.intent)
    assertEquals(2, parsed.bridgeDeviceId)
    assertNull(parsed.submitUrl)
    for (invalid in listOf(
      """{"collie_pairing_transport":1,"offer":$receiverOffer}""",
      wrapper.replace("\"bridge_device_id\":2", "\"bridge_device_id\":1"),
      wrapper.replace("\"bridge_device_id\":2", "\"bridge_device_id\":2.0"),
    )) assertThrows(EnrollmentFile.Invalid::class.java) { PairingTransport.parse(invalid, now) }
    assertThrows(EnrollmentFile.Invalid::class.java) { PairingTransport.parse(receiverOffer.toString(), now) }
  }

  @Test
  fun `signal transport pair bridge requires a provisioning address and keeps submit url optional`() {
    val address = "0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e"
    val wrapper = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"$address","offer":$offerJson}"""
    val parsed = PairingTransport.parse(wrapper, now)
    assertEquals(PairingTransport.parse(offerJson, now).offer, parsed.offer)
    assertEquals(address, parsed.signalProvisioningAddress)
    assertTrue(parsed.hasSignalRoute)
    assertFalse(parsed.signalBridgeSubmit)
    assertNull(parsed.submitUrl)
    assertNull(parsed.bridgeDeviceId)
    assertFalse(parsed.toString().contains(address))
    val withUrl = PairingTransport.parse(wrapper.replace("\"offer\":", "\"submit_url\":\"https://relay.example/submit\",\"offer\":"), now)
    assertEquals("https://relay.example/submit", withUrl.submitUrl.toString())
    assertEquals(address, withUrl.signalProvisioningAddress)
    // Signal's opaque address passes through unchanged: 1–64 characters from A–Z a–z 0–9 - _ =.
    for (signalForm in listOf("q-_9Zz0aB1cD2eF3gH4iJw==", "AAECAwQFBgcICQoLDA0ODw", "-_8AAQIDBAUGBwgJCgsMDQ==", "a", "=", "Z".repeat(64),
      address.uppercase(), "0f1e2d3c4b5a49688778695a4b3c2d1e")) {
      assertEquals(signalForm, PairingTransport.parse(wrapper.replace(address, signalForm), now).signalProvisioningAddress)
    }
    assertEquals("session_expired", assertThrows(EnrollmentFile.Invalid::class.java) { PairingTransport.parse(wrapper, now + 1) }.code)
    for (invalid in listOf(
      wrapper.replace(":2,", ":2.0,"),
      wrapper.replace(":2,", ":4,"),
      wrapper.replace(":2,", ":\"2\","),
      wrapper.replace("\"signal_provisioning_uuid\":\"$address\",", ""),
      wrapper.replace("\"$address\"", "null"),
      wrapper.replace("\"$address\"", "7"),
      wrapper.replace(address, ""),
      wrapper.replace(address, "$address/../../v1/messages"),
      wrapper.replace(address, "Z".repeat(65)),
      wrapper.replace(address, "+/8AAQIDBAUGBwgJCgsMDQ=="),
      wrapper.replace(address, "-/8AAQIDBAUGBwgJCgsMDQ=="),
      wrapper.replace(address, "AAECAwQFBgcICQoLDA0ODw%3D%3D"),
      wrapper.replace(address, "a b"),
      wrapper.replace(address, "a.b"),
      wrapper.replace(address, "a\\nb"),
      wrapper.replace(address, "\\u00e9"),
      wrapper.replace("\"offer\":", "\"signal_bridge_submit\":true,\"offer\":"),
      wrapper.replace("\"offer\":", "\"signal_bridge_submit\":false,\"offer\":"),
      wrapper.replace("\"offer\":", "\"bridge_device_id\":2,\"offer\":"),
      wrapper.replace("\"offer\":", "\"submit_url\":\"http://8.8.8.8/\",\"offer\":"),
      wrapper.replace("\"offer\":", "\"submit_url\":7,\"offer\":"),
      wrapper.replace("\"offer\":", "\"extra\":true,\"offer\":"),
      wrapper.replace("\"offer\":", "\"signal_provisioning_uuid\":\"$address\",\"offer\":"),
      wrapper.replace("\"offer\":$offerJson", "\"offer\":\"$address\""),
      """{"collie_pairing_transport":2,"signal_provisioning_uuid":"$address"}""",
      wrapper + "{}",
      "\uFEFF$wrapper",
    )) {
      assertThrows(invalid, EnrollmentFile.Invalid::class.java) { PairingTransport.parse(invalid, now) }
    }
  }

  @Test
  fun `signal transport add receiver requires bridge submit and a linked bridge device`() {
    val receiverOffer = ObjectMapper().readTree(offerJson).deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().put("intent", "add_receiver")
    val wrapper = """{"collie_pairing_transport":2,"bridge_device_id":3,"signal_bridge_submit":true,"offer":$receiverOffer}"""
    val parsed = PairingTransport.parse(wrapper, now)
    assertEquals("add_receiver", parsed.offer.intent)
    assertEquals(3, parsed.bridgeDeviceId)
    assertTrue(parsed.signalBridgeSubmit)
    assertTrue(parsed.hasSignalRoute)
    assertNull(parsed.signalProvisioningAddress)
    assertNull(parsed.submitUrl)
    assertEquals(Int.MAX_VALUE, PairingTransport.parse(wrapper.replace(":3,", ":${Int.MAX_VALUE},"), now).bridgeDeviceId)
    for (invalid in listOf(
      wrapper.replace("\"bridge_device_id\":3,", ""),
      wrapper.replace(":3,", ":1,"),
      wrapper.replace(":3,", ":0,"),
      wrapper.replace(":3,", ":-2,"),
      wrapper.replace(":3,", ":3.0,"),
      wrapper.replace(":3,", ":\"3\","),
      wrapper.replace(":3,", ":2147483648,"),
      wrapper.replace("\"signal_bridge_submit\":true,", ""),
      wrapper.replace(":true,", ":false,"),
      wrapper.replace(":true,", ":1,"),
      wrapper.replace(":true,", ":\"true\","),
      wrapper.replace("\"offer\":", "\"signal_provisioning_uuid\":\"0f1e2d3c-4b5a-4968-8778-695a4b3c2d1e\",\"offer\":"),
      wrapper.replace("\"offer\":", "\"submit_url\":\"https://relay.example/submit\",\"offer\":"),
      wrapper.replace("\"offer\":", "\"extra\":null,\"offer\":"),
      // A pair_bridge offer cannot use the bridge device route.
      wrapper.replace("$receiverOffer", offerJson),
    )) {
      assertThrows(invalid, EnrollmentFile.Invalid::class.java) { PairingTransport.parse(invalid, now) }
    }
  }

  @Test
  fun `HTTP requires local addresses and all URLs reject credentials and fragments`() {
    val allowed = listOf("10.1.2.3", "172.16.0.1", "172.31.255.254", "192.168.1.42", "100.64.0.1", "100.127.0.1",
      "127.0.0.1", "[::1]", "[fc00::1]", "[fd00::1]", "[fe80::1]", "[febf::1]", "relay.local", "localhost")
    val denied = listOf("8.8.8.8", "192.169.0.1", "172.32.0.1", "100.63.0.1", "100.128.0.1",
      "[fec0::1]", "[2001:db8::1]", "[::ffff:8.8.8.8]", "relay.example", "local.example", "0.0.0.0")
    allowed.forEach { PairingTransport.parseSubmitUrl("http://$it/pairing/v1/submit") }
    denied.forEach { assertThrows(EnrollmentFile.Invalid::class.java) { PairingTransport.parseSubmitUrl("http://$it/") } }
    assertEquals("https://relay.example/", PairingTransport.parseSubmitUrl("https://relay.example").toString())
    listOf("https://user:pass@relay.example/", "http://@127.0.0.1/", "https://relay.example/#", "ftp://127.0.0.1/").forEach {
      assertThrows(EnrollmentFile.Invalid::class.java) { PairingTransport.parseSubmitUrl(it) }
    }
  }

  @Test
  fun `local HTTP posts the exact sealed request and authenticates its chunked receipt`() {
    val offer = PairingV1.parseOffer(offerJson, now)
    val sealed = PairingV1.sealedFromVectorForTest(
      offer,
      vector["enrollment_json"].asText(),
      checkNotNull(offer.providerOrigin) + "/test",
      vector["request"]["client_public_key"].asText(),
      vector["shared_secret_hex"].asText(),
      vector["request"]["nonce"].asText(),
    )
    val method = AtomicReference<String>()
    val contentType = AtomicReference<String>()
    val received = AtomicReference<String>()
    withServer { server ->
      server.createContext("/pairing/v1/submit") { exchange ->
        exchange.use {
          method.set(it.requestMethod)
          contentType.set(it.requestHeaders.getFirst("Content-Type"))
          received.set(it.requestBody.readBytes().toString(Charsets.UTF_8))
          it.responseHeaders.set("Content-Type", "application/json")
          it.sendResponseHeaders(200, 0)
          it.responseBody.write(vector["response"].toString().toByteArray(Charsets.UTF_8))
        }
      }
      val url = PairingTransport.parseSubmitUrl("http://127.0.0.1:${server.address.port}/pairing/v1/submit")
      assertEquals(PairingTransport.Result.Accepted, PairingTransport.submit(url, sealed.json) { receipt ->
        PairingV1.openReceipt(offer, sealed, receipt) == vector["receipt_json"].asText()
      })
      assertEquals("POST", method.get())
      assertEquals("application/json", contentType.get())
      assertEquals(sealed.json, received.get())
      assertEquals(PairingTransport.Result.InvalidResponse, PairingTransport.submit(url, sealed.json) { false })
    }
  }

  @Test
  fun `v4 add receiver HTTP authenticates the exact receiver receipt and rejects wrong receiver`() {
    val offerNode = vector["offer"].deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().put("intent", "add_receiver")
    val offer = PairingV1.parseOffer(offerNode.toString(), now)
    val enrollment = checkNotNull(javaClass.getResourceAsStream("/colliesocket-encrypted-push-v4/fixtures/receiver.json")).use { it.readBytes().toString(Charsets.UTF_8) }
    val receiptJson = checkNotNull(javaClass.getResourceAsStream("/colliesocket-encrypted-push-v4/fixtures/receipt.json")).use { it.readBytes().toString(Charsets.UTF_8) }
    val sealed = PairingV1.sealedFromVectorForTest(
      offer, enrollment, "https://push.example.test/second", vector["request"]["client_public_key"].asText(),
      vector["shared_secret_hex"].asText(), vector["request"]["nonce"].asText(),
    )
    assertEquals("f0000000-0000-4000-8000-000000000003", sealed.expectedRequestId)
    assertEquals("f0000000-0000-4000-8000-000000000002", sealed.expectedReceiverId)
    assertEquals("second-instance", sealed.expectedInstance)
    assertEquals(1L, sealed.expectedEpoch)
    val response = AtomicReference(PairingV1.responseForTest(offer, sealed, receiptJson))
    val received = AtomicReference<String>()
    withServer { server ->
      server.createContext("/submit") { exchange ->
        exchange.use {
          received.set(it.requestBody.readBytes().toString(Charsets.UTF_8))
          val body = response.get().toByteArray(Charsets.UTF_8)
          it.sendResponseHeaders(200, body.size.toLong())
          it.responseBody.write(body)
        }
      }
      val url = PairingTransport.parseSubmitUrl("http://127.0.0.1:${server.address.port}/submit")
      assertEquals(PairingTransport.Result.Accepted, PairingTransport.submit(url, sealed.json) {
        PairingV1.openReceipt(offer, sealed, it) == receiptJson
      })
      assertEquals(sealed.json, received.get())
      val wrongReceiver = ObjectMapper().readTree(receiptJson).deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
        .put("receiver_id", "f0000000-0000-4000-8000-000000000001")
      response.set(PairingV1.responseForTest(offer, sealed, wrongReceiver.toString()))
      assertThrows(EnrollmentFile.Invalid::class.java) { PairingV1.openReceipt(offer, sealed, response.get()) }
      assertEquals(PairingTransport.Result.InvalidResponse, PairingTransport.submit(url, sealed.json) {
        PairingV1.openReceipt(offer, sealed, it) == receiptJson
      })
    }
  }

  @Test
  fun `redirects and oversized responses fail without invoking receipt verification`() {
    val redirected = AtomicBoolean(false)
    withServer { server ->
      server.createContext("/redirect") { exchange ->
        exchange.use {
          it.responseHeaders.set("Location", "/unexpected")
          it.sendResponseHeaders(307, -1)
        }
      }
      server.createContext("/unexpected") { exchange ->
        exchange.use {
          redirected.set(true)
          it.sendResponseHeaders(400, -1)
        }
      }
      server.createContext("/oversize") { exchange ->
        exchange.use {
          it.sendResponseHeaders(200, 2049)
          it.responseBody.write(ByteArray(2049))
        }
      }
      server.createContext("/expired") { exchange ->
        exchange.use {
          val body = """{"error":"session_expired"}""".toByteArray()
          it.sendResponseHeaders(410, body.size.toLong())
          it.responseBody.write(body)
        }
      }
      fun submit(path: String) = PairingTransport.submit(
        PairingTransport.parseSubmitUrl("http://127.0.0.1:${server.address.port}/$path"), "{}",
      ) { error("Receipt should not be verified") }
      assertEquals(PairingTransport.Result.InvalidResponse, submit("redirect"))
      assertFalse(redirected.get())
      assertEquals(PairingTransport.Result.InvalidResponse, submit("oversize"))
      assertEquals(PairingTransport.Result.Rejected("session_expired"), submit("expired"))
    }
  }

  @Test
  fun `local pairing tries a second validated address before sending the request`() {
    withServer { server ->
      server.createContext("/") { exchange ->
        exchange.requestBody.use { it.readBytes() }
        val receipt = "{}".toByteArray()
        exchange.sendResponseHeaders(200, receipt.size.toLong())
        exchange.responseBody.use { it.write(receipt) }
      }
      val url = PairingTransport.parseSubmitUrl("http://relay.local:${server.address.port}/")
      val lookup: (String) -> List<InetAddress> = { host ->
        assertEquals("relay.local", host)
        listOf(InetAddress.getByName("127.0.0.2"), InetAddress.getByName("127.0.0.1"))
      }
      assertEquals(PairingTransport.Result.Accepted, PairingTransport.submit(url, "{}", lookup) { it == "{}" })
    }
  }

  @Test
  fun `bare offers and connection failures enter offline fallback`() {
    val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    val unreachable = PairingTransport.parseSubmitUrl("http://127.0.0.1:$port/")
    assertEquals(PairingTransport.Result.Offline, PairingTransport.submit(null, "{}") { error("Unexpected receipt") })
    assertEquals(PairingTransport.Result.Offline, PairingTransport.submit(unreachable, "{}") { error("Unexpected receipt") })
  }

  @Test
  fun `transport 3 account tag computation, verification, and strict parsing`() {
    val receiverOffer = ObjectMapper().readTree(offerJson).deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().put("intent", "add_receiver")
    val parsedOffer = PairingTransport.parse(offerJson, now).offer
    val accountA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    val accountB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    val expectedTag = "2syt7TY6fhvqjNQC3i-gcQ"

    assertEquals(expectedTag, PairingTransport.computeAccountTag(parsedOffer, 2, accountA))
    // Cross-checked CollieSocket synthetic test vector.
    assertEquals(
      "vvchh2DxEwEcYMDjA-pAtQ",
      PairingTransport.computeAccountTag(
        parsedOffer.copy(
          sessionId = "11111111-2222-4333-8444-555555555555",
          serverPublicKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8",
        ),
        2,
        accountA,
      ),
    )

    val v3Receiver = """{"collie_pairing_transport":3,"bridge_device_id":2,"signal_bridge_submit":true,"account_tag":"$expectedTag","offer":$receiverOffer}"""
    val parsedV3 = PairingTransport.parse(v3Receiver, now)
    assertEquals(2, parsedV3.bridgeDeviceId)
    assertTrue(parsedV3.signalBridgeSubmit)
    assertEquals(expectedTag, parsedV3.accountTag)
    assertFalse(parsedV3.toString().contains(expectedTag))
    assertTrue(PairingTransport.matchesAccount(parsedV3, accountA))
    assertFalse(PairingTransport.matchesAccount(parsedV3, accountB))
    assertFalse(PairingTransport.matchesAccount(parsedV3, "not-a-uuid"))
    assertFalse(PairingTransport.matchesAccount(parsedV3, accountA.uppercase()))

    // Transport 3 pair_bridge allows no account_tag and stays valid.
    val address = "q-_9Zz0aB1cD2eF3gH4iJw=="
    val v3Pair = """{"collie_pairing_transport":3,"signal_provisioning_uuid":"$address","offer":$offerJson}"""
    val parsedV3Pair = PairingTransport.parse(v3Pair, now)
    assertNull(parsedV3Pair.accountTag)
    assertEquals(address, parsedV3Pair.signalProvisioningAddress)
    assertFalse(PairingTransport.matchesAccount(parsedV3Pair, accountA))

    // Non-canonical trailing bits in 22nd char (last char must have 4 low bits zero: A, Q, g, w; 'R' has low bit set).
    val nonCanonicalTag = expectedTag.dropLast(1) + "R"
    for (invalid in listOf(
      // Transport 3 add_receiver missing or malformed account_tag.
      """{"collie_pairing_transport":3,"bridge_device_id":2,"signal_bridge_submit":true,"offer":$receiverOffer}""",
      v3Receiver.replace(expectedTag, "${expectedTag}=="),
      v3Receiver.replace(expectedTag, nonCanonicalTag),
      v3Receiver.replace(expectedTag, expectedTag.dropLast(1)),
      v3Receiver.replace(expectedTag, "${expectedTag}A"),
      v3Receiver.replace("\"$expectedTag\"", "null"),
      v3Receiver.replace("\"$expectedTag\"", "123"),
      // Transport 3 pair_bridge must reject account_tag (even null).
      v3Pair.replace("\"offer\":", "\"account_tag\":\"$expectedTag\",\"offer\":"),
      v3Pair.replace("\"offer\":", "\"account_tag\":null,\"offer\":"),
      // Transport 2 must reject account_tag.
      """{"collie_pairing_transport":2,"bridge_device_id":2,"signal_bridge_submit":true,"account_tag":"$expectedTag","offer":$receiverOffer}""",
      """{"collie_pairing_transport":2,"signal_provisioning_uuid":"$address","account_tag":"$expectedTag","offer":$offerJson}""",
    )) {
      assertThrows(invalid, EnrollmentFile.Invalid::class.java) { PairingTransport.parse(invalid, now) }
    }
  }

  private fun withServer(block: (HttpServer) -> Unit) {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.start()
    try {
      block(server)
    } finally {
      server.stop(0)
    }
  }
}
