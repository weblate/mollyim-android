package org.thoughtcrime.securesms.net

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.Signature
import androidx.test.core.app.ApplicationProvider
import info.guardianproject.netcipher.proxy.OrbotHelper
import info.guardianproject.netcipher.proxy.SignatureUtils
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class OrbotHelperDetectionTest {

  companion object {
    private const val TOR_PROJECT_SIGNING_HASH =
      "A4:54:B8:7A:18:47:A8:9E:D7:F5:E7:0F:BA:6B:BA:96:F3:EF:29:C2:6E:09:81:20:4F:E3:47:BF:23:1D:FD:5B"
    private const val UNTRUSTED_SIGNING_HASH =
      "00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF"
    private const val START_TOR_RECEIVER = "org.torproject.android.service.StartTorReceiver"
  }

  private lateinit var app: Application

  @Before
  fun setup() {
    app = ApplicationProvider.getApplicationContext()
    resetOrbotHelperSingleton()
  }

  @After
  fun cleanup() {
    unmockkAll()
    resetOrbotHelperSingleton()
  }

  private fun resetOrbotHelperSingleton() {
    val field = OrbotHelper::class.java.getDeclaredField("instance")
    field.isAccessible = true
    field.set(null, null)
  }

  @Suppress("DEPRECATION")
  private fun installPackage(packageName: String, certBytes: ByteArray, withStartReceiver: Boolean) {
    val packageInfo = PackageInfo().apply {
      this.packageName = packageName
      signatures = arrayOf(Signature(certBytes))
      if (withStartReceiver) {
        receivers = arrayOf(
          ActivityInfo().apply {
            this.packageName = packageName
            name = START_TOR_RECEIVER
            exported = true
          }
        )
      }
    }
    val shadowPm = shadowOf(app.packageManager)
    shadowPm.installPackage(packageInfo)
    if (withStartReceiver) {
      val receiverInfo = ResolveInfo().apply {
        activityInfo = ActivityInfo().apply {
          this.packageName = packageName
          name = START_TOR_RECEIVER
          exported = true
        }
      }
      shadowPm.addResolveInfoForIntent(
        Intent(OrbotHelper.ACTION_START).setPackage(packageName),
        receiverInfo
      )
    }
  }

  @Test
  fun `validatePackageSignature verifies installed package certificate hash`() {
    val certBytes = "test-orbot-cert".toByteArray()
    val expectedHash = SignatureUtils.toHexStringWithColons(MessageDigest.getInstance("SHA-256").digest(certBytes))

    assertFalse(SignatureUtils.validatePackageSignature(app, OrbotHelper.ORBOT_PACKAGE_NAME, listOf(expectedHash)))

    installPackage(OrbotHelper.ORBOT_PACKAGE_NAME, certBytes, withStartReceiver = false)

    assertTrue(SignatureUtils.validatePackageSignature(app, OrbotHelper.ORBOT_PACKAGE_NAME, listOf(expectedHash)))
    assertFalse(SignatureUtils.validatePackageSignature(app, OrbotHelper.ORBOT_PACKAGE_NAME, listOf(UNTRUSTED_SIGNING_HASH)))
  }

  @Test
  fun `init returns false and notifies callback when Orbot is not installed`() {
    val notInstalledCount = AtomicInteger()
    val helper = OrbotHelper.get(app)
    helper.addStatusCallback(object : OrbotHelper.SimpleStatusCallback() {
      override fun onStatusTimeout() = Unit
      override fun onNotYetInstalled() {
        notInstalledCount.incrementAndGet()
      }
    })

    assertFalse(helper.init())
    assertFalse(helper.isInstalled)
    assertFalse(helper.supportsStatusBroadcast())
    assertEquals(1, notInstalledCount.get())
    assertTrue(shadowOf(app).broadcastIntents.isEmpty())
  }

  @Test
  fun `init rejects Orbot signed by untrusted certificate`() {
    installPackage(OrbotHelper.ORBOT_PACKAGE_NAME, "untrusted".toByteArray(), withStartReceiver = false)
    val helper = OrbotHelper.get(app)

    assertFalse(helper.init())
    assertFalse(helper.isInstalled)
    assertFalse(helper.supportsStatusBroadcast())
    assertTrue(shadowOf(app).broadcastIntents.isEmpty())
  }

  @Test
  fun `init detects Orbot 17_9_6+ without StartTorReceiver and skips start broadcast`() {
    installPackage(OrbotHelper.ORBOT_PACKAGE_NAME, "orbot-17.9.9".toByteArray(), withStartReceiver = false)
    mockkStatic(SignatureUtils::class)
    every { SignatureUtils.getSignatureHash(any(), OrbotHelper.ORBOT_PACKAGE_NAME) } returns listOf(TOR_PROJECT_SIGNING_HASH)

    val helper = OrbotHelper.get(app)

    assertTrue(helper.init())
    assertTrue(helper.isInstalled)
    assertFalse(helper.supportsStatusBroadcast())
    assertTrue(shadowOf(app).broadcastIntents.isEmpty())
  }

  @Test
  fun `init detects legacy Orbot with StartTorReceiver and sends start broadcast`() {
    installPackage(OrbotHelper.ORBOT_PACKAGE_NAME, "orbot-17.9.5".toByteArray(), withStartReceiver = true)
    mockkStatic(SignatureUtils::class)
    every { SignatureUtils.getSignatureHash(any(), OrbotHelper.ORBOT_PACKAGE_NAME) } returns listOf(TOR_PROJECT_SIGNING_HASH)

    val helper = OrbotHelper.get(app)

    assertTrue(helper.isTrustedOrbotInstalled())
    assertTrue(shadowOf(app).broadcastIntents.isEmpty())
    assertTrue(helper.init())
    assertTrue(helper.isInstalled)
    assertTrue(helper.supportsStatusBroadcast())

    val broadcasts = shadowOf(app).broadcastIntents
    assertEquals(1, broadcasts.size)
    assertEquals(OrbotHelper.ACTION_START, broadcasts[0].action)
    assertEquals(OrbotHelper.ORBOT_PACKAGE_NAME, broadcasts[0].component?.packageName)
    assertEquals(START_TOR_RECEIVER, broadcasts[0].component?.className)
  }
}
