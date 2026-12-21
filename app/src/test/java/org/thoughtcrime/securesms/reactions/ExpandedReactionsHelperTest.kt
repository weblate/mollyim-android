/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.reactions

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import org.junit.Test
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.database.model.ReactionRecord

class ExpandedReactionsHelperTest {

  private val selfId = RecipientId.from(1L)
  private val aliceId = RecipientId.from(2L)
  private val bobId = RecipientId.from(3L)
  private val carolId = RecipientId.from(4L)

  private fun reaction(emoji: String, author: RecipientId, timestamp: Long): ReactionRecord {
    return ReactionRecord(
      emoji = emoji,
      author = author,
      dateSent = timestamp,
      dateReceived = timestamp
    )
  }

  @Test
  fun `expanded mode shows all distinct reactions without +1 or +N collapsing`() {
    val records = listOf(
      reaction("👍", aliceId, 100L),
      reaction("❤️", bobId, 200L),
      reaction("😂", carolId, 300L),
      reaction("🎉", selfId, 400L),
      reaction("🔥", aliceId, 500L),
      reaction("🙏", bobId, 600L)
    )

    val pills = ExpandedReactionsHelper.buildSortedReactionPills(
      records = records,
      selfId = selfId,
      messageSenderId = aliceId,
      expanded = true,
      canonicalizer = { it }
    )

    assertThat(pills).hasSize(6)
    assertThat(pills.all { it.displayEmoji != null }).isTrue()
    assertThat(pills.map { it.displayEmoji }).isEqualTo(listOf("🙏", "🔥", "🎉", "😂", "❤️", "👍"))
  }

  @Test
  fun `legacy mode preserves 3-pill cap with overflow bubble`() {
    val records = listOf(
      reaction("👍", aliceId, 100L),
      reaction("❤️", bobId, 200L),
      reaction("😂", carolId, 300L),
      reaction("🎉", selfId, 400L)
    )

    val pills = ExpandedReactionsHelper.buildSortedReactionPills(
      records = records,
      selfId = selfId,
      messageSenderId = aliceId,
      expanded = false,
      canonicalizer = { it }
    )

    assertThat(pills).hasSize(3)
    assertThat(pills[0].displayEmoji).isEqualTo("🎉")
    assertThat(pills[1].displayEmoji).isEqualTo("😂")
    assertThat(pills[2].displayEmoji).isNull()
    assertThat(pills[2].count).isEqualTo(2)
  }

  @Test
  fun `marks pills reacted by the sender of an incoming message`() {
    val records = listOf(
      reaction("👍", aliceId, 100L),
      reaction("👍", bobId, 150L),
      reaction("❤️", selfId, 200L),
      reaction("😂", carolId, 300L)
    )

    val pills = ExpandedReactionsHelper.buildSortedReactionPills(
      records = records,
      selfId = selfId,
      messageSenderId = aliceId,
      expanded = true,
      canonicalizer = { it }
    )

    val thumbsUp = pills.first { it.displayEmoji == "👍" }
    val heart = pills.first { it.displayEmoji == "❤️" }
    val laugh = pills.first { it.displayEmoji == "😂" }

    assertThat(thumbsUp.count).isEqualTo(2)
    assertThat(thumbsUp.messageSenderReacted).isTrue()
    assertThat(thumbsUp.userWasSender).isFalse()

    assertThat(heart.messageSenderReacted).isFalse()
    assertThat(heart.userWasSender).isTrue()

    assertThat(laugh.messageSenderReacted).isFalse()
    assertThat(laugh.userWasSender).isFalse()
  }

  @Test
  fun `marks pills reacted by self on an outgoing message as messageSenderReacted`() {
    val records = listOf(
      reaction("🔥", selfId, 100L),
      reaction("🎉", bobId, 200L)
    )

    val pills = ExpandedReactionsHelper.buildSortedReactionPills(
      records = records,
      selfId = selfId,
      messageSenderId = selfId,
      expanded = true,
      canonicalizer = { it }
    )

    val fire = pills.first { it.displayEmoji == "🔥" }
    val party = pills.first { it.displayEmoji == "🎉" }

    assertThat(fire.messageSenderReacted).isTrue()
    assertThat(fire.userWasSender).isTrue()

    assertThat(party.messageSenderReacted).isFalse()
    assertThat(party.userWasSender).isFalse()
  }

  @Test
  fun `flow layout wraps on phone width and fits single row on tablet width`() {
    val pills = List(8) {
      ExpandedReactionsHelper.FlowChildSize(width = 40, height = 26, marginStart = 1, marginEnd = 1)
    }

    val phoneLayout = ExpandedReactionsHelper.computeFlowLayout(
      children = pills,
      maxWidth = 220,
      rowSpacing = 4,
      alignEnd = false,
      isLtr = true
    )

    assertThat(phoneLayout.rowCount).isEqualTo(2)
    assertThat(phoneLayout.width).isEqualTo(210)
    assertThat(phoneLayout.height).isEqualTo(56)
    assertThat(phoneLayout.placements[0].left).isEqualTo(1)
    assertThat(phoneLayout.placements[0].top).isEqualTo(0)
    assertThat(phoneLayout.placements[5].left).isEqualTo(1)
    assertThat(phoneLayout.placements[5].top).isEqualTo(30)

    val tabletLayout = ExpandedReactionsHelper.computeFlowLayout(
      children = pills,
      maxWidth = 500,
      rowSpacing = 4,
      alignEnd = false,
      isLtr = true
    )

    assertThat(tabletLayout.rowCount).isEqualTo(1)
    assertThat(tabletLayout.width).isEqualTo(336)
    assertThat(tabletLayout.height).isEqualTo(26)
  }

  @Test
  fun `flow layout right-aligns wrapped rows for outgoing messages in LTR`() {
    val pills = List(5) {
      ExpandedReactionsHelper.FlowChildSize(width = 40, height = 26, marginStart = 1, marginEnd = 1)
    }

    val outgoingLayout = ExpandedReactionsHelper.computeFlowLayout(
      children = pills,
      maxWidth = 130,
      rowSpacing = 4,
      alignEnd = true,
      isLtr = true
    )

    assertThat(outgoingLayout.rowCount).isEqualTo(2)
    assertThat(outgoingLayout.width).isEqualTo(126)
    // Row 2 has 2 pills (84px wide) and should align flush with the right edge (126px)
    assertThat(outgoingLayout.placements[3].left).isEqualTo(43)
    assertThat(outgoingLayout.placements[4].right).isEqualTo(125)
  }
}
