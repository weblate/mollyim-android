package im.molly.unifiedpush.enrollment

import android.app.Application
import android.content.Context
import im.molly.unifiedpush.model.MollySocketDevice
import im.molly.unifiedpush.control.ControlState
import im.molly.unifiedpush.control.ControlStateRead
import im.molly.unifiedpush.control.ImportIntent
import im.molly.unifiedpush.control.LegacyPending
import im.molly.unifiedpush.receiver.EncryptedPush
import io.mockk.every
import io.mockk.mockk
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SnapshotKeyValuePersistentStorage
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [35])
class EnrollmentExporterPersistenceTest {
  @get:Rule val signalStore = MockSignalStoreRule()

  private val context: Context get() = RuntimeEnvironment.getApplication()
  private val accountId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
  private val endpoint = "https://push.example.invalid/synthetic-endpoint"
  private val p256dh = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
  private val auth = "BTBZMqHH6r4Tts7J_aSIgg"
  private lateinit var storage: SnapshotKeyValuePersistentStorage
  private lateinit var executor: CountingExecutor
  private lateinit var values: UnifiedPushValues

  @Before
  fun setUp() {
    Log.initialize(SystemOutLogger())
    storage = SnapshotKeyValuePersistentStorage(KeyValueDataSet())
    executor = CountingExecutor()
    values = UnifiedPushValues(KeyValueStore(storage, executor))
    every { SignalStore.unifiedpush } returns values
    val aci = mockk<ServiceId.ACI>()
    every { aci.toString() } returns accountId
    every { signalStore.account.aci } returns aci
    values.device = MollySocketDevice(2, "SYNTHETIC-NOT-A-SIGNAL-CREDENTIAL")
    values.endpoint = endpoint
    values.endpointInstance = "fixture-instance"
    values.endpointP256dh = p256dh
    values.endpointAuth = auth
    values.mutateControl { it.copy(highestEpoch = 8) }
    values.replayState = EncryptedPush.ReplayState(System.currentTimeMillis() / 1000 - 1, emptyList()).serialize()
    values.store.blockUntilAllWritesFinished()
  }

  @After
  fun tearDown() {
    EnrollmentExporter.removeFiles(context)
    executor.shutdown()
  }

  @Test
  fun `persisted provisioning guard rejects pairing until acknowledged`() {
    val original = pairingEnrollment(4)
    val credential = checkNotNull(values.device)
    values.commitProvisionedDevice(credential)
    val restarted = UnifiedPushValues(KeyValueStore(storage, Executor { it.run() }))
    every { SignalStore.unifiedpush } returns restarted
    val control = restarted.controlState

    val failure = runCatching { pairingEnrollment(4) }.exceptionOrNull()
    assertEquals("not_ready", (failure as? EnrollmentFile.Invalid)?.code)
    assertEquals(control, restarted.controlState)

    restarted.acknowledgeProvisionedDevice()
    val next = pairingEnrollment(4)
    assertEquals(original.sequence + 1, next.sequence)
    assertEquals(next, restarted.controlState.intents.single { it.eligible })
  }

  @Test
  fun `new pairing intent and replay state survive restart`() {
    resetForFirstEnrollment()
    val export = pairingEnrollment(4)
    val persisted = storage.getDataSet()

    assertTrue(storage.lastWriteKeys.containsAll(setOf("up.control.state", "up.enrollment.replay")))
    assertNotNull(persisted.getString("up.control.state", null))
    assertNotNull(persisted.getString("up.enrollment.replay", null))

    val restored = UnifiedPushValues(KeyValueStore(storage, Executor { it.run() }))
    assertEquals(export.requestId, restored.controlState.intents.single().requestId)
    assertEquals(1, restored.controlState.importSequence)
    assertNotNull(restored.replayState)
  }

  @Test
  fun `pristine first enrollment atomically creates intent and replay state`() {
    resetForFirstEnrollment()

    val export = pairingEnrollment(0)
    val persisted = storage.getDataSet()

    assertTrue(storage.lastWriteKeys.containsAll(setOf("up.control.state", "up.enrollment.replay")))
    assertNotNull(persisted.getString("up.control.state", null))
    assertNotNull(persisted.getString("up.enrollment.replay", null))
    assertEquals(export.requestId, values.controlState.intents.single().requestId)
  }

  @Test
  fun `missing replay history refuses exports for pending and migrated state`() {
    val states = listOf(
      ControlState(highestEpoch = 3, legacyPending = LegacyPending(null, 3, null)),
      ControlState(highestEpoch = 3, legacyPending = LegacyPending("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", 3, null)),
    )

    for (state in states) {
      values.mutateControl { state }
      values.replayState = null
      val before = values.controlState
      val failure = runCatching {
        pairingEnrollment(0)
      }.exceptionOrNull()

      assertEquals("state_unavailable", (failure as? EnrollmentFile.Invalid)?.code)
      assertEquals(before, values.controlState)
      assertNull(values.replayState)
      assertFalse(File(checkNotNull(context.getExternalFilesDir(null)), EnrollmentExporter.FILE_NAME).exists())
    }
  }

