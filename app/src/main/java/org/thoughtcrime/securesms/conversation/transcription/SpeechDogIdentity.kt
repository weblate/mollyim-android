/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.transcription

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.flags.CollieFlags
import java.security.MessageDigest

/** Pins are supplied by the release configuration, not by the companion. */
internal data class SpeechDogPolicy(
  val signer: String,
  val minimumVersion: Long = 0L,
  val revokedSigners: Set<String> = emptySet()
) {
  private val normalizedRevoked: Set<String> = revokedSigners.map { it.lowercase() }.toSet()

  fun isConfigured(): Boolean = signer.isNotEmpty()

  fun isRevoked(certificateSha256: String): Boolean = certificateSha256.lowercase() in normalizedRevoked

  companion object {
    val REVOKED_SIGNERS: Set<String> = emptySet()

    fun configured() = SpeechDogPolicy(
      signer = BuildConfig.SPEECHDOG_SIGNER_SHA256,
      minimumVersion = BuildConfig.SPEECHDOG_MINIMUM_VERSION,
      revokedSigners = REVOKED_SIGNERS
    )
  }
}

internal sealed interface SpeechDogInstallStatus {
  data object NotInstalled : SpeechDogInstallStatus
  data class UpdateRequired(val installedVersion: Long, val minimumVersion: Long) : SpeechDogInstallStatus
  data class WrongKey(
    val packageName: String,
    val certificateSha256: String,
    val firstInstallTime: Long,
    val revoked: Boolean = false
  ) : SpeechDogInstallStatus
  data class Verified(
    val component: ComponentName,
    val uid: Int,
    val unofficialAllowed: Boolean = false
  ) : SpeechDogInstallStatus
}

/**
 * Off-by-default per-installation store for user-approved unofficial SpeechDog builds.
 * Keyed by (packageName, certificateSha256, firstInstallTime) so updates signed by the same
 * key continue working while reinstalls or different keys prompt again.
 */
internal class SpeechDogUnofficialApprovalStore(context: Context) {
  private val prefs = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

  fun isApproved(
    packageName: String,
    certificateSha256: String,
    firstInstallTime: Long,
    revokedSigners: Set<String> = emptySet()
  ): Boolean {
    val cert = certificateSha256.lowercase()
    if (packageName.isEmpty() || !SHA256_REGEX.matches(cert) || firstInstallTime <= 0L) return false
    if (revokedSigners.any { it.equals(cert, ignoreCase = true) }) return false
    if (!prefs.getBoolean(hasKey(packageName), false)) return false
    val storedCert = prefs.getString(certKey(packageName), null) ?: return false
    val storedInstallTime = prefs.getLong(installTimeKey(packageName), Long.MIN_VALUE)
    return storedCert == cert && storedInstallTime == firstInstallTime
  }

  fun approve(
    packageName: String,
    certificateSha256: String,
    firstInstallTime: Long,
    revokedSigners: Set<String> = emptySet()
  ): Boolean {
    val cert = certificateSha256.lowercase()
    if (packageName.isEmpty() || !SHA256_REGEX.matches(cert) || firstInstallTime <= 0L) return false
    if (revokedSigners.any { it.equals(cert, ignoreCase = true) }) {
      clear(packageName)
      return false
    }
    prefs.edit()
      .putBoolean(hasKey(packageName), true)
      .putString(certKey(packageName), cert)
      .putLong(installTimeKey(packageName), firstInstallTime)
      .apply()
    return true
  }

  fun clear(packageName: String) {
    if (packageName.isEmpty()) return
    prefs.edit()
      .remove(hasKey(packageName))
      .remove(certKey(packageName))
      .remove(installTimeKey(packageName))
      .apply()
  }

  companion object {
    const val PREFERENCES = "collie_speechdog_unofficial_approval"
    private val SHA256_REGEX = Regex("[0-9a-f]{64}")
    private fun hasKey(packageName: String) = "approved:$packageName"
    private fun certKey(packageName: String) = "cert:$packageName"
    private fun installTimeKey(packageName: String) = "first_install:$packageName"
  }
}

