/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.colliescribe.ipc.v1;

import android.os.ParcelFileDescriptor;
import org.colliescribe.ipc.v1.ITranscriptionCallback;

/** Prototype protocol. The broker authenticates the caller on every operation. */
interface ITranscriptionService {
  /** Returns a broker-issued generation; the callback echoes the challenge. */
  long handshake(long challenge, ITranscriptionCallback callback);
  /** Confirm the callback response from the authenticated client UID. */
  void confirmHandshake(long challenge, long generation, ITranscriptionCallback callback);
  void closeHandshake(long generation, ITranscriptionCallback callback);
  /** Returns a positive session ID, or zero when the request was not accepted. */
  long transcribe(long generation, long requestId, in ParcelFileDescriptor audio, String mimeType, ITranscriptionCallback callback);
  /** Blocking; call on a background thread. Requires a confirmed matching handshake.
   * For an accepted session, a normal return confirms teardown, including a retained
   * confirmed completion. Throws if teardown cannot be confirmed or the session is unknown;
   * authentication or handshake failures throw SecurityException. Binder failure leaves
   * teardown uncertain. */
  void cancel(long generation, long sessionId, ITranscriptionCallback callback);
  /** 0 absent or unverified, 1 installed and verified. Requires a confirmed handshake.
   * Supported pack ID: tinyasr-en-es-it-pt-v1. Performs disk reads on the Binder thread. */
  int getModelState(long generation, String packId, ITranscriptionCallback callback);
  /** Blocking: call on a background thread. 1 acknowledges installation, 0 means failure.
   * Requires two read-only regular file descriptors. Service closes its copies.
   * Both lengths and digests are independently pinned. Requires a confirmed handshake.
   * Binder failure or timeout is ambiguous; retain sources and query state after reconnecting.
   * No cancellation or timeout guarantee is provided. */
  int installModel(long generation, String packId, in ParcelFileDescriptor asr, in ParcelFileDescriptor vad, ITranscriptionCallback callback);
  /** At most one preview may be outstanding. Intermediate previews and their timestamps may
   * be dropped while it is outstanding. The final result is complete and never waits for ack. */
  long transcribeSegments(long generation, long requestId, in ParcelFileDescriptor audio, String mimeType, ITranscriptionCallback callback);
  /** Acknowledge the exact session sequence on a background thread; stale acknowledgements
   * are ignored, including after cancellation or completion. */
  void ackSegment(long generation, long sessionId, long sequence, ITranscriptionCallback callback);
}
