/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.gcm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.testutil.EmptyLogger
import java.io.IOException
import java.util.concurrent.CompletableFuture

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [35])
class FcmTokenCleanupTest {
  private val context: Context get() = ApplicationProvider.getApplicationContext()
  private val messaging = mockk<FirebaseMessaging>()
  private val installations = mockk<FirebaseInstallations>()

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    mockkStatic(FirebaseApp::class, FirebaseMessaging::class, FirebaseInstallations::class)
    val app = mockk<FirebaseApp>()
    every { FirebaseApp.initializeApp(context) } returns app
    every { FirebaseMessaging.getInstance() } returns messaging
    every { FirebaseInstallations.getInstance(app) } returns installations
    every { installations.delete() } returns Tasks.forResult(null)
    every { messaging.token } returns Tasks.forResult("fresh")
  }

  @After
  fun tearDown() {
    unmockkStatic(FirebaseApp::class, FirebaseMessaging::class, FirebaseInstallations::class)
  }

  @Test
  fun `switching away retires the cached token before the installation and normal refresh keeps the new token`() {
    every { messaging.deleteToken() } returns Tasks.forResult(null)

    CompletableFuture.runAsync {
      FcmUtil.deleteFirebaseInstallationId(context)
      repeat(2) { assertEquals("fresh", FcmUtil.getTokenWithoutAvailCheck(context).get()) }
    }.join()

    verifyOrder {
      messaging.deleteToken()
      installations.delete()
      messaging.token
    }
    verify(exactly = 1) { messaging.deleteToken() }
  }

  @Test
  fun `failed token removal still deletes the installation and blocks stale reads until retry succeeds`() {
    every { messaging.deleteToken() } returns Tasks.forException(IOException("offline"))

    CompletableFuture.runAsync {
      FcmUtil.deleteFirebaseInstallationId(context)
      assertFalse(FcmUtil.getTokenWithoutAvailCheck(context).isPresent)
    }.join()
    verify(exactly = 1) { installations.delete() }
    verify(exactly = 0) { messaging.token }

    every { messaging.deleteToken() } returns Tasks.forResult(null)
    assertEquals("fresh", CompletableFuture.supplyAsync { FcmUtil.getTokenWithoutAvailCheck(context) }.join().get())
    verify(exactly = 3) { messaging.deleteToken() }
  }
}
