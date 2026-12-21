package im.molly.unifiedpush.recovery

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoteRecoveryIdentityTest {
  private val mapper = ObjectMapper()
  private val account = RemoteRecoveryProtocol.newUuidV4()
  private val receiver = RemoteRecoveryProtocol.newUuidV4()
  private val install = RemoteRecoveryProtocol.newUuidV4()
  private val controller = RemoteRecoveryProtocol.encodeCanonicalBase64Url(ByteArray(32) { it.toByte() })

  @Test
  fun phoneAndControllerUseTheSameDisplayFormat() {
    val bytes = ByteArray(32) { (it + 0x9a).toByte() }
    assertEquals("9A9B-9C9D-9E9F-A0A1-A2A3-A4A5", RemoteRecoveryProtocol.publicKeyFingerprint(bytes))
  }

  @Test
  fun restoredDeviceSignsTheSamePublicReceiptWithoutExportingPrivateState() {
    val identity = RemoteRecoveryIdentity.generate(account, receiver, "https://example.org")
    val persisted = mapper.readTree(mapper.writeValueAsBytes(identity.toSealedState()))
    val restored = RemoteRecoveryIdentity.restore(persisted)
    val receipt = restored.receipt(RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER, install, 2, controller, true, true)
    assertEquals(identity.receipt(RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER, install, 2, controller, true, true), receipt)
    val public = mapper.readTree(receipt)
    assertFalse(public.has("private_key"))
    assertFalse(public.has("origin"))
    assertEquals("unreachable", public["reachability"].textValue())
    assertEquals(identity.fingerprint, RemoteRecoveryProtocol.publicKeyFingerprint(requireNotNull(RemoteRecoveryProtocol.parseCanonicalPublicKey(public["device_public_key"].textValue()))))
    assertThrows(IllegalArgumentException::class.java) {
      restored.receipt(RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER, install, 2, controller, false, true)
    }
  }

  @Test
  fun rejectsNonHttpsAndNonOriginUrlsBeforeEnrollment() {
    for (url in listOf("http://example.org", "https://example.org/path", "https://user@example.org", "https://example.org?query")) {
      assertThrows(IllegalArgumentException::class.java) { RemoteRecoveryIdentity.generate(account, receiver, url) }
    }
  }
}
