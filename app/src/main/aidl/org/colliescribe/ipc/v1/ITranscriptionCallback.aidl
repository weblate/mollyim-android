/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.colliescribe.ipc.v1;

/** Exactly one terminal callback for an accepted session. */
oneway interface ITranscriptionCallback {
  /** Echoes a client challenge; the client verifies this callback's Binder UID. */
  void onReady(long challenge);
  void onResult(long generation, long sessionId, String transcript);
  /** Error 3 means no input was handed off, but worker teardown was not confirmed. */
  void onError(long generation, long sessionId, int errorCode);
  void onSegment(long generation, long sessionId, long sequence, long startMs, long endMs, String text);
}
