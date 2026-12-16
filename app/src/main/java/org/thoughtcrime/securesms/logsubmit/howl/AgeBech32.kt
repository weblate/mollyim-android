/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit.howl

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Strict BIP-0173 Bech32 codec for age v1 X25519 recipients (`age1...`) and identities
 * (`AGE-SECRET-KEY-1...`).
 */
internal object AgeBech32 {
  const val RECIPIENT_HRP = "age"
  const val IDENTITY_HRP = "age-secret-key-"
  private const val KEY_LENGTH_BYTES = 32
  private const val MAX_BECH32_LENGTH = 90
  private const val CHECKSUM_LENGTH = 6
  private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
  private val CHARSET_REV = IntArray(128) { -1 }.apply {
    for (i in CHARSET.indices) {
      this[CHARSET[i].code] = i
    }
  }
  private val GENERATORS = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

  fun decodeRecipient(recipient: String): ByteArray {
    if (recipient.any { it in 'A'..'Z' }) {
      throw IllegalArgumentException("Age recipient must be lowercase")
    }
    val key = decode(recipient, RECIPIENT_HRP)
    if (key.size != KEY_LENGTH_BYTES) {
      throw IllegalArgumentException("Invalid age recipient key length")
    }
    return key
  }

  fun encodeRecipient(publicKey: ByteArray): String {
    require(publicKey.size == KEY_LENGTH_BYTES) { "X25519 public key must be 32 bytes" }
    return encode(RECIPIENT_HRP, publicKey)
  }

  fun decodeIdentity(identity: String): ByteArray {
    val key = decode(identity, IDENTITY_HRP)
    if (key.size != KEY_LENGTH_BYTES) {
      throw IllegalArgumentException("Invalid age identity key length")
    }
    return key
  }

  fun encodeIdentity(secretKey: ByteArray): String {
    require(secretKey.size == KEY_LENGTH_BYTES) { "X25519 secret key must be 32 bytes" }
    return encode(IDENTITY_HRP, secretKey).uppercase(Locale.US)
  }

  fun encode(hrp: String, data8Bit: ByteArray): String {
    val lowerHrp = hrp.lowercase(Locale.US)
    require(lowerHrp.isNotEmpty()) { "Bech32 HRP must not be empty" }
    val data5Bit = convertBits(data8Bit, fromBits = 8, toBits = 5, pad = true)
    val checksum = createChecksum(lowerHrp, data5Bit)
    val out = StringBuilder(lowerHrp.length + 1 + data5Bit.size + CHECKSUM_LENGTH)
    out.append(lowerHrp).append('1')
    for (v in data5Bit) {
      out.append(CHARSET[v.toInt()])
    }
    for (v in checksum) {
      out.append(CHARSET[v.toInt()])
    }
    val encoded = out.toString()
    require(encoded.length <= MAX_BECH32_LENGTH) { "Bech32 string exceeds maximum length" }
    return encoded
  }

  fun decode(bech32: String, expectedHrp: String): ByteArray {
    if (bech32.isEmpty() || bech32.length > MAX_BECH32_LENGTH) {
      throw IllegalArgumentException("Invalid Bech32 length")
    }
    var hasLower = false
    var hasUpper = false
    for (ch in bech32) {
      if (ch.code < 33 || ch.code > 126) {
        throw IllegalArgumentException("Invalid Bech32 character")
      }
      if (ch in 'a'..'z') hasLower = true
      if (ch in 'A'..'Z') hasUpper = true
    }
    if (hasLower && hasUpper) {
      throw IllegalArgumentException("Mixed-case Bech32 string is invalid")
    }

    val lower = bech32.lowercase(Locale.US)
    val separator = lower.lastIndexOf('1')
    if (separator < 1 || separator + 1 + CHECKSUM_LENGTH > lower.length) {
      throw IllegalArgumentException("Malformed Bech32 separator")
    }

    val hrp = lower.substring(0, separator)
    if (hrp != expectedHrp.lowercase(Locale.US)) {
      throw IllegalArgumentException("Unexpected Bech32 HRP")
    }

    val dataPartLen = lower.length - separator - 1
    val dataWithChecksum = ByteArray(dataPartLen)
    for (i in 0 until dataPartLen) {
      val code = lower[separator + 1 + i].code
      val value = if (code < CHARSET_REV.size) CHARSET_REV[code] else -1
      if (value < 0) {
        throw IllegalArgumentException("Invalid Bech32 data character")
      }
      dataWithChecksum[i] = value.toByte()
    }

    if (!verifyChecksum(hrp, dataWithChecksum)) {
      throw IllegalArgumentException("Invalid Bech32 checksum")
    }

    val payload5Bit = dataWithChecksum.copyOfRange(0, dataWithChecksum.size - CHECKSUM_LENGTH)
    return convertBits(payload5Bit, fromBits = 5, toBits = 8, pad = false)
  }

  private fun hrpExpand(hrp: String): ByteArray {
    val expanded = ByteArray(hrp.length * 2 + 1)
    for (i in hrp.indices) {
      expanded[i] = (hrp[i].code ushr 5).toByte()
    }
    expanded[hrp.length] = 0
    for (i in hrp.indices) {
      expanded[hrp.length + 1 + i] = (hrp[i].code and 31).toByte()
    }
    return expanded
  }

  private fun polymod(values: ByteArray): Int {
    var chk = 1
    for (b in values) {
      val top = chk ushr 25
      chk = ((chk and 0x01ffffff) shl 5) xor (b.toInt() and 0xff)
      for (i in 0 until 5) {
        if (((top ushr i) and 1) != 0) {
          chk = chk xor GENERATORS[i]
        }
      }
    }
    return chk
  }

  private fun verifyChecksum(hrp: String, dataWithChecksum: ByteArray): Boolean {
    val expanded = hrpExpand(hrp)
    val combined = ByteArray(expanded.size + dataWithChecksum.size)
    System.arraycopy(expanded, 0, combined, 0, expanded.size)
    System.arraycopy(dataWithChecksum, 0, combined, expanded.size, dataWithChecksum.size)
    return polymod(combined) == 1
  }

  private fun createChecksum(hrp: String, data5Bit: ByteArray): ByteArray {
    val expanded = hrpExpand(hrp)
    val combined = ByteArray(expanded.size + data5Bit.size + CHECKSUM_LENGTH)
    System.arraycopy(expanded, 0, combined, 0, expanded.size)
    System.arraycopy(data5Bit, 0, combined, expanded.size, data5Bit.size)
    val mod = polymod(combined) xor 1
    return ByteArray(CHECKSUM_LENGTH) { i ->
      ((mod ushr (5 * (5 - i))) and 31).toByte()
    }
  }

  private fun convertBits(data: ByteArray, fromBits: Int, toBits: Int, pad: Boolean): ByteArray {
    var acc = 0
    var bits = 0
    val maxv = (1 shl toBits) - 1
    val out = ByteArrayOutputStream()

    for (raw in data) {
      val value = raw.toInt() and 0xff
      if ((value ushr fromBits) != 0) {
        throw IllegalArgumentException("Invalid Bech32 group value")
      }
      acc = (acc shl fromBits) or value
      bits += fromBits
      while (bits >= toBits) {
        bits -= toBits
        out.write((acc ushr bits) and maxv)
      }
    }

    if (pad) {
      if (bits > 0) {
        out.write((acc shl (toBits - bits)) and maxv)
      }
    } else if (bits >= fromBits || ((acc shl (toBits - bits)) and maxv) != 0) {
      throw IllegalArgumentException("Invalid Bech32 padding")
    }

    return out.toByteArray()
  }
}
