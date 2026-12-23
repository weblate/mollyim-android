/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

/** Only cancellation error 2 confirms teardown; error 1 can also mean an unconfirmed worker. */
internal fun teardownMayBeUnconfirmed(error: Int): Boolean = error != 2
