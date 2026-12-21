/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.reactions

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.libsignal.zkgroup.groups.GroupMasterKey
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroup
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.ReactionRecord
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.GroupTestingUtils
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.testing.actions.scrollToDescendant
import org.thoughtcrime.securesms.util.DynamicTheme
import org.thoughtcrime.securesms.util.ThemePalettes
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class ExpandedReactionsDeviceTest {

  @get:Rule(order = 0)
  val animations = DisableAnimationsRule()

  @get:Rule(order = 1)
  val harness = SignalActivityRule(othersCount = 12, networkEnabled = false)

  private val instrumentation = InstrumentationRegistry.getInstrumentation()

  @Test
  fun expandedReactionsRenderAllEmojisHighlightSenderAndAvoidRareStateOverlap() {
    assumeTrue("Expanded message reactions flag must be enabled", CollieFlags.expandedMessageReactions)

    val aliceId = harness.others[0]
    val bobId = harness.others[1]
    val carolId = harness.others[2]
    val daveId = harness.others[3]
    val eveId = harness.others[4]
    val frankId = harness.others[5]
    val graceId = harness.others[6]
    val heidiId = harness.others[7]
    val ivanId = harness.others[8]
    val judyId = harness.others[9]
    val karlId = harness.others[10]
    val liamId = harness.others[11]
    val selfId = harness.self.id

    SignalDatabase.recipients.setProfileName(aliceId, ProfileName.fromParts("Alice", ""))
    val alice = Recipient.resolved(aliceId)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(alice)

    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val previousAutoLock = ScreenLockController.autoLock
    val previousLockAtStart = ScreenLockController.lockScreenAtStart
    val previousTheme = SignalStore.settings.theme
    val previousPureBlack = ThemePalettes.isPureBlackEnabled(harness.context)
    val insertedIds = mutableListOf<Long>()

    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      ScreenLockController.enableAutoLock(false)
      ScreenLockController.lockScreenAtStart = false

      val baseTime = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(5)

      val incomingBody = "Does this reaction layout work for everyone?"
      val incomingId = SignalDatabase.messages.insertMessageInbox(
        IncomingMessage(
          type = MessageType.NORMAL,
          from = aliceId,
          sentTimeMillis = baseTime,
          serverTimeMillis = baseTime,
          receivedTimeMillis = baseTime + 1_000L,
          body = incomingBody
        ),
        threadId
      ).get().messageId
      insertedIds += incomingId

      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("👍", aliceId, baseTime + 10, baseTime + 10))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("👍", bobId, baseTime + 20, baseTime + 20))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("❤️", selfId, baseTime + 30, baseTime + 30))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("😂", carolId, baseTime + 40, baseTime + 40))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("🎉", daveId, baseTime + 50, baseTime + 50))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("🔥", eveId, baseTime + 60, baseTime + 60))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("🙏", frankId, baseTime + 70, baseTime + 70))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("🤩", graceId, baseTime + 80, baseTime + 80))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("🚀", heidiId, baseTime + 90, baseTime + 90))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("✨", ivanId, baseTime + 95, baseTime + 95))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("🎯", judyId, baseTime + 96, baseTime + 96))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("🌟", karlId, baseTime + 97, baseTime + 97))
      SignalDatabase.reactions.addReaction(MessageId(incomingId), ReactionRecord("👏", liamId, baseTime + 98, baseTime + 98))

      val shortIncomingBody = "ok"
      val shortIncomingId = SignalDatabase.messages.insertMessageInbox(
        IncomingMessage(
          type = MessageType.NORMAL,
          from = aliceId,
          sentTimeMillis = baseTime + 10_000L,
          serverTimeMillis = baseTime + 10_000L,
          receivedTimeMillis = baseTime + 11_000L,
          body = shortIncomingBody
        ),
        threadId
      ).get().messageId
      insertedIds += shortIncomingId

      SignalDatabase.reactions.addReaction(MessageId(shortIncomingId), ReactionRecord("👍", aliceId, baseTime + 110, baseTime + 110))
      SignalDatabase.reactions.addReaction(MessageId(shortIncomingId), ReactionRecord("❤️", bobId, baseTime + 120, baseTime + 120))
      SignalDatabase.reactions.addReaction(MessageId(shortIncomingId), ReactionRecord("😂", carolId, baseTime + 130, baseTime + 130))
      SignalDatabase.reactions.addReaction(MessageId(shortIncomingId), ReactionRecord("🎉", daveId, baseTime + 140, baseTime + 140))
      SignalDatabase.reactions.addReaction(MessageId(shortIncomingId), ReactionRecord("🔥", eveId, baseTime + 150, baseTime + 150))
      SignalDatabase.reactions.addReaction(MessageId(shortIncomingId), ReactionRecord("🚀", frankId, baseTime + 160, baseTime + 160))

      val outgoingBody = "Ship it!"
      val outgoingId = SignalDatabase.messages.insertMessageOutbox(
        OutgoingMessage.text(alice, outgoingBody, expiresIn = 0L, sentTimeMillis = baseTime + 20_000L),
        threadId
      ).messageId
      insertedIds += outgoingId
      SignalDatabase.messages.markAsSent(outgoingId)

      SignalDatabase.reactions.addReaction(MessageId(outgoingId), ReactionRecord("🔥", selfId, baseTime + 210, baseTime + 210))
      SignalDatabase.reactions.addReaction(MessageId(outgoingId), ReactionRecord("👍", aliceId, baseTime + 220, baseTime + 220))
      SignalDatabase.reactions.addReaction(MessageId(outgoingId), ReactionRecord("🎉", bobId, baseTime + 230, baseTime + 230))
      SignalDatabase.reactions.addReaction(MessageId(outgoingId), ReactionRecord("👏", carolId, baseTime + 240, baseTime + 240))
      SignalDatabase.reactions.addReaction(MessageId(outgoingId), ReactionRecord("💯", daveId, baseTime + 250, baseTime + 250))

      val failedBody = "Retry me"
      val failedId = SignalDatabase.messages.insertMessageOutbox(
        OutgoingMessage.text(alice, failedBody, expiresIn = 0L, sentTimeMillis = baseTime + 30_000L),
        threadId
      ).messageId
      insertedIds += failedId
      SignalDatabase.messages.markAsSentFailed(failedId)

      SignalDatabase.reactions.addReaction(MessageId(failedId), ReactionRecord("😮", aliceId, baseTime + 310, baseTime + 310))
      SignalDatabase.reactions.addReaction(MessageId(failedId), ReactionRecord("👀", bobId, baseTime + 320, baseTime + 320))
      SignalDatabase.reactions.addReaction(MessageId(failedId), ReactionRecord("🙏", carolId, baseTime + 330, baseTime + 330))
      SignalDatabase.reactions.addReaction(MessageId(failedId), ReactionRecord("🔥", selfId, baseTime + 340, baseTime + 340))
      SignalDatabase.reactions.addReaction(MessageId(failedId), ReactionRecord("💡", daveId, baseTime + 350, baseTime + 350))

      val intent = ConversationIntents.createBuilderSync(harness.context, aliceId, threadId).build()

      applyTheme(SettingsValues.Theme.LIGHT, pureBlack = false)
      verifyConversationInTheme(intent, incomingBody, failedBody, "expanded_reactions_light.png")

      applyTheme(SettingsValues.Theme.DARK, pureBlack = false)
      verifyConversationInTheme(intent, incomingBody, failedBody, "expanded_reactions_dark.png")

      applyTheme(SettingsValues.Theme.DARK, pureBlack = true)
      verifyConversationInTheme(intent, incomingBody, failedBody, "expanded_reactions_pure_black.png")

      // Group chat with visible sender avatar + quoted reply (legacy/media ConversationItem)
      val selfMember = GroupTestingUtils.member(Recipient.self().requireAci())
      val decryptedGroup = DecryptedGroup.Builder()
        .members(listOf(selfMember) + harness.others.map { GroupTestingUtils.member(Recipient.resolved(it).requireAci(), role = Member.Role.DEFAULT) })
        .revision(0)
        .title("Design Crew")
        .build()
      val groupId = SignalDatabase.groups.create(GroupMasterKey(Random.nextBytes(GroupMasterKey.SIZE)), decryptedGroup, null)!!
      val groupRecipientId = SignalDatabase.recipients.getOrInsertFromGroupId(groupId)
      SignalDatabase.recipients.setProfileSharing(groupRecipientId, true)
      val groupRecipient = Recipient.resolved(groupRecipientId)
      val groupThreadId = SignalDatabase.threads.getOrCreateThreadIdFor(groupRecipient)

      val groupShortBody = "ok"
      val groupShortId = SignalDatabase.messages.insertMessageInbox(
        IncomingMessage(
          type = MessageType.NORMAL,
          from = aliceId,
          groupId = groupId,
          sentTimeMillis = baseTime + 40_000L,
          serverTimeMillis = baseTime + 40_000L,
          receivedTimeMillis = baseTime + 41_000L,
          body = groupShortBody
        ),
        groupThreadId
      ).get().messageId
      insertedIds += groupShortId

      val groupEmojis = listOf("👍", "❤️", "😂", "🎉", "🔥", "🙏", "🤩", "🚀", "✨", "🎯", "🌟", "👏")
      groupEmojis.forEachIndexed { index, emoji ->
        SignalDatabase.reactions.addReaction(
          MessageId(groupShortId),
          ReactionRecord(emoji, harness.others[index], baseTime + 410 + index, baseTime + 410 + index)
        )
      }

      val quotedReplyBody = "Quoted reply with 6 reactions"
      val quote = QuoteModel(baseTime + 40_000L, aliceId, groupShortBody, QuoteMissingState.None, null, null, QuoteModel.Type.NORMAL, null)
      val quotedReplyId = SignalDatabase.messages.insertMessageOutbox(
        OutgoingMessage.text(groupRecipient, quotedReplyBody, expiresIn = 0L, sentTimeMillis = baseTime + 50_000L).copy(outgoingQuote = quote),
        groupThreadId
      ).messageId
      insertedIds += quotedReplyId
      SignalDatabase.messages.markAsSent(quotedReplyId)

      listOf(
        "🔥" to selfId,
        "👍" to aliceId,
        "🎉" to bobId,
        "👏" to carolId,
        "💯" to daveId,
        "🚀" to eveId
      ).forEachIndexed { index, (emoji, author) ->
        SignalDatabase.reactions.addReaction(
          MessageId(quotedReplyId),
          ReactionRecord(emoji, author, baseTime + 510 + index, baseTime + 510 + index)
        )
      }

      val groupIntent = ConversationIntents.createBuilderSync(harness.context, groupRecipientId, groupThreadId).build()
      applyTheme(SettingsValues.Theme.DARK, pureBlack = false)
      verifyGroupAndQuotedConversation(groupIntent, groupShortBody, quotedReplyBody, "expanded_reactions_group_dark.png")
    } finally {
      insertedIds.forEach { SignalDatabase.messages.deleteMessage(it) }
      applyTheme(previousTheme, pureBlack = previousPureBlack)
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      ScreenLockController.enableAutoLock(previousAutoLock)
      ScreenLockController.lockScreenAtStart = previousLockAtStart
    }
  }

  private fun applyTheme(theme: SettingsValues.Theme, pureBlack: Boolean) {
    SignalStore.settings.theme = theme
    ThemePalettes.setPureBlack(harness.context, pureBlack)
    instrumentation.runOnMainSync {
      DynamicTheme.setDefaultDayNightMode(harness.context)
    }
    instrumentation.waitForIdleSync()
  }

  private fun verifyConversationInTheme(
    intent: Intent,
    incomingBody: String,
    failedBody: String,
    screenshotName: String
  ) {
    val launchIntent = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    harness.context.startActivity(launchIntent)
    scrollToDescendant(R.id.conversation_item_recycler, withText(failedBody), timeoutMs = 20_000)
    SystemClock.sleep(500)

    val activity = getResumedActivity()
    assertNotNull("Conversation activity should be resumed", activity)

    try {
      instrumentation.runOnMainSync {
        val root = activity!!.window.decorView

        val incomingRow = findRowContainingText(root, incomingBody)
        assertNotNull("Incoming row should be visible", incomingRow)
        val incomingReactions = incomingRow!!.findViewById<ReactionsConversationView>(R.id.conversation_item_reactions)
          ?: incomingRow.findViewById(R.id.reactions_view)
        assertNotNull("Incoming reactions view should exist", incomingReactions)
        assertEquals("All 12 distinct emoji pills should render without +N collapsing", 12, incomingReactions!!.childCount)
        assertTrue(
          "12 pills on a phone viewport should wrap onto multiple rows (height=${incomingReactions.height})",
          incomingReactions.height > incomingReactions.getChildAt(0).height
        )

        for (i in 0 until incomingReactions.childCount) {
          val countText = incomingReactions.getChildAt(i).findViewById<TextView>(R.id.reactions_pill_count)?.text?.toString().orEmpty()
          assertFalse("No pill should collapse into +N: $countText", countText.startsWith("+"))
        }

        val failedRow = findRowContainingText(root, failedBody)
        assertNotNull("Failed outgoing row should be visible", failedRow)
        val failedReactions = failedRow!!.findViewById<ReactionsConversationView>(R.id.conversation_item_reactions)
          ?: failedRow.findViewById(R.id.reactions_view)
        val failedAlert = failedRow.findViewById<View>(R.id.conversation_item_alert)
          ?: failedRow.findViewById(R.id.indicators_parent)

        assertNotNull("Failed row reactions should exist", failedReactions)
        assertEquals("All 5 distinct emoji pills should render on failed message", 5, failedReactions!!.childCount)

        if (failedAlert != null && failedAlert.isVisible) {
          val reactionsRect = Rect()
          val alertRect = Rect()
          failedReactions.getGlobalVisibleRect(reactionsRect)
          failedAlert.getGlobalVisibleRect(alertRect)
          assertFalse(
            "Reactions ($reactionsRect) must not overlap AlertView ($alertRect)",
            Rect.intersects(reactionsRect, alertRect)
          )
        }
      }

      captureScreenshot(activity!!, screenshotName)
    } finally {
      instrumentation.runOnMainSync {
        if (!activity!!.isFinishing && !activity.isDestroyed) {
          activity.finish()
        }
      }
      instrumentation.waitForIdleSync()
      SystemClock.sleep(300)
    }
  }

  private fun verifyGroupAndQuotedConversation(
    intent: Intent,
    shortIncomingBody: String,
    quotedReplyBody: String,
    screenshotName: String
  ) {
    val launchIntent = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    harness.context.startActivity(launchIntent)
    scrollToDescendant(R.id.conversation_item_recycler, withText(quotedReplyBody), timeoutMs = 20_000)
    SystemClock.sleep(500)

    val activity = getResumedActivity()
    assertNotNull("Group conversation activity should be resumed", activity)

    try {
      instrumentation.runOnMainSync {
        val root = activity!!.window.decorView

        val shortRow = findRowContainingText(root, shortIncomingBody)
        assertNotNull("Group incoming short row should be visible", shortRow)
        val shortReactions = shortRow!!.findViewById<ReactionsConversationView>(R.id.conversation_item_reactions)
          ?: shortRow.findViewById(R.id.reactions_view)
        val avatar = shortRow.findViewById<View>(R.id.contact_photo)

        assertNotNull("Group incoming reactions should exist", shortReactions)
        assertEquals("All 12 distinct emoji pills should render on group incoming short message", 12, shortReactions!!.childCount)
        assertTrue(
          "12 pills in group chat should wrap onto multiple rows (height=${shortReactions.height})",
          shortReactions.height > shortReactions.getChildAt(0).height
        )
        assertNotNull("Group avatar should exist", avatar)
        assertTrue("Group avatar should be visible", avatar!!.isVisible)

        val reactionsRect = Rect()
        val avatarRect = Rect()
        shortReactions.getGlobalVisibleRect(reactionsRect)
        avatar.getGlobalVisibleRect(avatarRect)
        assertFalse(
          "Group reactions ($reactionsRect) must not overlap sender avatar ($avatarRect)",
          Rect.intersects(reactionsRect, avatarRect)
        )

        val quotedRow = findRowContainingText(root, quotedReplyBody)
        assertNotNull("Quoted outgoing row should be visible", quotedRow)
        val quotedReactions = quotedRow!!.findViewById<ReactionsConversationView>(R.id.conversation_item_reactions)
          ?: quotedRow.findViewById(R.id.reactions_view)
        assertNotNull("Quoted reply reactions should exist", quotedReactions)
        assertEquals("All 6 distinct emoji pills should render on quoted reply", 6, quotedReactions!!.childCount)
      }

      captureScreenshot(activity!!, screenshotName)
    } finally {
      instrumentation.runOnMainSync {
        if (!activity!!.isFinishing && !activity.isDestroyed) {
          activity.finish()
        }
      }
      instrumentation.waitForIdleSync()
      SystemClock.sleep(300)
    }
  }

  private fun getResumedActivity(): Activity? {
    var resumed: Activity? = null
    instrumentation.runOnMainSync {
      resumed = ActivityLifecycleMonitorRegistry.getInstance()
        .getActivitiesInStage(Stage.RESUMED)
        .firstOrNull()
    }
    return resumed
  }

  private fun findRowContainingText(root: View, text: String): ViewGroup? {
    val bodyViews = ArrayList<View>()
    root.findViewsWithText(bodyViews, text, View.FIND_VIEWS_WITH_TEXT)
    val bodyView = bodyViews.firstOrNull { it.id == R.id.conversation_item_body } ?: bodyViews.firstOrNull() ?: return null
    var current: View? = bodyView
    while (current != null) {
      if (current is ViewGroup &&
        (current.findViewById<View>(R.id.conversation_item_reactions) != null ||
          current.findViewById<View>(R.id.reactions_view) != null)
      ) {
        return current
      }
      current = current.parent as? View
    }
    return null
  }

  private fun captureScreenshot(activity: Activity, fileName: String) {
    var previousFlags = 0
    instrumentation.runOnMainSync {
      previousFlags = activity.window.attributes.flags
      activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    instrumentation.waitForIdleSync()
    SystemClock.sleep(300)

    try {
      val bitmap = instrumentation.uiAutomation.takeScreenshot()
      assertNotNull("Screenshot bitmap should not be null", bitmap)
      val outDir = File(harness.context.getExternalFilesDir(null), "expanded_reactions_screenshots")
      outDir.mkdirs()
      val outFile = File(outDir, fileName)
      outFile.outputStream().use { stream ->
        assertTrue(bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, stream))
      }
    } finally {
      instrumentation.runOnMainSync {
        if (!activity.isDestroyed && (previousFlags and WindowManager.LayoutParams.FLAG_SECURE != 0)) {
          activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
      }
    }
  }
}
