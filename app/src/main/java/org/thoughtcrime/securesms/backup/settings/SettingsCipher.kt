/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object SettingsCipher {
  private const val MAX_JSON = 8 * 1024 * 1024
  private const val NONCE = 12
  private val random = SecureRandom()
  private val sidecar = "CSET\u0001".toByteArray()
  private val automatic = "CEXP\u0001\u0001".toByteArray()
  private val manual = "CEXP\u0001\u0002".toByteArray()

  fun recovery(data: ByteArray, key: ByteArray, backupId: ByteArray, companion: Boolean, encrypt: Boolean): ByteArray {
    require(key.size == 32 && backupId.isNotEmpty())
    val header = if (companion) automatic else sidecar
    val purpose = if (companion) "2026-collie-settings-export-v1" else "2026-collie-v2-settings-sidecar-v1"
    // RFC 5869 extract and expand for one SHA-256 block.
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(backupId, "HmacSHA256"))
    mac.init(SecretKeySpec(mac.doFinal(key), "HmacSHA256"))
    return crypt(data, header, header + backupId, mac.doFinal(purpose.toByteArray() + 1.toByte()), encrypt)
  }

  fun passphrase(data: ByteArray, password: CharArray, encrypt: Boolean): ByteArray {
    require(password.size >= 12)
    val salt = if (encrypt) {
      ByteArray(16).also(random::nextBytes)
    } else {
      require(data.size >= manual.size + 16 && data.copyOf(manual.size).contentEquals(manual))
      data.copyOfRange(manual.size, manual.size + 16)
    }
    val spec = PBEKeySpec(password, salt, 600_000, 256)
    try {
      val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
      return crypt(data, manual + salt, manual + salt, key, encrypt)
    } finally {
      spec.clearPassword()
    }
  }

  private fun crypt(data: ByteArray, header: ByteArray, aad: ByteArray, key: ByteArray, encrypt: Boolean): ByteArray {
    try {
      val offset = header.size + NONCE
      val iv = if (encrypt) {
        require(data.size <= MAX_JSON)
        ByteArray(NONCE).also(random::nextBytes)
      } else {
        require(data.size >= offset + 16 && data.copyOf(header.size).contentEquals(header))
        data.copyOfRange(header.size, offset)
      }
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
      cipher.updateAAD(aad)
      if (encrypt) {
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(data) }
        return header + iv + cipher.doFinal(compressed.toByteArray())
      }
      val authenticated = cipher.doFinal(data, offset, data.size - offset)
      return GZIPInputStream(authenticated.inputStream()).use { readBounded(it, MAX_JSON) }
    } finally {
      key.fill(0)
    }
  }

  fun readBounded(input: InputStream, limit: Int = MAX_JSON + 65536): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
      val count = input.read(buffer)
      if (count < 0) return result.toByteArray()
      require(result.size() + count <= limit)
      result.write(buffer, 0, count)
    }
  }
}
