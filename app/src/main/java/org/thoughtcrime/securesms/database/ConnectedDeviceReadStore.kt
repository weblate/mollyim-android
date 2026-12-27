/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import androidx.core.content.contentValuesOf
import org.signal.core.database.SqlUtil
import org.signal.core.database.select
import org.signal.core.database.update
import org.signal.core.database.withinTransaction
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.readToSingleObject
import org.signal.core.util.requireInt
import org.signal.core.util.requireLong
import org.thoughtcrime.securesms.database.MessageTable.MarkedMessageInfo
import org.thoughtcrime.securesms.database.ThreadTable.ReadStatus
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.storage.StorageSyncHelper
import java.util.LinkedList

/**
 * Collie-owned database queries for bounded connected-device notification reads and exclusion
 * checks, keeping [MessageTable] and [ThreadTable] hooks minimal while reusing
 * [MessageTable.setMessagesRead] for exact expiry calculation.
 */
object ConnectedDeviceReadStore {

  private data class RecipientIdAndRead(
    val recipientId: RecipientId,
    val read: ReadStatus
  )

  /**
   * Marks only the specified [messageIds] in [threadId] as read so later arrivals and excluded
   * messages in the same conversation remain unread with their expiration timers untouched.
   * Reactions and votes are separate events and may have arrived after the offer.
   */
  internal fun setMessagesReadByIds(threadId: Long, messageIds: Collection<Long>): List<MarkedMessageInfo> {
    val results = mutableListOf<MarkedMessageInfo>()

    SqlUtil.buildCollectionQuery(MessageTable.ID, messageIds).forEach { idQuery ->
      val query = """
        ${MessageTable.THREAD_ID} = ? AND
        (${idQuery.where}) AND
        ${MessageTable.STORY_TYPE} = 0 AND
        ${MessageTable.PARENT_STORY_ID} <= 0 AND
        (
          ${MessageTable.ORIGINAL_MESSAGE_ID} IS NULL OR
          ${MessageTable.LATEST_REVISION_ID} IS NULL
        ) AND
        ${MessageTable.READ} = 0
      """.trimIndent()
      val args = arrayOf(threadId.toString()) + idQuery.whereArgs
      // Recomputes thread state and filters the release channel after updating message rows so
      // a release-channel read is still distinguishable from a stale action.
      results += SignalDatabase.messages.setMessagesRead(query, args, releaseChannelId = null, clearEvents = false)
    }

    return results
  }

  private class AbortedReadException : RuntimeException()

