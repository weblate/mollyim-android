package org.thoughtcrime.securesms.gcm

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId
import org.signal.core.util.AppForegroundObserver
import org.signal.core.util.ServiceUtil
import org.signal.core.util.logging.Log
import org.signal.network.exceptions.PushNetworkException
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.jobs.MessageFetchJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues
import org.thoughtcrime.securesms.messages.DrainResult
import org.thoughtcrime.securesms.messages.UnifiedPushFetchResult
import org.thoughtcrime.securesms.messages.WebSocketDrainer
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [35])
class UnifiedPushFetchJobGoldenTest {

  @get:Rule
  val signalStore = MockSignalStoreRule()

  private val values = mockk<UnifiedPushValues>(relaxUnitFun = true)
  private val context: Application get() = ApplicationProvider.getApplicationContext()

  @Before
  fun setUp() {
    Log.initialize(SystemOutLogger())
    UnifiedPushLifecycle.resetForTests()
    mockkObject(WebSocketDrainer)
    mockkStatic(
      WebSocketDrainer::class,
      AppForegroundObserver::class,
      KeyCachingService::class,
      ServiceUtil::class,
      FcmFetchManager::class,
    )
    every { SignalStore.unifiedpush } returns values
    every { KeyCachingService.isLocked() } returns false
    every { AppForegroundObserver.isForegrounded() } returns false
    every { AppForegroundObserver.addListener(any()) } just Runs
    every { AppForegroundObserver.removeListener(any()) } just Runs
    every { FcmFetchManager.cancelMayHaveMessagesNotification(any()) } just Runs

    val aci = mockk<ServiceId.ACI>()
    every { aci.toString() } returns "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    every { SignalStore.account.isRegistered } returns true
    every { SignalStore.account.aci } returns aci
    every { SignalStore.account.hasAciIdentityKey() } returns true
    every { SignalStore.account.servicePassword } returns "SYNTHETIC-SERVICE-PASSWORD"
    every { SignalStore.account.deviceId } returns 1
    every { values.enabled } returns true
    every { values.device } returns im.molly.unifiedpush.model.MollySocketDevice(4, "SYNTHETIC-RELAY-PASSWORD")
    every { values.endpoint } returns "https://push.example.invalid/endpoint"
    every { values.endpointP256dh } returns "SYNTHETIC-P256DH"
    every { values.endpointAuth } returns "SYNTHETIC-AUTH"
    every { values.endpointInstance } returns "fixture-instance"
  }

  @After
  fun tearDown() {
    unmockkStatic(
      WebSocketDrainer::class,
      AppForegroundObserver::class,
      KeyCachingService::class,
      ServiceUtil::class,
      FcmFetchManager::class,
    )
    unmockkObject(WebSocketDrainer)
  }

  @Test
  fun `FcmJobService schedule pins persisted JobScheduler ids and PersistableBundle wire keys`() {
    val scheduler = mockk<JobScheduler>()
    val scheduled = mutableListOf<JobInfo>()
    every { ServiceUtil.getJobScheduler(context) } returns scheduler
    every { scheduler.schedule(any()) } answers {
      scheduled += firstArg<JobInfo>()
      JobScheduler.RESULT_SUCCESS
    }

    val authorization = currentAuthorization()
    FcmJobService.schedule(context)
    FcmJobService.schedule(context, null)
    FcmJobService.schedule(context, authorization)
    FcmJobService.scheduleAfterConnectionCooldown(context, 45_000L)

    assertEquals(listOf(1337, 1337, 1338, 1339), scheduled.map { it.id })

    val ordinary = scheduled[0]
    assertFalse(ordinary.extras.getBoolean("up_fetch_authorized", false))
    assertTrue(ordinary.isPersisted)
    assertEquals(JobInfo.NETWORK_TYPE_ANY, ordinary.networkType)
    assertEquals(0L, ordinary.minLatencyMillis)

    val nullAuth = scheduled[1]
    assertFalse(nullAuth.extras.getBoolean("up_fetch_authorized", false))

    val up = scheduled[2]
    assertTrue(up.isPersisted)
    assertEquals(JobInfo.NETWORK_TYPE_ANY, up.networkType)
    assertEquals(0L, up.minLatencyMillis)
    assertEquals(true, up.extras.getBoolean("up_fetch_authorized"))
    assertEquals(authorization.processInstanceId, up.extras.getString("up_fetch_process"))
    assertEquals(authorization.generation, up.extras.getLong("up_fetch_generation"))
    assertEquals(authorization.accountId, up.extras.getString("up_fetch_account"))
    assertEquals(authorization.localDeviceId, up.extras.getInt("up_fetch_local_device"))
    assertEquals(authorization.pushDeviceId, up.extras.getInt("up_fetch_push_device"))
    assertEquals(authorization.instance, up.extras.getString("up_fetch_instance"))
  }