  @Test
  fun `missing replay refuses export without migrating recognized legacy epoch keys`() {
    storage = SnapshotKeyValuePersistentStorage(
      KeyValueDataSet().apply {
        putLong("up.enrollment.epoch", 3)
        putLong("up.enrollment.pendingEpoch", 4)
      }
    )
    values = UnifiedPushValues(KeyValueStore(storage, executor))
    every { SignalStore.unifiedpush } returns values
    values.device = MollySocketDevice(2, "SYNTHETIC-NOT-A-SIGNAL-CREDENTIAL")
    values.endpoint = endpoint
    values.endpointInstance = "fixture-instance"
    values.endpointP256dh = p256dh
    values.endpointAuth = auth
    values.store.blockUntilAllWritesFinished()
    assertTrue(values.controlStateRead is ControlStateRead.Legacy)

    val failure = runCatching {
      pairingEnrollment(0)
    }.exceptionOrNull()

    assertEquals("state_unavailable", (failure as? EnrollmentFile.Invalid)?.code)
    assertTrue(values.controlStateRead is ControlStateRead.Legacy)
    val persisted = storage.getDataSet()
    assertEquals(3L, persisted.getLong("up.enrollment.epoch", 0))
    assertEquals(4L, persisted.getLong("up.enrollment.pendingEpoch", 0))
    assertNull(persisted.getString("up.control.state", null))
    assertNull(persisted.getString("up.enrollment.replay", null))
    assertFalse(File(checkNotNull(context.getExternalFilesDir(null)), EnrollmentExporter.FILE_NAME).exists())
  }

  @Test
  fun `malformed non-null replay history refuses export without mutation`() {
    values.replayState = """{"hw":1735689600,"seen":{}}"""
    val controlBefore = values.controlState
    val replayBefore = values.replayState

    val failure = runCatching {
      pairingEnrollment(4)
    }.exceptionOrNull()

    assertEquals("state_unavailable", (failure as? EnrollmentFile.Invalid)?.code)
    assertEquals(controlBefore, values.controlState)
    assertEquals(replayBefore, values.replayState)
    assertFalse(File(checkNotNull(context.getExternalFilesDir(null)), EnrollmentExporter.FILE_NAME).exists())
  }

  @Test
  fun `startup cleanup removes both legacy enrollment files`() {
    val directory = checkNotNull(context.getExternalFilesDir(null))
    val published = File(directory, EnrollmentExporter.FILE_NAME)
    val temporary = File(directory, "${EnrollmentExporter.FILE_NAME}.tmp")
    published.writeText("stale export")
    temporary.writeText("stale partial export")

    EnrollmentExporter.deleteStale(context)

    assertFalse(published.exists())
    assertFalse(temporary.exists())
  }

  @Test
  fun `database failure leaves cache and enrollment file unchanged`() {
    resetForFirstEnrollment()
    val before = values.controlState
    storage.nextWriteFailure = IllegalStateException("synthetic database write failure")

    val failure = runCatching {
      pairingEnrollment(4)
    }.exceptionOrNull()

    assertNotNull("the failed database result must reach the caller", failure)
    assertFalse(File(checkNotNull(context.getExternalFilesDir(null)), EnrollmentExporter.FILE_NAME).exists())
    assertEquals(before, values.controlState)
    assertEquals(before, UnifiedPushValues(KeyValueStore(storage, Executor { it.run() })).controlState)
    assertNull(values.replayState)
  }

  private fun resetForFirstEnrollment() {
    storage.removePersistedKey("up.control.state")
    storage.removePersistedKey("up.enrollment.epoch")
    storage.removePersistedKey("up.enrollment.pendingEpoch")
    values.store.resetCache()
    values.replayState = null
    values.store.blockUntilAllWritesFinished()
    assertTrue(values.controlStateRead is ControlStateRead.Absent)
  }

