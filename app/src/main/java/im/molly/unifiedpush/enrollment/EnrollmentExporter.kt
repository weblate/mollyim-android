package im.molly.unifiedpush.enrollment

import android.content.Context
import im.molly.unifiedpush.control.ControlState
import im.molly.unifiedpush.control.ControlStateRead
import im.molly.unifiedpush.control.EndpointUpdates
import im.molly.unifiedpush.control.ImportIntent
import im.molly.unifiedpush.control.Target
import im.molly.unifiedpush.control.UnifiedPushControlStore
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.model.MollySocketDevice
import im.molly.unifiedpush.receiver.EncryptedPush
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.ReplayStateUnavailableException
import java.io.File
import java.util.UUID

/** Prepares the enrollment payload for QR pairing and commits its intent to SignalStore. */
object EnrollmentExporter {

  const val FILE_NAME = "colliesocket-enrollment.json"
  private const val TEMP_NAME = "$FILE_NAME.tmp"

  /** Creates and validates pairing bytes entirely in memory; [validateSealed] runs before intent commit. */
  @JvmStatic
  @Synchronized
  internal fun exportForPairing(
    isDistributorActive: () -> Boolean,
    validateBeforeCommit: (ImportIntent) -> Unit = {},
    target: Target,
    instance: String,
    serverEpoch: Long? = null,
    allowRecovery: Boolean = false,
    selectEpoch: ((ControlState) -> Long)? = null,
    nowSeconds: Long = System.currentTimeMillis() / 1000,
    validateSealed: (ImportIntent, MollySocketDevice, String) -> Unit,
  ): ImportIntent {
    val values = SignalStore.unifiedpush
    if (values.controlStateRead == ControlStateRead.Corrupt) throw EnrollmentFile.Invalid("state_unavailable")
    if (!isDistributorActive()) throw EnrollmentFile.Invalid("not_ready")
    val store = UnifiedPushControlStore(values)
    val before = store.read()
    val replayIfAbsent = EncryptedPush.ReplayState(nowSeconds, emptyList()).serialize()

    val (device, accountId) = synchronized(UnifiedPushLifecycle.monitor) {
      val aci = SignalStore.account.aci
      val device = values.device
      if (aci == null || device == null || values.isProvisioningPending(device)) {
        throw EnrollmentFile.Invalid("not_ready")
      }
      device to aci.toString()
    }
    val explicitEpoch = EndpointUpdates.exportEpoch(serverEpoch)
    val exported = Target(target.endpoint, EnrollmentFile.canonicalKey(target.p256dh, 65), EnrollmentFile.canonicalKey(target.auth, 16))
    val newPairingInstance = instance != (values.endpointInstance ?: "default")
    val activeNow = allowRecovery && explicitEpoch <= before.activeEpoch

    return requireReplayStateAvailability {
      EndpointUpdates.recordIntent(
        store,
        fullRecovery = activeNow,
        replayIfAbsent = replayIfAbsent,
        validateCandidate = validateBeforeCommit,
      ) { old, sequence ->
        val epoch = selectEpoch?.invoke(old) ?: explicitEpoch
        if (epoch <= old.activeEpoch && !activeNow) throw EnrollmentFile.Invalid("recovery_ack_required")

        // A matching epoch alone is not enough to reuse a candidate key: the intent may belong to a different
        // Signal account, linked device, or UnifiedPush instance that happens to use the same epoch number.
        val sameEpoch = old.intents.filter {
          it.epoch == epoch && it.accountId == accountId && it.deviceId == device.deviceId && it.instance == instance
        }
        val sameEpochKey = when {
          sameEpoch.isNotEmpty() -> {
            if (sameEpoch.any { !sameExportParameters(it, accountId, device.deviceId, device.password, instance, exported) }) {
              throw EnrollmentFile.Invalid("same_epoch_conflict")
            }
            val keys = sameEpoch.map { it.controlKey }.toSet()
            val ids = sameEpoch.map { it.keyId }.toSet()
            if (keys.size != 1 || ids.size != 1) throw EnrollmentFile.Invalid("same_epoch_conflict")
            keys.single()
          }
          epoch == old.activeEpoch && old.key != null &&
            (old.activeImportId == null && !newPairingInstance ||
              (old.activeAccountId == accountId && old.activeDeviceId == device.deviceId && old.activeInstance == instance)) -> {
            if (old.serverTarget != exported) throw EnrollmentFile.Invalid("same_epoch_conflict")
            old.key
          }
          epoch == old.activeEpoch && old.key == null && !newPairingInstance -> throw EnrollmentFile.Invalid("same_epoch_conflict")
          else -> null
        }
        val controlKey = sameEpochKey ?: EnrollmentFile.newControlKey()
        val keyId = ControlKeyId.derive(controlKey, accountId, device.deviceId, instance)
        val candidate = ImportIntent(
          requestId = UUID.randomUUID().toString(),
          sequence = sequence,
          epoch = epoch,
          controlKey = controlKey,
          keyId = keyId,
          target = exported,
          accountId = accountId,
          deviceId = device.deviceId,
          password = device.password,
          instance = instance,
          recovery = activeNow,
        )
        // Validate immutable bytes while still inside the state transaction, before sequence/intent commit.
        validateSealed(candidate, device, EnrollmentFile.render(candidate.toInput()))
        candidate
      }
    }
  }

  private fun ImportIntent.toInput() = EnrollmentFile.Input(
    requestId = requestId,
    accountId = accountId,
    deviceId = deviceId,
    password = password,
    endpoint = target.endpoint,
    p256dh = target.p256dh,
    auth = target.auth,
    instance = instance,
    epoch = epoch,
    controlKey = controlKey,
    importSequence = sequence,
  )

  private fun sameExportParameters(
    intent: ImportIntent,
    accountId: String,
    deviceId: Int,
    password: String,
    instance: String,
    target: Target,
  ): Boolean = intent.accountId == accountId && intent.deviceId == deviceId && intent.password == password &&
    intent.instance == instance && intent.target == target

  private inline fun <T> requireReplayStateAvailability(block: () -> T): T = try {
    block()
  } catch (_: ReplayStateUnavailableException) {
    throw EnrollmentFile.Invalid("state_unavailable")
  }

  /** Deletes published or temporary files left by older versions. */
  @JvmStatic
  @Synchronized
  fun removeFiles(context: Context) {
    val dir = context.getExternalFilesDir(null) ?: return
    File(dir, FILE_NAME).delete()
    File(dir, TEMP_NAME).delete()
  }

  /** Synchronously removes legacy enrollment files during startup. */
  @JvmStatic
  @Synchronized
  fun deleteStale(context: Context) {
    removeFiles(context)
  }

}
