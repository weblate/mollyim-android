/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.preferences.widgets

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPrivacyPreferenceTest {

  @Test
  fun `all displays both contact and message`() {
    val pref = NotificationPrivacyPreference("all")
    assertTrue(pref.isDisplayContact)
    assertTrue(pref.isDisplayMessage)
    assertFalse(pref.isDisplayMessageOnly)
    assertFalse(pref.isDisplayNothing)
  }

  @Test
  fun `contact displays only contact`() {
    val pref = NotificationPrivacyPreference("contact")
    assertTrue(pref.isDisplayContact)
    assertFalse(pref.isDisplayMessage)
    assertFalse(pref.isDisplayMessageOnly)
    assertFalse(pref.isDisplayNothing)
  }

  @Test
  fun `message displays only message and not contact or nothing`() {
    val pref = NotificationPrivacyPreference("message")
    assertFalse(pref.isDisplayContact)
    assertTrue(pref.isDisplayMessage)
    assertTrue(pref.isDisplayMessageOnly)
    assertFalse(pref.isDisplayNothing)
  }

  @Test
  fun `none and unknown values display nothing`() {
    for (value in listOf("none", "", "unknown")) {
      val pref = NotificationPrivacyPreference(value)
      assertFalse(pref.isDisplayContact)
      assertFalse(pref.isDisplayMessage)
      assertFalse(pref.isDisplayMessageOnly)
      assertTrue(pref.isDisplayNothing)
    }
  }
}
