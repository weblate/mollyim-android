package im.molly.unifiedpush

import androidx.annotation.WorkerThread
import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonMappingException
import im.molly.unifiedpush.model.ConnectionRequest
import im.molly.unifiedpush.model.ConnectionResult
import im.molly.unifiedpush.model.LinkStatus
import im.molly.unifiedpush.model.MollySocketDevice
import im.molly.unifiedpush.model.Response
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.signal.core.util.Base64
import org.signal.core.util.JsonUtils
import org.signal.core.util.Util
import org.signal.core.util.ThreadUtil
import org.signal.core.util.crypto.DeviceNameCipher
import org.signal.core.util.logging.Log
import org.signal.libsignal.net.RequestResult
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.util.KeyHelper
import org.signal.network.api.RegistrationApiV2
import org.signal.network.api.RegistrationApiV2.DeviceAttributes
import org.signal.remoteconfig.RemoteConfig
import org.thoughtcrime.securesms.crypto.ReentrantSessionLock
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.dependencies.AppDependencies.keysApi
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.linkdevice.LinkDeviceRepository
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.registration.data.RegistrationRepository
import org.whispersystems.signalservice.api.NetworkResultUtil
import org.whispersystems.signalservice.api.crypto.SignalSessionBuilder
import org.whispersystems.signalservice.api.push.SignalServiceAddress
import org.whispersystems.signalservice.internal.push.DeviceLimit
import org.whispersystems.signalservice.internal.push.DeviceLimitExceededException
import java.io.IOException
import java.net.MalformedURLException

object MollySocketRepository {

  private val TAG = Log.tag(MollySocketRepository::class)

  private val MEDIA_TYPE_JSON = "application/json; charset=utf-8".toMediaType()

  /**
   * The server a new linked device is for. Only a pairing offer proves the server is CollieSocket; every other route
   * (a MollySocket URL, an air-gapped setup, or no server chosen yet) keeps the name a legacy MollySocket expects.
   */
  enum class BridgeKind(val deviceName: String) {
    LEGACY("MollySocket"),
    COLLIESOCKET("CollieSocket"),
  }

  @Throws(IOException::class, DeviceLimitExceededException::class)
  fun createDevice(kind: BridgeKind = BridgeKind.LEGACY, cleanupDevice: (MollySocketDevice) -> Unit): MollySocketDevice {
    Log.d(TAG, "Creating device for $kind relay")

    val password = Util.getSecret(18)
    val device = MollySocketDevice(
      deviceId = registerNewDevice(password, kind.deviceName),
      password = password,
    )

    try {
      loadPreKeys(device.deviceId)
      SignalStore.account.isMultiDevice = true
    } catch (e: Exception) {
      // Hand the new ID to the caller's account-scoped cleanup while its lease still pins the account.
      Log.w(TAG, "Post-registration setup failed for new $device, cleaning it up.", e)
      val interrupted = Thread.interrupted()
      try {
        cleanupDevice(device)
      } catch (cleanup: Exception) {
        Log.w(TAG, "Could not remove $device after failed post-registration setup.", cleanup)
        e.addSuppressed(cleanup)
      } finally {
        if (interrupted) Thread.currentThread().interrupt()
      }
      throw e
    }

    return device
  }

  @Throws(IOException::class, DeviceLimitExceededException::class)
  private fun registerNewDevice(password: String, deviceName: String): Int {
    val fetchResult = AppDependencies.linkDeviceApi.getDeviceVerificationCode()
    val verificationCode = fetchResult.successOrThrow()

    val registrationId = KeyHelper.generateRegistrationId(false)
    val encryptedDeviceName = DeviceNameCipher.encryptDeviceName(
      deviceName.toByteArray(), SignalStore.account.aciIdentityKey
    )

    // Numberless accounts have no PNI, and the service omits both its registration ID and its
    // prekeys for them.
    val pniIdentityKey = SignalStore.account.pniIdentityKeyOrNull

    // The server checks the optionalPhoneNumber capability with numberless accounts
    // https://github.com/signalapp/Signal-Server/blob/398888f224289f2e52baa78e2df285ae179eaad0/service/src/main/java/org/whispersystems/textsecuregcm/controllers/DeviceController.java#L247
    val deviceAttributes = DeviceAttributes(
      fetchesMessages = true,
      registrationId = registrationId,
      pniRegistrationId = pniIdentityKey?.let { RegistrationRepository.getPniRegistrationId() },
      name = Base64.encodeWithPadding(encryptedDeviceName),
      capabilities = RegistrationApiV2.AccountAttributes.Capabilities(
        storage = false,
        versionedExpirationTimer = true,
        attachmentBackfill = true,
        spqr = true,
        usernameChangeSyncMessage = true,
        optionalPhoneNumber = true,
        replyPrivately = false,
        adminRemoveAndDelete = false
      )
    )

    val aciPreKeyCollection = RegistrationRepository.generateSignedAndLastResortPreKeys(SignalStore.account.aciIdentityKey, SignalStore.account.aciPreKeys).let {
      RegistrationApiV2.PreKeyCollection(
        it.identityKey,
        it.signedPreKey,
        it.lastResortKyberPreKey
      )
    }

    val pniPreKeyCollection = pniIdentityKey?.let { pniKey ->
      RegistrationRepository.generateSignedAndLastResortPreKeys(pniKey, SignalStore.account.pniPreKeys).let {
        RegistrationApiV2.PreKeyCollection(
          it.identityKey,
          it.signedPreKey,
          it.lastResortKyberPreKey
        )
      }
    }

    val result = runBlocking {
      AppDependencies.registrationApiV2.registerAsSecondaryDevice(
        Recipient.self().requireAci(),
        password,
        verificationCode.verificationCode,
        deviceAttributes,
        aciPreKeyCollection,
        pniPreKeyCollection,
        null
      )
    }

    return when (result) {
      is RequestResult.Success -> result.result.deviceId
      is RequestResult.NonSuccess<RegistrationApiV2.RegisterAsLinkedDeviceError> -> {
        if (result.error is RegistrationApiV2.RegisterAsLinkedDeviceError.MaxLinkedDevices) {
          // The mapped 411 error doesn't carry the server's current/max, so use the configured limit.
          // +1 to match the server's count, which includes the primary device.
          throw DeviceLimitExceededException(DeviceLimit(max = RemoteConfig.maxLinkedDevices + 1))
        } else {
          throw IOException("NonSuccess linked device response: ${result.error}")
        }
      }
      is RequestResult.RetryableNetworkError -> throw result.networkError
      is RequestResult.ApplicationError -> throw result.cause
    }
  }

