/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.util

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.AndroidAutoValues
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceNotificationBridge
import org.thoughtcrime.securesms.recipients.Recipient

/**
 * Serializes dynamic shortcut publication and removal against connected-device policy changes
 * without holding the publication lock during contact/avatar loading in [ConversationUtil].
 */
internal object ConnectedDeviceShortcuts {

  private val publicationLock = Any()

  @JvmStatic
  fun currentPolicyRevision(): Long = AndroidAutoValues.policyRevision

  @JvmStatic
  fun removeIfExcluded(context: Context, recipient: Recipient): Boolean {
    if (!ConnectedDeviceNotificationBridge.shouldExcludeShortcut(recipient)) return false
    ConversationUtil.removeLongLivedShortcuts(context, listOf(recipient.id))
    return true
  }

  @JvmStatic
  fun beginPush(context: Context, recipient: Recipient): Long {
    val policyRevision = AndroidAutoValues.policyRevision
    return if (removeIfExcluded(context, recipient)) -1L else policyRevision
  }

  @JvmStatic
  fun clearAll(context: Context) {
    synchronized(publicationLock) {
      val shortcutInfos = ShortcutManagerCompat.getDynamicShortcuts(context)
      ShortcutManagerCompat.removeLongLivedShortcuts(context, shortcutInfos.map { it.id })
    }
  }

  @JvmStatic
  fun filterActiveRecipients(context: Context, rankedRecipients: List<Recipient>): List<Recipient> {
    if (!CollieFlags.androidAuto) return rankedRecipients
    val eligibleRecipients = ArrayList<Recipient>(rankedRecipients.size)
    val excludedIds = ArrayList<RecipientId>()
    for (recipient in rankedRecipients) {
      if (ConnectedDeviceNotificationBridge.shouldExcludeShortcut(recipient)) {
        excludedIds.add(recipient.id)
      } else {
        eligibleRecipients.add(recipient)
      }
    }
    if (excludedIds.isNotEmpty()) {
      ConversationUtil.removeLongLivedShortcuts(context, excludedIds)
    }
    return eligibleRecipients
  }

  @JvmStatic
  fun setDynamicShortcuts(
    context: Context,
    rankedRecipients: List<Recipient>,
    shortcuts: List<ShortcutInfoCompat>,
    policyRevision: Long
  ): Boolean {
    synchronized(publicationLock) {
      if (CollieFlags.androidAuto) {
        if (!ConnectedDeviceNotificationBridge.canPublish() || policyRevision != AndroidAutoValues.policyRevision) {
          return true
        }
        val stillEligible = ArrayList<ShortcutInfoCompat>(shortcuts.size)
        val newlyExcluded = ArrayList<RecipientId>()
        for (i in shortcuts.indices) {
          val recipient = rankedRecipients.getOrNull(i)
          if (recipient != null && ConnectedDeviceNotificationBridge.shouldExcludeShortcut(recipient)) {
            newlyExcluded.add(recipient.id)
          } else {
            stillEligible.add(shortcuts[i])
          }
        }
        if (newlyExcluded.isNotEmpty()) {
          ConversationUtil.removeLongLivedShortcuts(context, newlyExcluded)
        }
        if (!ConnectedDeviceNotificationBridge.canPublish() || policyRevision != AndroidAutoValues.policyRevision) {
          return true
        }
        return ShortcutManagerCompat.setDynamicShortcuts(context, stillEligible)
      }
      return ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
    }
  }

  @JvmStatic
  fun pushDynamicShortcut(
    context: Context,
    recipient: Recipient,
    shortcutInfo: ShortcutInfoCompat,
    policyRevision: Long
  ): Boolean {
    synchronized(publicationLock) {
      if (CollieFlags.androidAuto) {
        if (!ConnectedDeviceNotificationBridge.canPublish() || policyRevision != AndroidAutoValues.policyRevision) {
          return true
        }
        if (ConnectedDeviceNotificationBridge.shouldExcludeShortcut(recipient)) {
          ConversationUtil.removeLongLivedShortcuts(context, listOf(recipient.id))
          return true
        }
        if (!ConnectedDeviceNotificationBridge.canPublish() || policyRevision != AndroidAutoValues.policyRevision) {
          return true
        }
      }
      return ShortcutManagerCompat.pushDynamicShortcut(context, shortcutInfo)
    }
  }
}
