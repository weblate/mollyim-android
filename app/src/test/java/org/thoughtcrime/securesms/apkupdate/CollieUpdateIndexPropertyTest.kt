/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.apkupdate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.thoughtcrime.securesms.testing.Property
import java.io.IOException
import kotlin.random.Random

/**
 * Generated update repositories, checked against a short model of which update the app may offer:
 * the newest version that is newer than the installed one, has no release channel or known
 * vulnerability, and runs on this phone.
 */
class CollieUpdateIndexPropertyTest {

  @Test
  fun `offers exactly the newest eligible version`() = Property.check(::repository) { repo ->
    val result = parse(repo)
    val expected = repo.versions.filter { it.eligible(repo.current) }.maxByOrNull { it.code }
    assertEquals(expected?.let { CollieUpdateIndex.Update(it.code, it.name, repo.profile) }, result.update)
  }

  @Test
  fun `the order of versions in the index does not matter`() = Property.check(::repository) { repo ->
    assertEquals(parse(repo), parse(repo.copy(versions = repo.versions.reversed())))
  }

  @Test
  fun `one version with a wrong identity rejects the whole index`() = Property.check({ random ->
    val repo = repository(random).let { if (it.versions.isEmpty()) it.copy(versions = listOf(version(random, it.current))) else it }
    val broken = repo.versions.indices.random(random)
    repo.copy(versions = repo.versions.mapIndexed { i, v -> if (i == broken) v.copy(fault = Fault.entries.random(random)) else v })
  }) { repo ->
    assertThrows(IOException::class.java) { parse(repo) }
  }

  private enum class Abi { NONE_LISTED, SUPPORTED, UNSUPPORTED }
  private enum class Fault { WRONG_SIGNER, WRONG_FILE_NAME, WRONG_HASH, WRONG_PACKAGE, BAD_VERSION_NAME }

  private data class Version(
    val code: Long,
    val name: String,
    val channel: Boolean,
    val knownVuln: Boolean,
    val minSdk: Int,
    val maxSdk: Int?,
    val abi: Abi,
    val fault: Fault? = null
  ) {
    fun eligible(current: Long) = code > current && !channel && !knownVuln && minSdk <= SDK && (maxSdk == null || maxSdk >= SDK) && abi != Abi.UNSUPPORTED
  }

  private data class Repo(val profile: CollieUpdateProfile, val current: Long, val versions: List<Version>)

  private fun repository(random: Random): Repo {
    val current = random.nextLong(100, 200_000)
    val count = random.nextInt(0, 7)
    val codes = generateSequence { current + random.nextLong(-4, 6) }.filter { it > 0 }.distinct().take(count).toList()
    return Repo(CollieUpdateProfile.entries.random(random), current, codes.map { version(random, it) })
  }

  private fun version(random: Random, code: Long) = Version(
    code = code,
    name = "8.${random.nextInt(30, 50)}.${random.nextInt(0, 5)}-${random.nextInt(1, 9)}",
    channel = random.nextInt(5) == 0,
    knownVuln = random.nextInt(6) == 0,
    minSdk = random.nextInt(SDK - 8, SDK + 3),
    maxSdk = if (random.nextInt(4) == 0) random.nextInt(SDK - 3, SDK + 5) else null,
    abi = Abi.entries.random(random)
  )

  private fun parse(repo: Repo): CollieUpdateIndex.Result =
    CollieUpdateIndex.parseVerifiedIndex(repo.profile, json(repo).toByteArray(), TIMESTAMP, repo.current, SDK, setOf("arm64-v8a"))

  private fun json(repo: Repo): String {
    val profile = repo.profile
    val versions = repo.versions.joinToString(",") { v ->
      val hash = "%064x".format(v.code)
      val fileHash = if (v.fault == Fault.WRONG_HASH) "%064x".format(v.code + 1) else hash
      val fileName = if (v.fault == Fault.WRONG_FILE_NAME) "/${profile.packageName}_${v.code + 1}.apk" else "/${profile.packageName}_${v.code}.apk"
      val signer = if (v.fault == Fault.WRONG_SIGNER) "00".repeat(32) else profile.apkCertificate
      val packageName = if (v.fault == Fault.WRONG_PACKAGE) "im.collie.other" else profile.packageName
      val name = if (v.fault == Fault.BAD_VERSION_NAME) "${v.name}-dev" else v.name
      val channels = if (v.channel) ""","releaseChannels":["Beta"]""" else ""
      val antiFeatures = if (v.knownVuln) ""","antiFeatures":{"KnownVuln":{}}""" else ""
      val maxSdk = v.maxSdk?.let { ""","maxSdkVersion":$it""" } ?: ""
      val abis = when (v.abi) {
        Abi.NONE_LISTED -> ""
        Abi.SUPPORTED -> ""","nativecode":["x86_64","arm64-v8a"]"""
        Abi.UNSUPPORTED -> ""","nativecode":["x86_64"]"""
      }
      """"$hash":{"file":{"name":"$fileName","size":100,"sha256":"$fileHash"}$channels$antiFeatures,""" +
        """"manifest":{"packageName":"$packageName","versionCode":${v.code},"versionName":"$name","signer":{"sha256":["$signer"]},""" +
        """"usesSdk":{"minSdkVersion":${v.minSdk}$maxSdk}$abis}}"""
    }
    return """{"repo":{"address":"${profile.repositoryUrl}","timestamp":$TIMESTAMP},""" +
      """"packages":{"${profile.packageName}":{"metadata":{"preferredSigner":"${profile.apkCertificate}"},"versions":{$versions}}}}"""
  }

  private companion object {
    const val SDK = 35
    const val TIMESTAMP = 1794370488000L
  }
}
