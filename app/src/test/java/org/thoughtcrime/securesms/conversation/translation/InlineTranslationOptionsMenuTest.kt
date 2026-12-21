/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.app.Application
import android.graphics.Typeface
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.ContextThemeWrapper
import android.view.MenuInflater
import android.view.View
import android.widget.PopupMenu
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.reactivex.rxjava3.core.Observable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.concurrent.LifecycleDisposable
import org.signal.storage.keyvalue.LabsValues
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.ConversationOptionsMenu
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.messagerequests.MessageRequestState
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class InlineTranslationOptionsMenuTest {

  @get:Rule
  val signalStore = MockSignalStoreRule()

  private lateinit var themedContext: ContextThemeWrapper

  @Before
  fun setUp() {
    mockkObject(CollieFlags)
    every { SignalStore.labs } returns mockk<LabsValues>(relaxed = true) {
      every { individualChatPlaintextExport } returns false
    }
    val app = ApplicationProvider.getApplicationContext<Application>()
    themedContext = ContextThemeWrapper(app, com.google.android.material.R.style.Theme_Material3_Light)
  }

  @After
  fun tearDown() {
    unmockkObject(CollieFlags)
  }

  @Test
  fun hidesTranslationToggleWhenBetaFlagIsDisabled() {
    every { CollieFlags.inlineTranslation } returns false
    val callback = mockCallback(showToggle = true, isActive = false)
    val menu = createMenu(callback)

    assertNull(menu.findItem(R.id.menu_inline_translation))
  }

  @Test
  fun hidesTranslationToggleWhenSnapshotDisablesIt() {
    every { CollieFlags.inlineTranslation } returns true
    val callback = mockCallback(showToggle = false, isActive = false)
    val menu = createMenu(callback)

    assertNull(menu.findItem(R.id.menu_inline_translation))
  }

  @Test
  fun showsItalicTranslateMessagesWhenInactiveAndDispatchesCallback() {
    every { CollieFlags.inlineTranslation } returns true
    val callback = mockCallback(showToggle = true, isActive = false)
    val provider = ConversationOptionsMenu.Provider(themedContext, callback, LifecycleDisposable(), afterFirstRenderMode = true)
    val menu = PopupMenu(themedContext, View(themedContext)).menu

    provider.onCreateMenu(menu, MenuInflater(themedContext))

    val item = menu.findItem(R.id.menu_inline_translation)
    assertNotNull(item)
    val title = item.title
    assertEquals(themedContext.getString(R.string.InlineTranslation__menu_translate), title.toString())
    assertItalicSpan(title)

    assertTrue(provider.onMenuItemSelected(item))
    verify(exactly = 1) { callback.handleInlineTranslationToggle() }
  }

  @Test
  fun showsItalicTranslationOptionsWhenActive() {
    every { CollieFlags.inlineTranslation } returns true
    val callback = mockCallback(showToggle = true, isActive = true)
    val menu = createMenu(callback)

    val item = menu.findItem(R.id.menu_inline_translation)
    assertNotNull(item)
    val title = item.title
    assertEquals(themedContext.getString(R.string.InlineTranslation__menu_options), title.toString())
    assertItalicSpan(title)
  }

  private fun createMenu(callback: ConversationOptionsMenu.Callback) =
    PopupMenu(themedContext, View(themedContext)).menu.also { menu ->
      ConversationOptionsMenu.Provider(themedContext, callback, LifecycleDisposable(), afterFirstRenderMode = true)
        .onCreateMenu(menu, MenuInflater(themedContext))
    }

  private fun assertItalicSpan(title: CharSequence?) {
    val spanned = title as? Spanned
    assertNotNull("Collie menu item title must be a Spanned with italic styling", spanned)
    val spans = spanned!!.getSpans(0, spanned.length, StyleSpan::class.java)
    assertTrue(
      "Expected an italic StyleSpan covering the full menu title",
      spans.any { it.style == Typeface.ITALIC && spanned.getSpanStart(it) == 0 && spanned.getSpanEnd(it) == spanned.length }
    )
  }

  private fun mockCallback(showToggle: Boolean, isActive: Boolean): ConversationOptionsMenu.Callback {
    val recipient = mockk<Recipient>(relaxed = true) {
      every { isGroup } returns false
      every { isSelf } returns false
      every { isReleaseNotes } returns false
      every { isBlocked } returns false
      every { isMuted } returns false
      every { expiresInSeconds } returns 0
      every { contactUri } returns null
      every { hasE164 } returns false
      every { shouldShowE164 } returns false
    }
    val snapshot = ConversationOptionsMenu.Snapshot(
      recipient = recipient,
      isPushAvailable = true,
      canShowAsBubble = Observable.just(false),
      isActiveGroup = false,
      isActiveV2Group = false,
      isInActiveGroup = false,
      hasActiveGroupCall = false,
      distributionType = 0,
      threadId = 1L,
      messageRequestState = MessageRequestState.NONE,
      isInBubble = false,
      showInlineTranslationToggle = showToggle,
      isInlineTranslationActive = isActive
    )
    return mockk(relaxed = true) {
      every { getSnapshot() } returns snapshot
    }
  }
}