  /**
   * Marks only the given [messageIds] in [threadId] as read, leaving any excluded or newly
   * arrived messages unread and preserving the thread's unread status when unread messages remain.
   * When [commitGuard] is provided, authorization is rechecked inside the transaction before writing
   * and again before commit so a concurrent lock or revocation rolls back the SQLite transaction.
   */
  fun setReadByMessageIds(
    threadId: Long,
    messageIds: Collection<Long>,
    commitGuard: (() -> Boolean)? = null
  ): List<MarkedMessageInfo> {
    if (messageIds.isEmpty()) {
      return emptyList()
    }

    val messageRecords: MutableList<MarkedMessageInfo> = LinkedList()
    var needsSync = false

    try {
      SignalDatabase.writableDatabase.withinTransaction { db ->
        if (commitGuard != null && !commitGuard()) throw AbortedReadException()
        val previous = db
          .select(ThreadTable.RECIPIENT_ID, ThreadTable.READ)
          .from(ThreadTable.TABLE_NAME)
          .where("${ThreadTable.ID} = ?", threadId)
          .run()
          .readToSingleObject {
            RecipientIdAndRead(
              recipientId = RecipientId.from(it.requireLong(ThreadTable.RECIPIENT_ID)),
              read = ReadStatus.deserialize(it.requireInt(ThreadTable.READ))
            )
          }

        messageRecords += setMessagesReadByIds(threadId, messageIds)
        if (messageRecords.isEmpty()) return@withinTransaction

        val unreadCount = SignalDatabase.messages.getUnreadCount(threadId)
        val unreadMentionsCount = SignalDatabase.messages.getUnreadMentionCount(threadId)
        val lastSeenTimestamp = SignalDatabase.messages.getMostRecentReadMessageDateReceived(threadId) ?: System.currentTimeMillis()

        val contentValues = contentValuesOf(
          ThreadTable.READ to if (unreadCount == 0) ReadStatus.Read.serialize() else ReadStatus.Unread.serialize(),
          ThreadTable.UNREAD_COUNT to unreadCount,
          ThreadTable.UNREAD_SELF_MENTION_COUNT to unreadMentionsCount,
          ThreadTable.LAST_SEEN to lastSeenTimestamp
        )

        db.update(ThreadTable.TABLE_NAME)
          .values(contentValues)
          .where("${ThreadTable.ID} = ?", threadId)
          .run()

        if (unreadCount == 0 && previous != null && previous.read == ReadStatus.ForcedUnread) {
          SignalDatabase.recipients.markNeedsSync(previous.recipientId)
          needsSync = true
        }

        if (commitGuard != null && !commitGuard()) throw AbortedReadException()
      }
    } catch (_: AbortedReadException) {
      return emptyList()
    }

    if (messageRecords.isEmpty()) return emptyList()
    AppDependencies.databaseObserver.notifyVerboseConversationListeners(setOf(threadId))
    AppDependencies.databaseObserver.notifyConversationListListeners()

    if (needsSync) {
      StorageSyncHelper.scheduleSyncForDataChange()
    }

    val releaseChannel = SignalStore.releaseChannel.releaseChannelRecipientId
    return messageRecords.filterNot { it.syncMessageId.recipientId == releaseChannel }
  }

  /**
   * A sent transcript clears the entire thread on a linked device. Check even unread rows
   * omitted for length before offering or accepting a reply.
   */
  fun hasUnreadOutsideOffer(threadId: Long, offeredIds: Collection<Long>): Boolean {
    val allowed = offeredIds.toSet()
    SignalDatabase.readableDatabase.select(MessageTable.ID)
      .from(MessageTable.TABLE_NAME)
      .where("${MessageTable.THREAD_ID} = ? AND ${MessageTable.STORY_TYPE} = 0 AND ${MessageTable.PARENT_STORY_ID} <= 0 AND ${MessageTable.READ} = 0", threadId)
      .limit(allowed.size + 1)
      .run()
      .use { cursor ->
        while (cursor.moveToNext()) {
          if (cursor.requireLong(MessageTable.ID) !in allowed) return true
        }
      }
    return false
  }

  /** Unread reminders have no message records. Apply only the enabled exclusions. */
  fun hasUnreadExcludedMessage(threadId: Long, disappearing: Boolean, viewOnce: Boolean): Boolean {
    val exclusions = mutableListOf<String>()
    if (disappearing) {
      exclusions += "${MessageTable.EXPIRES_IN} > 0 OR ${MessageTable.EXPIRE_STARTED} > 0"
      if (CollieFlags.localDisappearingMessages) {
        exclusions += "${MessageTable.LOCAL_EXPIRES_IN} > 0 OR ${MessageTable.LOCAL_EXPIRE_STARTED} > 0"
      }
    }
    if (viewOnce) exclusions += "${MessageTable.VIEW_ONCE} = 1"
    if (exclusions.isEmpty()) return false

    return SignalDatabase.readableDatabase.select(MessageTable.ID)
      .from(MessageTable.TABLE_NAME)
      .where("${MessageTable.THREAD_ID} = ? AND ${MessageTable.STORY_TYPE} = 0 AND ${MessageTable.PARENT_STORY_ID} <= 0 AND ${MessageTable.READ} = 0 AND (${exclusions.joinToString(" OR ")})", threadId)
      .limit(1)
      .run()
      .use { it.moveToFirst() }
  }
}
