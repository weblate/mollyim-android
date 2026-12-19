/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush

import android.app.Application
import im.molly.unifiedpush.model.MollySocketDevice
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.linkdevice.LinkDeviceRepository
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class MollySocketRepositoryTest {

  @get:Rule
  val signalStore = MockSignalStoreRule()

  private val newDeviceId = 9
  private val prekeyFailure = IOException("synthetic prekey setup failure")
  private val storeFailure = IllegalStateException("synthetic multi-device flag failure")

  @Before
  fun setUp() {
    Log.initialize(SystemOutLogger())
    mockkObject(MollySocketRepository, recordPrivateCalls = true)
    mockkObject(LinkDeviceRepository)
    // Registration succeeds and returns a new device ID; only the steps after it run for real.
    every { MollySocketRepository["registerNewDevice"](any<String>(), any<String>()) } returns newDeviceId
  }

  @After
  fun tearDown() {
    unmockkObject(MollySocketRepository, LinkDeviceRepository)
  }

  @Test
  fun `setup failure gives the created device to the cleanup callback`() {
    every { MollySocketRepository["loadPreKeys"](newDeviceId) } throws prekeyFailure
    val cleanupFailure = IOException("cleanup failed")
    var cleaned: MollySocketDevice? = null
    val failure = runCatching {
      MollySocketRepository.createDevice { device ->
        cleaned = device
        throw cleanupFailure
      }
    }.exceptionOrNull()

    assertSame(prekeyFailure, failure)
    assertSame(cleanupFailure, failure!!.suppressed.single())
    assertEquals(newDeviceId, cleaned!!.deviceId)
    assertTrue(!cleaned.toString().contains(cleaned!!.password))
  }

  @Test
  fun `new device is kept when prekey setup succeeds`() {
    every { MollySocketRepository["loadPreKeys"](newDeviceId) } returns Unit

    val device = createDevice().getOrThrow()

    assertEquals(newDeviceId, device.deviceId)
    verify(exactly = 1) { signalStore.account.isMultiDevice = true }
    coVerify(exactly = 0) { LinkDeviceRepository.removeDevice(any()) }
  }

  @Test
  fun `new device is removed when prekey setup fails`() {
    every { MollySocketRepository["loadPreKeys"](newDeviceId) } throws prekeyFailure
    coEvery { LinkDeviceRepository.removeDevice(newDeviceId) } returns true

    val failure = createDevice().exceptionOrNull()

    assertSame(prekeyFailure, failure)
    assertEquals(0, failure!!.suppressed.size)
    verify(exactly = 0) { signalStore.account.isMultiDevice = any() }
    coVerify(exactly = 1) { LinkDeviceRepository.removeDevice(newDeviceId) }
  }

  @Test
  fun `failed removal after prekey setup failure keeps the original error`() {
    every { MollySocketRepository["loadPreKeys"](newDeviceId) } throws prekeyFailure
    coEvery { LinkDeviceRepository.removeDevice(newDeviceId) } returns false

    val failure = createDevice().exceptionOrNull()

    assertSame(prekeyFailure, failure)
    assertTrue(failure!!.suppressed.single() is IOException)
    verify(exactly = 0) { signalStore.account.isMultiDevice = any() }
    coVerify(exactly = 1) { LinkDeviceRepository.removeDevice(newDeviceId) }
  }

  @Test
  fun `new device is removed when marking account multi-device fails`() {
    every { MollySocketRepository["loadPreKeys"](newDeviceId) } returns Unit
    every { signalStore.account.isMultiDevice = true } throws storeFailure
    coEvery { LinkDeviceRepository.removeDevice(newDeviceId) } returns true

    val failure = createDevice().exceptionOrNull()

    assertSame(storeFailure, failure)
    assertEquals(0, failure!!.suppressed.size)
    coVerify(exactly = 1) { LinkDeviceRepository.removeDevice(newDeviceId) }
  }

  @Test
  fun `failed removal after multi-device flag failure keeps the original error`() {
    every { MollySocketRepository["loadPreKeys"](newDeviceId) } returns Unit
    every { signalStore.account.isMultiDevice = true } throws storeFailure
    coEvery { LinkDeviceRepository.removeDevice(newDeviceId) } returns false

    val failure = createDevice().exceptionOrNull()

    assertSame(storeFailure, failure)
    assertTrue(failure!!.suppressed.single() is IOException)
    coVerify(exactly = 1) { LinkDeviceRepository.removeDevice(newDeviceId) }
  }

  @Test
  fun `a legacy relay link keeps the MollySocket device name`() {
    every { MollySocketRepository["loadPreKeys"](newDeviceId) } returns Unit

    createDevice().getOrThrow()

    verify(exactly = 1) { MollySocketRepository["registerNewDevice"](any<String>(), "MollySocket") }
  }

  @Test
  fun `a CollieSocket link is named CollieSocket`() {
    every { MollySocketRepository["loadPreKeys"](newDeviceId) } returns Unit

    createDevice(MollySocketRepository.BridgeKind.COLLIESOCKET).getOrThrow()

    verify(exactly = 1) { MollySocketRepository["registerNewDevice"](any<String>(), "CollieSocket") }
    verify(exactly = 0) { MollySocketRepository["registerNewDevice"](any<String>(), "MollySocket") }
  }

  /** Device removal refuses the main thread, which is the Robolectric test thread. */
  private fun createDevice(kind: MollySocketRepository.BridgeKind = MollySocketRepository.BridgeKind.LEGACY): Result<MollySocketDevice> {
    val executor = Executors.newSingleThreadExecutor()
    return try {
      executor.submit<Result<MollySocketDevice>> {
        runCatching { MollySocketRepository.createDevice(kind, MollySocketRepository::removeDevice) }
      }.get(5, TimeUnit.SECONDS)
    } finally {
      executor.shutdownNow()
    }
  }
}
