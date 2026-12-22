/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecoveryIdentityDeviceTest {
  @Test
  fun phoneCanReopenSealedIdentityAndSignTheSameReceipt() {
    val mapper = ObjectMapper()
    val identity = RemoteRecoveryIdentity.generate(
      RemoteRecoveryProtocol.newUuidV4(),
      RemoteRecoveryProtocol.newUuidV4(),
      "https://recovery.example.invalid",
    )
    val install = RemoteRecoveryProtocol.newUuidV4()
    val controller = RemoteRecoveryProtocol.encodeCanonicalBase64Url(ByteArray(32) { it.toByte() })
    fun receipt(phone: RemoteRecoveryIdentity) =
      phone.receipt(RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER, install, 1, controller, true, true)

    val original = receipt(identity)
    val sealer = RemoteRecoveryStore.KeyStoreSealer
    val sealed = sealer.seal(mapper.writeValueAsBytes(identity.toSealedState()))
    val reopened = RemoteRecoveryIdentity.restore(mapper.readTree(sealer.unseal(sealed)))
    assertEquals(identity.fingerprint, reopened.fingerprint)
    assertEquals(original, receipt(reopened))
    assertFalse(mapper.readTree(original).has("private_key"))
  }
}
