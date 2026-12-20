/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.chatlist

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.database.MessageTestHelper
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testing.SignalActivityRule

@RunWith(AndroidJUnit4::class)
class ChatListArchiveGestureDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)
  @get:Rule val compose = createEmptyComposeRule()

  @Test
  fun inboxSwipeHonorsThePreferenceAfterReturningFromSettings() {
    assumeTrue(CollieFlags.disableSwipeToArchive)
    val previous = SignalStore.settings.swipeToArchive
    val sender = harness.others.first()
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(sender, false)
    val tag = ChatListTestTags.thread(threadId)
    try {
      MessageTestHelper.insertIncoming(sender, body = "Archive this chat", threadId = threadId)
      SignalDatabase.threads.update(threadId, false)
      SignalStore.settings.swipeToArchive = false
      ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
        lateinit var model: ChatListViewModel
        scenario.onActivity { activity ->
          val factory = viewModelFactory { initializer { ChatListViewModel(isArchived = false, savedStateHandle = SavedStateHandle()) } }
          model = ViewModelProvider(activity, factory)[ChatListViewModel::class.java]
          activity.setContent {
            SignalTheme {
              ChatListScreen(state = model.state.collectAsState().value, onEvent = model::onEvent, modifier = Modifier.systemBarsPadding())
            }
          }
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        val row = compose.onNodeWithTag(tag)
        row.performTouchInput { swipeRight(startX = left + 20f, endX = right - 20f, durationMillis = 400) }
        row.assertIsDisplayed()
        assertFalse(SignalDatabase.threads.isArchived(sender))

        SignalStore.settings.swipeToArchive = true
        model.onEvent(ChatListEvent.ScreenResumed)
        compose.waitUntil(15_000) { model.state.value.isSwipeEnabled }
        compose.waitForIdle()
        row.performTouchInput { swipeRight(startX = left + 20f, endX = right - 20f, durationMillis = 400) }
        compose.waitUntil(15_000) { SignalDatabase.threads.isArchived(sender) }
      }
    } finally {
      SignalStore.settings.swipeToArchive = previous
      SignalDatabase.threads.deleteConversations(setOf(threadId), syncThreadDeletes = false)
    }
  }
}
