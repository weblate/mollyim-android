package im.molly.unifiedpush.enrollment

import android.app.Application
import android.content.Context
import com.fasterxml.jackson.databind.ObjectMapper
import im.molly.unifiedpush.control.ControlState
import im.molly.unifiedpush.control.ControlStateRead
import im.molly.unifiedpush.control.ImportIntent
import im.molly.unifiedpush.control.Target
import im.molly.unifiedpush.model.MollySocketDevice
import im.molly.unifiedpush.receiver.EncryptedPush
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [35])
class EnrollmentExporterTest {
  @get:Rule val signalStore = MockSignalStoreRule()

  private val context: Context get() = RuntimeEnvironment.getApplication()
  private val values = spyk(UnifiedPushValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()))))
  private val accountId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
  private val endpoint = "https://push.example.invalid/synthetic-endpoint"
  private val p256dh = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
  private val auth = "BTBZMqHH6r4Tts7J_aSIgg"
  private val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

  @Before fun setUp() {
    Log.initialize(SystemOutLogger())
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
  }

  @After fun cleanup() = EnrollmentExporter.removeFiles(context)

  @Test
  fun `pairing above the prior high water mark advances it`() {
    val intent = pairingEnrollment(8)

    assertEquals(9, intent.epoch)
    assertEquals(9, values.controlState.highestEpoch)
  }

  @Test
  fun `four concurrent new intents are capped and every saved intent shares the same epoch key`() {
    val workerCount = 5
    val ready = CountDownLatch(workerCount)
    val start = CountDownLatch(1)
    val exports = ConcurrentLinkedQueue<ImportIntent>()
    val failures = ConcurrentLinkedQueue<String>()
    val pool = Executors.newFixedThreadPool(workerCount)
    repeat(workerCount) {
      pool.execute {
        ready.countDown()
        if (!start.await(5, TimeUnit.SECONDS)) throw AssertionError("exports did not start")
        try {
          exports.add(pairingEnrollment(4))
        } catch (e: EnrollmentFile.Invalid) {
          failures.add(e.code)
        }
      }
    }
    assertTrue(ready.await(5, TimeUnit.SECONDS))
    start.countDown()
    pool.shutdown()
    assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS))

    assertEquals(4, exports.size)
    assertEquals(listOf("pending_limit"), failures.toList())
    val state = values.controlState
    assertEquals(4, state.intents.size)
    assertEquals(4, state.importSequence)
    assertEquals(5, state.pendingEpoch)
    assertEquals(1, state.intents.count { it.eligible })
    assertEquals(1, state.intents.map { it.controlKey }.toSet().size)
    assertEquals(exports.maxBy { it.sequence }, state.intents.single { it.eligible })
    assertTrue(exports.all { it.epoch == 5L })
    assertEquals(8, state.highestEpoch)
  }

  @Test
  fun `pairing seal failure rolls back the enrollment intent without filesystem staging`() {
    val before = values.controlState
    var rendered = false

    try {
      EnrollmentExporter.exportForPairing(
        isDistributorActive = { true },
        target = Target(endpoint, p256dh, auth),
        instance = "fixture-instance",
      ) { candidate, bridgeCredential, enrollment ->
        rendered = true
        assertTrue(enrollment.contains("\"enrollment_version\":3"))
        assertEquals(1L, candidate.sequence)
        assertEquals(values.device?.password, bridgeCredential.password)
        assertEquals("fixture-instance", candidate.instance)
        assertEquals(before, values.controlState)
        throw EnrollmentFile.Invalid("invalid_key")
      }
      fail("expected pairing seal validation to fail")
    } catch (e: EnrollmentFile.Invalid) {
      assertEquals("invalid_key", e.code)
    }

    assertTrue(rendered)
    assertEquals(before, values.controlState)
    val dir = checkNotNull(context.getExternalFilesDir(null))
    assertFalse(File(dir, EnrollmentExporter.FILE_NAME).exists())
    assertFalse(File(dir, "${EnrollmentExporter.FILE_NAME}.tmp").exists())
  }

  @Test
  fun `pairing seal callback receives the typed candidate route and bridge credential before commit`() {
    var sealedCandidate: ImportIntent? = null
    var bridgePassword: String? = null
    val target = Target("https://pairing.example.test/push", p256dh, auth)
    EnrollmentExporter.exportForPairing(
      isDistributorActive = { true },
      target = target,
      instance = "pairing-v1-test",
      validateSealed = { candidate, bridge, json ->
        assertTrue(json.contains("\"enrollment_version\":3"))
        assertEquals(target.endpoint, candidate.target.endpoint)
        assertEquals(target.p256dh, candidate.target.p256dh)
        assertEquals("pairing-v1-test", candidate.instance)
        sealedCandidate = candidate
        bridgePassword = bridge.password
      },
    )
    assertNotNull(sealedCandidate)
    assertEquals(values.device?.password, bridgePassword)
    assertEquals(sealedCandidate, values.controlState.intents.single())
    assertFalse(File(checkNotNull(context.getExternalFilesDir(null)), EnrollmentExporter.FILE_NAME).exists())
  }

  @Test
  fun `replacement pairing uses the relay epoch and requires explicit recovery before lowering it`() {
    val previous = Target(endpoint, p256dh, auth)
    values.mutateControl { ControlState(key = key, activeEpoch = 5, highestEpoch = 5, serverTarget = previous) }
    val target = Target("https://replacement.example.test/push", p256dh, auth)

    try {
      EnrollmentExporter.exportForPairing({ true }, target = target, instance = "pairing-v1-replacement") { _, _, _ -> }
      fail("expected explicit confirmation before lowering the epoch")
    } catch (e: EnrollmentFile.Invalid) {
      assertEquals("recovery_ack_required", e.code)
    }
    assertTrue(values.controlState.intents.isEmpty())

    val replacement = EnrollmentExporter.exportForPairing(
      { true }, target = target, instance = "pairing-v1-replacement", serverEpoch = 5,
    ) { _, _, _ -> }
    assertEquals(6L, replacement.epoch)
    assertFalse(replacement.recovery)
    val freshRelay = EnrollmentExporter.exportForPairing(
      { true }, target = target, instance = "pairing-v1-new-relay", serverEpoch = 0, allowRecovery = true,
    ) { _, _, _ -> }
    assertEquals(1L, freshRelay.epoch)
    assertTrue(freshRelay.recovery)
    assertEquals(freshRelay, values.controlState.intents.single { it.eligible })
    assertEquals(5L, values.controlState.activeEpoch)
    assertEquals(previous, values.controlState.serverTarget)
  }

  @Test
  fun `pairing final binding validation runs before an intent can supersede prior state`() {
    val before = values.controlState
    var sealed = false
    val dir = checkNotNull(context.getExternalFilesDir(null))

    try {
      EnrollmentExporter.exportForPairing(
        isDistributorActive = { true },
        target = Target(endpoint, p256dh, auth),
        instance = "fixture-instance",
        validateBeforeCommit = { candidate ->
          assertTrue(sealed)
          assertEquals(before, values.controlState)
          assertEquals(1, candidate.sequence)
          throw EnrollmentFile.Invalid("offer_expired")
        },
      ) { candidate, bridgeCredential, _ ->
        assertEquals(1L, candidate.sequence)
        assertEquals(values.device?.password, bridgeCredential.password)
        sealed = true
      }
      fail("expected final binding validation to fail")
    } catch (e: EnrollmentFile.Invalid) {
      assertEquals("offer_expired", e.code)
    }

    assertTrue(sealed)
    assertEquals(before, values.controlState)
    assertFalse(File(dir, EnrollmentExporter.FILE_NAME).exists())
    assertFalse(File(dir, "${EnrollmentExporter.FILE_NAME}.tmp").exists())
  }

  @Test
  fun `exports at different epochs retain both importable intents across restart`() {
    val earlier = pairingEnrollment(4)
    val later = pairingEnrollment(5)

    assertEquals(5, earlier.epoch)
    assertEquals(6, later.epoch)
    assertEquals(2, values.controlState.importSequence)
    assertEquals(listOf(earlier.requestId, later.requestId), values.controlState.intents.map { it.requestId })
    assertTrue(values.controlState.intents.all { it.eligible })
    assertEquals(2, values.controlState.intents.map { it.controlKey }.toSet().size)

    val restored = (ControlState.parse(values.controlState.serialize()) as ControlStateRead.Current).state
    assertEquals(values.controlState.intents, restored.intents)
    assertEquals(2, restored.importSequence)
    assertTrue(restored.intents.all { it.eligible })
  }

  @Test
  fun `explicit same epoch recovery reuses the active key and binds a fresh sequence and ID`() {
    val serverTarget = Target(endpoint, p256dh, auth)
    values.mutateControl { ControlState(key = key, activeEpoch = 5, highestEpoch = 5, serverTarget = serverTarget) }

    lateinit var enrollment: String
    val intent = pairingEnrollment(4, allowRecovery = true) { enrollment = it }
    val json = ObjectMapper().readTree(enrollment)
    assertTrue(intent.recovery)
    val state = values.controlState
    assertEquals(5, intent.epoch)
    assertEquals(key, json["control_key"].asText())
    assertEquals(1, json["import_seq"].asLong())
    assertEquals(state.intents.single().requestId, json["request_id"].asText())
    assertEquals(key, state.key)
    assertEquals(5, state.activeEpoch)
    assertEquals(state.intents.single().keyId, ControlKeyId.derive(key, accountId, 2, "fixture-instance"))
  }

  @Test
  fun `same epoch key reuse is limited to the same account device and UnifiedPush instance`() {
    data class ContextCase(val name: String, val account: String, val deviceId: Int, val instance: String, val reusesKey: Boolean)
    val accountB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    val cases = listOf(
      ContextCase("same", accountId, 2, "fixture-instance", true),
      ContextCase("account", accountB, 2, "fixture-instance", false),
      ContextCase("device", accountId, 3, "fixture-instance", false),
      ContextCase("instance", accountId, 2, "replacement-instance", false),
    )

    for ((index, case) in cases.withIndex()) {
      val oldId = "00000000-0000-4000-8000-%012d".format(index + 1)
      val oldIntent = ImportIntent(
        requestId = oldId,
        sequence = 1,
        epoch = 1,
        controlKey = key,
        keyId = ControlKeyId.derive(key, accountId, 2, "fixture-instance"),
        target = Target(endpoint, p256dh, auth),
        accountId = accountId,
        deviceId = 2,
        password = "SYNTHETIC-NOT-A-SIGNAL-CREDENTIAL",
        instance = "fixture-instance",
        recovery = false,
      )
      values.mutateControl { ControlState(intents = listOf(oldIntent), importSequence = 1, highestEpoch = 1) }
      values.device = MollySocketDevice(case.deviceId, "SYNTHETIC-NOT-A-SIGNAL-CREDENTIAL")
      values.endpointInstance = case.instance
      val aci = mockk<ServiceId.ACI>()
      every { aci.toString() } returns case.account
      every { signalStore.account.aci } returns aci

      val next = pairingEnrollment(0)
      assertEquals(2L, next.sequence)

      assertEquals(case.name, case.reusesKey, next.controlKey == key)
      assertEquals(case.name, case.account, next.accountId)
      assertEquals(case.name, case.deviceId, next.deviceId)
      assertEquals(case.name, case.instance, next.instance)
      assertFalse(values.controlState.intents.single { it.sequence == 1L }.eligible)
    }
  }

  @Test
  fun `pairing at a remembered epoch requires explicit recovery`() {
    values.mutateControl { ControlState(key = key, activeEpoch = 5, highestEpoch = 5, serverTarget = Target(endpoint, p256dh, auth)) }
    val failure = try {
      pairingEnrollment(4)
      null
    } catch (e: EnrollmentFile.Invalid) { e.code }
    assertEquals("recovery_ack_required", failure)
    assertEquals(0, values.controlState.importSequence)
  }

  @Test
  fun `missing live account or device context refuses export without changing key or sequence`() {
    val initial = ControlState(key = key, activeEpoch = 3, highestEpoch = 3, importSequence = 7)
    for (missing in listOf("account", "device")) {
      values.mutateControl { initial }
      if (missing == "account") {
        every { signalStore.account.aci } returns null
      } else {
        values.device = null
      }

      val failure = try {
        pairingEnrollment(0)
        null
      } catch (e: EnrollmentFile.Invalid) { e.code }

      assertEquals(missing, "not_ready", failure)
      assertEquals(missing, initial, values.controlState)
      assertEquals(missing, key, values.controlState.key)
      assertEquals(missing, 7, values.controlState.importSequence)
      assertTrue(missing, values.controlState.intents.isEmpty())
    }
  }

  @Test
  fun `corrupt local state refuses export before publishing a file`() {
    every { values.controlStateRead } returns ControlStateRead.Corrupt
    val dir = checkNotNull(context.getExternalFilesDir(null))
    try {
      pairingEnrollment(4)
      throw AssertionError("expected state refusal")
    } catch (e: EnrollmentFile.Invalid) {
      assertEquals("state_unavailable", e.code)
    }
    assertFalse(File(dir, EnrollmentExporter.FILE_NAME).exists())
    assertFalse(File(dir, "${EnrollmentExporter.FILE_NAME}.tmp").exists())
  }
}

internal fun pairingEnrollment(
  serverEpoch: Long,
  allowRecovery: Boolean = false,
  nowSeconds: Long = System.currentTimeMillis() / 1000,
  onEnrollment: (String) -> Unit = {},
): ImportIntent {
  val values = SignalStore.unifiedpush
  val endpoint = checkNotNull(values.endpoint)
  val p256dh = checkNotNull(values.endpointP256dh)
  val auth = checkNotNull(values.endpointAuth)
  return EnrollmentExporter.exportForPairing(
    isDistributorActive = { true },
    target = Target(endpoint, p256dh, auth),
    instance = values.endpointInstance ?: "default",
    serverEpoch = serverEpoch,
    allowRecovery = allowRecovery,
    nowSeconds = nowSeconds,
  ) { _, _, enrollment -> onEnrollment(enrollment) }
}
