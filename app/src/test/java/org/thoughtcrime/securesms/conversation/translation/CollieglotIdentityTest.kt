/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class CollieglotIdentityTest {
  private val pkg = "org.collieglot.translator"
  private val serviceClass = "dev.davidv.translator.ipc.TranslationProviderService"
  private val onboardingClass = "dev.davidv.translator.ipc.ProviderOnboardingActivity"

  private val approvedBytes = byteArrayOf(1, 2, 3, 4)
  private val rotatedBytes = byteArrayOf(5, 6, 7, 8)
  private val wrongBytes = byteArrayOf(9, 10, 11, 12)
  private val revokedBytes = byteArrayOf(13, 14, 15, 16)

  private val approvedHex = CollieglotIdentity.sha256(approvedBytes)
  private val revokedHex = CollieglotIdentity.sha256(revokedBytes)

  private fun buildPackageInfo(
    versionCode: Long = 41L,
    lastUpdateTime: Long = 1_700_000_000_000L,
    uid: Int = 10_123,
    sourceDir: String = "/data/app/$pkg/base.apk",
    enabled: Boolean = true,
    installedFlag: Boolean = true,
    sharedUserId: String? = null,
    splitSourceDirs: Array<String>? = null,
    splitNames: Array<String>? = null,
    hasMultipleSigners: Boolean = false,
    currentSigners: List<ByteArray>? = listOf(approvedBytes),
    signingHistory: List<ByteArray>? = listOf(approvedBytes)
  ): PackageInfo {
    val appInfo = ApplicationInfo().apply {
      packageName = pkg
      this.enabled = enabled
      flags = if (installedFlag) ApplicationInfo.FLAG_INSTALLED else 0
      this.uid = uid
      this.sourceDir = sourceDir
      this.splitSourceDirs = splitSourceDirs
    }
    val signing = mockk<SigningInfo>()
    every { signing.hasMultipleSigners() } returns hasMultipleSigners
    every { signing.apkContentsSigners } returns currentSigners?.map(::Signature)?.toTypedArray()
    every { signing.signingCertificateHistory } returns signingHistory?.map(::Signature)?.toTypedArray()

    return PackageInfo().apply {
      packageName = pkg
      applicationInfo = appInfo
      this.signingInfo = signing
      this.sharedUserId = sharedUserId
      if (splitNames != null) this.splitNames = splitNames
      longVersionCode = versionCode
      this.lastUpdateTime = lastUpdateTime
    }
  }

  private fun mockContext(
    installed: Boolean = true,
    versionCode: Long = 41L,
    lastUpdateTime: Long = 1_700_000_000_000L,
    uid: Int = 10_123,
    sourceDir: String = "/data/app/$pkg/base.apk",
    enabled: Boolean = true,
    installedFlag: Boolean = true,
    sharedUserId: String? = null,
    packagesForUid: Array<String>? = arrayOf(pkg),
    splitSourceDirs: Array<String>? = null,
    splitNames: Array<String>? = null,
    hasMultipleSigners: Boolean = false,
    currentSigners: List<ByteArray>? = listOf(approvedBytes),
    signingHistory: List<ByteArray>? = listOf(approvedBytes),
    postCheckPackageInfo: PackageInfo? = null,
    hasApprovedCert: Boolean = true,
    hasRevokedCert: Boolean = false,
    hasSigningCertError: Throwable? = null,
    revokedCertError: Throwable? = null,
    serviceExported: Boolean = true,
    serviceEnabled: Boolean = true,
    serviceUid: Int = uid,
    onboardingExported: Boolean = true,
    onboardingEnabled: Boolean = true
  ): Context {
    val pm = mockk<PackageManager>(relaxed = true)
    if (!installed) {
      every { pm.getPackageInfo(pkg, any<Int>()) } throws PackageManager.NameNotFoundException(pkg)
    } else {
      val pkgInfo = buildPackageInfo(
        versionCode = versionCode,
        lastUpdateTime = lastUpdateTime,
        uid = uid,
        sourceDir = sourceDir,
        enabled = enabled,
        installedFlag = installedFlag,
        sharedUserId = sharedUserId,
        splitSourceDirs = splitSourceDirs,
        splitNames = splitNames,
        hasMultipleSigners = hasMultipleSigners,
        currentSigners = currentSigners,
        signingHistory = signingHistory
      )
      if (postCheckPackageInfo == null) {
        every { pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES) } returns pkgInfo
      } else {
        var lookupCount = 0
        every { pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES) } answers {
          if (lookupCount++ % 2 == 0) pkgInfo else postCheckPackageInfo
        }
      }
      every { pm.getPackageInfo(pkg, 0) } returns pkgInfo
      every { pm.getPackagesForUid(uid) } returns packagesForUid
      every { pm.hasSigningCertificate(pkg, any<ByteArray>(), PackageManager.CERT_INPUT_SHA256) } answers {
        hasSigningCertError?.let { throw it }
        val digest = secondArg<ByteArray>()
        when {
          digest.contentEquals(CollieglotIdentity.hexToBytes(approvedHex)!!) -> hasApprovedCert
          digest.contentEquals(CollieglotIdentity.hexToBytes(revokedHex)!!) -> {
            revokedCertError?.let { throw it }
            hasRevokedCert
          }
          else -> false
        }
      }

      val svcInfo = ServiceInfo().apply {
        packageName = pkg
        name = serviceClass
        exported = serviceExported
        this.enabled = serviceEnabled
        applicationInfo = ApplicationInfo().apply {
          packageName = pkg
          this.uid = serviceUid
        }
      }
      every { pm.getServiceInfo(ComponentName(pkg, serviceClass), 0) } returns svcInfo
      every { pm.getComponentEnabledSetting(ComponentName(pkg, serviceClass)) } returns PackageManager.COMPONENT_ENABLED_STATE_DEFAULT

      val activityInfo = ActivityInfo().apply {
        packageName = pkg
        name = onboardingClass
        exported = onboardingExported
        this.enabled = onboardingEnabled
      }
      every { pm.getActivityInfo(ComponentName(pkg, onboardingClass), 0) } returns activityInfo
      every { pm.getComponentEnabledSetting(ComponentName(pkg, onboardingClass)) } returns PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
    }

    val context = mockk<Context>(relaxed = true)
    every { context.packageManager } returns pm
    return context
  }

  private fun identity(
    context: Context,
    policy: CollieglotPolicy = CollieglotPolicy(pkg, approvedHex, minimumVersion = 41L),
    featureEnabled: Boolean = true,
    sdkInt: Int = 34
  ) = CollieglotIdentity(context, policy, featureEnabled = { featureEnabled }, sdkInt = sdkInt)

  @Test
  fun validPinnedCollieglotVerifiesServiceAndOnboarding() {
    val id = identity(mockContext(versionCode = 41L))
    assertEquals(CollieglotInstallState.VERIFIED, id.installState())
    assertEquals(VerifiedTranslationService(ComponentName(pkg, serviceClass), 10_123), id.service())
    assertNotNull(id.onboardingIntent())
  }

  @Test
  fun disabledFeatureUnsupportedSdkOrInvalidPolicyReportsNotInstalled() {
    val ctx = mockContext()
    assertEquals(CollieglotInstallState.NOT_INSTALLED, identity(ctx, featureEnabled = false).installState())
    assertEquals(CollieglotInstallState.NOT_INSTALLED, identity(ctx, sdkInt = 27).installState())
    assertEquals(CollieglotInstallState.NOT_INSTALLED, identity(ctx, policy = CollieglotPolicy(pkg, "")).installState())
    assertEquals(CollieglotInstallState.NOT_INSTALLED, identity(ctx, policy = CollieglotPolicy("", approvedHex)).installState())
    assertEquals(CollieglotInstallState.NOT_INSTALLED, identity(ctx, policy = CollieglotPolicy(pkg, "not-hex")).installState())
    assertEquals(CollieglotInstallState.NOT_INSTALLED, identity(ctx, policy = CollieglotPolicy(pkg, approvedHex, minimumVersion = -1L)).installState())
  }

  @Test
  fun missingPackageReportsNotInstalled() {
    val id = identity(mockContext(installed = false))
    assertEquals(CollieglotInstallState.NOT_INSTALLED, id.installState())
    assertNull(id.service())
    assertNull(id.onboardingIntent())
  }

  @Test
  fun rotatedV3SignerPassesViaHasSigningCertificate() {
    val ctx = mockContext(
      currentSigners = listOf(rotatedBytes),
      signingHistory = listOf(approvedBytes, rotatedBytes),
      hasApprovedCert = true
    )
    val id = identity(ctx)
    assertEquals(CollieglotInstallState.VERIFIED, id.installState())
    assertNotNull(id.service())
  }

  @Test
  fun wrongSignerIsRejected() {
    val ctx = mockContext(
      currentSigners = listOf(wrongBytes),
      signingHistory = listOf(wrongBytes),
      hasApprovedCert = false
    )
    val id = identity(ctx)
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, id.installState())
    assertNull(id.service())
    assertNull(id.onboardingIntent())
  }

  @Test
  fun multiSignerOrMissingCurrentSignerIsRejected() {
    val multiCtx = mockContext(
      hasMultipleSigners = true,
      currentSigners = listOf(approvedBytes, rotatedBytes),
      hasApprovedCert = true
    )
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(multiCtx).installState())
    assertNull(identity(multiCtx).service())

    val emptySignersCtx = mockContext(currentSigners = emptyList(), hasApprovedCert = true)
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(emptySignersCtx).installState())

    val nullSignersCtx = mockContext(currentSigners = null, hasApprovedCert = true)
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(nullSignersCtx).installState())
  }

  @Test
  fun revokedCurrentSignerOrLineageSignerIsRejected() {
    val policy = CollieglotPolicy(pkg, approvedHex, minimumVersion = 41L, revokedSigners = setOf(revokedHex))

    val revokedCurrent = mockContext(
      currentSigners = listOf(revokedBytes),
      signingHistory = listOf(approvedBytes, revokedBytes),
      hasApprovedCert = true,
      hasRevokedCert = true
    )
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(revokedCurrent, policy).installState())
    assertNull(identity(revokedCurrent, policy).service())

    val revokedHistory = mockContext(
      currentSigners = listOf(rotatedBytes),
      signingHistory = listOf(approvedBytes, revokedBytes, rotatedBytes),
      hasApprovedCert = true,
      hasRevokedCert = false
    )
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(revokedHistory, policy).installState())
    assertNull(identity(revokedHistory, policy).service())

    val revokedLineageOnly = mockContext(
      currentSigners = listOf(rotatedBytes),
      signingHistory = listOf(approvedBytes, rotatedBytes),
      hasApprovedCert = true,
      hasRevokedCert = true
    )
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(revokedLineageOnly, policy).installState())
    assertNull(identity(revokedLineageOnly, policy).service())

    val malformedRevokedPolicy = CollieglotPolicy(pkg, approvedHex, minimumVersion = 41L, revokedSigners = setOf("bad"))
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(mockContext(), malformedRevokedPolicy).installState())
  }

  @Test
  fun certificateLookupErrorFailsClosed() {
    val ctx = mockContext(hasSigningCertError = RuntimeException("binder died"))
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(ctx).installState())
    assertNull(identity(ctx).service())

    val revokedErrorCtx = mockContext(
      hasApprovedCert = true,
      revokedCertError = RuntimeException("binder died")
    )
    val policyWithRevoked = CollieglotPolicy(pkg, approvedHex, minimumVersion = 41L, revokedSigners = setOf(revokedHex))
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(revokedErrorCtx, policyWithRevoked).installState())
    assertNull(identity(revokedErrorCtx, policyWithRevoked).service())
  }

  @Test
  fun approvedPinAbsentFromSigningSnapshotIsRejected() {
    val ctx = mockContext(
      currentSigners = listOf(wrongBytes),
      signingHistory = listOf(wrongBytes),
      hasApprovedCert = true
    )
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(ctx).installState())
    assertNull(identity(ctx).service())
  }

  @Test
  fun packageRevisionChangeAcrossLookupsIsRejected() {
    val changedRevisions = listOf(
      buildPackageInfo(versionCode = 42L),
      buildPackageInfo(lastUpdateTime = 1_700_000_000_001L),
      buildPackageInfo(uid = 10_999),
      buildPackageInfo(sourceDir = "/data/app/$pkg-updated/base.apk"),
      buildPackageInfo(currentSigners = listOf(rotatedBytes), signingHistory = listOf(approvedBytes, rotatedBytes))
    )
    changedRevisions.forEach { postInfo ->
      val ctx = mockContext(postCheckPackageInfo = postInfo)
      assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(ctx).installState())
      assertNull(identity(ctx).service())
    }
  }

  @Test
  fun belowMinimumVersionIsRejected() {
    val ctx = mockContext(versionCode = 40L)
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(ctx, CollieglotPolicy(pkg, approvedHex, minimumVersion = 41L)).installState())
    assertNull(identity(ctx, CollieglotPolicy(pkg, approvedHex, minimumVersion = 41L)).service())
    assertNotNull(identity(ctx, CollieglotPolicy(pkg, approvedHex, minimumVersion = 0L)).service())
  }

  @Test
  fun splitApkIsRejected() {
    val splitDirsCtx = mockContext(splitSourceDirs = arrayOf("/data/app/split_config.arm64_v8a.apk"))
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(splitDirsCtx).installState())
    assertNull(identity(splitDirsCtx).service())

    val splitNamesCtx = mockContext(splitNames = arrayOf("config.arm64_v8a"))
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(splitNamesCtx).installState())
    assertNull(identity(splitNamesCtx).service())
  }

  @Test
  fun sharedUserIdAndSharedUidAreRejected() {
    val sharedUserIdCtx = mockContext(sharedUserId = "org.example.shared")
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(sharedUserIdCtx).installState())
    assertNull(identity(sharedUserIdCtx).service())

    val sharedUidCtx = mockContext(packagesForUid = arrayOf(pkg, "org.example.other"))
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(sharedUidCtx).installState())
    assertNull(identity(sharedUidCtx).service())

    val throwingUidCtx = mockContext()
    every { throwingUidCtx.packageManager.getPackagesForUid(any()) } throws RuntimeException("binder died")
    assertEquals(CollieglotInstallState.UNAPPROVED_VERSION, identity(throwingUidCtx).installState())
    assertNull(identity(throwingUidCtx).service())
  }

  @Test
  fun unexportedDisabledOrMismatchedUidComponentIsRejected() {
    assertNull(identity(mockContext(serviceExported = false)).service())
    assertNull(identity(mockContext(serviceEnabled = false)).service())
    assertNull(identity(mockContext(serviceUid = 99_999)).service())
    assertNull(identity(mockContext(onboardingExported = false)).onboardingIntent())
    assertNull(identity(mockContext(onboardingEnabled = false)).onboardingIntent())

    val throwingComponentCtx = mockContext()
    every { throwingComponentCtx.packageManager.getComponentEnabledSetting(any()) } throws IllegalArgumentException("missing component")
    assertNull(identity(throwingComponentCtx).service())
    assertNull(identity(throwingComponentCtx).onboardingIntent())
  }
}
