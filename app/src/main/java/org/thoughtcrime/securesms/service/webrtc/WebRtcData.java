package org.thoughtcrime.securesms.service.webrtc;

import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.signal.ringrtc.CallId;
import org.signal.ringrtc.CallManager;
import org.thoughtcrime.securesms.ringrtc.RemotePeer;
import org.thoughtcrime.securesms.calls.runtime.CallMessageAge;
import org.whispersystems.signalservice.api.messages.calls.HangupMessage;
import org.whispersystems.signalservice.api.messages.calls.OfferMessage;
import org.signal.core.models.ServiceId;

import java.util.UUID;

/**
 * Collection of classes to ease passing calling data around.
 */
public class WebRtcData {

  /**
   * Low-level metadata Information about the call.
   */
  public static class CallMetadata {
    private final @NonNull RemotePeer remotePeer;
    private final          int        remoteDevice;

    public CallMetadata(@NonNull RemotePeer remotePeer, int remoteDevice) {
      this.remotePeer   = remotePeer;
      this.remoteDevice = remoteDevice;
    }

    @NonNull RemotePeer getRemotePeer() {
      return remotePeer;
    }

    @NonNull CallId getCallId() {
      return remotePeer.getCallId();
    }

    int getRemoteDevice() {
      return remoteDevice;
    }
  }

  /**
   * Metadata for a call offer to be sent or received.
   */
  public static class OfferMetadata {
    private final @Nullable byte[]            opaque;
    private final @NonNull  OfferMessage.Type offerType;

    public OfferMetadata(@Nullable byte[] opaque, @NonNull OfferMessage.Type offerType) {
      this.opaque    = opaque;
      this.offerType = offerType;
    }

    @Nullable byte[] getOpaque() {
      return opaque;
    }

    @NonNull OfferMessage.Type getOfferType() {
      return offerType;
    }
  }

  /**
   * Additional metadata for a received call.
   */
  public static class ReceivedOfferMetadata {
    private final @NonNull  ServiceId destinationServiceId;
    private final @Nullable byte[]    remoteIdentityKey;
    private final           long      serverReceivedTimestamp;
    private final           long      serverDeliveredTimestamp;
    private final           CallMessageAge messageAge;

    public ReceivedOfferMetadata(@NonNull ServiceId destinationServiceId,
                                 @Nullable byte[] remoteIdentityKey,
                                 long serverReceivedTimestamp,
                                 long serverDeliveredTimestamp)
    {
      this.destinationServiceId     = destinationServiceId;
      this.remoteIdentityKey        = remoteIdentityKey;
      this.serverReceivedTimestamp  = serverReceivedTimestamp;
      this.serverDeliveredTimestamp = serverDeliveredTimestamp;
      this.messageAge               = CallMessageAge.fromTimestamps(serverReceivedTimestamp, serverDeliveredTimestamp, SystemClock::elapsedRealtime);
    }

    @NonNull ServiceId getDestinationServiceId() {
      return destinationServiceId;
    }

    @Nullable byte[] getRemoteIdentityKey() {
      return remoteIdentityKey;
    }

    long getServerReceivedTimestamp() {
      return serverReceivedTimestamp;
    }

    long getServerDeliveredTimestamp() {
      return serverDeliveredTimestamp;
    }

    long getMessageAgeSeconds() {
      return messageAge.seconds();
    }
  }

  /**
   * Metadata for an answer to be sent or received.
   */
  public static class AnswerMetadata {
    private final @Nullable byte[] opaque;

    public AnswerMetadata(@Nullable byte[] opaque) {
      this.opaque = opaque;
    }

    @Nullable byte[] getOpaque() {
      return opaque;
    }
  }

  /**
   * Additional metadata for a received answer.
   */
  public static class ReceivedAnswerMetadata {
    private final @NonNull byte[]  remoteIdentityKey;

    public ReceivedAnswerMetadata(@NonNull byte[] remoteIdentityKey) {
      this.remoteIdentityKey = remoteIdentityKey;
    }

    @NonNull byte[] getRemoteIdentityKey() {
      return remoteIdentityKey;
    }
  }

  /**
   * Metadata for a remote or local hangup.
   */
  public static class HangupMetadata {
    private final @NonNull HangupMessage.Type type;
    private final          int                deviceId;

    static @NonNull HangupMetadata fromType(@NonNull HangupMessage.Type type) {
      return new HangupMetadata(type, 0);
    }

    public HangupMetadata(@NonNull HangupMessage.Type type, int deviceId) {
      this.type     = type;
      this.deviceId = deviceId;
    }

    @NonNull HangupMessage.Type getType() {
      return type;
    }

    @NonNull CallManager.HangupType getCallHangupType() {
      switch (type) {
        case ACCEPTED:        return CallManager.HangupType.ACCEPTED;
        case BUSY:            return CallManager.HangupType.BUSY;
        case NORMAL:          return CallManager.HangupType.NORMAL;
        case DECLINED:        return CallManager.HangupType.DECLINED;
        case NEED_PERMISSION: return CallManager.HangupType.NEED_PERMISSION;
        default:              throw new IllegalArgumentException("Unexpected hangup type: " + type);
      }
    }

    int getDeviceId() {
      return deviceId;
    }
  }

  /**
   * An opaque calling message.
   */
  public static class OpaqueMessageMetadata {
    private final UUID   uuid;
    private final byte[] opaque;
    private final int    remoteDeviceId;
    private final CallMessageAge messageAge;
    private final boolean urgent;

    public OpaqueMessageMetadata(@NonNull UUID uuid, @NonNull byte[] opaque, int remoteDeviceId, long messageAgeSeconds) {
      this(uuid, opaque, remoteDeviceId, CallMessageAge.fromSeconds(messageAgeSeconds, SystemClock::elapsedRealtime), false);
    }

    private OpaqueMessageMetadata(@NonNull UUID uuid, @NonNull byte[] opaque, int remoteDeviceId, CallMessageAge messageAge, boolean urgent) {
      this.urgent            = urgent;
      this.uuid              = uuid;
      this.opaque            = opaque;
      this.remoteDeviceId    = remoteDeviceId;
      this.messageAge        = messageAge;
    }

    public static OpaqueMessageMetadata fromMillis(@NonNull UUID uuid, @NonNull byte[] opaque, int remoteDeviceId, long messageAgeMillis) {
      return fromMillis(uuid, opaque, remoteDeviceId, messageAgeMillis, false);
    }

    public static OpaqueMessageMetadata fromMillis(@NonNull UUID uuid, @NonNull byte[] opaque, int remoteDeviceId, long messageAgeMillis, boolean urgent) {
      return new OpaqueMessageMetadata(uuid, opaque, remoteDeviceId, CallMessageAge.fromMillis(messageAgeMillis, SystemClock::elapsedRealtime), urgent);
    }

    @NonNull UUID getUuid() {
      return uuid;
    }

    @NonNull byte[] getOpaque() {
      return opaque;
    }

    int getRemoteDeviceId() {
      return remoteDeviceId;
    }

    long getMessageAgeSeconds() {
      return messageAge.seconds();
    }

    boolean isUrgent() {
      return urgent;
    }
  }
}
