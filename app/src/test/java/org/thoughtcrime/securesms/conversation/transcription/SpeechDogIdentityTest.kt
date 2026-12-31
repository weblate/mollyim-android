/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class SpeechDogIdentityTest {
  private val officialBytes = byteArrayOf(1, 2, 3, 4)
  private val unofficialBytes = byteArrayOf(5, 6, 7, 8)
  private val otherUnofficialBytes = byteArrayOf(9, 10, 11, 12)
  private val revokedBytes = byteArrayOf(13, 14, 15, 16)

  private val officialHex = SpeechDogIdentity.sha256(officialBytes)
  private val unofficialHex = SpeechDogIdentity.sha256(unofficialBytes)
  private val otherUnofficialHex = SpeechDogIdentity.sha256(otherUnofficialBytes)
  private val revokedHex = SpeechDogIdentity.sha256(revokedBytes)

  private lateinit var appContext: Application
  private lateinit var approvalStore: SpeechDogUnofficialApprovalStore

  @Before
  fun setUp() {
    appContext = ApplicationProvider.getApplicationContext()
    approvalStore = SpeechDogUnofficialApprovalStore(appContext)
    approvalStore.clear(SpeechDogIdentity.PACKAGE)
  }

  private fun mockContext(
    installed: Boolean = true,
    versionCode: Long = 10L,
    firstInstallTime: Long = 1_700_000_000_000L,
    uid: Int = 10_042,
    signerBytes: ByteArray = officialBytes,
    hasMultipleSigners: Boolean = false,
    hasOfficialCert: Boolean = true,
    hasRevokedCert: Boolean = false,
    splitSourceDirs: Array<String>? = null,
    splitNames: Array<String>? = null,
    serviceExported: Boolean = true,
    serviceEnabled: Boolean = true,
    serviceUid: Int = uid,
    servicePackage: String = SpeechDogIdentity.PACKAGE,
    serviceName: String = "${SpeechDogIdentity.PACKAGE}.ipc.TranscriptionService",
    packagesForUid: Array<String>? = arrayOf(SpeechDogIdentity.PACKAGE)
  ): Context {
    val pm = mockk<PackageManager>(relaxed = true)
    if (!installed) {
      every { pm.getPackageInfo(SpeechDogIdentity.PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES) } throws
        PackageManager.NameNotFoundException(SpeechDogIdentity.PACKAGE)
    } else {
      val appInfo = ApplicationInfo().apply {
        packageName = SpeechDogIdentity.PACKAGE
        enabled = true
        flags = ApplicationInfo.FLAG_INSTALLED
        this.uid = uid
        this.splitSourceDirs = splitSourceDirs
      }
      val signing = mockk<SigningInfo>()
      every { signing.hasMultipleSigners() } returns hasMultipleSigners
      val signature = Signature(signerBytes)
      every { signing.apkContentsSigners } returns if (hasMultipleSigners) arrayOf(signature, Signature(unofficialBytes)) else arrayOf(signature)
      every { signing.signingCertificateHistory } returns arrayOf(signature)

      val pkgInfo = PackageInfo().apply {
        packageName = SpeechDogIdentity.PACKAGE
        applicationInfo = appInfo
        this.signingInfo = signing
        this.firstInstallTime = firstInstallTime
        if (splitNames != null) this.splitNames = splitNames
        longVersionCode = versionCode
      }
      every { pm.getPackageInfo(SpeechDogIdentity.PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES) } returns pkgInfo
      every { pm.getPackagesForUid(uid) } returns packagesForUid
      every { pm.hasSigningCertificate(SpeechDogIdentity.PACKAGE, any<ByteArray>(), PackageManager.CERT_INPUT_SHA256) } answers {
        val digest = secondArg<ByteArray>()
        when {
          digest.contentEquals(SpeechDogIdentity.hexToBytes(officialHex)!!) -> hasOfficialCert
          digest.contentEquals(SpeechDogIdentity.hexToBytes(revokedHex)!!) -> hasRevokedCert
          else -> false
        }
      }
      val svcAppInfo = ApplicationInfo().apply {
        packageName = servicePackage
        this.uid = serviceUid
      }
      val svcInfo = ServiceInfo().apply {
        packageName = servicePackage
        name = serviceName
        exported = serviceExported
        enabled = serviceEnabled
        applicationInfo = svcAppInfo
      }
      val resolveInfo = ResolveInfo().apply { serviceInfo = svcInfo }
      @Suppress("DEPRECATION")
      every { pm.queryIntentServices(match<Intent> { it.action == SpeechDogIdentity.ACTION_TRANSCRIBE && it.`package` == SpeechDogIdentity.PACKAGE }, 0) } returns listOf(resolveInfo)
      every { pm.getComponentEnabledSetting(ComponentName(servicePackage, serviceName)) } returns PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
    }

    val context = mockk<Context>(relaxed = true)
    every { context.packageManager } returns pm
    every { context.applicationContext } returns appContext
    return context
  }

  private fun identity(
    context: Context,
    policy: SpeechDogPolicy = SpeechDogPolicy(officialHex, minimumVersion = 0L),
    enabled: Boolean = true,
    sdkInt: Int = 34
  ) = SpeechDogIdentity(context, policy, approvalStore, featureEnabled = { enabled }, sdkInt = sdkInt)

  @Test
  fun `missing package reports NotInstalled`() {
    val id = identity(mockContext(installed = false))
    assertEquals(SpeechDogInstallStatus.NotInstalled, id.status())
    assertNull(id.service())
  }

  @Test
  fun `disabled feature flag or unconfigured policy reports NotInstalled`() {
    val ctx = mockContext()
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(ctx, enabled = false).status())
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(ctx, sdkInt = 27).status())
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(ctx, policy = SpeechDogPolicy("")).status())
  }

  @Test
  fun `official signer verifies monolithic APK via hasSigningCertificate`() {
    val ctx = mockContext(
      versionCode = 10L,
      splitSourceDirs = emptyArray(),
      splitNames = emptyArray()
    )
    val status = identity(ctx, SpeechDogPolicy(officialHex, minimumVersion = 10L)).status()
    assertEquals(
      SpeechDogInstallStatus.Verified(
        ComponentName(SpeechDogIdentity.PACKAGE, "${SpeechDogIdentity.PACKAGE}.ipc.TranscriptionService"),
        10_042,
        unofficialAllowed = false
      ),
      status
    )
  }

  @Test
  fun `split APKs are rejected as NotInstalled`() {
    val splitDirOnly = mockContext(splitSourceDirs = arrayOf("/data/app/split_config.arm64_v8a.apk"))
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(splitDirOnly).status())

    val splitNameOnly = mockContext(splitNames = arrayOf("config.arm64_v8a"))
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(splitNameOnly).status())

    val bothSplits = mockContext(
      splitSourceDirs = arrayOf("/data/app/split_config.arm64_v8a.apk"),
      splitNames = arrayOf("config.arm64_v8a")
    )
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(bothSplits).status())
  }

  @Test
  fun `v3 rotated official lineage verifies via hasSigningCertificate`() {
    // Current APK signer differs from original pinned key, but PackageManager.hasSigningCertificate confirms rotation lineage.
    val ctx = mockContext(signerBytes = unofficialBytes, hasOfficialCert = true)
    val status = identity(ctx, SpeechDogPolicy(officialHex)).status()
    assertTrue(status is SpeechDogInstallStatus.Verified)
    assertFalse((status as SpeechDogInstallStatus.Verified).unofficialAllowed)
  }

  @Test
  fun `multi-signer APK is rejected even when official certificate is present`() {
    val ctx = mockContext(hasMultipleSigners = true, hasOfficialCert = true)
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(ctx).status())
  }

  @Test
  fun `installed version below minimum floor reports UpdateRequired`() {
    val ctx = mockContext(versionCode = 4L)
    val status = identity(ctx, SpeechDogPolicy(officialHex, minimumVersion = 5L)).status()
    assertEquals(SpeechDogInstallStatus.UpdateRequired(installedVersion = 4L, minimumVersion = 5L), status)
  }

  @Test
  fun `zero minimum version allows any version`() {
    val ctx = mockContext(versionCode = 1L)
    assertNotNull(identity(ctx, SpeechDogPolicy(officialHex, minimumVersion = 0L)).service())
  }

  @Test
  fun `wrong key is reported and off by default`() {
    val ctx = mockContext(signerBytes = unofficialBytes, hasOfficialCert = false, firstInstallTime = 123_456L)
    val status = identity(ctx).status()
    assertEquals(
      SpeechDogInstallStatus.WrongKey(SpeechDogIdentity.PACKAGE, unofficialHex, 123_456L, revoked = false),
      status
    )
    assertNull(identity(ctx).service())
  }

  @Test
  fun `use anyway persists across same-key updates and invalidates on reinstall or key change`() {
    val policy = SpeechDogPolicy(officialHex, minimumVersion = 5L)
    val initialCtx = mockContext(
      versionCode = 5L,
      firstInstallTime = 111_000L,
      signerBytes = unofficialBytes,
      hasOfficialCert = false
    )
    val id1 = identity(initialCtx, policy)
    val wrongKey = id1.status() as SpeechDogInstallStatus.WrongKey
    assertTrue(id1.allowUnofficial(wrongKey))

    val verified1 = id1.status() as SpeechDogInstallStatus.Verified
    assertTrue(verified1.unofficialAllowed)

    // In-place update signed with the same key keeps firstInstallTime unchanged: stays approved.
    val updatedCtx = mockContext(
      versionCode = 6L,
      firstInstallTime = 111_000L,
      signerBytes = unofficialBytes,
      hasOfficialCert = false
    )
    val verifiedAfterUpdate = identity(updatedCtx, policy).status() as SpeechDogInstallStatus.Verified
    assertTrue(verifiedAfterUpdate.unofficialAllowed)

    // Uninstall + reinstall with the same key changes firstInstallTime: must prompt again.
    val reinstalledCtx = mockContext(
      versionCode = 6L,
      firstInstallTime = 222_000L,
      signerBytes = unofficialBytes,
      hasOfficialCert = false
    )
    val afterReinstall = identity(reinstalledCtx, policy).status()
    assertEquals(
      SpeechDogInstallStatus.WrongKey(SpeechDogIdentity.PACKAGE, unofficialHex, 222_000L, revoked = false),
      afterReinstall
    )

    // Different signing key (even with the old firstInstallTime): must prompt again.
    val differentKeyCtx = mockContext(
      versionCode = 6L,
      firstInstallTime = 111_000L,
      signerBytes = otherUnofficialBytes,
      hasOfficialCert = false
    )
    val afterKeyChange = identity(differentKeyCtx, policy).status()
    assertEquals(
      SpeechDogInstallStatus.WrongKey(SpeechDogIdentity.PACKAGE, otherUnofficialHex, 111_000L, revoked = false),
      afterKeyChange
    )
  }

  @Test
  fun `verifying official copy clears prior unofficial approval so it never auto-switches`() {
    val policy = SpeechDogPolicy(officialHex)
    val unofficialCtx = mockContext(firstInstallTime = 111_000L, signerBytes = unofficialBytes, hasOfficialCert = false)
    val idUnofficial = identity(unofficialCtx, policy)
    assertTrue(idUnofficial.allowUnofficial(idUnofficial.status() as SpeechDogInstallStatus.WrongKey))
    assertTrue(idUnofficial.status() is SpeechDogInstallStatus.Verified)

    // Official copy verified -> clears stored unofficial approval.
    val officialCtx = mockContext(firstInstallTime = 111_000L, signerBytes = officialBytes, hasOfficialCert = true)
    val officialStatus = identity(officialCtx, policy).status() as SpeechDogInstallStatus.Verified
    assertFalse(officialStatus.unofficialAllowed)

    // Unofficial copy returns (even with same install time): must NOT auto-approve.
    assertTrue(identity(unofficialCtx, policy).status() is SpeechDogInstallStatus.WrongKey)
  }

  @Test
  fun `revoked signer is blocked from use anyway even if previously approved`() {
    // Simulate a cert that was previously approved before being added to the revoked list.
    assertTrue(approvalStore.approve(SpeechDogIdentity.PACKAGE, revokedHex, 111_000L))
    val policy = SpeechDogPolicy(officialHex, revokedSigners = setOf(revokedHex))
    val ctx = mockContext(
      firstInstallTime = 111_000L,
      signerBytes = revokedBytes,
      hasOfficialCert = false,
      hasRevokedCert = true
    )
    val id = identity(ctx, policy)
    val status = id.status()
    assertEquals(
      SpeechDogInstallStatus.WrongKey(SpeechDogIdentity.PACKAGE, revokedHex, 111_000L, revoked = true),
      status
    )
    assertFalse(id.allowUnofficial(status as SpeechDogInstallStatus.WrongKey))
    assertFalse(id.allowUnofficial(status.copy(revoked = false)))
    assertNull(id.service())
  }

  @Test
  fun `unexported disabled or mismatched-uid service is rejected`() {
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(mockContext(serviceExported = false)).status())
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(mockContext(serviceEnabled = false)).status())
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(mockContext(serviceUid = 99_999)).status())
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(mockContext(packagesForUid = arrayOf(SpeechDogIdentity.PACKAGE, "other.pkg"))).status())
  }

  @Test
  fun `package manager runtime exceptions fail closed as NotInstalled`() {
    val throwingUidCtx = mockContext()
    every { throwingUidCtx.packageManager.getPackagesForUid(any()) } throws RuntimeException("binder died")
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(throwingUidCtx).status())

    val throwingComponentCtx = mockContext()
    every { throwingComponentCtx.packageManager.getComponentEnabledSetting(any()) } throws IllegalArgumentException("missing component")
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(throwingComponentCtx).status())
  }

  @Test
  fun `hasSigningCertificate runtime exceptions fail closed as NotInstalled`() {
    val officialDigest = SpeechDogIdentity.hexToBytes(officialHex)!!
    val revokedDigest = SpeechDogIdentity.hexToBytes(revokedHex)!!
    val policy = SpeechDogPolicy(officialHex, revokedSigners = setOf(revokedHex))

    val throwingOfficialCtx = mockContext(signerBytes = officialBytes, hasOfficialCert = true)
    every {
      throwingOfficialCtx.packageManager.hasSigningCertificate(
        SpeechDogIdentity.PACKAGE,
        match<ByteArray> { it.contentEquals(officialDigest) },
        PackageManager.CERT_INPUT_SHA256
      )
    } throws RuntimeException("binder died")
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(throwingOfficialCtx, policy).status())

    assertTrue(approvalStore.approve(SpeechDogIdentity.PACKAGE, unofficialHex, 111_000L))
    val throwingOfficialWithApprovalCtx = mockContext(
      firstInstallTime = 111_000L,
      signerBytes = unofficialBytes,
      hasOfficialCert = false
    )
    every {
      throwingOfficialWithApprovalCtx.packageManager.hasSigningCertificate(
        SpeechDogIdentity.PACKAGE,
        match<ByteArray> { it.contentEquals(officialDigest) },
        PackageManager.CERT_INPUT_SHA256
      )
    } throws RuntimeException("binder died")
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(throwingOfficialWithApprovalCtx, policy).status())

    val throwingRevokedCtx = mockContext(
      firstInstallTime = 111_000L,
      signerBytes = unofficialBytes,
      hasOfficialCert = false
    )
    every {
      throwingRevokedCtx.packageManager.hasSigningCertificate(
        SpeechDogIdentity.PACKAGE,
        match<ByteArray> { it.contentEquals(revokedDigest) },
        PackageManager.CERT_INPUT_SHA256
      )
    } throws RuntimeException("binder died")
    assertEquals(SpeechDogInstallStatus.NotInstalled, identity(throwingRevokedCtx, policy).status())
  }

  @Test
  fun `unofficial approval store rejects non-positive firstInstallTime`() {
    assertFalse(approvalStore.approve(SpeechDogIdentity.PACKAGE, unofficialHex, 0L))
    assertFalse(approvalStore.approve(SpeechDogIdentity.PACKAGE, unofficialHex, -1L))
    assertFalse(approvalStore.isApproved(SpeechDogIdentity.PACKAGE, unofficialHex, 0L))
    assertFalse(approvalStore.isApproved(SpeechDogIdentity.PACKAGE, unofficialHex, -1L))
  }
}
