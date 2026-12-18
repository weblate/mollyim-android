package org.whispersystems.signalservice.api.messages

import org.signal.core.util.Base64
import org.whispersystems.signalservice.internal.push.OutgoingPushMessage
import org.whispersystems.signalservice.internal.push.OutgoingPushMessageList

/**
 * The per-device request body for an endpoint-update frame (see `contracts/encrypted-push/v2` in
 * https://github.com/0cwa/colliesocket, "Placing the blob in the Signal send").
 *
 * Only CollieSocket's own entry carries the frame, as standard padded base64 of the frame bytes with type 1 and the
 * registration ID the Signal server expects for that device. Every other device gets an ordinary entry from
 * [encryptOther]. The blob is never given to another device and never encrypted.
 */
object ControlMessageList {

  /** `DOUBLE_RATCHET`, named `CIPHERTEXT` in older definitions. CollieSocket never reads it. */
  const val DOUBLE_RATCHET_TYPE = 1

  private const val PRIMARY_DEVICE_ID = 1

  /**
   * The devices that get an ordinary entry: the primary, every device in [devicesWithSession] and every device a
   * 410 reported stale ([staleDevices]), except the sender and CollieSocket. A stale device's session was
   * archived, so its entry is built from a freshly fetched pre-key bundle instead of being left for a later 409.
   */
  @JvmStatic
  fun otherDevices(devicesWithSession: Collection<Int>, staleDevices: Collection<Int>, localDeviceId: Int, controlDeviceId: Int): MutableSet<Int> =
    (devicesWithSession + staleDevices + PRIMARY_DEVICE_ID).toSortedSet().apply {
      remove(localDeviceId)
      remove(controlDeviceId)
    }

  @JvmStatic
  fun build(
    destination: String,
    timestamp: Long,
    controlDeviceId: Int,
    controlRegistrationId: Int,
    frame: ByteArray,
    otherDeviceIds: Collection<Int>,
    encryptOther: (Int) -> OutgoingPushMessage
  ): OutgoingPushMessageList {
    val others = otherDeviceIds.filter { it != controlDeviceId }.distinct().sorted().map { encryptOther(it) }
    val control = OutgoingPushMessage(DOUBLE_RATCHET_TYPE, controlDeviceId, controlRegistrationId, Base64.encodeWithPadding(frame))
    return OutgoingPushMessageList(destination, timestamp, others + control, online = false, urgent = false)
  }
}
