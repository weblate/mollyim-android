package im.molly.unifiedpush.enrollment

import org.signal.core.util.Base64
import org.signal.core.util.urlEncode
import org.signal.network.NetworkResult
import org.signal.network.websocket.WebSocketRequestMessage
import org.signal.network.websocket.put
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.whispersystems.signalservice.api.fromWebSocketRequest
import org.whispersystems.signalservice.api.provisioning.ProvisioningMessage

/**
 * Delivers a sealed pairing/v1 request over Signal (`collie_pairing_transport: 2`). Signal only relays
 * the sealed JSON, which is already encrypted to the offer's ephemeral key. Nothing else is sent: no
 * Signal identity key, profile key, or backup or master key.
 *
 * - `pair_bridge`: `PUT /v1/provisioning/{address}` over the authenticated Signal WebSocket, with the
 *   sealed JSON as the base64 provisioning message body, as `ProvisioningApi` sends provisioning messages.
 * - `add_receiver`: `COLLIESOCKET-PAIR\0\x01` followed by the sealed JSON, sent to this account's own
 *   bridge device through the endpoint-update control send.
 *
 * Success means only that Signal accepted the message. The route completes on the matching encrypted
 * confirmation push, so success is [PairingTransport.Result.AwaitingPush]. Every failure is
 * [PairingTransport.Result.Offline], which offers the manual share fallback.
 */
internal object PairingSignalTransport {
  /** `COLLIESOCKET-PAIR`, a zero byte, then frame version 1. */
  val FRAME_PREFIX: ByteArray = "COLLIESOCKET-PAIR".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 1)

  /** pairing/v1's limit on the outer sealed request JSON. */
  const val MAX_REQUEST_BYTES = 11_264

  /** The pinned limit on the complete `add_receiver` frame: the 19-byte prefix plus the largest request. */
  const val MAX_FRAME_BYTES = 11_283

  /** The Signal operations this transport uses. The default sends through the app's Signal connection. */
  interface Network {
    /** Returns the HTTP status of `PUT [path]` with a provisioning message [body]. Throws on network failure. */
    fun putProvisioningMessage(path: String, body: String): Int

    /** Sends [frame] to this account's own [bridgeDeviceId]. Throws on any failure. */
    fun sendToOwnDevice(accountId: String, localDeviceId: Int, bridgeDeviceId: Int, frame: ByteArray)
  }

  object SignalNetwork : Network {
    override fun putProvisioningMessage(path: String, body: String): Int {
      val request = WebSocketRequestMessage.put(path, ProvisioningMessage(body))
      // Keep the exact status: only 200 and 204 count as delivered.
      val status = NetworkResult.WebSocketResponseConverter { response -> NetworkResult.Success(response.status) }
      return when (val result = NetworkResult.fromWebSocketRequest(AppDependencies.authWebSocket, request, webSocketResponseConverter = status)) {
        is NetworkResult.Success -> result.result
        is NetworkResult.StatusCodeError -> result.code
        is NetworkResult.NetworkError -> throw result.exception
        is NetworkResult.ApplicationError -> throw java.io.IOException("Provisioning request failed", result.throwable)
      }
    }

    override fun sendToOwnDevice(accountId: String, localDeviceId: Int, bridgeDeviceId: Int, frame: ByteArray) {
      AppDependencies.signalServiceMessageSender.sendControlMessage(accountId, localDeviceId, bridgeDeviceId, frame)
    }
  }

  /** The exact request bytes, or null when they exceed pairing/v1's limit. */
  private fun requestBytes(requestJson: String): ByteArray? =
    requestJson.toByteArray(Charsets.UTF_8).takeIf { it.isNotEmpty() && it.size <= MAX_REQUEST_BYTES }

  /** The `add_receiver` frame for [requestJson], or null when it exceeds either limit. */
  fun frame(requestJson: String): ByteArray? {
    val request = requestBytes(requestJson) ?: return null
    return (FRAME_PREFIX + request).takeIf { it.size <= MAX_FRAME_BYTES }
  }

  /**
   * Sends [requestJson] over the Signal route [scan] selects. [accountId] and [localDeviceId] are the sealed
   * session's own account and device; the frame is never sent to another account or to another device ID.
   */
  fun deliver(
    scan: PairingTransport.Scan,
    requestJson: String,
    accountId: String,
    localDeviceId: Int,
    network: Network = SignalNetwork,
  ): PairingTransport.Result {
    val address = scan.signalProvisioningAddress
    return try {
      when {
        address != null && scan.offer.intent == "pair_bridge" && !scan.signalBridgeSubmit && scan.bridgeDeviceId == null && scan.accountTag == null -> {
          if (!PairingTransport.isSignalProvisioningAddress(address)) return PairingTransport.Result.Offline
          val request = requestBytes(requestJson) ?: return PairingTransport.Result.Offline
          // The address alphabet is A–Z a–z 0–9 - _ =, so this percent-encodes only `=` (as %3D).
          val status = network.putProvisioningMessage("/v1/provisioning/${address.urlEncode()}", Base64.encodeWithPadding(request))
          if (status == 200 || status == 204) PairingTransport.Result.AwaitingPush else PairingTransport.Result.Offline
        }
        address == null && scan.signalBridgeSubmit && scan.offer.intent == "add_receiver" -> {
          val bridge = scan.bridgeDeviceId ?: return PairingTransport.Result.Offline
          if (!OWN_ACCOUNT.matches(accountId)) return PairingTransport.Result.Offline
          if (scan.accountTag != null && !PairingTransport.matchesAccount(scan, accountId)) {
            return PairingTransport.Result.Rejected("wrong_account")
          }
          if (bridge < 2 || bridge == localDeviceId) return PairingTransport.Result.Offline
          val frame = frame(requestJson) ?: return PairingTransport.Result.Offline
          network.sendToOwnDevice(accountId, localDeviceId, bridge, frame)
          PairingTransport.Result.AwaitingPush
        }
        else -> PairingTransport.Result.Offline
      }
    } catch (_: Exception) {
      // Send failures carry no detail for the user: the share fallback is the same for every cause.
      PairingTransport.Result.Offline
    }
  }

  /**
   * Tries the Signal route first and then the optional secondary `submit_url`; the result is
   * [PairingTransport.Result.Offline] only when neither delivered the request.
   */
  fun deliverWithFallback(
    scan: PairingTransport.Scan,
    requestJson: String,
    accountId: String,
    localDeviceId: Int,
    network: Network = SignalNetwork,
    submitUrl: (okhttp3.HttpUrl) -> PairingTransport.Result,
  ): PairingTransport.Result {
    if (scan.hasSignalRoute) {
      val signal = deliver(scan, requestJson, accountId, localDeviceId, network)
      if (signal != PairingTransport.Result.Offline) return signal
    }
    return scan.submitUrl?.let(submitUrl) ?: PairingTransport.Result.Offline
  }

  private val OWN_ACCOUNT = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
}
