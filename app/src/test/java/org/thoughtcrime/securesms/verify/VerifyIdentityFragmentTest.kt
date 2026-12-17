/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.verify

import android.Manifest
import android.app.Application
import android.os.Looper
import android.view.View
import androidx.fragment.app.FragmentActivity
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.libsignal.protocol.IdentityKey
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.crypto.IdentityKeyParcelable
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class VerifyIdentityFragmentTest {

  @get:Rule
  val signalStore = MockSignalStoreRule()

  // libsignal's native library is not loadable here, and no key material is read.
  private val identityKey = mockk<IdentityKey>()

  @Before
  fun setUp() {
    every { signalStore.account.aciIdentityKey } returns mockk { every { publicKey } returns identityKey }
    shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA)
    mockkConstructor(VerifyDisplayFragment::class)
    every { anyConstructed<VerifyDisplayFragment>().onCreateView(any(), any(), any()) } answers { View(secondArg<android.view.ViewGroup>().context) }
  }

  @After
  fun tearDown() {
    unmockkConstructor(VerifyDisplayFragment::class)
  }

  @Test
  fun `scanner can be reopened before the previous scanner transaction settles`() {
    val controller = Robolectric.buildActivity(FragmentActivity::class.java)
    val activity = controller.get()
    activity.setTheme(R.style.Theme_Molly_Material3_Light)
    // Not made visible: with no window the scanner's exit animation finishes at once, so the old
    // scanner is destroyed between the reopen being recorded and being run, as in the nightly crash.
    controller.create().start().resume()

    val fragment = VerifyIdentityFragment.create(RecipientId.from(1), IdentityKeyParcelable(identityKey), false)
    activity.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
    shadowOf(Looper.getMainLooper()).idle()

    fun shown() = fragment.childFragmentManager.findFragmentById(R.id.fragment_container)

    fragment.onQrCodeContainerClicked()
    shadowOf(Looper.getMainLooper()).idle()
    assertTrue(shown() is VerifyScanFragment)

    // Back out of the scanner and tap the QR code again before the pop has run.
    fragment.childFragmentManager.popBackStack()
    fragment.onQrCodeContainerClicked()
    shadowOf(Looper.getMainLooper()).idle()

    assertTrue(shown() is VerifyScanFragment)
    assertNotNull(shown()?.view)
  }
}
