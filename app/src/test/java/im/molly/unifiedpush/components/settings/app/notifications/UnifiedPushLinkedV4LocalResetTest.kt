package im.molly.unifiedpush.components.settings.app.notifications

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Observer
import androidx.test.core.app.ApplicationProvider
import im.molly.unifiedpush.control.ControlReset
import im.molly.unifiedpush.control.ControlState
import im.molly.unifiedpush.control.ReceiverControlState
import im.molly.unifiedpush.control.Target
import im.molly.unifiedpush.enrollment.PairingRegistrationGate
import im.molly.unifiedpush.enrollment.PairingV1
import im.molly.unifiedpush.enrollment.RelayDisclosure
import im.molly.unifiedpush.health.PushHealth
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.receiver.EncryptedPush
import im.molly.unifiedpush.receiver.LockedPushState
import im.molly.unifiedpush.receiver.UnifiedPushReceiver
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import org.signal.core.models.ServiceId
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValuePersistenceException
import org.signal.storage.keyvalue.KeyValuePersistentStorage
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.UiHintValues
import org.thoughtcrime.securesms.ApplicationContext
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JobManager
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.jobs.UnifiedPushControlJob
import org.thoughtcrime.securesms.jobs.UnifiedPushHealthJob
import org.thoughtcrime.securesms.keyvalue.AccountValues
import org.thoughtcrime.securesms.keyvalue.MiscellaneousValues
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SettingsValues.ForceWebsocketMode
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues
import org.thoughtcrime.securesms.main.setup.SetupStatusRepository
import org.thoughtcrime.securesms.messages.IncomingMessageObserver
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SnapshotKeyValuePersistentStorage
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import org.thoughtcrime.securesms.util.livedata.LiveDataRule
import org.unifiedpush.android.connector.UnifiedPush
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class UnifiedPushLinkedV4LocalResetTest {

  private val signalStore = MockSignalStoreRule(
    setOf(AccountValues::class, SettingsValues::class, MiscellaneousValues::class, UiHintValues::class),
  )

  @get:Rule
  val rules: RuleChain = RuleChain.outerRule(LiveDataRule()).around(signalStore)

  private val application: Application = ApplicationProvider.getApplicationContext()
  private lateinit var storage: ControllableStorage
  private lateinit var values: UnifiedPushValues

  private val accountId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
  private val distributorId = "org.example.distributor"
  private val oldOrigin = "https://old-push.example.test"
  private val newOrigin = "https://new-push.example.test"
  private val oldEndpoint = "$oldOrigin/stale"
  private val newEndpoint = "$newOrigin/fresh"
  private val fixtureKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
  private val fixtureP256dh = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
  private val fixtureAuth = "MDEyMzQ1Njc4OTo7PD0-Pw"
  private val vapidKey = "B".repeat(87)

  private var deliveryMethod = NotificationDeliveryMethod.UNIFIEDPUSH
  private var forceWebsocketMode = ForceWebsocketMode.ENABLED_AUTOMATICALLY
  private var savedDistributor: String? = distributorId
  private var ackDistributor: String? = distributorId

  @Before
  fun setUp() {
    Log.initialize(SystemOutLogger())
    UnifiedPushLifecycle.resetForTests(initiallyReady = true)
    PairingRegistrationGate.current()?.let { PairingRegistrationGate.cancel(it.binding.instance) }
    application.getSharedPreferences("collie_locked_push", Application.MODE_PRIVATE).edit().clear().commit()

    storage = ControllableStorage(KeyValueDataSet())
    values = UnifiedPushValues(KeyValueStore(storage, Executor { it.run() }))
    every { SignalStore.unifiedpush } returns values

    val aci = mockk<ServiceId.ACI>()
    every { aci.toString() } returns accountId
    every { signalStore.account.aci } returns aci
    every { signalStore.account.isRegistered } returns true
    every { signalStore.account.isLinkedDevice } returns true
    every { signalStore.account.isPrimaryDevice } returns false
    every { signalStore.account.isUnauthorizedReceived } returns false
    every { signalStore.misc.isClientDeprecated } returns false
    every { signalStore.account.hasAciIdentityKey() } returns true
    every { signalStore.account.servicePassword } returns "SYNTHETIC-SERVICE-PASSWORD"
    every { signalStore.account.deviceId } returns 2

    deliveryMethod = NotificationDeliveryMethod.UNIFIEDPUSH
    forceWebsocketMode = ForceWebsocketMode.ENABLED_AUTOMATICALLY
    every { signalStore.settings.preferredNotificationMethod } answers { deliveryMethod }
    every { signalStore.settings.preferredNotificationMethod = any() } answers { deliveryMethod = firstArg() }
    every { signalStore.settings.forceWebsocketMode } answers { forceWebsocketMode }
    every { signalStore.settings.forceWebsocketMode = any() } answers { forceWebsocketMode = firstArg() }

    mockkStatic(AppDependencies::class, UnifiedPush::class, KeyCachingService::class)
    every { AppDependencies.application } returns application
    every { AppDependencies.isInitialized } returns false
    every { KeyCachingService.isLocked() } returns false

    savedDistributor = distributorId
    ackDistributor = distributorId
    every { UnifiedPush.getDistributors(application) } returns listOf(distributorId)
    every { UnifiedPush.getSavedDistributor(application) } answers { savedDistributor }
    every { UnifiedPush.getAckDistributor(application) } answers { ackDistributor }
    every { UnifiedPush.saveDistributor(application, any()) } answers { savedDistributor = secondArg() }
    every { UnifiedPush.unregisterApp(any(), any()) } answers {
      // Simulate connector clearing saved distributor on last instance unregister.
      savedDistributor = null
      ackDistributor = null
    }
  }

  @After
  fun tearDown() {
    ShadowDialog.getLatestDialog()?.dismiss()
    PairingRegistrationGate.current()?.let { PairingRegistrationGate.cancel(it.binding.instance) }
    application.getSharedPreferences("collie_locked_push", Application.MODE_PRIVATE).edit().clear().commit()
    unmockkStatic(AppDependencies::class, UnifiedPush::class, KeyCachingService::class)
  }

  @Test
  fun `linked device local reset clears stale v4 binding, locked state, and health fallback while keeping replay`() = runBlocking {
    val replay = seedStaleLinkedV4State()
    val pendingGateOffer = addReceiverOffer("11111111-1111-4111-8111-111111111111", oldOrigin)
    val gateBinding = requireNotNull(
      PairingRegistrationGate.begin(
        distributorId = distributorId,
        offer = pendingGateOffer,
        accountId = accountId,
        deviceId = 2,
        lifecycleGeneration = UnifiedPushLifecycle.currentGeneration(),
        previousEndpoint = oldEndpoint,
        previousP256dh = fixtureP256dh,
        previousAuth = fixtureAuth,
        previousInstance = "pairing-v1-stale",
        previousDistributorId = distributorId,
      ) {},
    )
    mockkObject(LockedPushState)
    try {
      val staleConfirmation = LockedPushState.PairingConfirmation(
        sessionId = pendingGateOffer.sessionId,
        instance = "pairing-v1-pending",
        distributor = distributorId,
        vapid = vapidKey,
        providerOrigin = oldOrigin,
        expiresAt = pendingGateOffer.expiresAt,
        hostLabel = "Old relay",
        importId = "77777777-7777-4777-8777-777777777777",
        keyId = "",
        epoch = 1,
        scopeDigest = "stale-digest",
        receiverId = "66666666-6666-4666-8666-666666666666",
      )
      every { LockedPushState.peekPairingConfirmation(application) } returns staleConfirmation
      every { LockedPushState.clearForLocalReset(application) } answers { callOriginal() }

      val cleared = ControlReset.resetLinkedV4ReceiverLocally(application)

      assertTrue(cleared)
      assertNull(values.v4ReceiverState)
      assertNull(values.v4PendingReceiverState)
      assertNull(values.pairingEndpointBinding)
      assertNull(values.endpoint)
      assertNull(values.endpointP256dh)
      assertNull(values.endpointAuth)
      assertNull(values.endpointInstance)
      assertFalse(values.enabled)
      assertFalse(values.health.fallback)
      assertEquals(0, values.health.failures)
      assertNull(values.health.lastResult)
      assertEquals(0L, values.health.lastResultAt)
      assertEquals(0L, values.healthNextCheckAt)
      assertFalse(values.registrationFailed)
      assertFalse(values.registrationRetryScheduled)
      assertNull(values.statusCode)
      assertEquals(ControlState(), values.controlState)
      assertEquals(replay, values.replayState)
      assertEquals(NotificationDeliveryMethod.WEBSOCKET, deliveryMethod)
      assertEquals(ForceWebsocketMode.DISABLED_AUTOMATICALLY, forceWebsocketMode)
      assertNull(PairingRegistrationGate.current())
      assertFalse(LockedPushState.isEncryptedEnrollment(application))
      assertNull(LockedPushState.protectedPairingInstance(application))
      assertNull(LockedPushState.protectedPairingDistributor(application))
      assertFalse(LockedPushState.hasPending(application))
      assertFalse(LockedPushState.hasLocalPairingState(application))
      assertEquals("saved distributor should be restored after unregister", distributorId, savedDistributor)
      assertTrue(UnifiedPushLifecycle.isReady())
      verify { UnifiedPush.unregisterApp(any(), "pairing-v1-stale") }
      verify { UnifiedPush.unregisterApp(any(), "pairing-v1-pending") }
      verify { UnifiedPush.unregisterApp(any(), gateBinding.instance) }
    } finally {
      unmockkObject(LockedPushState)
    }
  }

  @Test
  fun `primary device and locked app cannot run linked-device local reset`() = runBlocking {
    seedStaleLinkedV4State()
    val originalReceiver = values.v4ReceiverState
    val originalBinding = values.pairingEndpointBinding

    every { signalStore.account.isLinkedDevice } returns false
    assertFalse(ControlReset.resetLinkedV4ReceiverLocally(application))
    assertEquals(originalReceiver, values.v4ReceiverState)
    assertEquals(originalBinding, values.pairingEndpointBinding)
    assertEquals(NotificationDeliveryMethod.UNIFIEDPUSH, deliveryMethod)

    every { signalStore.account.isLinkedDevice } returns true
    every { KeyCachingService.isLocked() } returns true
    assertFalse(ControlReset.resetLinkedV4ReceiverLocally(application))
    assertEquals(originalReceiver, values.v4ReceiverState)
    assertEquals(originalBinding, values.pairingEndpointBinding)
    assertEquals(NotificationDeliveryMethod.UNIFIEDPUSH, deliveryMethod)
  }

  @Test
  fun `local reset preserves user-forced WebSocket mode and non-UnifiedPush delivery method`() = runBlocking {
    seedStaleLinkedV4State()
    deliveryMethod = NotificationDeliveryMethod.FCM
    forceWebsocketMode = ForceWebsocketMode.ENABLED_BY_USER

    assertTrue(ControlReset.resetLinkedV4ReceiverLocally(application))
    assertEquals(NotificationDeliveryMethod.FCM, deliveryMethod)
    assertEquals(ForceWebsocketMode.ENABLED_BY_USER, forceWebsocketMode)
  }

  @Test
  fun `post-reset linked device can evaluate and seal a fresh add_receiver QR on a new push server`() = runBlocking {
    val replay = seedStaleLinkedV4State()
    val freshOffer = addReceiverOffer("22222222-2222-4222-8222-222222222222", newOrigin)
    val coordinator = PairingV1Coordinator(application)

    // Before reset, the stale binding on oldOrigin blocks re-pairing to newOrigin.
    assertTrue(coordinator.hasExistingBridgeSetup())
    val blockedPlan = coordinator.evaluateOffer(freshOffer, distributorId)
    assertTrue("stale origin should block re-pairing before reset: $blockedPlan", blockedPlan is PairingV1Coordinator.OfferPlan.Failed)

    assertTrue(ControlReset.resetLinkedV4ReceiverLocally(application))
    assertFalse(coordinator.hasExistingBridgeSetup())

    // After reset, evaluateOffer enters Register cleanly even though the old route was on a different origin.
    val plan = coordinator.evaluateOffer(freshOffer, distributorId)
    assertTrue("expected OfferPlan.Register after local reset, got $plan", plan is PairingV1Coordinator.OfferPlan.Register)

    val scope = requireNotNull(RelayDisclosure.capture(application))
    val registration = requireNotNull(
      PairingRegistrationGate.begin(
        distributorId = distributorId,
        offer = freshOffer,
        accountId = accountId,
        deviceId = 2,
        lifecycleGeneration = scope.generation,
        previousEndpoint = null,
        previousP256dh = null,
        previousAuth = null,
        previousInstance = "default",
        previousDistributorId = distributorId,
        disclosure = scope,
      ) {},
    )
    ackDistributor = distributorId
    val claimed = PairingRegistrationGate.Endpoint(newEndpoint, fixtureP256dh, fixtureAuth, registration.instance)
    assertNotNull(PairingRegistrationGate.claim(registration.instance, distributorId, distributorId, accountId, 2, claimed))

    val readyPlan = coordinator.evaluateOffer(freshOffer, distributorId)
    assertTrue("expected OfferPlan.Ready after claiming endpoint, got $readyPlan", readyPlan is PairingV1Coordinator.OfferPlan.Ready)
    val consent = (readyPlan as PairingV1Coordinator.OfferPlan.Ready).consent

    mockkObject(PairingV1, LockedPushState)
    try {
      every { PairingV1.seal(freshOffer, any(), newEndpoint, any()) } returns PairingV1.SealedRequest(
        json = """{"pairing_version":1,"intent":"add_receiver"}""",
        receiptKey = ByteArray(32),
        transcript = ByteArray(32),
        requestNonce = ByteArray(12),
        requestCiphertext = ByteArray(16),
        expectedRequestId = "99999999-9999-4999-8999-999999999999",
        expectedReceiverId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
      )
      every { LockedPushState.savePairingConfirmation(application, any()) } returns true
      every { LockedPushState.peekPairingConfirmation(application) } returns null

      val sealed = coordinator.sealAfterConsent(
        offer = freshOffer,
        disclosure = scope,
        consented = consent,
        replaceApproved = false,
        bridgeDeviceId = 3,
      )
      assertTrue("fresh add_receiver sealing should succeed after reset: $sealed", sealed is PairingV1Coordinator.SealResult.Ready)
      val pending = ReceiverControlState.parse(values.v4PendingReceiverState)
      assertNotNull(pending)
      assertEquals(3, pending!!.bridgeDeviceId)
      assertEquals(newEndpoint, pending.target.endpoint)
      assertEquals(replay, values.replayState)
    } finally {
      coordinator.clear()
      unmockkObject(PairingV1, LockedPushState)
    }
  }

  @Test
  fun `view model reset updates settings state and surfaces persistence failure`() {
    seedStaleLinkedV4State()
    val viewModel = UnifiedPushSettingsViewModel(application)
    val before = requireNotNull(viewModel.state.value)
    assertTrue(before.canResetLinkedRelayLocally)
    assertTrue(before.encryptedEnrollment)
    assertTrue(before.pushFallback)

    awaitRefresh(viewModel, { !it.canResetLinkedRelayLocally && !it.encryptedEnrollment && !it.pushFallback }) {
      viewModel.resetLinkedRelayState()
    }
    shadowOf(Looper.getMainLooper()).idle()

    val after = requireNotNull(viewModel.state.value)
    assertFalse(after.canResetLinkedRelayLocally)
    assertFalse(after.encryptedEnrollment)
    assertFalse(after.pushFallback)
    assertFalse(after.awaitingPushConfirmation)
    assertNull(after.pairingHost)
    assertNull(after.pairingOrigin)
    assertNull(after.endpoint)
    assertEquals(
      application.getString(R.string.UnifiedPushSettingsFragment__remove_relay_access_linked_done),
      ShadowToast.getTextOfLatestToast().toString(),
    )

    // Re-seed and verify a persistence failure reports the error toast while keeping lifecycle and recovery retryable.
    seedStaleLinkedV4State()
    awaitRefresh(viewModel, { it.canResetLinkedRelayLocally && it.encryptedEnrollment }) {
      viewModel.refresh()
    }
    ShadowToast.reset()
    storage.failAfterWriteNumber = 2
    awaitRefresh(viewModel, { !it.encryptedEnrollment }) {
      viewModel.resetLinkedRelayState()
    }
    shadowOf(Looper.getMainLooper()).idle()
    assertTrue(requireNotNull(viewModel.state.value).canResetLinkedRelayLocally)
    assertTrue("lifecycle must stay ready after persistence failure", UnifiedPushLifecycle.isReady())
    assertFalse("self-set transition marker must be cleared after persistence failure", values.hasIncompleteAccountTransition)
    assertNotNull("QR pairing disclosure must remain available after persistence failure", RelayDisclosure.capture(application))
    assertEquals(
      application.getString(R.string.UnifiedPushSettingsFragment__remove_relay_access_linked_failed),
      ShadowToast.getTextOfLatestToast().toString(),
    )

    // Retrying reset after the write failure must complete cleanly and keep lifecycle/QR pairing ready.
    ShadowToast.reset()
    awaitRefresh(viewModel, { !it.canResetLinkedRelayLocally }) {
      viewModel.resetLinkedRelayState()
    }
    shadowOf(Looper.getMainLooper()).idle()
    assertFalse(requireNotNull(viewModel.state.value).canResetLinkedRelayLocally)
    assertTrue(UnifiedPushLifecycle.isReady())
    assertFalse(values.hasIncompleteAccountTransition)
    assertNotNull(RelayDisclosure.capture(application))
    assertEquals(
      application.getString(R.string.UnifiedPushSettingsFragment__remove_relay_access_linked_done),
      ShadowToast.getTextOfLatestToast().toString(),
    )
  }

  @Test
  fun `persistence failure keeps active pairing gate intact and preserves inherited transition marker`() = runBlocking {
    seedStaleLinkedV4State()
    val pendingGateOffer = addReceiverOffer("11111111-1111-4111-8111-111111111111", oldOrigin)
    val gateBinding = requireNotNull(
      PairingRegistrationGate.begin(
        distributorId = distributorId,
        offer = pendingGateOffer,
        accountId = accountId,
        deviceId = 2,
        lifecycleGeneration = UnifiedPushLifecycle.currentGeneration(),
        previousEndpoint = oldEndpoint,
        previousP256dh = fixtureP256dh,
        previousAuth = fixtureAuth,
        previousInstance = "pairing-v1-stale",
        previousDistributorId = distributorId,
      ) {},
    )

    storage.failAfterWriteNumber = 2
    assertThrows(KeyValuePersistenceException::class.java) {
      runBlocking { ControlReset.resetLinkedV4ReceiverLocally(application) }
    }
    assertEquals("active pairing gate must not be cancelled when durable clear fails", gateBinding.instance, PairingRegistrationGate.current()?.binding?.instance)
    assertTrue(UnifiedPushLifecycle.isReady())
    assertFalse(values.hasIncompleteAccountTransition)
    verify(exactly = 0) { UnifiedPush.unregisterApp(any(), gateBinding.instance) }

    // Pre-existing inherited incomplete transition marker must stay preserved across failure.
    values.setIncompleteAccountTransition(true)
    storage.failAfterWriteNumber = 2
    assertThrows(KeyValuePersistenceException::class.java) {
      runBlocking { ControlReset.resetLinkedV4ReceiverLocally(application) }
    }
    assertTrue("inherited incomplete transition marker must be preserved", values.hasIncompleteAccountTransition)
    assertFalse("lifecycle must stay not-ready when an inherited marker was preserved", UnifiedPushLifecycle.isReady())
  }

  @Test
  fun `local reset unregisters legacy default instance when no pairing binding exists`() = runBlocking {
    values.setEndpointRegistration(oldEndpoint, fixtureP256dh, fixtureAuth, null)
    values.enabled = true

    assertTrue(ControlReset.resetLinkedV4ReceiverLocally(application))
    assertNull(values.endpoint)
    assertNull(values.endpointInstance)
    verify { UnifiedPush.unregisterApp(any(), "default") }
    assertEquals("saved distributor should be restored after default unregister", distributorId, savedDistributor)
  }

  @Test
  fun `post-reset cleanup cancels control and health jobs, resets network, and updates push services on main thread`() {
    seedStaleLinkedV4State()
    val jobManager = mockk<JobManager>(relaxed = true)
    val observer = mockk<IncomingMessageObserver>(relaxed = true)
    val appContext = mockk<ApplicationContext>(relaxed = true)
    var updatedOnMainThread = false
    every { appContext.updatePushNotificationServices() } answers {
      updatedOnMainThread = Looper.myLooper() == Looper.getMainLooper()
    }
    val wrappedContext = object : ContextWrapper(application) {
      override fun getApplicationContext(): Context = appContext
    }
    every { AppDependencies.isInitialized } returns true
    every { AppDependencies.jobManager } returns jobManager
    every { AppDependencies.incomingMessageObserver } returns observer
    every { AppDependencies.resetNetwork(any()) } returns Unit
    every { UnifiedPush.getDistributors(any()) } returns listOf(distributorId)
    every { UnifiedPush.getSavedDistributor(any()) } answers { savedDistributor }
    every { UnifiedPush.getAckDistributor(any()) } answers { ackDistributor }
    every { UnifiedPush.saveDistributor(any(), any()) } answers { savedDistributor = secondArg() }

    mockkObject(SetupStatusRepository, UnifiedPushReceiver.Companion)
    try {
      every { SetupStatusRepository.refresh() } returns Unit
      every { UnifiedPushReceiver.applyPendingEndpoint(any()) } returns Unit

      val done = CountDownLatch(1)
      var cleared = false
      var failure: Throwable? = null
      val job = CoroutineScope(Dispatchers.IO).launch {
        try {
          cleared = ControlReset.resetLinkedV4ReceiverLocally(wrappedContext)
        } catch (t: Throwable) {
          failure = t
        } finally {
          done.countDown()
        }
      }
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (done.count > 0 && System.nanoTime() < deadline) {
        shadowOf(Looper.getMainLooper()).idle()
        done.await(20, TimeUnit.MILLISECONDS)
      }
      job.cancel()

      assertNull("unexpected reset failure: $failure", failure)
      assertEquals(0L, done.count)
      assertTrue(cleared)
      verify { jobManager.cancelAllInQueue(UnifiedPushControlJob.KEY) }
      verify { jobManager.cancelAllInQueue(UnifiedPushHealthJob.KEY) }
      verify { AppDependencies.resetNetwork(true) }
      verify { appContext.updatePushNotificationServices() }
      assertTrue("updatePushNotificationServices() must be dispatched on the main thread", updatedOnMainThread)
    } finally {
      unmockkObject(SetupStatusRepository, UnifiedPushReceiver.Companion)
    }
  }

  @Test
  fun `legacy health job does not pollute health state after linked-device local reset`() = runBlocking {
    seedStaleLinkedV4State()
    assertTrue(ControlReset.resetLinkedV4ReceiverLocally(application))

    val previousDistributorActive = UnifiedPushHealthJob.distributorActive
    UnifiedPushHealthJob.distributorActive = { false }
    try {
      for (manual in listOf(false, true)) {
        UnifiedPushHealthJob.Factory().create(
          Job.Parameters.Builder().build(),
          JsonJobData.Builder().putBoolean("manual", manual).putBoolean("v4_only", false).serialize(),
        ).onRun()
      }
      assertEquals(0, values.health.failures)
      assertFalse(values.health.fallback)
      assertNull(values.health.lastResult)
      assertEquals(0L, values.health.lastResultAt)

      // Even if a primary device has switched away from UnifiedPush, legacy health probe must not record DISTRIBUTOR.
      every { signalStore.account.isLinkedDevice } returns false
      deliveryMethod = NotificationDeliveryMethod.WEBSOCKET
      UnifiedPushHealthJob.Factory().create(
        Job.Parameters.Builder().build(),
        JsonJobData.Builder().putBoolean("manual", true).putBoolean("v4_only", false).serialize(),
      ).onRun()
      assertEquals(0, values.health.failures)
      assertNull(values.health.lastResult)
    } finally {
      UnifiedPushHealthJob.distributorActive = previousDistributorActive
    }
  }

  @Test
  fun `remove relay access dialog offers linked local reset or primary websocket switch`() {
    val controller = Robolectric.buildActivity(FragmentActivity::class.java)
    val activity = controller.get()
    activity.setTheme(R.style.Theme_Molly_Material3_Light)
    controller.setup()
    try {
      var resetCount = 0
      var primarySwitchCount = 0
      val linkedDialog = buildRemoveRelayAccessDialog(
        context = activity,
        canResetLinkedRelayLocally = true,
        canOpenLinkedDevices = false,
        onConfirmLinkedReset = { resetCount++ },
        onConfirmPrimarySwitchToWebSocket = { primarySwitchCount++ },
      )
      linkedDialog.show()
      val linkedMessage = linkedDialog.findViewById<TextView>(android.R.id.message)!!.text.toString()
      assertEquals(activity.getString(R.string.UnifiedPushSettingsFragment__remove_relay_access_linked_message), linkedMessage)
      assertEquals(
        activity.getString(R.string.UnifiedPushSettingsFragment__remove_relay_access_linked_confirm),
        linkedDialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString(),
      )
      assertEquals(
        activity.getString(android.R.string.cancel),
        linkedDialog.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString(),
      )
      linkedDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
      shadowOf(Looper.getMainLooper()).idle()
      assertEquals(0, resetCount)
      assertEquals(0, primarySwitchCount)

      val linkedConfirmDialog = buildRemoveRelayAccessDialog(
        context = activity,
        canResetLinkedRelayLocally = true,
        canOpenLinkedDevices = false,
        onConfirmLinkedReset = { resetCount++ },
        onConfirmPrimarySwitchToWebSocket = { primarySwitchCount++ },
      )
      linkedConfirmDialog.show()
      linkedConfirmDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
      shadowOf(Looper.getMainLooper()).idle()
      assertEquals(1, resetCount)
      assertEquals(0, primarySwitchCount)

      val primaryDialog = buildRemoveRelayAccessDialog(
        context = activity,
        canResetLinkedRelayLocally = false,
        canOpenLinkedDevices = true,
        onConfirmLinkedReset = { resetCount++ },
        onConfirmPrimarySwitchToWebSocket = { primarySwitchCount++ },
      )
      primaryDialog.show()
      val primaryMessage = primaryDialog.findViewById<TextView>(android.R.id.message)!!.text.toString()
      assertEquals(activity.getString(R.string.UnifiedPushSettingsFragment__remove_relay_access_primary_message), primaryMessage)
      assertEquals(
        activity.getString(R.string.UnifiedPushSettingsFragment__remove_relay_access_primary_confirm),
        primaryDialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString(),
      )
      assertEquals(
        activity.getString(android.R.string.cancel),
        primaryDialog.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString(),
      )
      primaryDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
      shadowOf(Looper.getMainLooper()).idle()
      assertEquals(1, resetCount)
      assertEquals(0, primarySwitchCount)

      val primaryConfirmDialog = buildRemoveRelayAccessDialog(
        context = activity,
        canResetLinkedRelayLocally = false,
        canOpenLinkedDevices = true,
        onConfirmLinkedReset = { resetCount++ },
        onConfirmPrimarySwitchToWebSocket = { primarySwitchCount++ },
      )
      primaryConfirmDialog.show()
      primaryConfirmDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
      shadowOf(Looper.getMainLooper()).idle()
      assertEquals("primary switch dialog must not invoke linked reset", 1, resetCount)
      assertEquals(1, primarySwitchCount)

      val unavailableDialog = buildRemoveRelayAccessDialog(
        context = activity,
        canResetLinkedRelayLocally = false,
        canOpenLinkedDevices = false,
        onConfirmLinkedReset = { resetCount++ },
        onConfirmPrimarySwitchToWebSocket = { primarySwitchCount++ },
      )
      unavailableDialog.show()
      val unavailableMessage = unavailableDialog.findViewById<TextView>(android.R.id.message)!!.text.toString()
      assertEquals(activity.getString(R.string.UnifiedPushSettingsFragment__remove_relay_access_unavailable_message), unavailableMessage)
      unavailableDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
      shadowOf(Looper.getMainLooper()).idle()
      assertEquals(1, resetCount)
      assertEquals(1, primarySwitchCount)
    } finally {
      ShadowDialog.getLatestDialog()?.dismiss()
      controller.pause().stop().destroy()
    }
  }

  @Test
  fun `primary device switchDeliveryToWebSocket switches delivery and updates push services`() {
    every { signalStore.account.isLinkedDevice } returns false
    every { signalStore.account.isPrimaryDevice } returns true
    every { signalStore.account.deviceId } returns 1

    val appContext = mockk<ApplicationContext>(relaxed = true)
    mockkStatic(ApplicationContext::class)
    mockkObject(LockedPushState)
    try {
      every { ApplicationContext.getInstance(application) } returns appContext
      every { AppDependencies.resetNetwork(true) } returns Unit
      every { LockedPushState.revokeV4PairingConfirmationForUserChoice(application) } returns Unit

      val viewModel = UnifiedPushSettingsViewModel(application)
      assertTrue(viewModel.state.value?.canOpenLinkedDevices == true)

      assertTrue(viewModel.switchDeliveryToWebSocket())

      assertEquals(NotificationDeliveryMethod.WEBSOCKET, deliveryMethod)
      verify(exactly = 1) { LockedPushState.revokeV4PairingConfirmationForUserChoice(application) }
      verify(exactly = 1) { signalStore.uiHints.setHasPromptedOptimizeDoze(false) }
      verify(exactly = 1) { appContext.updatePushNotificationServices() }
      verify(exactly = 1) { AppDependencies.resetNetwork(true) }
    } finally {
      unmockkObject(LockedPushState)
      unmockkStatic(ApplicationContext::class)
    }
  }

  private fun seedStaleLinkedV4State(): String {
    val replay = EncryptedPush.ReplayState(
      System.currentTimeMillis() / 1000,
      listOf(EncryptedPush.ReplayState.Seen("55555555-5555-4555-8555-555555555555", System.currentTimeMillis() / 1000 + 300)),
    ).serialize()
    val confirmed = ReceiverControlState(
      receiverId = "33333333-3333-4333-8333-333333333333",
      importId = "44444444-4444-4444-8444-444444444444",
      accountId = accountId,
      bridgeDeviceId = 2,
      instance = "pairing-v1-stale",
      hostLabel = "Stale relay",
      controlKey = fixtureKey,
      epoch = 2,
      target = Target(oldEndpoint, fixtureP256dh, fixtureAuth),
      confirmed = true,
    )
    val pending = confirmed.copy(
      receiverId = "66666666-6666-4666-8666-666666666666",
      importId = "77777777-7777-4777-8777-777777777777",
      instance = "pairing-v1-pending",
      confirmed = false,
      epoch = 1,
    )
    val binding = UnifiedPushValues.PairingEndpointBinding(
      instance = confirmed.instance,
      distributorId = distributorId,
      vapidPublicKey = vapidKey,
      providerOrigin = oldOrigin,
      endpointOrigin = oldOrigin,
      sessionId = "old-session",
      expiresAt = System.currentTimeMillis() / 1000 + 3600,
      accountId = accountId,
      deviceId = 2,
      hostLabel = "Stale relay",
      importId = confirmed.importId,
    )
    values.mutateControlWithReceiverAndReplay(
      replay = replay,
      receiverState = confirmed.serialize(),
      clearPendingV4ReceiverState = true,
      pairingEndpointRegistration = UnifiedPushValues.PairingEndpointRegistration(
        oldEndpoint, fixtureP256dh, fixtureAuth, binding,
      ),
    )
    values.commitV4ReceiverAttempt(pending.serialize(), replay)
    values.health.failures = 2
    values.health.fallback = true
    values.health.lastResult = PushHealth.Hop.COLLIESOCKET_OR_PROVIDER.code
    values.health.lastResultAt = System.currentTimeMillis() / 1000
    values.healthNextCheckAt = System.currentTimeMillis() + 3_600_000L
    values.registrationFailed = true
    values.registrationRetryScheduled = true
    values.statusCode = "revoked"
    LockedPushState.setEncryptedEnrollment(application, true)
    LockedPushState.setProtectedPairingRoute(application, confirmed.instance, distributorId)
    return replay
  }

  private fun addReceiverOffer(sessionId: String, origin: String): PairingV1.Offer = PairingV1.Offer(
    sessionId = sessionId,
    intent = "add_receiver",
    expiresAt = System.currentTimeMillis() / 1000 + 600,
    hostLabel = "Fresh relay",
    providerOrigin = origin,
    vapidPublicKey = vapidKey,
    serverPublicKey = "X".repeat(43),
  )

  private fun awaitRefresh(
    viewModel: UnifiedPushSettingsViewModel,
    expected: (UnifiedPushSettingsState) -> Boolean,
    action: () -> Unit,
  ) {
    val refreshed = CountDownLatch(1)
    val observer = Observer<UnifiedPushSettingsState> { state ->
      if (expected(state)) refreshed.countDown()
    }
    viewModel.state.observeForever(observer)
    try {
      action()
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (refreshed.count > 0 && System.nanoTime() < deadline) {
        shadowOf(Looper.getMainLooper()).idle()
        refreshed.await(50, TimeUnit.MILLISECONDS)
      }
      assertEquals("settings state did not refresh after reset", 0L, refreshed.count)
    } finally {
      viewModel.state.removeObserver(observer)
    }
  }

  private class ControllableStorage(initial: KeyValueDataSet) : KeyValuePersistentStorage {
    private val delegate = SnapshotKeyValuePersistentStorage(initial)

    @Volatile
    var failAfterWriteNumber = 0
    private var writesSinceArmed = 0

    override fun writeDataSet(dataSet: KeyValueDataSet, removes: Collection<String>) {
      delegate.writeDataSet(dataSet, removes)
      if (failAfterWriteNumber > 0) {
        writesSinceArmed++
        if (writesSinceArmed == failAfterWriteNumber) {
          failAfterWriteNumber = 0
          writesSinceArmed = 0
          throw IllegalStateException("synthetic write committed before acknowledgement failed")
        }
      }
    }

    override fun getDataSet(): KeyValueDataSet = delegate.getDataSet()
  }
}
