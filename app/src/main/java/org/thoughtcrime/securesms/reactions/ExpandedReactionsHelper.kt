/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.reactions

import org.signal.core.models.recipients.RecipientId
import org.signal.emoji.EmojiUtil
import org.thoughtcrime.securesms.database.model.ReactionRecord

/**
 * Pure aggregation and flow-wrapping layout helpers for [ReactionsConversationView].
 */
object ExpandedReactionsHelper {

  data class ReactionPillModel(
    val baseEmoji: String?,
    @JvmField val displayEmoji: String?,
    @JvmField val count: Int,
    val lastSeen: Long,
    @JvmField val userWasSender: Boolean,
    val messageSenderReacted: Boolean
  ) : Comparable<ReactionPillModel> {

    override fun compareTo(other: ReactionPillModel): Int {
      if (count != other.count) {
        return count.compareTo(other.count)
      }
      return lastSeen.compareTo(other.lastSeen)
    }
  }

  data class FlowChildSize(
    val width: Int,
    val height: Int,
    val marginStart: Int,
    val marginEnd: Int
  )

  data class FlowPlacement(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
  )

  data class FlowLayoutResult(
    val width: Int,
    val height: Int,
    val rowCount: Int,
    val placements: List<FlowPlacement>
  )

  private class MutableReaction(
    val baseEmoji: String,
    var displayEmoji: String,
    var count: Int,
    var lastSeen: Long,
    var userWasSender: Boolean,
    var messageSenderReacted: Boolean
  ) {
    fun update(displayEmoji: String, lastSeen: Long, isSelf: Boolean, isMessageSender: Boolean) {
      if (!this.userWasSender) {
        if (isSelf || lastSeen > this.lastSeen) {
          this.displayEmoji = displayEmoji
        }
      }
      this.count += 1
      this.lastSeen = maxOf(this.lastSeen, lastSeen)
      this.userWasSender = this.userWasSender || isSelf
      this.messageSenderReacted = this.messageSenderReacted || isMessageSender
    }

    fun toModel(): ReactionPillModel = ReactionPillModel(
      baseEmoji = baseEmoji,
      displayEmoji = displayEmoji,
      count = count,
      lastSeen = lastSeen,
      userWasSender = userWasSender,
      messageSenderReacted = messageSenderReacted
    )
  }

  @JvmStatic
  @JvmOverloads
  fun buildSortedReactionPills(
    records: List<ReactionRecord>,
    selfId: RecipientId,
    messageSenderId: RecipientId?,
    expanded: Boolean,
    canonicalizer: (String) -> String = EmojiUtil::getCanonicalRepresentation
  ): List<ReactionPillModel> {
    if (records.isEmpty()) {
      return emptyList()
    }

    val counters = LinkedHashMap<String, MutableReaction>()

    for (record in records) {
      val baseEmoji = canonicalizer(record.emoji)
      val isSelf = selfId == record.author
      val isMessageSender = messageSenderId != null && messageSenderId == record.author
      val existing = counters[baseEmoji]

      if (existing == null) {
        counters[baseEmoji] = MutableReaction(
          baseEmoji = baseEmoji,
          displayEmoji = record.emoji,
          count = 1,
          lastSeen = record.dateReceived,
          userWasSender = isSelf,
          messageSenderReacted = isMessageSender
        )
      } else {
        existing.update(
          displayEmoji = record.emoji,
          lastSeen = record.dateReceived,
          isSelf = isSelf,
          isMessageSender = isMessageSender
        )
      }
    }

    val reactions = counters.values.map { it.toModel() }.sortedDescending()

    if (expanded || reactions.size <= 3) {
      return reactions
    }

    val mergedOverflow = reactions.drop(2).fold(
      ReactionPillModel(
        baseEmoji = null,
        displayEmoji = null,
        count = 0,
        lastSeen = 0L,
        userWasSender = false,
        messageSenderReacted = false
      )
    ) { acc, item ->
      ReactionPillModel(
        baseEmoji = null,
        displayEmoji = null,
        count = acc.count + item.count,
        lastSeen = maxOf(acc.lastSeen, item.lastSeen),
        userWasSender = acc.userWasSender || item.userWasSender,
        messageSenderReacted = acc.messageSenderReacted || item.messageSenderReacted
      )
    }

    return listOf(reactions[0], reactions[1], mergedOverflow)
  }

  @JvmStatic
  fun computeFlowLayout(
    children: List<FlowChildSize>,
    maxWidth: Int,
    rowSpacing: Int,
    alignEnd: Boolean,
    isLtr: Boolean
  ): FlowLayoutResult {
    if (children.isEmpty()) {
      return FlowLayoutResult(width = 0, height = 0, rowCount = 0, placements = emptyList())
    }

    val effectiveMaxWidth = if (maxWidth > 0) maxWidth else Int.MAX_VALUE
    val rows = ArrayList<MutableList<Int>>()
    val rowWidths = ArrayList<Int>()
    val rowHeights = ArrayList<Int>()

    var currentRow = ArrayList<Int>()
    var currentRowWidth = 0
    var currentRowHeight = 0

    for (index in children.indices) {
      val child = children[index]
      val childSpan = child.marginStart + child.width + child.marginEnd

      if (currentRow.isNotEmpty() && currentRowWidth + childSpan > effectiveMaxWidth) {
        rows.add(currentRow)
        rowWidths.add(currentRowWidth)
        rowHeights.add(currentRowHeight)

        currentRow = ArrayList()
        currentRowWidth = 0
        currentRowHeight = 0
      }

      currentRow.add(index)
      currentRowWidth += childSpan
      currentRowHeight = maxOf(currentRowHeight, child.height)
    }

    if (currentRow.isNotEmpty()) {
      rows.add(currentRow)
      rowWidths.add(currentRowWidth)
      rowHeights.add(currentRowHeight)
    }

    val totalWidth = rowWidths.maxOrNull() ?: 0
    val totalHeight = rowHeights.sum() + (rows.size - 1).coerceAtLeast(0) * rowSpacing
    val placements = arrayOfNulls<FlowPlacement>(children.size)

    val placeFromRight = if (isLtr) alignEnd else !alignEnd
    var top = 0

    for (rowIndex in rows.indices) {
      val row = rows[rowIndex]
      val rowWidth = rowWidths[rowIndex]
      val rowHeight = rowHeights[rowIndex]

      if (isLtr) {
        var x = if (placeFromRight) totalWidth - rowWidth else 0
        for (childIndex in row) {
          val child = children[childIndex]
          val left = x + child.marginStart
          val childTop = top + (rowHeight - child.height) / 2
          placements[childIndex] = FlowPlacement(
            left = left,
            top = childTop,
            right = left + child.width,
            bottom = childTop + child.height
          )
          x += child.marginStart + child.width + child.marginEnd
        }
      } else {
        var rightEdge = if (placeFromRight) totalWidth else rowWidth
        for (childIndex in row) {
          val child = children[childIndex]
          val right = rightEdge - child.marginStart
          val left = right - child.width
          val childTop = top + (rowHeight - child.height) / 2
          placements[childIndex] = FlowPlacement(
            left = left,
            top = childTop,
            right = right,
            bottom = childTop + child.height
          )
          rightEdge -= child.marginStart + child.width + child.marginEnd
        }
      }

      top += rowHeight + rowSpacing
    }

    return FlowLayoutResult(
      width = totalWidth,
      height = totalHeight,
      rowCount = rows.size,
      placements = placements.map { it!! }
    )
  }
}
