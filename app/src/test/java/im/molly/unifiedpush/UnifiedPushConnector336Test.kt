package im.molly.unifiedpush

import android.app.Application
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.database.sqlite.SQLiteDatabase
import android.os.BadParcelableException
import androidx.test.core.app.ApplicationProvider
import im.molly.unifiedpush.control.ControlState
import im.molly.unifiedpush.enrollment.ControlKeyId
import im.molly.unifiedpush.enrollment.PairingDistributorRegistration
import im.molly.unifiedpush.enrollment.PairingRegistrationGate
import im.molly.unifiedpush.enrollment.PairingV1
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.model.MollySocketDevice
import im.molly.unifiedpush.receiver.LockedPushState
import im.molly.unifiedpush.receiver.UnifiedPushReceiver
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PublicKeySet
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.keys.DefaultKeyManager
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class UnifiedPushConnector336Test {
  @get:Rule val dependencies = MockAppDependenciesRule()
  @get:Rule val signalStore = MockSignalStoreRule()

  private val context: Application get() = ApplicationProvider.getApplicationContext()

  @Before
  fun setUp() {
    Log.initialize(SystemOutLogger())
    UnifiedPushLifecycle.resetForTests()
    resetConnectorDbSingleton()
    mockkConstructor(DefaultKeyManager::class)
    every { anyConstructed<DefaultKeyManager>().exists(any()) } returns true
    every { anyConstructed<DefaultKeyManager>().generate(any()) } just runs
    every { anyConstructed<DefaultKeyManager>().delete(any()) } just runs
    every { anyConstructed<DefaultKeyManager>().getPublicKeySet(any()) } returns PublicKeySet("pub", "auth")
  }

  @After
  fun tearDown() {
    unmockkConstructor(DefaultKeyManager::class)
    resetConnectorDbSingleton()
  }

  @Test
  fun `pairing promotion across distributors preserves promoted token in connector 3 3 6 database and unregisters previous instance`() {
    val oldDistributor = "org.example.old"
    val newDistributor = "org.example.new"
    registerDistributorReceiver(oldDistributor)
    registerDistributorReceiver(newDistributor)

    UnifiedPush.saveDistributor(context, oldDistributor)
    UnifiedPush.register(context, "default")
    val defaultToken = shadowOf(context).broadcastIntents
      .last { it.action == "org.unifiedpush.android.distributor.REGISTER" }
      .getStringExtra("token")!!

    // Acknowledge the old distributor via a real NEW_ENDPOINT broadcast.
    mockkStatic(KeyCachingService::class, LockedPushState::class)
    mockkObject(LockedPushState)
    try {
      every { KeyCachingService.isLocked() } returns true
      every { LockedPushState.protectedPairingInstance(any()) } returns null
      every { LockedPushState.pendingRegistration(any()) } returns null
      every { LockedPushState.savePending(any(), any()) } just runs
      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.NEW_ENDPOINT")
          .putExtra("token", defaultToken)
          .putExtra("endpoint", "https://push.example.invalid/old"),
      )
    } finally {
      unmockkObject(LockedPushState)
      unmockkStatic(KeyCachingService::class, LockedPushState::class)
    }
    assertEquals(oldDistributor, UnifiedPush.getAckDistributor(context))

    val binding = PairingRegistrationGate.Binding(
      instance = "pair-1",
      distributorId = newDistributor,
      vapidPublicKey = "B" + "A".repeat(86),
      providerOrigin = "https://push.example.invalid",
      sessionId = "session-1",
      expiresAt = System.currentTimeMillis() / 1000 + 600,
      accountId = "account-aci",
      deviceId = 1,
      lifecycleGeneration = UnifiedPushLifecycle.currentGeneration(),
      previousEndpoint = "https://push.example.invalid/old",
      previousP256dh = "pub",
      previousAuth = "auth",
      previousInstance = "default",
      hostLabel = "Bridge",
      previousDistributorId = oldDistributor,
      disclosure = null,
    )

    PairingDistributorRegistration.register(context, binding)
    val pairToken = shadowOf(context).broadcastIntents
      .last { it.action == "org.unifiedpush.android.distributor.REGISTER" && it.`package` == newDistributor }
      .getStringExtra("token")!!

    assertTrue(PairingDistributorRegistration.promote(context, binding))

    assertEquals(newDistributor, UnifiedPush.getSavedDistributor(context))
    assertEquals(newDistributor, UnifiedPush.getAckDistributor(context))
    assertEquals(newDistributor, UnifiedPushDistributor.savedDistributorSnapshot(context))
    assertTrue(UnifiedPushDistributor.checkIfActiveWithoutChangingDistributor())

    // Verify promoted token survived distributor deletion and points to the new distributor,
    // while the previous instance was unregistered and removed.
    SQLiteDatabase.openDatabase(context.getDatabasePath("unifiedpush-connector").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
      db.query("tokens", arrayOf("instance", "distributor"), "connectorToken = ?", arrayOf(pairToken), null, null, null).use { c ->
        assertTrue("promoted token must survive distributor switch", c.moveToFirst())
        assertEquals("pair-1", c.getString(0))
        assertEquals(newDistributor, c.getString(1))
      }
      db.query("tokens", arrayOf("connectorToken"), "instance = ?", arrayOf("default"), null, null, null).use { c ->
        assertFalse("previous instance token must be removed", c.moveToFirst())
      }
    }

    val unregisterBroadcasts = shadowOf(context).broadcastIntents
      .filter { it.action == "org.unifiedpush.android.distributor.UNREGISTER" }
    assertTrue(
      "previous distributor must receive UNREGISTER with its original token",
      unregisterBroadcasts.any { it.`package` == oldDistributor && it.getStringExtra("token") == defaultToken },
    )
  }

  @Test
  fun `unregistered broadcast in connector 3 3 6 records tombstone even after connector removes last distributor`() {
    val distributor = "org.example.distributor"
    registerDistributorReceiver(distributor)

    UnifiedPush.saveDistributor(context, distributor)
    UnifiedPush.register(context, "default")
    val token = shadowOf(context).broadcastIntents
      .last { it.action == "org.unifiedpush.android.distributor.REGISTER" }
      .getStringExtra("token")!!

    val savedPending = mutableListOf<LockedPushState.Endpoint>()
    mockkStatic(KeyCachingService::class, LockedPushState::class)
    mockkObject(LockedPushState)
    try {
      every { KeyCachingService.isLocked() } returns true
      every { LockedPushState.protectedPairingInstance(any()) } returns null
      every { LockedPushState.pendingRegistration(any()) } returns null
      every { LockedPushState.savePending(any(), any()) } answers { savedPending += secondArg<LockedPushState.Endpoint>() }

      // Acknowledge the distributor first.
      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.NEW_ENDPOINT")
          .putExtra("token", token)
          .putExtra("endpoint", "https://push.example.invalid/live"),
      )
      assertEquals(distributor, UnifiedPush.getAckDistributor(context))
      savedPending.clear()

      // Deliver UNREGISTERED with a pending selection matching this distributor: connector 3.3.6
      // deletes the distributor before calling onUnregistered, so pre-removal snapshot must admit it.
      every { LockedPushState.pendingRegistration(any()) } returns
        LockedPushState.PendingRegistration("sel-1", distributor, ready = true)
      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.UNREGISTERED").putExtra("token", token),
      )

      assertNull("connector 3.3.6 deletes the last distributor before onUnregistered", UnifiedPush.getSavedDistributor(context))
      assertEquals(listOf(LockedPushState.Endpoint(null, null, null, "default")), savedPending)
    } finally {
      unmockkObject(LockedPushState)
      unmockkStatic(KeyCachingService::class, LockedPushState::class)
    }
  }

  @Test
  fun `unlocked unregistered broadcast in connector 3 3 6 admits tombstone using pre-removal distributor snapshot`() {
    val distributor = "org.example.distributor"
    registerDistributorReceiver(distributor)

    UnifiedPush.saveDistributor(context, distributor)
    UnifiedPush.register(context, "default")
    val token = shadowOf(context).broadcastIntents
      .last { it.action == "org.unifiedpush.android.distributor.REGISTER" }
      .getStringExtra("token")!!

    val savedPending = mutableListOf<LockedPushState.Endpoint>()
    val values = mockk<UnifiedPushValues>(relaxed = true)
    mockkStatic(KeyCachingService::class, LockedPushState::class)
    mockkObject(LockedPushState)
    try {
      every { SignalStore.unifiedpush } returns values
      every { values.pairingEndpointBinding } returns null
      every { values.endpointInstance } returns "default"
      every { LockedPushState.protectedPairingInstance(any()) } returns null
      every { LockedPushState.pendingRegistration(any()) } returns null
      every { LockedPushState.peekPending(any()) } returns null
      every { LockedPushState.savePending(any(), any()) } answers { savedPending += secondArg<LockedPushState.Endpoint>() }

      // Acknowledge the distributor while locked so NEW_ENDPOINT does not touch SignalStore.
      every { KeyCachingService.isLocked() } returns true
      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.NEW_ENDPOINT")
          .putExtra("token", token)
          .putExtra("endpoint", "https://push.example.invalid/live"),
      )
      assertEquals(distributor, UnifiedPush.getAckDistributor(context))
      savedPending.clear()

      // Now unlock and deliver UNREGISTERED: connector 3.3.6 removes the last distributor before
      // calling onUnregistered, so UnifiedPushReceiver must still admit and persist the tombstone.
      every { KeyCachingService.isLocked() } returns false
      UnifiedPushLifecycle.resetForTests(initiallyReady = false)
      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.UNREGISTERED").putExtra("token", token),
      )

      assertNull("connector 3.3.6 deletes the last distributor before onUnregistered", UnifiedPush.getSavedDistributor(context))
      assertEquals(listOf(LockedPushState.Endpoint(null, null, null, "default")), savedPending)
    } finally {
      unmockkObject(LockedPushState)
      unmockkStatic(KeyCachingService::class, LockedPushState::class)
    }
  }

  @Test
  fun `unregistered broadcast with newDistributor extra does not silently migrate distributor`() {
    val original = "org.example.original"
    val untrusted = "org.example.untrusted"
    registerDistributorReceiver(original)
    registerDistributorReceiver(untrusted)

    UnifiedPush.saveDistributor(context, original)
    UnifiedPush.register(context, "default")
    val token = shadowOf(context).broadcastIntents
      .last { it.action == "org.unifiedpush.android.distributor.REGISTER" }
      .getStringExtra("token")!!
    shadowOf(context).clearBroadcastIntents()

    mockkStatic(KeyCachingService::class, LockedPushState::class)
    mockkObject(LockedPushState)
    try {
      every { KeyCachingService.isLocked() } returns true
      every { LockedPushState.protectedPairingInstance(any()) } returns null
      every { LockedPushState.pendingRegistration(any()) } returns null
      every { LockedPushState.savePending(any(), any()) } just runs

      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.UNREGISTERED")
          .putExtra("token", token)
          .putExtra("newDistributor", untrusted),
      )

      assertNull(UnifiedPush.getSavedDistributor(context))
      assertFalse(
        "receiver must not register with an unconsented newDistributor",
        shadowOf(context).broadcastIntents.any {
          it.action == "org.unifiedpush.android.distributor.REGISTER" && it.`package` == untrusted
        },
      )
    } finally {
      unmockkObject(LockedPushState)
      unmockkStatic(KeyCachingService::class, LockedPushState::class)
    }
  }

  @Test
  fun `temp unavailable broadcast with newDistributor extra does not silently register fallback distributor`() {
    val original = "org.example.original"
    val untrusted = "org.example.untrusted"
    registerDistributorReceiver(original)
    registerDistributorReceiver(untrusted)

    UnifiedPush.saveDistributor(context, original)
    UnifiedPush.register(context, "default")
    val token = shadowOf(context).broadcastIntents
      .last { it.action == "org.unifiedpush.android.distributor.REGISTER" }
      .getStringExtra("token")!!
    shadowOf(context).clearBroadcastIntents()

    UnifiedPushReceiver().onReceive(
      context,
      Intent("org.unifiedpush.android.connector.TEMP_UNAVAILABLE")
        .putExtra("token", token)
        .putExtra("newDistributor", untrusted),
    )

    assertEquals(original, UnifiedPush.getSavedDistributor(context))
    assertFalse(
      "receiver must not register with an unconsented fallback newDistributor",
      shadowOf(context).broadcastIntents.any {
        it.action == "org.unifiedpush.android.distributor.REGISTER" && it.`package` == untrusted
      },
    )
  }

  @Test
  fun `temporary fallback endpoint is ignored by UnifiedPushReceiver`() {
    val values = mockk<UnifiedPushValues>(relaxed = true)
    mockkObject(LockedPushState)
    mockkStatic(KeyCachingService::class, LockedPushState::class)
    try {
      every { KeyCachingService.isLocked() } returns true
      every { SignalStore.unifiedpush } returns values
      UnifiedPushReceiver().onNewEndpoint(
        context,
        PushEndpoint("https://push.example.invalid/temp", PublicKeySet("pub", "auth"), temporary = true),
        "default",
      )
      verify(exactly = 0) { LockedPushState.savePending(any(), any()) }
      verify(exactly = 0) { values.setEndpointRegistration(any(), any(), any(), any()) }
    } finally {
      unmockkStatic(KeyCachingService::class, LockedPushState::class)
      unmockkObject(LockedPushState)
    }
  }

  @Test
  fun `unregistered tombstone admitted with pending registration commits cleanly in connector 3 3 6`() {
    val distributor = "org.example.distributor"
    registerDistributorReceiver(distributor)
    val values = UnifiedPushValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet())))
    configureFakeAccount(values)
    values.setEndpointRegistration("https://push.example.invalid/live", "pub", "auth", "default")

    UnifiedPush.saveDistributor(context, distributor)
    UnifiedPush.register(context, "default")
    val token = shadowOf(context).broadcastIntents
      .last { it.action == "org.unifiedpush.android.distributor.REGISTER" }
      .getStringExtra("token")!!

    val pending = AtomicReference<LockedPushState.Endpoint?>()
    val registration = AtomicReference<LockedPushState.PendingRegistration?>()
    mockkStatic(KeyCachingService::class, LockedPushState::class)
    mockkObject(LockedPushState)
    try {
      stubPendingAndSelection(pending, registration)
      every { KeyCachingService.isLocked() } returns true

      // Acknowledge the distributor first.
      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.NEW_ENDPOINT")
          .putExtra("token", token)
          .putExtra("endpoint", "https://push.example.invalid/live"),
      )
      assertEquals(distributor, UnifiedPush.getAckDistributor(context))
      pending.set(null)

      // Active pendingRegistration matches the distributor when UNREGISTERED arrives.
      registration.set(LockedPushState.PendingRegistration("sel-1", distributor, ready = true))
      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.UNREGISTERED").putExtra("token", token),
      )

      assertNull(UnifiedPush.getSavedDistributor(context))
      assertEquals(LockedPushState.Endpoint(null, null, null, "default"), pending.get())
      assertNull("dead pending registration must be cleared after last-distributor removal", registration.get())

      every { KeyCachingService.isLocked() } returns false
      val committed = UnifiedPushReceiver.commitPendingEndpoint(context)
      assertNotNull("tombstone must commit instead of being discarded", committed?.value)
      assertEquals("default", committed?.value?.unregisteredInstance)
      assertNull(values.endpoint)
      assertNull(values.endpointInstance)
      assertNull(pending.get())
    } finally {
      unmockkObject(LockedPushState)
      unmockkStatic(KeyCachingService::class, LockedPushState::class)
    }
  }

  @Test
  fun `unregistered tombstone for confirmed pairing route with pending registration commits cleanly`() {
    val distributor = "org.example.distributor"
    val accountId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    val fixtureKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    registerDistributorReceiver(distributor)
    val values = UnifiedPushValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet())))
    configureFakeAccount(values, accountId)
    val binding = UnifiedPushValues.PairingEndpointBinding(
      instance = "pair-1",
      distributorId = distributor,
      vapidPublicKey = "B" + "A".repeat(86),
      providerOrigin = "https://push.example.test",
      endpointOrigin = "https://push.example.test",
      sessionId = "session-1",
      expiresAt = Long.MAX_VALUE,
      accountId = accountId,
      deviceId = 1,
      hostLabel = "Bridge",
    )
    values.setPairingEndpointRegistration("https://push.example.test/live", "pub", "auth", binding)
    values.mutateControl {
      ControlState(
        key = fixtureKey,
        activeKeyId = ControlKeyId.derive(fixtureKey, accountId, 2, "pair-1"),
        activeImportId = "22222222-2222-4222-8222-222222222222",
        activeImportSeq = 1,
        activeAccountId = accountId,
        activeDeviceId = 2,
        activeInstance = "pair-1",
        activeEpoch = 1,
        highestEpoch = 1,
        importSequence = 1,
      )
    }

    UnifiedPush.saveDistributor(context, distributor)
    UnifiedPush.register(context, "pair-1")
    val token = shadowOf(context).broadcastIntents
      .last { it.action == "org.unifiedpush.android.distributor.REGISTER" }
      .getStringExtra("token")!!

    val pending = AtomicReference<LockedPushState.Endpoint?>()
    val registration = AtomicReference<LockedPushState.PendingRegistration?>()
    mockkStatic(KeyCachingService::class, LockedPushState::class)
    mockkObject(LockedPushState)
    try {
      stubPendingAndSelection(pending, registration)
      every { KeyCachingService.isLocked() } returns true
      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.NEW_ENDPOINT")
          .putExtra("token", token)
          .putExtra("endpoint", "https://push.example.test/live"),
      )
      assertEquals(distributor, UnifiedPush.getAckDistributor(context))
      pending.set(null)

      every { KeyCachingService.isLocked() } returns false
      registration.set(LockedPushState.PendingRegistration("sel-pair", distributor, ready = true))
      UnifiedPushLifecycle.resetForTests(initiallyReady = false)
      UnifiedPushReceiver().onReceive(
        context,
        Intent("org.unifiedpush.android.connector.UNREGISTERED").putExtra("token", token),
      )

      assertNull(UnifiedPush.getSavedDistributor(context))
      assertEquals(LockedPushState.Endpoint(null, null, null, "pair-1"), pending.get())
      assertNull("dead pending registration must be cleared for confirmed pairing route", registration.get())

      UnifiedPushLifecycle.resetForTests(initiallyReady = true)
      val committed = UnifiedPushReceiver.commitPendingEndpoint(context)
      assertNotNull("confirmed pairing tombstone must commit instead of being discarded", committed?.value)
      assertEquals("pair-1", committed?.value?.unregisteredInstance)
      assertNull(values.endpoint)
      assertNull(values.pairingEndpointBinding)
      assertNull(pending.get())
    } finally {
      unmockkObject(LockedPushState)
      unmockkStatic(KeyCachingService::class, LockedPushState::class)
    }
  }

  @Test
  fun `discard preserves unacknowledged and acknowledged previous distributor when no prior registration exists`() {
    val previousDistributor = "org.example.previous"
    val candidateDistributor = "org.example.candidate"
    registerDistributorReceiver(previousDistributor)
    registerDistributorReceiver(candidateDistributor)

    fun binding(instance: String) = PairingRegistrationGate.Binding(
      instance = instance,
      distributorId = candidateDistributor,
      vapidPublicKey = "B" + "A".repeat(86),
      providerOrigin = "https://push.example.invalid",
      sessionId = "session-$instance",
      expiresAt = System.currentTimeMillis() / 1000 + 600,
      accountId = "account-aci",
      deviceId = 1,
      lifecycleGeneration = UnifiedPushLifecycle.currentGeneration(),
      previousEndpoint = null,
      previousP256dh = null,
      previousAuth = null,
      previousInstance = "default",
      hostLabel = "Bridge",
      previousDistributorId = previousDistributor,
      disclosure = null,
    )

    // Case 1: unacknowledged previous distributor with no existing registration.
    UnifiedPush.saveDistributor(context, previousDistributor)
    assertEquals(previousDistributor, UnifiedPush.getSavedDistributor(context))
    assertNull(UnifiedPush.getAckDistributor(context))

    val unackBinding = binding("pair-unack")
    PairingDistributorRegistration.register(context, unackBinding)
    PairingDistributorRegistration.discard(context, unackBinding)

    assertEquals(previousDistributor, UnifiedPush.getSavedDistributor(context))
    assertNull(UnifiedPush.getAckDistributor(context))

    // Case 2: acknowledged previous distributor with no existing registration.
    SQLiteDatabase.openDatabase(context.getDatabasePath("unifiedpush-connector").path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
      db.update(
        "distributors",
        ContentValues().apply { put("ack", 1) },
        "distributor = ?",
        arrayOf(previousDistributor),
      )
    }
    assertEquals(previousDistributor, UnifiedPush.getAckDistributor(context))

    val ackBinding = binding("pair-ack")
    PairingDistributorRegistration.register(context, ackBinding)
    PairingDistributorRegistration.discard(context, ackBinding)

    assertEquals(previousDistributor, UnifiedPush.getSavedDistributor(context))
    assertEquals(previousDistributor, UnifiedPush.getAckDistributor(context))
  }

  @Test
  fun `malformed unregistered and temp unavailable broadcasts return early without crashing`() {
    val original = "org.example.original"
    registerDistributorReceiver(original)
    UnifiedPush.saveDistributor(context, original)
    UnifiedPush.register(context, "default")
    shadowOf(context).clearBroadcastIntents()

    val malformedUnregistered = object : Intent("org.unifiedpush.android.connector.UNREGISTERED") {
      override fun hasExtra(name: String?): Boolean = throw BadParcelableException("malformed")
    }
    val malformedTempUnavailable = object : Intent("org.unifiedpush.android.connector.TEMP_UNAVAILABLE") {
      override fun hasExtra(name: String?): Boolean = throw BadParcelableException("malformed")
    }

    val receiver = UnifiedPushReceiver()
    receiver.onReceive(context, malformedUnregistered)
    receiver.onReceive(context, malformedTempUnavailable)

    assertEquals(original, UnifiedPush.getSavedDistributor(context))
    assertTrue(
      "malformed broadcasts must not trigger fallback registration",
      shadowOf(context).broadcastIntents.none { it.action == "org.unifiedpush.android.distributor.REGISTER" },
    )
  }

  private fun configureFakeAccount(
    values: UnifiedPushValues,
    accountId: String = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
  ) {
    val aci = mockk<ServiceId.ACI>()
    every { aci.toString() } returns accountId
    every { SignalStore.unifiedpush } returns values
    every { SignalStore.account.aci } returns aci
    every { SignalStore.account.isRegistered } returns true
    every { SignalStore.account.isLinkedDevice } returns false
    every { SignalStore.account.isUnauthorizedReceived } returns false
    every { SignalStore.account.hasAciIdentityKey() } returns true
    every { SignalStore.account.servicePassword } returns "SYNTHETIC-SERVICE-PASSWORD"
    every { SignalStore.account.deviceId } returns 1
    every { SignalStore.settings.preferredNotificationMethod } returns SettingsValues.NotificationDeliveryMethod.UNIFIEDPUSH
    values.device = MollySocketDevice(2, "SYNTHETIC-NOT-A-SIGNAL-CREDENTIAL")
  }

  private fun stubPendingAndSelection(
    pending: AtomicReference<LockedPushState.Endpoint?>,
    registration: AtomicReference<LockedPushState.PendingRegistration?>,
  ) {
    every { LockedPushState.protectedPairingInstance(any()) } returns null
    every { LockedPushState.setProtectedPairingRoute(any(), any(), any()) } just runs
    every { LockedPushState.savePending(any(), any()) } answers { pending.set(secondArg()) }
    every { LockedPushState.peekPending(any()) } answers { pending.get() }
    every { LockedPushState.clearPending(any()) } answers { pending.set(null) }
    every { LockedPushState.discardPending(any()) } answers { pending.set(null); true }
    every { LockedPushState.pendingRegistration(any()) } answers { registration.get() }
    every { LockedPushState.clearRegistrationIfCurrent(any(), any()) } answers {
      if (registration.get()?.id == secondArg<String>()) {
        registration.set(null)
        true
      } else {
        false
      }
    }
  }

  private fun registerDistributorReceiver(packageName: String) {
    val info = ResolveInfo().apply {
      activityInfo = ActivityInfo().apply {
        this.packageName = packageName
        name = "DistributorReceiver"
        exported = true
      }
    }
    shadowOf(context.packageManager).addResolveInfoForIntent(
      Intent("org.unifiedpush.android.distributor.REGISTER"),
      info,
    )
  }

  private fun resetConnectorDbSingleton() {
    val dbStoreClass = Class.forName("org.unifiedpush.android.connector.internal.DBStore")
    val field = dbStoreClass.getDeclaredField("instance").apply { isAccessible = true }
    (field.get(null) as? android.database.sqlite.SQLiteOpenHelper)?.close()
    field.set(null, null)
  }
}
