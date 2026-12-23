/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.jobs

import android.app.Application
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.model.MollySocketDevice
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId
import org.signal.core.util.Base64
import org.signal.core.util.logging.Log
import org.signal.network.NetworkResult
import org.signal.remoteconfig.RemoteConfig
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JobManager
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import org.thoughtcrime.securesms.util.ProfileUtil
import org.whispersystems.signalservice.api.profiles.SignalServiceProfile
import org.whispersystems.signalservice.internal.push.WhoAmIResponse

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class AccountConsistencyWorkerJobTest {

  private val accountId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
  private val localKey = byteArrayOf(5, 1, 2, 3)

  @get:Rule
  val signalStore = MockSignalStoreRule(mockCompanion = false)

  private val unifiedPush = mockk<UnifiedPushValues>(relaxUnitFun = true)
  private val jobManager = mockk<JobManager>(relaxed = true)
  private var marker = true
  private var serverKey = Base64.encodeWithPadding(localKey)
  private var serverAccountId = accountId
  private var serverPni: String? = null

  @Before
  fun setUp() {
    Log.initialize(SystemOutLogger())
    UnifiedPushLifecycle.resetForTests()

    signalStore.stubUnifiedPush(unifiedPush)
    every { unifiedPush.hasIncompleteAccountTransition } answers { marker }
    every { unifiedPush.setIncompleteAccountTransition(any()) } answers { marker = firstArg() }
    every { unifiedPush.pendingRelayCleanup } returns null
    every { unifiedPush.device } returns MollySocketDevice(deviceId = 2, password = "SYNTHETIC")
    every { unifiedPush.endpoint } returns "https://push.example.invalid/endpoint"
    every { unifiedPush.endpointP256dh } returns null
    every { unifiedPush.endpointAuth } returns null
    every { unifiedPush.endpointInstance } returns null
    every { unifiedPush.enabled } returns true

    val aci = mockk<ServiceId.ACI>()
    every { aci.toString() } returns accountId
    every { signalStore.account.aci } returns aci
    every { signalStore.account.pni } returns null
    every { signalStore.account.isRegistered } returns true
    every { signalStore.account.isUnauthorizedReceived } returns false
    every { signalStore.account.hasAciIdentityKey() } returns true
    every { signalStore.account.aciIdentityKey.publicKey.serialize() } returns localKey
    every { signalStore.account.servicePassword } returns "SYNTHETIC-SERVICE-PASSWORD"
    every { signalStore.account.deviceId } returns 1
    every { signalStore.registration.isRegistrationComplete } returns true
    every { signalStore.registration.inProgressRegistrationDataBlobUri } returns null

    mockkObject(AppDependencies)
    mockkStatic(AppDependencies::class)
    every { AppDependencies.isInitialized } returns false
    every { AppDependencies.jobManager } returns jobManager
    every { AppDependencies.accountApi.whoAmI() } answers { NetworkResult.Success(WhoAmIResponse(aci = serverAccountId, pni = serverPni)) }

    mockkObject(RemoteConfig)
    every { RemoteConfig.defaultMaxBackoff } returns 1_000L

    mockkObject(Recipient)
    mockkStatic(Recipient::class)
    every { Recipient.self() } returns mockk()
    mockkStatic(ProfileUtil::class)
    every { ProfileUtil.retrieveProfileSync(any(), any<Recipient>(), any(), any()).profile } answers {
      mockk<SignalServiceProfile> { every { identityKey } returns serverKey }
    }
  }

  @After
  fun tearDown() {
    unmockkStatic(ProfileUtil::class)
    unmockkStatic(Recipient::class)
    unmockkObject(Recipient)
    unmockkObject(RemoteConfig)
    unmockkStatic(AppDependencies::class)
    unmockkObject(AppDependencies)
    UnifiedPushLifecycle.resetForTests()
  }

  @Test
  fun `marker left by a killed process is cleared once the server confirms the account`() {
    UnifiedPushAccountTransition.initializeFromSignalStore()
    assertFalse(UnifiedPushLifecycle.isReady())

    assertTrue(newJob().run().isSuccess)

    assertFalse(marker)
    assertTrue(UnifiedPushLifecycle.isReady())
    verify(exactly = 1) { jobManager.add(any<UnifiedPushRefreshJob>()) }
  }

  @Test
  fun `marker stays when the server has a different identity key`() {
    serverKey = Base64.encodeWithPadding(byteArrayOf(5, 9, 9, 9))
    assertRecoveryRefused()
  }

  @Test
  fun `marker stays when the credentials belong to another account`() {
    serverAccountId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    assertRecoveryRefused()
  }

  @Test
  fun `marker stays when the server knows a phone number identity that is missing here`() {
    serverPni = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
    assertRecoveryRefused()
  }

  @Test
  fun `marker stays while a re-registration of the same account is unfinished`() {
    every { signalStore.registration.inProgressRegistrationDataBlobUri } returns "content://in-progress"
    assertRecoveryRefused()
    verify(exactly = 0) { AppDependencies.accountApi }
  }

  @Test
  fun `marker set by a registration in this process is left to that registration`() {
    UnifiedPushAccountTransition.initializeFromSignalStore()
    runBlocking { UnifiedPushAccountTransition.withTransition(keepIncompleteMarker = true) { } }

    assertTrue(newJob().run().isRetry)

    assertTrue(marker)
    assertFalse(UnifiedPushLifecycle.isReady())
    verify(exactly = 0) { AppDependencies.accountApi }
  }

  @Test
  fun `account change during the server check keeps the marker`() {
    UnifiedPushAccountTransition.initializeFromSignalStore()
    every { AppDependencies.accountApi.whoAmI() } answers {
      runBlocking { UnifiedPushAccountTransition.withTransition(keepIncompleteMarker = true) { } }
      NetworkResult.Success(WhoAmIResponse(aci = accountId))
    }

    assertTrue(newJob().run().isRetry)

    assertTrue(marker)
    assertFalse(UnifiedPushLifecycle.isReady())
  }

  @Test
  fun `startup queues recovery on a linked device`() {
    every { signalStore.account.isPrimaryDevice } returns false

    AccountConsistencyWorkerJob.enqueueIfNecessary()

    verify(exactly = 1) { jobManager.add(any<AccountConsistencyWorkerJob>()) }
  }

  private fun assertRecoveryRefused() {
    UnifiedPushAccountTransition.initializeFromSignalStore()

    assertTrue(newJob().run().isRetry)

    assertTrue(marker)
    assertFalse(UnifiedPushLifecycle.isReady())
    verify(exactly = 0) { jobManager.add(any()) }
  }

  private fun newJob(): AccountConsistencyWorkerJob =
    AccountConsistencyWorkerJob.Factory().create(Job.Parameters.Builder().build(), null).apply { setContext(mockk(relaxed = true)) }
}