  @Test
  fun `FcmJobService rejects locked, foregrounded, and malformed UnifiedPush PersistableBundles`() {
    val service = spyk(Robolectric.buildService(FcmJobService::class.java).create().get())
    every { service.jobFinished(any(), any()) } returns Unit

    val malformedMissingInstance = PersistableBundle().apply {
      putBoolean("up_fetch_authorized", true)
      putString("up_fetch_process", "proc")
      putLong("up_fetch_generation", 1L)
      putString("up_fetch_account", "acct")
      putInt("up_fetch_local_device", 1)
      putInt("up_fetch_push_device", 4)
    }
    val malformedNullString = PersistableBundle().apply {
      putBoolean("up_fetch_authorized", true)
      putString("up_fetch_process", null)
      putLong("up_fetch_generation", 1L)
      putString("up_fetch_account", "acct")
      putInt("up_fetch_local_device", 1)
      putInt("up_fetch_push_device", 4)
      putString("up_fetch_instance", "inst")
    }

    assertFalse(service.onStartJob(jobParams(malformedMissingInstance)))
    assertFalse(service.onStartJob(jobParams(malformedNullString)))

    every { KeyCachingService.isLocked() } returns true
    assertFalse(service.onStartJob(jobParams(PersistableBundle())))
    every { KeyCachingService.isLocked() } returns false

    every { AppForegroundObserver.isForegrounded() } returns true
    assertFalse(service.onStartJob(jobParams(PersistableBundle())))

    verify(exactly = 0) { WebSocketDrainer.blockUntilDrainedAndProcessed() }
    verify(exactly = 0) { WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(any(), any()) }
  }

