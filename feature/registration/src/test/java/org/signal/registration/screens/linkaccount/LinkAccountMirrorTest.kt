/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.signal.registration.screens.linkaccount

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class LinkAccountMirrorTest {
  private val pin = "ab".repeat(32)
  private val token = "cd".repeat(32)
  private val scan = "collie-mirror://v1?host=192.168.1.2&port=12345&pin=$pin&token=$token"

  @Test
  fun acceptsOnlyCanonicalPrivateAddresses() {
    for (ip in listOf("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.1.2")) {
      val destination = checkNotNull(LinkingMirror.parse(scan.replace("192.168.1.2", ip)))
      assertEquals(ip, destination.address.address.hostAddress)
      assertEquals(12345, destination.address.port)
      assertFalse(destination.toString().contains(token))
    }
    for (ip in listOf("127.0.0.1", "172.32.0.1", "172.15.0.1", "169.254.1.1", "10.1", "10.1.01.1", "10.256.0.1", "host.local", "10.1.2.3@host")) {
      assertNull(LinkingMirror.parse(scan.replace("192.168.1.2", ip)))
    }
  }

  @Test
  fun rejectsAlteredProtocolAndMalformedCredentials() {
    for (invalid in listOf(scan.replace("v1", "v2"), scan.replace(pin, pin.uppercase()), scan.dropLast(1), "$scan\n", "$scan&token=$token", scan.replace("12345", "0"), scan.replace("12345", "65536"))) {
      assertNull(LinkingMirror.parse(invalid))
    }
  }

  @Test
  fun matchesOriginalEscapedUrl() {
    assertEquals("8cb9ebe4", LinkingMirror.matchCode("sgnl://linkdevice?uuid=a&pub_key=b%3D&capabilities=nopni,nopni2"))
  }
}
