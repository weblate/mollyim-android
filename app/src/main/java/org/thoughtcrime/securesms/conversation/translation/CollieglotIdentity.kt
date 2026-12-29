/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.flags.CollieFlags
import java.security.MessageDigest

internal data class VerifiedTranslationService(val component: ComponentName, val uid: Int)

internal enum class CollieglotInstallState {
  NOT_INSTALLED,
  UNAPPROVED_VERSION,
  VERIFIED
}

/** Pins are supplied by the release configuration, not by the companion. */
internal data class CollieglotPolicy(
  val packageName: String,
  val signer: String,
  val minimumVersion: Long = 0L,
  val revokedSigners: Set<String> = emptySet()
) {
  private val normalizedSigner: String = signer.lowercase()
  private val normalizedRevoked: Set<String> = revokedSigners.map { it.lowercase() }.toSet()

  fun isConfigured(): Boolean =
    packageName.isNotEmpty() &&
      SHA256_REGEX.matches(normalizedSigner) &&
      minimumVersion >= 0L

  fun isApproved(certificateSha256: String): Boolean = certificateSha256.lowercase() == normalizedSigner

  fun isRevoked(certificateSha256: String): Boolean = certificateSha256.lowercase() in normalizedRevoked

  companion object {
    val REVOKED_SIGNERS: Set<String> = emptySet()
    private val SHA256_REGEX = Regex("[0-9a-f]{64}")

    fun configured() = CollieglotPolicy(
      packageName = BuildConfig.COLLIEGLOT_PACKAGE,
      signer = BuildConfig.COLLIEGLOT_SIGNER_SHA256,
      minimumVersion = BuildConfig.COLLIEGLOT_MINIMUM_VERSION,
      revokedSigners = REVOKED_SIGNERS
    )
  }
}

/**
 * Verifies the configured monolithic provider package, its signing certificate (including
 * platform-verified APK v3 rotation lineage), revocation list, UID isolation, and minimum version.
 */
