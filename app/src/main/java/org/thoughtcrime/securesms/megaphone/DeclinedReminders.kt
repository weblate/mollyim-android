/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.megaphone

import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.main.setup.SetupItem

/** Signal's own recurring reminders ask for some of the same things as Collie's setup, so "Don't remind me" covers them too. */
object DeclinedReminders {

  @JvmStatic
  fun covers(event: Megaphones.Event): Boolean {
    val item = itemFor(event) ?: return false
    return CollieFlags.setupChecklist && SignalStore.collieSetup.isDeclined(item)
  }

  fun itemFor(event: Megaphones.Event): SetupItem? = when (event) {
    Megaphones.Event.NOTIFICATIONS -> SetupItem.NOTIFICATIONS
    Megaphones.Event.ENABLE_APP_UPDATES -> SetupItem.UPDATE_CHECKS
    Megaphones.Event.BACKUPS_GENERIC_UPSELL -> SetupItem.BACKUPS
    else -> null
  }
}
