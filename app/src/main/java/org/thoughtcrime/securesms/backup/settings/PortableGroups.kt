/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.signal.core.models.ServiceId.ACI
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.grouphub.GroupHub
import org.thoughtcrime.securesms.grouphub.GroupHubStore
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.groups.v2.admission.AdmissionStatus
import org.thoughtcrime.securesms.groups.v2.admission.GroupAdmission
import org.thoughtcrime.securesms.groups.v2.admission.GroupAdmissionMode
import org.thoughtcrime.securesms.groups.v2.admission.GroupAdmissionSettings
import org.thoughtcrime.securesms.groups.v2.admission.GroupAdmissionValues
import org.thoughtcrime.securesms.keyvalue.SignalStore

internal object PortableGroups {
  const val HUB = "misc.group_hubs"
  const val ADMISSION = GroupAdmissionValues.KEY

  @Serializable
  private data class Hub(val account: String, val name: String, val subgroups: List<String>)

  @Serializable
  private data class Policy(val account: String, val mode: GroupAdmissionMode, val people: List<String>)

  @Serializable
  private data class Decision(val account: String, val status: AdmissionStatus)

  private fun account(): String? = SignalStore.account.aci?.takeIf { it.isValid }?.toString()

  fun capture(target: MutableMap<String, String>) {
    if (!CollieFlags.groupHubs && !CollieFlags.groupAdmission) return
    val account = account() ?: return
    if (CollieFlags.groupHubs) {
      for (hub in GroupHubStore(account).read()) {
        target["$HUB/group:${hub.general}"] = Json.encodeToString(Hub.serializer(), Hub(account, hub.name, hub.subgroups))
      }
    }
    if (CollieFlags.groupAdmission) {
      val state = SignalStore.groupAdmission.read(account)
      target[ADMISSION] = Json.encodeToString(Policy.serializer(), Policy(account, state.settings.mode, state.settings.allowedPeople.sorted()))
      // Never serialize intents, pending writes, generations or membership evidence.
      for ((group, record) in state.records) {
        target["$ADMISSION/group:$group"] = Json.encodeToString(Decision.serializer(), Decision(account, record.status))
      }
    }
  }

  fun validate(name: String, identity: String?, value: String): String? {
    if (name == HUB && !CollieFlags.groupHubs || name == ADMISSION && !CollieFlags.groupAdmission) return null
    val account = account() ?: return null
    if (identity == null) {
      if (name != ADMISSION) return null
      val policy = Json.decodeFromString(Policy.serializer(), value)
      if (policy.account != account) return null
      val people = policy.people.map { raw ->
        val aci = ACI.parseOrThrow(raw)
        require(aci.isValid && aci != ACI.DELETED_CONTACT)
        aci.toString()
      }.distinct().sorted().filter(GroupAdmission::canRestoreAllowedPerson)
      return Json.encodeToString(Policy.serializer(), policy.copy(people = people))
    }
    val group = StableRecipientKeys.group(identity) as? GroupId.V2 ?: return null
    if (!SignalDatabase.groups.groupExists(group)) return null
    if (name == ADMISSION) {
      val decision = Json.decodeFromString(Decision.serializer(), value)
      if (decision.account != account) return null
      return Json.encodeToString(Decision.serializer(), Decision(account, AdmissionStatus.HELD))
    }

    val hub = Json.decodeFromString(Hub.serializer(), value)
    if (hub.account != account) return null
    val rooms = hub.subgroups.filter { id ->
      val room = StableRecipientKeys.group("group:$id") ?: return null
      SignalDatabase.groups.groupExists(room)
    }
    val checked = GroupHub(hub.name, group.toString(), rooms)
    return Json.encodeToString(Hub.serializer(), Hub(account, checked.name, checked.subgroups))
  }

  fun applyHub(identity: String, value: String) {
    val hub = Json.decodeFromString(Hub.serializer(), value)
    val store = GroupHubStore(hub.account)
    val group = identity.removePrefix("group:")
    store.save(GroupHub(hub.name, group, hub.subgroups), isEditing = store.read().any { it.general == group })
  }

  fun applyAdmission(entries: Map<String, String>): Set<String> {
    val account = account() ?: return emptySet()
    val policy = entries[ADMISSION]?.let { Json.decodeFromString(Policy.serializer(), it) }
    if (policy != null && policy.account != account) return emptySet()
    val groups = entries.filterKeys { it != ADMISSION }.map { (key, value) ->
      val decision = Json.decodeFromString(Decision.serializer(), value)
      if (decision.account != account || decision.status != AdmissionStatus.HELD) return emptySet()
      StableRecipientKeys.group(key.substringAfter('/')) as? GroupId.V2 ?: return emptySet()
    }
    val settings = policy?.let { GroupAdmissionSettings(it.mode, it.people.toSet()) }
    GroupAdmission.restoreHeld(account, settings, groups)
    return entries.keys
  }
}