  @Test
  fun `interrupted pairing cannot return while the control write is queued`() {
    val blockerStarted = CountDownLatch(1)
    val releaseBlocker = CountDownLatch(1)
    val baseSubmissions = executor.submittedCount
    executor.execute {
      blockerStarted.countDown()
      check(releaseBlocker.await(10, TimeUnit.SECONDS))
    }
    assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))

    val finished = CountDownLatch(1)
    val result = AtomicReference<ImportIntent?>()
    val failure = AtomicReference<Throwable?>()
    val thread = Thread {
      try {
        result.set(pairingEnrollment(4))
      } catch (e: Throwable) {
        failure.set(e)
      } finally {
        finished.countDown()
      }
    }
    thread.start()

    assertTrue(executor.awaitSubmissions(baseSubmissions + 2, 5, TimeUnit.SECONDS))
    thread.interrupt()
    assertFalse("an interrupted queued write must not be treated as complete", finished.await(300, TimeUnit.MILLISECONDS))
    assertFalse(File(checkNotNull(context.getExternalFilesDir(null)), EnrollmentExporter.FILE_NAME).exists())

    releaseBlocker.countDown()
    assertTrue(finished.await(10, TimeUnit.SECONDS))
    thread.join(1000)
    assertNull(result.get())
    assertNotNull("the interrupted persistence wait must fail", failure.get())
    assertFalse(File(checkNotNull(context.getExternalFilesDir(null)), EnrollmentExporter.FILE_NAME).exists())

    val state = values.controlState
    assertEquals(1, state.importSequence)
    val intent = state.intents.single()
    assertEquals(intent.requestId, UnifiedPushValues(KeyValueStore(storage, Executor { it.run() })).controlState.intents.single().requestId)
    assertNotNull(values.replayState)
  }

  @Test
  fun `pairing refuses missing replay history without writing or changing the previous intent`() {
    val original = pairingEnrollment(4)
    storage.removePersistedKey("up.enrollment.replay")
    values.store.resetCache()
    assertNull(values.replayState)
    storage.nextWriteFailure = IllegalStateException("synthetic replay initialization failure")

    val failure = runCatching {
      pairingEnrollment(4)
    }.exceptionOrNull()

    assertEquals("state_unavailable", (failure as? EnrollmentFile.Invalid)?.code)
    assertFalse(File(checkNotNull(context.getExternalFilesDir(null)), EnrollmentExporter.FILE_NAME).exists())
    assertNull(values.replayState)
    assertEquals(original.requestId, values.controlState.intents.single().requestId)
    assertNotNull(storage.nextWriteFailure)
  }

  @Test
  fun `pairing refuses to seed a lost replay clock after explicit control reset`() {
    resetForFirstEnrollment()
    values.mutateControl { it.copy(highestEpoch = 1) }
    val highWater = 1_735_689_600L
    values.replayState = EncryptedPush.ReplayState(highWater, emptyList()).serialize()
    values.store.blockUntilAllWritesFinished()
    values.clearControl()
    val resetState = values.controlState
    assertEquals(ControlState(), resetState)

    values.replayState = null
    values.store.blockUntilAllWritesFinished()
    storage.removePersistedKey("up.enrollment.replay")
    values.store.resetCache()

    val failure = runCatching {
      pairingEnrollment(0, nowSeconds = highWater - 1)
    }.exceptionOrNull()

    assertEquals("state_unavailable", (failure as? EnrollmentFile.Invalid)?.code)
    assertEquals(resetState, values.controlState)
    assertNull(values.replayState)
    val directory = checkNotNull(context.getExternalFilesDir(null))
    assertFalse(File(directory, EnrollmentExporter.FILE_NAME).exists())
    assertFalse(File(directory, "${EnrollmentExporter.FILE_NAME}.tmp").exists())
  }

  @Test
  fun `pairing cannot initialize missing replay below the accepted clock mark with a pending intent`() {
    resetForFirstEnrollment()
    pairingEnrollment(4, nowSeconds = 100)
    val highWater = 200L
    values.replayState = EncryptedPush.ReplayState(highWater, emptyList()).serialize()
    values.store.blockUntilAllWritesFinished()
    val stateBefore = values.controlState
    storage.removePersistedKey("up.enrollment.replay")
    values.store.resetCache()

    val failure = runCatching {
      pairingEnrollment(4, nowSeconds = highWater - 1)
    }.exceptionOrNull()

    assertEquals("state_unavailable", (failure as? EnrollmentFile.Invalid)?.code)
    assertEquals(stateBefore, values.controlState)
    assertNull(values.replayState)
    val directory = checkNotNull(context.getExternalFilesDir(null))
    assertFalse(File(directory, EnrollmentExporter.FILE_NAME).exists())
    assertFalse(File(directory, "${EnrollmentExporter.FILE_NAME}.tmp").exists())
  }

  private class CountingExecutor : Executor {
    private val delegate = Executors.newSingleThreadExecutor()
    private val lock = Object()
    private val submitted = AtomicInteger()
    val submittedCount: Int get() = submitted.get()

    override fun execute(command: Runnable) {
      submitted.incrementAndGet()
      synchronized(lock) { lock.notifyAll() }
      delegate.execute(command)
    }

    fun awaitSubmissions(target: Int, timeout: Long, unit: TimeUnit): Boolean {
      val deadline = System.nanoTime() + unit.toNanos(timeout)
      synchronized(lock) {
        while (submitted.get() < target) {
          val remaining = deadline - System.nanoTime()
          if (remaining <= 0) return false
          TimeUnit.NANOSECONDS.timedWait(lock, remaining)
        }
      }
      return true
    }

    fun shutdown() {
      delegate.shutdownNow()
      delegate.awaitTermination(5, TimeUnit.SECONDS)
    }
  }

}
