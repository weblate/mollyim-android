/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.WorkerThread
import org.signal.core.util.Hex
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.flags.CollieFlags
import java.io.File
import java.security.MessageDigest

internal data class VerifiedTranslationService(val component: ComponentName, val uid: Int)

internal enum class CollieglotInstallState {
  NOT_INSTALLED,
  UNAPPROVED_VERSION,
  VERIFIED
}

/** Approval is for one reviewed monolithic APK and its current signer. */
internal class CollieglotIdentity(context: Context) {
  private val packageManager = context.packageManager

  @WorkerThread
  fun installState(): CollieglotInstallState {
    if (!configured || Build.VERSION.SDK_INT < 28) return CollieglotInstallState.NOT_INSTALLED
    if (verifiedPackage() != null) return CollieglotInstallState.VERIFIED
    return try {
      packageManager.getPackageInfo(PACKAGE, 0)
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
      val info = packageManager.getServiceInfo(SERVICE, 0)
      VerifiedTranslationService(SERVICE, app.uid).takeIf {
        info.packageName == PACKAGE && info.name == SERVICE.className && info.applicationInfo.uid == app.uid && info.exported && enabled(SERVICE, info.enabled)
      }
    }.getOrNull()
  }

  @WorkerThread
  fun onboardingIntent(): Intent? {
    verifiedPackage() ?: return null
    return runCatching {
      val info = packageManager.getActivityInfo(ONBOARDING, 0)
      if (info.packageName != PACKAGE || info.name != ONBOARDING.className || !info.exported || !enabled(ONBOARDING, info.enabled)) return null

      Intent("org.collie.translation.ipc.v1.action.ONBOARD_OR_SETUP")
        .setComponent(ONBOARDING)
        .putExtra("org.collie.translation.ipc.v1.extra.CLIENT_PROTOCOL_VERSION", 1)
    }.getOrNull()
  }

  private fun enabled(component: ComponentName, manifestEnabled: Boolean): Boolean {
    return when (packageManager.getComponentEnabledSetting(component)) {
      PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> manifestEnabled
      PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
      else -> false
    }
  }

  @WorkerThread
  private fun verifiedPackage(): ApplicationInfo? {
    if (!configured || Build.VERSION.SDK_INT < 28) return null
    return runCatching {
      val info = packageManager.getPackageInfo(PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
      val app = info.applicationInfo ?: return null
      val signing = info.signingInfo ?: return null
      if (info.packageName != PACKAGE || app.packageName != PACKAGE || app.flags and ApplicationInfo.FLAG_INSTALLED == 0) return null
      if (!app.enabled || !app.splitSourceDirs.isNullOrEmpty() || !info.splitNames.isNullOrEmpty()) return null
      if (!matchesApprovedCurrentSigner(
          BuildConfig.COLLIEGLOT_SIGNER_SHA256,
          signing.hasMultipleSigners(),
          signing.apkContentsSigners?.map { it.toByteArray() }
        )
      ) return null

      val digest = MessageDigest.getInstance("SHA-256")
      File(app.sourceDir).inputStream().use { apk ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
          val count = apk.read(buffer)
          if (count == -1) break
          digest.update(buffer, 0, count)
        }
      }
      app.takeIf { Hex.toStringCondensed(digest.digest()) == BuildConfig.COLLIEGLOT_APK_SHA256 }
    }.getOrNull()
  }

  companion object {
    val configured: Boolean
      get() = Build.VERSION.SDK_INT >= 28 &&
        CollieFlags.inlineTranslation &&
        PACKAGE.isNotEmpty() &&
        BuildConfig.COLLIEGLOT_SIGNER_SHA256.isNotEmpty() &&
        BuildConfig.COLLIEGLOT_APK_SHA256.isNotEmpty()

    const val PACKAGE = BuildConfig.COLLIEGLOT_PACKAGE
    private val SERVICE = ComponentName(PACKAGE, "dev.davidv.translator.ipc.TranslationProviderService")
    private val ONBOARDING = ComponentName(PACKAGE, "dev.davidv.translator.ipc.ProviderOnboardingActivity")
  }
}

internal fun matchesApprovedCurrentSigner(approved: String, multipleSigners: Boolean, currentSigners: List<ByteArray>?): Boolean {
  if (multipleSigners || approved.isEmpty()) return false
  val signer = currentSigners?.singleOrNull() ?: return false
  return Hex.toStringCondensed(MessageDigest.getInstance("SHA-256").digest(signer)) == approved
}
