/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

internal data class SettingsPreview(val changes: List<SettingsChange>, val skipped: Int)
internal data class SettingsChange(val key: String, val category: String, val current: String?, val value: String, val warning: String?)
internal data class SettingsResult(val applied: Int, val kept: Int, val dormant: Int, val skipped: Int)

/** Resolve the trust boundary before consulting a settings adapter, including on automatic restore. */
internal object SettingsDiff {
  fun preview(
    imported: Map<String, String>,
    portableOnly: Boolean,
    canonicalKey: (String) -> String = { it },
    current: (Set<String>) -> Map<String, String>,
    validate: (String, String, Boolean) -> String?,
    warning: (String, String?, String) -> String?
  ): SettingsPreview {
    val allowed = imported.keys.mapNotNull { key ->
      val scope = CollieSettingsSnapshot.scope(key) ?: return@mapNotNull null
      if (portableOnly && !scope.portable) return@mapNotNull null
      key to scope
    }
    val live = current(allowed.mapTo(mutableSetOf()) { it.second.category })
    var skipped = imported.size - allowed.size
    // Two spellings of one recipient share a key. Validate first, so an invalid entry cannot veto a valid one.
    val candidates = mutableMapOf<String, MutableList<String>>()
    for ((importedKey, scope) in allowed) {
      val key = canonicalKey(importedKey)
      val value = validate(key, imported.getValue(importedKey), scope.portable)
      if (value == null) skipped++ else candidates.getOrPut(key) { mutableListOf() } += value
    }
    val changes = candidates.mapNotNull { (key, values) ->
      val value = values.distinct().singleOrNull()
      if (value == null) {
        // Valid entries that disagree: do not let file order choose.
        skipped += values.size
        return@mapNotNull null
      }
      val scope = checkNotNull(CollieSettingsSnapshot.scope(key))
      if (!portableOnly && live[key] == value) return@mapNotNull null
      val impact = if (scope.portable) null else warning(key, live[key], value)
      SettingsChange(key, scope.category, live[key], value, impact)
    }
    return SettingsPreview(changes, skipped)
  }
}