internal open class SpeechDogIdentity(
  context: Context,
  private val policy: SpeechDogPolicy,
  private val approvalStore: SpeechDogUnofficialApprovalStore = SpeechDogUnofficialApprovalStore(context),
  private val featureEnabled: () -> Boolean = { CollieFlags.voiceTranscription },
  private val sdkInt: Int = Build.VERSION.SDK_INT
) {
  private val packageManager = context.packageManager

  open fun status(): SpeechDogInstallStatus {
    if (!featureEnabled() || sdkInt < 28 || !policy.isConfigured()) return SpeechDogInstallStatus.NotInstalled
    val info = try {
      packageManager.getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
    } catch (_: PackageManager.NameNotFoundException) {
      return SpeechDogInstallStatus.NotInstalled
    } catch (_: RuntimeException) {
      return SpeechDogInstallStatus.NotInstalled
    }
    val app = info.applicationInfo ?: return SpeechDogInstallStatus.NotInstalled
    if (info.packageName != PACKAGE || app.packageName != PACKAGE || !app.enabled || (app.flags and ApplicationInfo.FLAG_INSTALLED) == 0) {
      return SpeechDogInstallStatus.NotInstalled
    }
    if (!app.splitSourceDirs.isNullOrEmpty() || !info.splitNames.isNullOrEmpty()) {
      return SpeechDogInstallStatus.NotInstalled
    }
    if (runCatching { packageManager.getPackagesForUid(app.uid) }.getOrNull()?.singleOrNull() != PACKAGE) {
      return SpeechDogInstallStatus.NotInstalled
    }
    val signing = info.signingInfo ?: return SpeechDogInstallStatus.NotInstalled
    if (signing.hasMultipleSigners()) return SpeechDogInstallStatus.NotInstalled
    val currentSigner = signing.apkContentsSigners?.singleOrNull()
      ?: signing.signingCertificateHistory?.lastOrNull()
      ?: return SpeechDogInstallStatus.NotInstalled
    val certSha256 = sha256(currentSigner.toByteArray())

    val revoked = policy.isRevoked(certSha256) || policy.revokedSigners.any {
      hasSigningCertificate(PACKAGE, it) ?: return SpeechDogInstallStatus.NotInstalled
    }
    if (revoked) {
      approvalStore.clear(PACKAGE)
      return SpeechDogInstallStatus.WrongKey(PACKAGE, certSha256, info.firstInstallTime, revoked = true)
    }

    val officialMatch = hasSigningCertificate(PACKAGE, policy.signer)
      ?: return SpeechDogInstallStatus.NotInstalled
    if (officialMatch) {
      // Never retain an unofficial approval once an official Collie copy is present.
      approvalStore.clear(PACKAGE)
    } else if (!approvalStore.isApproved(PACKAGE, certSha256, info.firstInstallTime, policy.revokedSigners)) {
      return SpeechDogInstallStatus.WrongKey(PACKAGE, certSha256, info.firstInstallTime, revoked = false)
    }

    if (policy.minimumVersion > 0L && info.longVersionCode < policy.minimumVersion) {
      return SpeechDogInstallStatus.UpdateRequired(info.longVersionCode, policy.minimumVersion)
    }

    val component = resolveTranscribeService(app.uid) ?: return SpeechDogInstallStatus.NotInstalled
    return SpeechDogInstallStatus.Verified(component, app.uid, unofficialAllowed = !officialMatch)
  }

  open fun service(): SpeechDogInstallStatus.Verified? = status() as? SpeechDogInstallStatus.Verified

  fun allowUnofficial(wrongKey: SpeechDogInstallStatus.WrongKey): Boolean {
    if (!featureEnabled() || sdkInt < 28 || !policy.isConfigured()) return false
    if (wrongKey.packageName != PACKAGE || wrongKey.revoked || policy.isRevoked(wrongKey.certificateSha256)) return false
    return approvalStore.approve(wrongKey.packageName, wrongKey.certificateSha256, wrongKey.firstInstallTime, policy.revokedSigners)
  }

  fun launchIntent(): Intent? = runCatching { packageManager.getLaunchIntentForPackage(PACKAGE) }.getOrNull()

  private fun hasSigningCertificate(packageName: String, sha256Hex: String): Boolean? {
    val digest = hexToBytes(sha256Hex) ?: return null
    return try {
      packageManager.hasSigningCertificate(packageName, digest, PackageManager.CERT_INPUT_SHA256)
    } catch (_: RuntimeException) {
      null
    }
  }

  private fun resolveTranscribeService(uid: Int): ComponentName? {
    val query = Intent(ACTION_TRANSCRIBE).setPackage(PACKAGE)
    @Suppress("DEPRECATION")
    val resolved = runCatching { packageManager.queryIntentServices(query, 0) }.getOrNull().orEmpty()
    val service = resolved.mapNotNull { it.serviceInfo }.singleOrNull { info ->
      if (info.packageName != PACKAGE || info.name.isNullOrBlank() || !info.exported || info.applicationInfo?.uid != uid) {
        return@singleOrNull false
      }
      val component = ComponentName(info.packageName, info.name)
      isComponentEnabled(component, info.enabled)
    } ?: return null
    return ComponentName(service.packageName, service.name)
  }

  private fun isComponentEnabled(component: ComponentName, manifestEnabled: Boolean): Boolean {
    return when (runCatching { packageManager.getComponentEnabledSetting(component) }.getOrNull()) {
      PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> manifestEnabled
      PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
      else -> false
    }
  }

  companion object {
    const val PACKAGE = "im.collie.speechdog"
    const val ACTION_TRANSCRIBE = "im.collie.speechdog.action.TRANSCRIBE"

    internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    internal fun hexToBytes(hex: String): ByteArray? {
      if (hex.length != 64) return null
      val out = ByteArray(32)
      for (i in out.indices) {
        val hi = Character.digit(hex[i * 2], 16)
        val lo = Character.digit(hex[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
      }
      return out
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
  }
}