  @Test
  fun `FcmJobService finishes UnifiedPush job with exact reschedule policy for drained, retryable, revoked`() {
    val authorization = currentAuthorization()
    val extras = scheduledExtrasFor(authorization)
    val service = spyk(Robolectric.buildService(FcmJobService::class.java).create().get())

    // 1. DRAINED -> cancel notification, jobFinished(false)
    val drainedLatch = CountDownLatch(1)
    var drainedReschedule: Boolean? = null
    every { service.jobFinished(any(), any()) } answers {
      drainedReschedule = secondArg()
      drainedLatch.countDown()
    }
    every { WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(authorization, 60_000L) } returns UnifiedPushFetchResult.DRAINED
    assertTrue(service.onStartJob(jobParams(extras)))
    assertTrue(drainedLatch.await(5, TimeUnit.SECONDS))
    assertEquals(false, drainedReschedule)
    verify(exactly = 1) { FcmFetchManager.cancelMayHaveMessagesNotification(service) }

    // 2. RETRYABLE_FAILURE with live lease -> jobFinished(true)
    val retryLatch = CountDownLatch(1)
    var retryReschedule: Boolean? = null
    every { service.jobFinished(any(), any()) } answers {
      retryReschedule = secondArg()
      retryLatch.countDown()
    }
    every { WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(authorization, 60_000L) } returns UnifiedPushFetchResult.RETRYABLE_FAILURE
    assertTrue(service.onStartJob(jobParams(extras)))
    assertTrue(retryLatch.await(5, TimeUnit.SECONDS))
    assertEquals(true, retryReschedule)

    // 3. RETRYABLE_FAILURE when account context changed mid-flight -> jobFinished(false)
    val staleRetryLatch = CountDownLatch(1)
    var staleRetryReschedule: Boolean? = null
    every { service.jobFinished(any(), any()) } answers {
      staleRetryReschedule = secondArg()
      staleRetryLatch.countDown()
    }
    every { WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(authorization, 60_000L) } answers {
      every { values.enabled } returns false
      UnifiedPushFetchResult.RETRYABLE_FAILURE
    }
    assertTrue(service.onStartJob(jobParams(extras)))
    assertTrue(staleRetryLatch.await(5, TimeUnit.SECONDS))
    assertEquals(false, staleRetryReschedule)

    // Restore enabled for REVOKED check
    every { values.enabled } returns true

    // 4. REVOKED -> jobFinished(false)
    val revokedLatch = CountDownLatch(1)
    var revokedReschedule: Boolean? = null
    every { service.jobFinished(any(), any()) } answers {
      revokedReschedule = secondArg()
      revokedLatch.countDown()
    }
    every { WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(authorization, 60_000L) } returns UnifiedPushFetchResult.REVOKED
    assertTrue(service.onStartJob(jobParams(extras)))
    assertTrue(revokedLatch.await(5, TimeUnit.SECONDS))
    assertEquals(false, revokedReschedule)
  }

  @Test
  fun `FcmJobService ordinary job handles drained, deferred, and failed results`() {
    val service = spyk(Robolectric.buildService(FcmJobService::class.java).create().get())
    val cases = listOf(
      DrainResult.DRAINED to false,
      DrainResult.DEFERRED to false,
      DrainResult.FAILED to true,
    )
    for ((drainResult, expectedReschedule) in cases) {
      val latch = CountDownLatch(1)
      var actualReschedule: Boolean? = null
      every { service.jobFinished(any(), any()) } answers {
        actualReschedule = secondArg()
        latch.countDown()
      }
      every { WebSocketDrainer.blockUntilDrainedAndProcessed() } returns drainResult
      assertTrue(service.onStartJob(jobParams(PersistableBundle())))
      assertTrue(latch.await(5, TimeUnit.SECONDS))
      assertEquals(expectedReschedule, actualReschedule)
    }
  }

