/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.groups.v2.admission.AdmissionAccountState
import org.thoughtcrime.securesms.groups.v2.admission.AdmissionIntent
import org.thoughtcrime.securesms.groups.v2.admission.AdmissionMembership
import org.thoughtcrime.securesms.groups.v2.admission.AdmissionRecord
import org.thoughtcrime.securesms.groups.v2.admission.AdmissionStatus
import org.thoughtcrime.securesms.groups.v2.admission.ConsentKind
import org.thoughtcrime.securesms.groups.v2.admission.GroupAdmissionMode
import org.thoughtcrime.securesms.groups.v2.admission.GroupAdmissionSettings
import org.thoughtcrime.securesms.groups.v2.admission.MembershipKind
import org.thoughtcrime.securesms.groups.v2.admission.withRestoredHolds

class PortableAdmissionTest {
  private val membership = AdmissionMembership(MembershipKind.FULL, "member:2", 5, 2)
  private val prior = AdmissionRecord(membership, AdmissionStatus.LOCAL_CONSENT, "old", "writing")
  private val intent = AdmissionIntent("operation", ConsentKind.JOIN, originEpisode = null)
  private val state = AdmissionAccountState(
    account = "account",
    records = mapOf("selected" to prior, "kept" to prior),
    intents = mapOf("selected" to intent, "kept" to intent)
  )

  @Test
  fun `selected records require new local consent without touching kept groups`() {
    val restored = state.withRestoredHolds(null, mapOf("selected" to membership))
    val held = restored.records.getValue("selected")
    assertEquals(AdmissionStatus.HELD, held.status)
    assertNotEquals(prior.generation, held.generation)
    assertNull(held.pendingWrite)
    assertEquals(prior, restored.records["kept"])
    assertEquals(mapOf("kept" to intent), restored.intents)
    assertEquals(state.settings, restored.settings)
  }

  @Test
  fun `a restored policy clears intents and holds restored memberships even in Signal default mode`() {
    val policy = GroupAdmissionSettings(GroupAdmissionMode.SIGNAL_DEFAULT)
    val restored = state.withRestoredHolds(policy, mapOf("new" to membership))
    assertTrue(restored.isHeld("new"))
    assertTrue(restored.intents.isEmpty())
  }

  @Test
  fun `a restrictive imported policy keeps accepted groups admitted like a normal mode change`() {
    val signalDefault = AdmissionAccountState(
      account = "account",
      records = mapOf("relied" to AdmissionRecord(membership, AdmissionStatus.SIGNAL_DEFAULT, "relied"))
    )
    val accepted = AdmissionRecord(membership, AdmissionStatus.EXISTING_GROUP, "baseline")
    val policy = GroupAdmissionSettings(GroupAdmissionMode.DEVICE_CONTACTS)

    val restored = signalDefault.withRestoredHolds(policy, emptyMap(), mapOf("accepted" to accepted))

    assertEquals(policy, restored.settings)
    assertFalse(restored.isHeld("accepted"))
    assertTrue(restored.isHeld("relied"))
    assertTrue(restored.isHeld("unknown"))
  }
}
