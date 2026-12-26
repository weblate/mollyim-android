/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.keyvalue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.thoughtcrime.securesms.main.setup.SetupChoice
import org.thoughtcrime.securesms.main.setup.SetupItem
import org.thoughtcrime.securesms.testutil.DirectExecutor

class CollieSetupValuesTest {

  private fun values(stored: KeyValueDataSet = KeyValueDataSet()) = CollieSetupValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(stored), DirectExecutor()))

  @Test
  fun `items hidden by an earlier version stay hidden until they get a choice of their own`() {
    val values = values(KeyValueDataSet().apply { putString("collie.setup.hidden_items", "BATTERY,BACKUPS") })
    assertEquals(SetupChoice.HIDDEN, values.choice(SetupItem.BATTERY))
    assertEquals(SetupChoice.HIDDEN, values.choice(SetupItem.BACKUPS))
    assertEquals(SetupChoice.NONE, values.choice(SetupItem.NOTIFICATIONS))

    values.setChoice(SetupItem.BACKUPS, SetupChoice.NONE)
    assertEquals(SetupChoice.NONE, values.choice(SetupItem.BACKUPS))
    assertEquals(SetupChoice.HIDDEN, values.choice(SetupItem.BATTERY))
  }

  @Test
  fun `a choice covers one item`() {
    val values = values()
    values.setChoice(SetupItem.NOTIFICATIONS, SetupChoice.DECLINED)

    assertTrue(values.isDeclined(SetupItem.NOTIFICATIONS))
    assertEquals(SetupChoice.NONE, values.choice(SetupItem.BACKUPS))
  }

  @Test
  fun `notification privacy chosen defaults true for existing installs`() {
    val values = values()
    assertTrue(values.notificationPrivacyChosen)

    values.notificationPrivacyChosen = false
    assertEquals(false, values.notificationPrivacyChosen)
  }
}
