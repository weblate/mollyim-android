/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import android.content.Context
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.calls.permissions.CallContext
import org.thoughtcrime.securesms.calls.permissions.CallPermission
import org.thoughtcrime.securesms.calls.permissions.CallPermissions
import org.thoughtcrime.securesms.calls.permissions.CallPolicyState
import org.thoughtcrime.securesms.database.RecipientTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore

internal object DeviceCallSettings {
  const val PREFIX = "collie.local_call_permissions/"
  const val DISABLED = PREFIX + "allCallingDisabled"
  const val DIRECT = PREFIX + "directDefault"
  const val GROUP = PREFIX + "groupDefault"
  const val ON_DEMAND = PREFIX + "onDemandCalling"

  fun capture(result: MutableMap<String, String>) {
    if (!CollieFlags.callSafety || !CallPermissions.settings().available) return
    val policy = SignalStore.callPermissions.read()
    result[DISABLED] = policy.allCallingDisabled.toString()
    result[DIRECT] = policy.directDefault.name
    result[GROUP] = policy.groupDefault.name
    result[ON_DEMAND] = SignalStore.callPermissions.isOnDemandCallingEnabled().toString()
    for ((key, permission) in policy.overrides) {
      val id = RecipientId.from(key.substringAfter(':'))
      val stable = StableRecipientKeys.key(id) ?: continue
      if (resolveOverride(stable) == key) result[PREFIX + stable] = permission.name
    }
  }

  private fun resolveOverride(identity: String): String? {
    val id = StableRecipientKeys.resolve(identity) ?: return null
    val record = SignalDatabase.recipients.getRecord(id)
    val context = when (record.recipientType) {
      RecipientTable.RecipientType.INDIVIDUAL -> CallContext.DIRECT
      RecipientTable.RecipientType.GV2 -> CallContext.GROUP
      else -> return null
    }
    return CallPolicyState.key(context, record.id.toLong())
  }

  fun validate(key: String, value: String): String? {
    if (!CollieFlags.callSafety || !CallPermissions.settings().available) return null
    return when (key) {
      DISABLED, ON_DEMAND -> value.toBooleanStrictOrNull()?.toString()
      else -> value.takeIf {
        (it == CallPermission.ALLOW.name || it == CallPermission.BLOCK.name) &&
          (key == DIRECT || key == GROUP || resolveOverride(key.removePrefix(PREFIX)) != null)
      }
    }
  }

  fun warning(context: Context, key: String, value: String): String = when {
    key == ON_DEMAND -> context.getString(R.string.SettingsImport__on_demand)
    key == DISABLED && value == "false" -> context.getString(R.string.SettingsImport__enable_calls)
    value == CallPermission.ALLOW.name -> context.getString(R.string.SettingsImport__allow_calls)
    else -> context.getString(R.string.SettingsImport__end_call)
  }

  fun apply(changes: Map<String, String>): Set<String> {
    if (changes.isEmpty()) return emptySet()
    val applied = mutableSetOf<String>()
    if (changes.keys.any { it != ON_DEMAND }) {
      SignalDatabase.runInTransaction {
        // Resolve under the same writer lock as recipient merges. Do not let two aliases
        // for the same recipient turn a BLOCK into an ALLOW by file order.
        val overrides = mutableMapOf<String, CallPermission>()
        val requested = mutableMapOf<String, String>()
        for ((key, value) in changes) {
          when (key) {
            ON_DEMAND -> continue
            DISABLED, DIRECT, GROUP -> Unit
            else -> {
              val local = resolveOverride(key.removePrefix(PREFIX)) ?: continue
              // Preview merges aliases, but a recipient merge before commit can still join two keys.
              overrides.merge(local, CallPermission.valueOf(value)) { a, b -> if (a == b) a else CallPermission.BLOCK }
              requested[key] = local
            }
          }
          applied += key
        }
        if (applied.isNotEmpty()) {
          CallPermissions.applyImportedSettings(
            changes[DISABLED]?.toBooleanStrict(),
            changes[DIRECT]?.let(CallPermission::valueOf),
            changes[GROUP]?.let(CallPermission::valueOf),
            overrides
          )
        }
        // A choice that lost to BLOCK did not take effect, so it counts as skipped.
        applied.removeAll { key -> requested[key]?.let { overrides.getValue(it).name != changes.getValue(key) } == true }
      }
    }
    changes[ON_DEMAND]?.let {
      SignalStore.callPermissions.setOnDemandCallingEnabled(it.toBooleanStrict())
      applied += ON_DEMAND
    }
    return applied
  }
}