  @Test
  fun `MessageFetchJob pins literal JsonJobData wire keys and malformed authorization handling`() {
    val ordinary = MessageFetchJob()
    assertNull(ordinary.serialize())
    assertFalse(MessageFetchJob.isUnifiedPushSerializedData(null))
    assertEquals(MessageFetchJob.KEY, ordinary.factoryKey)

    val authorization = currentAuthorization()
    val upJob = MessageFetchJob.forUnifiedPush(authorization)
    assertEquals(MessageFetchJob.UNIFIED_PUSH_KEY, upJob.factoryKey)
    assertEquals("__notification_received", upJob.parameters.queue)

    val serialized = checkNotNull(upJob.serialize())
    assertTrue(MessageFetchJob.isUnifiedPushSerializedData(serialized))

    val parsed = JsonJobData.deserialize(serialized)
    assertEquals(true, parsed.getBooleanOrDefault("up_fetch_authorized", false))
    assertEquals(authorization.processInstanceId, parsed.getString("up_fetch_process"))
    assertEquals(authorization.generation, parsed.getLong("up_fetch_generation"))
    assertEquals(authorization.accountId, parsed.getString("up_fetch_account"))
    assertEquals(authorization.localDeviceId, parsed.getInt("up_fetch_local_device"))
    assertEquals(authorization.pushDeviceId, parsed.getInt("up_fetch_push_device"))
    assertEquals(authorization.instance, parsed.getString("up_fetch_instance"))

    // Round-trip through both factories preserves exact serialized bytes
    val fromUpFactory = MessageFetchJob.UnifiedPushFactory().create(upJob.parameters, serialized)
    assertEquals(MessageFetchJob.UNIFIED_PUSH_KEY, fromUpFactory.factoryKey)
    assertArrayEquals(serialized, fromUpFactory.serialize())

    val fromLegacyFactory = MessageFetchJob.Factory().create(upJob.parameters, serialized)
    assertEquals(MessageFetchJob.KEY, fromLegacyFactory.factoryKey)
    assertArrayEquals(serialized, fromLegacyFactory.serialize())

    // UnifiedPushFactory with missing up_fetch_authorized must NEVER downgrade to ordinary fetch
    val missingFlagOnUpFactory = MessageFetchJob.UnifiedPushFactory().create(upJob.parameters, null)
    missingFlagOnUpFactory.setContext(context)
    missingFlagOnUpFactory.onRun()
    val missingFlagBytes = missingFlagOnUpFactory.serialize()
    assertNotNull(missingFlagBytes)
    assertTrue(MessageFetchJob.isUnifiedPushSerializedData(missingFlagBytes))

    // Malformed payload with up_fetch_authorized=true but missing fields is dropped silently
    val malformedBytes = JsonJobData.Builder()
      .putBoolean("up_fetch_authorized", true)
      .putString("up_fetch_process", "proc")
      .serialize()
    val malformedLegacy = MessageFetchJob.Factory().create(upJob.parameters, malformedBytes)
    malformedLegacy.setContext(context)
    malformedLegacy.onRun()

    verify(exactly = 0) { WebSocketDrainer.blockUntilDrainedAndProcessed() }
    verify(exactly = 0) { WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(any(), any()) }
  }

  @Test
  fun `MessageFetchJob onRun and onShouldRetry preserve UnifiedPush retry and revocation semantics`() {
    val authorization = currentAuthorization()
    val upJob = MessageFetchJob.forUnifiedPush(authorization).apply { setContext(context) }

    every { WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(authorization, 60_000L) } returns UnifiedPushFetchResult.DRAINED
    upJob.onRun()

    every { WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(authorization, 60_000L) } returns UnifiedPushFetchResult.REVOKED
    upJob.onRun()

    every { WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(authorization, 60_000L) } returns UnifiedPushFetchResult.RETRYABLE_FAILURE
    assertThrows(PushNetworkException::class.java) { upJob.onRun() }

    assertFalse(upJob.onShouldRetry(IOException("not network")))
    assertTrue(upJob.onShouldRetry(PushNetworkException("retry while live")))

    every { values.enabled } returns false
    assertFalse(upJob.onShouldRetry(PushNetworkException("drop after revocation")))

    val ordinaryJob = MessageFetchJob()
    assertTrue(ordinaryJob.onShouldRetry(PushNetworkException("ordinary retries")))
    assertFalse(ordinaryJob.onShouldRetry(IOException("ordinary non-network")))
  }

  private fun currentAuthorization(): UnifiedPushAccountTransition.FetchAuthorization {
    val lease = checkNotNull(UnifiedPushAccountTransition.acquireLease())
    return lease.use { UnifiedPushAccountTransition.fetchAuthorization(it) }
  }

  private fun scheduledExtrasFor(authorization: UnifiedPushAccountTransition.FetchAuthorization): PersistableBundle {
    val scheduler = mockk<JobScheduler>()
    val scheduledJob = slot<JobInfo>()
    every { ServiceUtil.getJobScheduler(context) } returns scheduler
    every { scheduler.schedule(capture(scheduledJob)) } returns JobScheduler.RESULT_SUCCESS
    FcmJobService.schedule(context, authorization)
    return scheduledJob.captured.extras
  }

  private fun jobParams(extras: PersistableBundle): JobParameters {
    val params = mockk<JobParameters>()
    every { params.extras } returns extras
    return params
  }
}
