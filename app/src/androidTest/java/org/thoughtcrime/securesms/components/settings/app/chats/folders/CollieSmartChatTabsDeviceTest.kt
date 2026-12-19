/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.chats.folders

import android.app.Activity
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.hamcrest.Matchers.allOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.libsignal.zkgroup.groups.GroupMasterKey
import org.signal.storageservice.storage.protos.groups.Member
import org.signal.storageservice.storage.protos.groups.local.DecryptedGroup
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.chatlist.ChatListScreen
import org.thoughtcrime.securesms.chatlist.ChatListTestTags
import org.thoughtcrime.securesms.chatlist.ChatListViewModel
import org.thoughtcrime.securesms.collie.criteria.ui.CollieRuleBuilderTestTags
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.database.GroupReceiptTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.GroupTestingUtils
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * Drives smart chat tabs on a device with the shared acceptance chats. Optional capture checkpoints
 * allow screenshots to be taken from the device session.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class CollieSmartChatTabsDeviceTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 12, networkEnabled = false)

  @get:Rule
  val animations = DisableAnimationsRule()

  @get:Rule
  val compose = createEmptyComposeRule()

  private val context get() = harness.context

  private var bookClubThread = 0L
  private var familyThread = 0L
  private var workThread = 0L
  private var nightShiftThread = 0L
  private var directThread = 0L
  private var extraThread = 0L
  private var screenSecurity = true
  private var previousOverlay: String? = null
  private lateinit var smallId: ChatFolderId
  private lateinit var unreadId: ChatFolderId

  @Before
  fun seed() {
    assumeTrue("Requires TrailBlazer Beta smartChatTabs", CollieFlags.smartChatTabs)
    previousOverlay = org.thoughtcrime.securesms.keyvalue.SignalStore.collieChatFolders.overlayJson
    screenSecurity = org.thoughtcrime.securesms.keyvalue.SignalStore.settings.isScreenSecurityEnabled
    org.thoughtcrime.securesms.keyvalue.SignalStore.settings.isScreenSecurityEnabled = false
    val others = harness.others
    bookClubThread = group("Book club", others.subList(0, 5))
    familyThread = group("Family", others.subList(0, 11))
    workThread = group("Work", others.subList(0, 3))
    nightShiftThread = group("Night shift", others.subList(3, 6))
    SignalDatabase.recipients.setMuted(SignalDatabase.threads.getRecipientIdForThreadId(nightShiftThread)!!, Long.MAX_VALUE)
    directThread = incoming(others[11])

    val small = ChatFolderRecord(name = "Small", showGroupChats = true, showMutedChats = false, groupSizeRule = CollieGroupSizeRule(maxMembers = 6))
    ChatFoldersRepository.createFolder(small, setOf(Recipient.resolved(SignalDatabase.threads.getRecipientIdForThreadId(familyThread)!!)), setOf(Recipient.resolved(SignalDatabase.threads.getRecipientIdForThreadId(workThread)!!)))
    smallId = small.chatFolderId
    val unread = ChatFolderRecord(name = "Unread", showUnread = true, showIndividualChats = true, showGroupChats = true)
    unreadId = unread.chatFolderId
    ChatFoldersRepository.createFolder(unread, emptySet(), emptySet())
    ChatFoldersRepository.saveCatchAll(CollieCatchAllConfig(mode = CollieCatchAllMode.UNCATEGORIZED, hideWhenEmpty = true))
  }

  @After
  fun resetRules() {
    SignalDatabase.chatFolders.getCurrentChatFolders().filter { (::smallId.isInitialized && it.chatFolderId == smallId) || (::unreadId.isInitialized && it.chatFolderId == unreadId) }.forEach { ChatFoldersRepository.deleteFolder(it) }
    SignalDatabase.threads.deleteConversations(setOf(bookClubThread, familyThread, workThread, nightShiftThread, directThread, extraThread).filter { it > 0 }.toSet(), syncThreadDeletes = false)
    org.thoughtcrime.securesms.keyvalue.SignalStore.collieChatFolders.overlayJson = previousOverlay
    org.thoughtcrime.securesms.keyvalue.SignalStore.settings.isScreenSecurityEnabled = screenSecurity
  }

  @Test
  fun legacyAllChatsRemainsVisible() {
    ChatFoldersRepository.saveCatchAll(CollieCatchAllConfig())
    ActivityScenario.launch(MainActivity::class.java).use {
      val all = context.getString(R.string.ChatFoldersFragment__all_chats)
      awaitTab(all)
      captureCheckpoint("legacy-all")
    }
  }

  @Test
  fun composeCatchAllFallsBackWhenEmptyAndReturnsWithoutStealingSelection() {
    val folders = SignalDatabase.chatFolders.getCurrentChatFolders()
    val catchAllTag = ChatListTestTags.folder(folders.single { it.folderType == ChatFolderRecord.FolderType.ALL }.id)
    val smallTag = ChatListTestTags.folder(folders.single { it.chatFolderId == smallId }.id)
    ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
      scenario.onActivity { activity ->
        val factory = viewModelFactory { initializer { ChatListViewModel(isArchived = false, savedStateHandle = SavedStateHandle()) } }
        val model = ViewModelProvider(activity, factory)[ChatListViewModel::class.java]
        activity.setContent {
          SignalTheme {
            ChatListScreen(state = model.state.collectAsState().value, onEvent = model::onEvent, modifier = Modifier.systemBarsPadding())
          }
        }
      }

      awaitNode(catchAllTag)
      compose.onNodeWithText(context.getString(R.string.CollieSmartTabs__other)).assertIsDisplayed()
      ChatFoldersRepository.saveCatchAll(CollieCatchAllConfig(mode = CollieCatchAllMode.UNCATEGORIZED, customName = "Later", hideWhenEmpty = true))
      compose.waitUntil(15_000) { compose.onAllNodesWithText("Later").fetchSemanticsNodes().isNotEmpty() }
      compose.onNodeWithText("Later").assertIsDisplayed()
      compose.onNodeWithTag(catchAllTag).performClick().assertIsSelected()
      captureCheckpoint("compose-later")

      SignalDatabase.threads.setArchived(setOf(workThread, nightShiftThread, directThread), true)
      compose.waitUntil(15_000) { compose.onAllNodesWithTag(catchAllTag).fetchSemanticsNodes().isEmpty() }
      compose.onNodeWithTag(smallTag).assertIsSelected()
      captureCheckpoint("compose-hidden")

      extraThread = incoming(harness.others[10])
      awaitNode(catchAllTag)
      compose.onNodeWithText("Later").assertIsDisplayed()
      compose.onNodeWithTag(smallTag).assertIsSelected()
      captureCheckpoint("compose-returned")
    }
  }

  @Test
  fun smartTabsFilterEditAndHideOther() {
    val other = context.getString(R.string.CollieSmartTabs__other)

      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      awaitTab("Small")
      awaitTab(other)
      assertEquals(listOf("Small", "Unread", other), tabNames())

      withScreenSecurityDisabled {
        captureCheckpoint("small")
        clickTab(other)
        awaitListContains("Work", "Night shift")
        captureCheckpoint("other")

        onView(allOf(withId(R.id.name), withText(other), isDescendantOfA(withId(R.id.chat_folder_list)))).perform(longClick())
        onView(withText(context.getString(R.string.CollieSmartTabs__edit_catch_all_tab))).inRoot(isPlatformPopup()).perform(click())
        awaitNode(CollieSmartTabsTestTags.MODE_UNCATEGORIZED)
        compose.onNodeWithTag(CollieSmartTabsTestTags.MODE_UNCATEGORIZED).assertIsSelected()
        compose.onNodeWithTag(CollieSmartTabsTestTags.NAME).assertIsDisplayed()
        captureCheckpoint("catch-all-editor")
        compose.onNodeWithTag(CollieSmartTabsTestTags.MODE_ALL).performClick()
        compose.onNodeWithTag(CollieSmartTabsTestTags.CANCEL).performClick()
        compose.onNodeWithText(context.getString(R.string.CreateFoldersFragment__discard_changes_title)).assertIsDisplayed()
        captureCheckpoint("catch-all-discard")
        compose.onNodeWithText(context.getString(R.string.CreateFoldersFragment__discard)).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(CollieSmartTabsTestTags.SAVE).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() }
        onView(allOf(withId(R.id.name), withText(other), isDescendantOfA(withId(R.id.chat_folder_list)))).perform(longClick())
        onView(withText(context.getString(R.string.CollieSmartTabs__edit_catch_all_tab))).inRoot(isPlatformPopup()).perform(click())
        awaitNode(CollieSmartTabsTestTags.MODE_UNCATEGORIZED)
        compose.onNodeWithTag(CollieSmartTabsTestTags.MODE_UNCATEGORIZED).assertIsSelected()
        compose.onNodeWithTag(CollieSmartTabsTestTags.SAVE).assertIsNotEnabled()
        compose.onNodeWithTag(CollieSmartTabsTestTags.NAME_COUNT, useUnmergedTree = true).assertTextEquals("0 / 32")
        compose.onNodeWithTag(CollieSmartTabsTestTags.NAME).performTextReplacement("Later")
        closeSoftKeyboard()
        compose.onNodeWithTag(CollieSmartTabsTestTags.NAME_COUNT, useUnmergedTree = true).assertTextEquals("5 / 32")
        compose.onNodeWithTag(CollieSmartTabsTestTags.NAME_CLEAR, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(CollieSmartTabsTestTags.SAVE).assertIsEnabled()
        captureCheckpoint("catch-all-polished")
        compose.onNodeWithTag(CollieSmartTabsTestTags.NAME_CLEAR, useUnmergedTree = true).performClick()
        compose.onNodeWithTag(CollieSmartTabsTestTags.SAVE).assertIsNotEnabled()
        compose.onNodeWithTag(CollieSmartTabsTestTags.CANCEL).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(CollieSmartTabsTestTags.SAVE).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() }
      }

      // Categorize everything left in Other: it hides and the list falls back to the first visible tab.
      SignalDatabase.threads.setArchived(setOf(workThread, nightShiftThread, directThread), true)
      compose.waitUntil(15_000) { tabNames() == listOf("Small", "Unread") }
      compose.waitUntil(15_000) { selectedTabName() == "Small" }
      captureCheckpoint("other-hidden")

      // A new uncategorized chat brings Other back at the end.
      extraThread = incoming(harness.others[10])
      compose.waitUntil(15_000) { tabNames() == listOf("Small", "Unread", other) }
      compose.waitUntil(15_000) { selectedTabName() == "Small" }
      captureCheckpoint("other-returned")
    }
  }

  @Test
  fun folderSettingsShowRulesAndLiveCount() {
    ActivityScenario.launch<Activity>(AppSettingsActivity.chatFolders(context)).use {
      val other = context.getString(R.string.CollieSmartTabs__other)
      compose.waitUntil(15_000) { compose.onAllNodesWithText(other).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
      compose.onNodeWithText("Groups (≤ 6) · +1 included · −1 excluded").assertIsDisplayed()
      captureCheckpoint("folder-settings")
    }

    val smallFolderId = SignalDatabase.chatFolders.getCurrentChatFolders().single { it.chatFolderId == smallId }.id
    ActivityScenario.launch<Activity>(AppSettingsActivity.createChatFolder(context, smallFolderId, null)).use {
      awaitNode(CollieSmartTabsTestTags.MATCH_COUNT)
      compose.onNodeWithTag(CollieSmartTabsTestTags.GROUPS_PREFIX + "small").assertIsSelected()
      compose.waitUntil(15_000) { matchCount().startsWith("Matches 2 chats (direct: 0, groups: 2)") }
      captureCheckpoint("small-rule")
      compose.onNodeWithTag(CollieSmartTabsTestTags.MAX_FIELD).performTextReplacement("")
      closeSoftKeyboard()
      compose.waitForIdle()
      pressBack()
      val discardTitle = context.getString(R.string.CreateFoldersFragment__discard_changes_title)
      compose.waitUntil(10_000) { compose.onAllNodesWithText(discardTitle).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
      compose.onNodeWithText(discardTitle).assertIsDisplayed()
      captureCheckpoint("rule-discard")
      compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
      compose.onNodeWithTag(CollieSmartTabsTestTags.MAX_FIELD).performTextReplacement("6")
      closeSoftKeyboard()

      compose.onNode(hasTestTag(CollieSmartTabsTestTags.GROUPS_PREFIX + "large")).performClick()
      compose.waitUntil(15_000) { matchCount().startsWith("Matches 1 chat (direct: 0, groups: 1)") }
      captureCheckpoint("large-rule")
    }
  }

  @Test
  fun advancedRulesBuilderInFolderEditor() {
    assumeTrue("Requires TrailBlazer Beta criteriaRuleBuilder", CollieFlags.criteriaRuleBuilder)
    val smallFolderId = SignalDatabase.chatFolders.getCurrentChatFolders().single { it.chatFolderId == smallId }.id
    ActivityScenario.launch<Activity>(AppSettingsActivity.createChatFolder(context, smallFolderId, null)).use {
      withScreenSecurityDisabled {
        awaitNode(CollieSmartTabsTestTags.ADVANCED_RULES)
        compose.onNodeWithTag(CollieSmartTabsTestTags.ADVANCED_RULES).performClick()
        awaitNode(CollieSmartTabsTestTags.SIMPLE_RULES)
        awaitNode(CollieRuleBuilderTestTags.MATCH_MODE_TOGGLE)
        compose.onNodeWithTag(CollieRuleBuilderTestTags.MATCH_MODE_ALL).assertIsSelected()
        compose.onNodeWithTag(CollieRuleBuilderTestTags.item(bookClubThread.toString())).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag(CollieRuleBuilderTestTags.itemAvatar(bookClubThread.toString()), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag(CollieRuleBuilderTestTags.itemBadge(bookClubThread.toString()), useUnmergedTree = true)
          .assertTextEquals(context.getString(R.string.CollieRuleBuilder__match))
        compose.onNodeWithTag(CollieRuleBuilderTestTags.item(familyThread.toString())).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag(CollieRuleBuilderTestTags.itemBadge(familyThread.toString()), useUnmergedTree = true)
          .assertTextEquals(context.getString(R.string.CollieRuleBuilder__match))
        captureCheckpoint("advanced-rules-editor")

        compose.onNodeWithTag(CollieSmartTabsTestTags.SIMPLE_RULES).performScrollTo().performClick()
        awaitNode(CollieSmartTabsTestTags.MATCH_COUNT)
        compose.onNodeWithTag(CollieSmartTabsTestTags.GROUPS_PREFIX + "small").assertIsSelected()
        captureCheckpoint("back-to-simple-rules")
      }
    }
  }

  // region Fixture

  private fun group(title: String, members: List<RecipientId>): Long {
    val self = GroupTestingUtils.member(Recipient.self().requireAci())
    val decryptedGroup = DecryptedGroup.Builder()
      .members(listOf(self) + members.map { GroupTestingUtils.member(Recipient.resolved(it).requireAci(), role = Member.Role.DEFAULT) })
      .revision(0)
      .title(title)
      .build()
    val groupId = SignalDatabase.groups.create(GroupMasterKey(Random.nextBytes(GroupMasterKey.SIZE)), decryptedGroup, null)!!
    val recipientId = SignalDatabase.recipients.getOrInsertFromGroupId(groupId)
    SignalDatabase.recipients.setProfileSharing(recipientId, true)
    val recipient = Recipient.resolved(recipientId)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
    val messageId = SignalDatabase.messages.insertMessageOutbox(
      message = OutgoingMessage(recipient = recipient, body = "Hello $title", timestamp = System.currentTimeMillis(), isSecure = true),
      threadId = threadId,
      forceSms = false,
      defaultReceiptStatus = GroupReceiptTable.STATUS_UNKNOWN,
      insertListener = null
    ).messageId
    SignalDatabase.messages.markAsSent(messageId)
    SignalDatabase.threads.update(threadId, false)
    return threadId
  }

  private fun incoming(from: RecipientId): Long {
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(from, false)
    val now = System.currentTimeMillis()
    SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(type = MessageType.NORMAL, from = from, groupId = null, body = "Are you around?", sentTimeMillis = now, receivedTimeMillis = now, serverTimeMillis = now, isUnidentified = true),
      threadId
    )
    SignalDatabase.threads.update(threadId, false)
    return threadId
  }

  // endregion

  // region Conversation list

  private fun tabNames(): List<String> {
    val names = AtomicReference<List<String>>(emptyList())
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      val list = resumedActivity()?.findViewById<RecyclerView>(R.id.chat_folder_list)
      names.set(
        if (list == null || list.visibility != View.VISIBLE) {
          emptyList()
        } else {
          (0 until list.childCount).mapNotNull { list.getChildAt(it).findViewById<android.widget.TextView>(R.id.name)?.text?.toString() }
        }
      )
    }
    return names.get()
  }

  private fun selectedTabName(): String? {
    val name = AtomicReference<String?>()
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      val list = resumedActivity()?.findViewById<RecyclerView>(R.id.chat_folder_list) ?: return@runOnMainSync
      name.set((0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.isSelected }?.findViewById<android.widget.TextView>(R.id.name)?.text?.toString())
    }
    return name.get()
  }

  private fun awaitTab(name: String) {
    compose.waitUntil(20_000) { name in tabNames() }
  }

  private fun clickTab(name: String) {
    onView(allOf(withId(R.id.name), withText(name), isDescendantOfA(withId(R.id.chat_folder_list)))).perform(click())
    compose.waitUntil(10_000) { selectedTabName() == name }
  }

  private fun awaitListContains(vararg names: String) {
    compose.waitUntil(15_000) {
      val shown = AtomicBoolean()
      InstrumentationRegistry.getInstrumentation().runOnMainSync {
        val root = resumedActivity()?.window?.decorView ?: return@runOnMainSync
        shown.set(names.all { name -> root.findViewsWithTextCompat(name) })
      }
      shown.get()
    }
  }

  private fun View.findViewsWithTextCompat(text: String): Boolean {
    val found = ArrayList<View>()
    findViewsWithText(found, text, View.FIND_VIEWS_WITH_TEXT)
    return found.isNotEmpty()
  }

  private fun matchCount(): String {
    val nodes = compose.onAllNodesWithTag(CollieSmartTabsTestTags.MATCH_COUNT).fetchSemanticsNodes(atLeastOneRootRequired = false)
    return nodes.firstOrNull()?.config?.let { config ->
      config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }?.joinToString { it.text }
    } ?: ""
  }

  private fun awaitNode(tag: String) {
    compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
  }

  // endregion

  // region Screenshots

  private fun resumedActivity(): Activity? {
    return ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()
  }

  private fun onActivity(action: (Activity) -> Unit) {
    InstrumentationRegistry.getInstrumentation().runOnMainSync { resumedActivity()?.let(action) }
  }

  /** Screen security blanks screenshots; it is turned back on for every window that had it. */
  private fun withScreenSecurityDisabled(block: () -> Unit) {
    val secured = AtomicReference<Activity?>()
    onActivity { activity ->
      if (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
        secured.set(activity)
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
      }
    }
    try {
      block()
    } finally {
      InstrumentationRegistry.getInstrumentation().runOnMainSync {
        secured.get()?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
      }
    }
  }

  private fun captureCheckpoint(name: String) {
    if (InstrumentationRegistry.getArguments().getString("capture") == "true") {
      android.util.Log.i("SMART_TABS_CAPTURE", name)
      Thread.sleep(15000)
    }
  }

  // endregion
}