internal class CollieglotIdentity(
  context: Context,
  private val policy: CollieglotPolicy = CollieglotPolicy.configured(),
  private val featureEnabled: () -> Boolean = { CollieFlags.inlineTranslation },
  private val sdkInt: Int = Build.VERSION.SDK_INT
) {
  private val packageManager = context.packageManager
  private val serviceComponent = ComponentName(policy.packageName, SERVICE_CLASS)
  private val onboardingComponent = ComponentName(policy.packageName, ONBOARDING_CLASS)

  @WorkerThread
  fun installState(): CollieglotInstallState {
    if (!isConfigured()) return CollieglotInstallState.NOT_INSTALLED
    if (verifiedPackage() != null) return CollieglotInstallState.VERIFIED
    return try {
      packageManager.getPackageInfo(policy.packageName, 0)
      CollieglotInstallState.UNAPPROVED_VERSION
    } catch (_: PackageManager.NameNotFoundException) {
      CollieglotInstallState.NOT_INSTALLED
    } catch (_: RuntimeException) {
      CollieglotInstallState.NOT_INSTALLED
    }
  }

  @WorkerThread
  fun service(): VerifiedTranslationService? {
    val app = verifiedPackage() ?: return null
    return runCatching {
      val info = packageManager.getServiceInfo(serviceComponent, 0)
      VerifiedTranslationService(serviceComponent, app.uid).takeIf {
        info.packageName == policy.packageName &&
          info.name == serviceComponent.className &&
          info.applicationInfo?.uid == app.uid &&
          info.exported &&
          enabled(serviceComponent, info.enabled)
      }
    }.getOrNull()
  }

  @WorkerThread
  fun onboardingIntent(): Intent? {
    verifiedPackage() ?: return null
    return runCatching {
      val info = packageManager.getActivityInfo(onboardingComponent, 0)
      if (
        info.packageName != policy.packageName ||
        info.name != onboardingComponent.className ||
        !info.exported ||
        !enabled(onboardingComponent, info.enabled)
      ) {
        return null
      }

      Intent("org.collie.translation.ipc.v1.action.ONBOARD_OR_SETUP")
        .setComponent(onboardingComponent)
        .putExtra("org.collie.translation.ipc.v1.extra.CLIENT_PROTOCOL_VERSION", 1)
    }.getOrNull()
  }

  private fun isConfigured(): Boolean =
    sdkInt >= 28 &&
      Build.VERSION.SDK_INT >= 28 &&
      featureEnabled() &&
      policy.isConfigured()

  private fun enabled(component: ComponentName, manifestEnabled: Boolean): Boolean {
    return when (runCatching { packageManager.getComponentEnabledSetting(component) }.getOrNull()) {
      PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> manifestEnabled
      PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
      else -> false
    }
  }

  @RequiresApi(28)
  private fun hasSigningCertificate(packageName: String, sha256Hex: String): Boolean? {
    val digest = hexToBytes(sha256Hex) ?: return null
    return runCatching {
      packageManager.hasSigningCertificate(packageName, digest, PackageManager.CERT_INPUT_SHA256)
    }.getOrNull()
  }

  @RequiresApi(28)
  private fun hasRevokedCertificate(
    packageName: String,
    currentSha256: String,
    historySha256s: List<String>
  ): Boolean {
    if (policy.isRevoked(currentSha256)) return true
    if (historySha256s.any { policy.isRevoked(it) }) return true
    return policy.revokedSigners.any { revokedHex ->
      // Fail closed if the revocation lookup throws or encounters a malformed digest.
      hasSigningCertificate(packageName, revokedHex) != false
    }
  }

  @RequiresApi(28)
  private fun matchesRevision(
    expectedInfo: PackageInfo,
    expectedApp: ApplicationInfo,
    expectedSignerSha256: String,
    actualInfo: PackageInfo
  ): Boolean {
    val actualApp = actualInfo.applicationInfo ?: return false
    val actualSigning = actualInfo.signingInfo ?: return false
    if (actualInfo.packageName != policy.packageName || actualApp.packageName != policy.packageName) return false
    if (actualSigning.hasMultipleSigners()) return false
    val actualSigner = actualSigning.apkContentsSigners?.singleOrNull() ?: return false
    return actualInfo.longVersionCode == expectedInfo.longVersionCode &&
      actualInfo.lastUpdateTime == expectedInfo.lastUpdateTime &&
      actualApp.uid == expectedApp.uid &&
      actualApp.sourceDir == expectedApp.sourceDir &&
      sha256(actualSigner.toByteArray()) == expectedSignerSha256
  }

  @WorkerThread
  private fun verifiedPackage(): ApplicationInfo? {
    if (!isConfigured() || Build.VERSION.SDK_INT < 28) return null
    return verifiedPackageApi28()
  }

  @WorkerThread
  @RequiresApi(28)
  private fun verifiedPackageApi28(): ApplicationInfo? {
    return runCatching {
      val info = packageManager.getPackageInfo(policy.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
      val app = info.applicationInfo ?: return null
      val signing = info.signingInfo ?: return null
      if (info.packageName != policy.packageName || app.packageName != policy.packageName) return null
      if (!app.enabled || (app.flags and ApplicationInfo.FLAG_INSTALLED) == 0) return null
      if (!info.sharedUserId.isNullOrEmpty()) return null
      if (packageManager.getPackagesForUid(app.uid)?.singleOrNull() != policy.packageName) return null
      if (!app.splitSourceDirs.isNullOrEmpty() || !info.splitNames.isNullOrEmpty()) return null
      if (signing.hasMultipleSigners()) return null

      val currentSigner = signing.apkContentsSigners?.singleOrNull() ?: return null
      val currentSha256 = sha256(currentSigner.toByteArray())
      val historySha256s = signing.signingCertificateHistory?.map { sha256(it.toByteArray()) }.orEmpty()
      if (!policy.isApproved(currentSha256) && historySha256s.none { policy.isApproved(it) }) return null
      if (hasRevokedCertificate(policy.packageName, currentSha256, historySha256s)) return null
      if (hasSigningCertificate(policy.packageName, policy.signer) != true) return null

      if (policy.minimumVersion > 0L && info.longVersionCode < policy.minimumVersion) return null

      val postInfo = packageManager.getPackageInfo(policy.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
      if (!matchesRevision(info, app, currentSha256, postInfo)) return null

      app
    }.getOrNull()
  }

  companion object {
    val configured: Boolean
      get() = Build.VERSION.SDK_INT >= 28 &&
        CollieFlags.inlineTranslation &&
        CollieglotPolicy.configured().isConfigured()

    const val PACKAGE = BuildConfig.COLLIEGLOT_PACKAGE
    private const val SERVICE_CLASS = "dev.davidv.translator.ipc.TranslationProviderService"
    private const val ONBOARDING_CLASS = "dev.davidv.translator.ipc.ProviderOnboardingActivity"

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
