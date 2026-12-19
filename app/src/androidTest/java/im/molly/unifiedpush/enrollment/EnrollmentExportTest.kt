/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.enrollment

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fasterxml.jackson.databind.ObjectMapper
import im.molly.unifiedpush.control.ImportIntent
import im.molly.unifiedpush.control.Target
import im.molly.unifiedpush.model.MollySocketDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File

/**
 * Runs the pairing enrollment path against synthetic state (the rule registers a fake self; nothing talks to Signal).
 * Optional instrumentation arguments `ep_endpoint`, `ep_p256dh`, `ep_auth` seed a provider endpoint whose
 * keys the test harness holds. An explicit `ep_endpoint` also writes the test payload for the harness to pull.
 */
@RunWith(AndroidJUnit4::class)
class EnrollmentExportTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 0)

  private val args = InstrumentationRegistry.getArguments()
  private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

  private fun seed() {
    SignalStore.unifiedpush.device = MollySocketDevice(deviceId = 2, password = "SYNTHETIC-NOT-A-SIGNAL-CREDENTIAL")
    SignalStore.unifiedpush.endpoint = args.getString("ep_endpoint") ?: "https://push.example.invalid/synthetic-endpoint"
    SignalStore.unifiedpush.endpointInstance = "default"
    SignalStore.unifiedpush.endpointP256dh = args.getString("ep_p256dh") ?: "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
    SignalStore.unifiedpush.endpointAuth = args.getString("ep_auth") ?: "BTBZMqHH6r4Tts7J_aSIgg"
    SignalStore.unifiedpush.pendingEnrollmentEpoch = 0
  }

  private val dir get() = checkNotNull(context.getExternalFilesDir(null))

  @Test
  fun pairingRendersTheContractPayloadInMemory() {
    seed()
    EnrollmentExporter.removeFiles(context)

    val serverEpoch = args.getString("ep_server_epoch")?.toLong()
    lateinit var enrollment: String
    val first = createPairingEnrollment(serverEpoch) { enrollment = it }

    val file = File(dir, EnrollmentExporter.FILE_NAME)
    assertFalse(file.exists())
    assertFalse(File(dir, EnrollmentExporter.FILE_NAME + ".tmp").exists())
    val json = ObjectMapper().readTree(enrollment)
    assertEquals(3, json["enrollment_version"].asInt())
    assertEquals(first.requestId, json["request_id"].asText())
    assertEquals(first.sequence, json["import_seq"].asLong())
    assertEquals(SignalStore.account.aci.toString(), json["account_id"].asText())
    assertEquals(2, json["device_id"].asInt())
    assertEquals((serverEpoch ?: 0) + 1, json["subscription"]["subscription_epoch"].asLong())
    assertEquals(SignalStore.unifiedpush.endpoint, json["subscription"]["endpoint"].asText())
    assertEquals((serverEpoch ?: 0) + 1, SignalStore.unifiedpush.pendingEnrollmentEpoch)

    val second = createPairingEnrollment(serverEpoch) { enrollment = it }
    val secondJson = ObjectMapper().readTree(enrollment)
    assertEquals(second.requestId, secondJson["request_id"].asText())
    assertTrue(second.requestId != first.requestId)
    assertEquals(json["control_key"].asText(), secondJson["control_key"].asText())
    assertTrue(secondJson["import_seq"].asLong() > json["import_seq"].asLong())
    if (args.getString("ep_endpoint") != null) file.writeText(enrollment)
  }

  @Test
  fun enteredServerEpochGivesTheNextEpoch() {
    seed()
    assertEquals(1L, createPairingEnrollment().epoch)
    assertEquals(2L, createPairingEnrollment(1).epoch)
    assertEquals(2L, SignalStore.unifiedpush.pendingEnrollmentEpoch)
    assertEquals(8L, createPairingEnrollment(7).epoch)
  }

  @Test
  fun refusedPairingDoesNotRenderOrAllocateAnIntent() {
    seed()
    val before = SignalStore.unifiedpush.controlState
    val replay = SignalStore.unifiedpush.replayState
    val noPayload: (String) -> Unit = { fail("unexpected enrollment payload") }

    fun assertRefused(code: String, block: () -> Unit) {
      try {
        block()
        fail("expected refusal")
      } catch (e: EnrollmentFile.Invalid) {
        assertEquals(code, e.code)
      }
      assertEquals(before, SignalStore.unifiedpush.controlState)
      assertEquals(replay, SignalStore.unifiedpush.replayState)
    }

    assertRefused("invalid_epoch") { createPairingEnrollment(-1, onEnrollment = noPayload) }
    assertRefused("invalid_epoch") { createPairingEnrollment(9007199254740991L, onEnrollment = noPayload) }
    assertRefused("not_ready") { createPairingEnrollment(isDistributorActive = { false }, onEnrollment = noPayload) }
    SignalStore.unifiedpush.device = null
    assertRefused("not_ready") { createPairingEnrollment(onEnrollment = noPayload) }
  }

  @Test
  fun deleteStaleRemovesAnEarlierExport() {
    val file = File(dir, EnrollmentExporter.FILE_NAME).apply { writeText("previous export") }
    val temporary = File(dir, EnrollmentExporter.FILE_NAME + ".tmp").apply { writeText("partial export") }

    EnrollmentExporter.deleteStale(context)

    assertFalse(file.exists())
    assertFalse(temporary.exists())
  }
}

/** Supplies the seeded registration to the same enrollment path as QR pairing. */
internal fun createPairingEnrollment(
  serverEpoch: Long? = null,
  isDistributorActive: () -> Boolean = { true },
  onEnrollment: (String) -> Unit = {},
): ImportIntent {
  val values = SignalStore.unifiedpush
  val endpoint = checkNotNull(values.endpoint)
  val p256dh = checkNotNull(values.endpointP256dh)
  val auth = checkNotNull(values.endpointAuth)
  return EnrollmentExporter.exportForPairing(
    isDistributorActive = isDistributorActive,
    target = Target(endpoint, p256dh, auth),
    instance = values.endpointInstance ?: "default",
    serverEpoch = serverEpoch,
  ) { _, _, enrollment -> onEnrollment(enrollment) }
}

/** Publishes a synthetic enrollment after its intent is committed, for a host-driven test. */
internal fun writePairingEnrollmentForHost(directory: File) {
  lateinit var enrollment: String
  createPairingEnrollment { enrollment = it }
  File(directory, EnrollmentExporter.FILE_NAME).writeText(enrollment)
}
