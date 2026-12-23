/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.transcription

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.BuildConfig
import java.io.File
import java.security.MessageDigest

/** Pins are supplied by the release configuration, not by the companion. */
internal data class SpeechDogPolicy(val signer: String, val apkHashes: Set<String>, val minimumVersion: Long) {
  fun isConfigured() = signer.isNotEmpty() && apkHashes.isNotEmpty() && minimumVersion > 0

  companion object {
    fun configured() = SpeechDogPolicy(BuildConfig.SPEECHDOG_SIGNER_SHA256, setOf(BuildConfig.SPEECHDOG_APK_SHA256).filter { it.isNotEmpty() }.toSet(), BuildConfig.SPEECHDOG_MINIMUM_VERSION)
  }
}

internal data class VerifiedSpeechDog(val component: ComponentName, val uid: Int)

internal class SpeechDogIdentity(context: Context, private val policy: SpeechDogPolicy) {
  private val packageManager = context.packageManager

  fun service(): VerifiedSpeechDog? {
    if (!CollieFlags.voiceTranscription || Build.VERSION.SDK_INT < 28 || policy.signer.isEmpty() || policy.apkHashes.isEmpty() || policy.minimumVersion <= 0) return null
    return runCatching {
      val info = packageManager.getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
      val app = info.applicationInfo ?: return null
      val signing = info.signingInfo ?: return null
      if (info.packageName != PACKAGE || app.packageName != PACKAGE || !app.enabled || app.flags and ApplicationInfo.FLAG_INSTALLED == 0) return null
      if (!app.splitSourceDirs.isNullOrEmpty() || !info.splitNames.isNullOrEmpty() || info.longVersionCode < policy.minimumVersion) return null
      if (packageManager.getPackagesForUid(app.uid)?.singleOrNull() != PACKAGE) return null
      if (signing.hasMultipleSigners()) return null
      val signer = signing.apkContentsSigners?.singleOrNull() ?: return null
      if (sha256(signer.toByteArray()) != policy.signer) return null
      val apkHash = File(app.sourceDir).inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16384)
        while (true) {
          val count = input.read(buffer)
          if (count < 0) break
          digest.update(buffer, 0, count)
        }
        digest.digest().toHex()
      }
      if (apkHash !in policy.apkHashes) return null
      val current = packageManager.getPackageInfo(PACKAGE, 0)
      if (current.lastUpdateTime != info.lastUpdateTime || current.applicationInfo?.sourceDir != app.sourceDir) return null
      val service = packageManager.getServiceInfo(COMPONENT, 0)
      val enabled = when (packageManager.getComponentEnabledSetting(COMPONENT)) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> service.enabled
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        else -> false
      }
      if (!service.exported || !enabled || service.packageName != PACKAGE || service.name != COMPONENT.className || service.applicationInfo.uid != app.uid) return null
      VerifiedSpeechDog(COMPONENT, app.uid)
    }.getOrNull()
  }

  companion object {
    const val PACKAGE = "org.speechdog.offline"
    private val COMPONENT = ComponentName(PACKAGE, "$PACKAGE.ipc.TranscriptionService")
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
  }
}