  /**
   * We need to load prekeys, else we get a bug if MollySocket is the only linked device:
   * - SignalStore.account.isMultiDevice is set to `true` => we try to [sendSyncMessage][org.whispersystems.signalservice.api.SignalServiceMessageSender.sendSyncMessage]
   * - [SignalServiceAccountDataStore.containsSession] returns false for this device
   * - So, [getEncryptedMessage][org.whispersystems.signalservice.api.SignalServiceMessageSender.getEncryptedMessage] removes this device => it returns a OutgoingPushMessageList with an empty message list
   * - [sendMessage][org.whispersystems.signalservice.api.SignalServiceMessageSender.sendMessage] fails with NonSuccessfulResponseCodeException: [400],
   *     we don't get the Mismatched device exception [409] which allow handling ExtraDevices/MissingDevices.
   * - We're stuck in a loop where we can't send a message.
   */
  private fun loadPreKeys(deviceId: Int) {
    val recipient = SignalServiceAddress(Recipient.self().requireAci())
    val localProtocolAddress = SignalProtocolAddress(recipient.identifier, deviceId)
    val aciStore = AppDependencies.protocolStore.aci()
    val preKeys = NetworkResultUtil.toPreKeysLegacy(
      keysApi.getPreKeysSync(
        destination = recipient, sealedSenderAccess = null, deviceId = deviceId
      )
    )
    preKeys.forEach { preKey ->
      val preKeyAddress = SignalProtocolAddress(recipient.identifier, preKey.deviceId)
      val sessionBuilder = SignalSessionBuilder(
        ReentrantSessionLock.INSTANCE,
        SessionBuilder(aciStore, preKeyAddress, localProtocolAddress)
      )
      sessionBuilder.process(preKey)
    }
  }

  @WorkerThread
  @Throws(IOException::class)
  fun removeDevice(device: MollySocketDevice) {
    ThreadUtil.assertNotMainThread()
    if (!runBlocking { LinkDeviceRepository.removeDevice(device.deviceId) }) {
      throw IOException("Failed to remove MollySocket linked device")
    }
  }

  @WorkerThread
  fun getDeviceStatus(device: MollySocketDevice): LinkStatus {
    ThreadUtil.assertNotMainThread()
    return when (device.isLinked()) {
      true -> LinkStatus.LINKED
      false -> LinkStatus.NOT_LINKED
      else -> LinkStatus.UNKNOWN
    }
  }

  private fun MollySocketDevice.isLinked(): Boolean? {
    return runBlocking { LinkDeviceRepository.loadDevices() }?.any {
      // A linked device can change its own name, and an unreadable name has a fallback value.
      // Neither means its credential was revoked: keep tracking it until its ID is gone.
      it.id == deviceId
    }
  }

  fun discoverMollySocketServer(url: HttpUrl): Boolean {
    if (!url.isHttps) return false
    try {
      val request = Request.Builder().url(url).build()
      val client = AppDependencies.okHttpClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
      client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) {
          Log.d(TAG, "Unexpected code: $response")
          return false
        }
        val body = response.body
        JsonUtils.fromJson(body.byteStream(), Response::class.java)
      }
      Log.d(TAG, "URL is OK")
    } catch (e: Exception) {
      Log.d(TAG, "Exception: $e")
      return when (e) {
        is MalformedURLException,
        is JsonParseException,
        is JsonMappingException,
        is JsonProcessingException -> false

        else -> throw IOException("Can not check server status")
      }
    }
    return true
  }

  @Throws(IOException::class)
  fun registerDeviceOnServer(
    url: HttpUrl,
    device: MollySocketDevice,
    endpoint: String,
    ping: Boolean = false,
  ): ConnectionResult? {
    if (!url.isHttps) throw IOException("Relay registration requires HTTPS")
    val requestData = ConnectionRequest(
      uuid = SignalStore.account.requireAci().toString(),
      deviceId = device.deviceId,
      password = device.password,
      endpoint = endpoint,
      ping = ping,
    )

    val postBody = JsonUtils.toJson(requestData).toRequestBody(MEDIA_TYPE_JSON)
    val request = Request.Builder().url(url).post(postBody).build()
    val client = AppDependencies.okHttpClient.newBuilder().followRedirects(false).followSslRedirects(false).build()

    client.newCall(request).execute().use { response ->
      if (!response.isSuccessful) {
        Log.d(TAG, "Unexpected code: $response")
        return null
      }
      val body = response.body
      val resp = JsonUtils.fromJson(body.byteStream(), Response::class.java)

      val status = resp.mollySocket.status
      Log.d(TAG, "Status: $status")

      return status
    }
  }
}
