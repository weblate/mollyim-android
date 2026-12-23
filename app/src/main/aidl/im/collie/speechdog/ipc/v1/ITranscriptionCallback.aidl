/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0 OR MIT
 */
package im.collie.speechdog.ipc.v1;

oneway interface ITranscriptionCallback {
  void onSegment(long sessionId, long sequence, long startMs, long endMs, String text);
  void onResult(long sessionId, String transcript);
  void onError(long sessionId, int errorCode);
}
