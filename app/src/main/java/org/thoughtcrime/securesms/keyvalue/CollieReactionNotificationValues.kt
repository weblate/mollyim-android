/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.keyvalue

import androidx.annotation.WorkerThread
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.SignalStoreValues

/**
 * Collie-only reaction notification routing rules and per-chat/per-profile overrides.
 * Kept out of legacy V1 `.backup` exports; portable backup coverage is handled via V2
 * `CollieSettingsSnapshot` using stable recipient and profile identifiers.
 */
class CollieReactionNotificationValues(store: KeyValueStore) : SignalStoreValues(store) {

  companion object {
    internal const val RULES = "collie.reaction_notifications.rules.v1"
    internal const val PER_CHAT = "collie.reaction_notifications.per_chat.v1"
    internal const val PER_PROFILE = "collie.reaction_notifications.per_profile.v1"
  }

  override fun onFirstEverAppLaunch() = Unit

  override val keysToIncludeInBackup: List<String> = emptyList()

  var rulesJson: String?
    get() = getString(RULES, null)
    @WorkerThread
    set(value) {
      writeString(RULES, value)
    }

  var perChatOverridesJson: String?
    get() = getString(PER_CHAT, null)
    @WorkerThread
    set(value) {
      writeString(PER_CHAT, value)
    }

  var perProfileOverridesJson: String?
    get() = getString(PER_PROFILE, null)
    @WorkerThread
    set(value) {
      writeString(PER_PROFILE, value)
    }

  private fun writeString(key: String, value: String?) {
    val writer = store.beginWrite()
    if (value == null) {
      writer.remove(key)
    } else {
      writer.putString(key, value)
    }
    writer.commitAndWaitForPersistence()
  }
}
