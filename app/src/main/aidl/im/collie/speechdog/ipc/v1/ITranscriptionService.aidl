/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0 OR MIT
 */
package im.collie.speechdog.ipc.v1;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import im.collie.speechdog.ipc.v1.ITranscriptionCallback;

interface ITranscriptionService {
  Bundle getServiceInfo();
  long transcribe(long requestId, in ParcelFileDescriptor audio, String mimeType, in Bundle options, ITranscriptionCallback callback);
  void cancel(long sessionId, ITranscriptionCallback callback);
  void ackSegment(long sessionId, long sequence, ITranscriptionCallback callback);
}
