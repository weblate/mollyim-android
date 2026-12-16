/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.collie.criteria

import android.app.Application
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.thoughtcrime.securesms.components.settings.app.chats.folders.ChatFolderRecord
import org.thoughtcrime.securesms.components.settings.app.chats.folders.ChatFoldersRepository
import org.thoughtcrime.securesms.components.settings.app.chats.folders.CollieChatFacts
import org.thoughtcrime.securesms.components.settings.app.chats.folders.CollieChatFolderEvaluator
import org.thoughtcrime.securesms.components.settings.app.chats.folders.CollieChatFolderRulesStore
import org.thoughtcrime.securesms.components.settings.app.chats.folders.CollieGroupSizeRule
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.CollieChatFolderValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.thoughtcrime.securesms.testutil.SnapshotKeyValuePersistentStorage

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class SmartChatTabsCriteriaBridgeTest {
  @get:Rule val recipients = RecipientTestRule(mockSignalStoreCompanion = true)

  @Before
  fun setUp() {
    mockkObject(CollieFlags)
    every { CollieFlags.smartChatTabs } returns true
    every { CollieFlags.criteriaRuleBuilder } returns true
  }

  @After
  fun tearDown() {
    unmockkObject(CollieFlags)
  }

  @Test fun `landed evaluator and compiled rules agree for folder facts`() {
    val folders = listOf(
      ChatFolderRecord(showIndividualChats = true, showGroupChats = true),
      ChatFolderRecord(showGroupChats = true, groupSizeRule = CollieGroupSizeRule(maxMembers = 6), showUnread = true, showMutedChats = false, includedChats = listOf(10), excludedChats = listOf(11)),
      ChatFolderRecord(showGroupChats = true, groupSizeRule = CollieGroupSizeRule()),
      ChatFolderRecord(includedChats = listOf(10), excludedChats = listOf(10))
    )
    for (folder in folders) {
      val criteria = requireNotNull(SmartChatTabsCriteriaBridge.fromRecord(folder))
      assertEquals(folder, SmartChatTabsCriteriaBridge.applyToRecord(criteria, folder))
      for (kind in CollieChatFacts.Kind.entries) for (count in listOf(0, 1, 6, 7)) for (unread in listOf(false, true)) for (muted in listOf(false, true)) for (id in listOf(10L, 11L, 12L)) {
        val facts = CollieChatFacts(id, id, kind, count, unread, muted)
        assertEquals("$folder / $facts", CollieChatFolderEvaluator.matches(folder, facts), ChatFolderCriteriaAdapter.evaluateChatFolderWithVisibility(criteria, SmartChatTabsCriteriaBridge.item(facts)).visible)
      }
    }
    assertNull(SmartChatTabsCriteriaBridge.fromRecord(ChatFolderRecord(folderType = ChatFolderRecord.FolderType.ALL)))
    val original = ChatFolderRecord(showIndividualChats = true)
    val criteria = requireNotNull(SmartChatTabsCriteriaBridge.fromRecord(original))
    assertNull(SmartChatTabsCriteriaBridge.applyToRecord(criteria.copy(spec = criteria.spec.copy(alwaysIncludeIds = listOf("not-a-thread-id"))), original))
  }

  @Test fun `persisted local overlay reloads before recompiling criteria`() {
    ChatFoldersRepository.createFolder(ChatFolderRecord(name = "Small", showGroupChats = true, showMutedChats = false, groupSizeRule = CollieGroupSizeRule(maxMembers = 6)), emptySet(), emptySet())
    val before = SignalDatabase.chatFolders.getCurrentChatFolders().single { it.name == "Small" }
    val beforeCriteria = requireNotNull(SmartChatTabsCriteriaBridge.fromRecord(before))
    // Reopen the stored JSON in a fresh key-value instance and drop the process-local cache.
    val persisted = requireNotNull(recipients.signalStore.collieChatFolders.overlayJson)
    val data = KeyValueDataSet().apply { putString(CollieChatFolderValues.OVERLAY, persisted) }
    val reopened = CollieChatFolderValues(KeyValueStore(SnapshotKeyValuePersistentStorage(data), Runnable::run))
    every { SignalStore.collieChatFolders } returns reopened
    CollieChatFolderRulesStore::class.java.getDeclaredField("cachedJson").apply { isAccessible = true }.set(null, null)
    CollieChatFolderRulesStore::class.java.getDeclaredField("cachedOverlay").apply { isAccessible = true }.set(null, CollieChatFolderRulesStore.Overlay())
    val after = SignalDatabase.chatFolders.getCurrentChatFolders().single { it.name == "Small" }
    val afterCriteria = requireNotNull(SmartChatTabsCriteriaBridge.fromRecord(after))
    assertEquals(before.groupSizeRule, after.groupSizeRule)
    assertEquals(beforeCriteria.spec, afterCriteria.spec)
    assertEquals(beforeCriteria.visibility, afterCriteria.visibility)
    assertEquals(after, SmartChatTabsCriteriaBridge.applyToRecord(afterCriteria, after))
    assertEquals(emptyList<String>(), recipients.signalStore.collieChatFolders.keysToIncludeInBackup)
  }
}
