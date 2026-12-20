/*
 * Copyright 2026 Collie Messenger
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.starred

import android.app.Activity
import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.LifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.bumptech.glide.RequestManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.CoreUiDependenciesRule
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.util.logging.Log
import org.signal.emoji.EmojiDependencies
import org.signal.emoji.EmojiSource
import org.signal.storage.keyvalue.LabsValues
import org.signal.storage.keyvalue.UiHintValues
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.avatar.fallback.FallbackAvatar
import org.thoughtcrime.securesms.conversation.v2.ConversationAdapterV2
import org.thoughtcrime.securesms.conversation.ConversationItem
import org.thoughtcrime.securesms.conversation.ConversationItemDisplayMode
import org.thoughtcrime.securesms.conversation.ConversationMessage
import org.thoughtcrime.securesms.conversation.colors.ChatColors
import org.thoughtcrime.securesms.conversation.colors.Colorizer
import org.thoughtcrime.securesms.conversation.mutiselect.MultiselectCollection
import org.thoughtcrime.securesms.conversation.mutiselect.MultiselectPart
import org.thoughtcrime.securesms.conversation.v2.items.V2ConversationContext
import org.thoughtcrime.securesms.conversation.v2.items.V2ConversationItemTextOnlyViewHolder
import org.thoughtcrime.securesms.conversation.v2.items.bridge
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.StoryType
import org.thoughtcrime.securesms.databinding.V2ConversationItemMediaIncomingBinding
import org.thoughtcrime.securesms.databinding.V2ConversationItemTextOnlyIncomingBinding
import org.thoughtcrime.securesms.mms.SlideDeck
import org.thoughtcrime.securesms.dependencies.EmojiDependenciesProvider
import org.thoughtcrime.securesms.keyvalue.AccountValues
import org.thoughtcrime.securesms.keyvalue.InternalValues
import org.thoughtcrime.securesms.keyvalue.MiscellaneousValues
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.main.ChatDropdownItems
import org.thoughtcrime.securesms.main.MainToolbarCallback
import org.thoughtcrime.securesms.main.MainToolbarState
import org.thoughtcrime.securesms.recipients.LiveRecipient
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testutil.EmptyLogger
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import java.util.Locale
import java.util.Optional

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StarredMessagesUxPolishTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @get:Rule
  val coreUiDependenciesRule = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  @get:Rule
  val signalStore = MockSignalStoreRule(
    relaxed = setOf(
      InternalValues::class,
      SettingsValues::class,
      AccountValues::class,
      MiscellaneousValues::class,
      UiHintValues::class
    )
  )

  private lateinit var themedContext: ContextThemeWrapper
  private lateinit var labs: LabsValues

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    EmojiDependencies.testInject(ApplicationProvider.getApplicationContext(), EmojiDependenciesProvider)
    val emojiSource = EmojiSource.loadAssetBasedEmojis()
    mockkObject(EmojiSource)
    every { EmojiSource.latest } returns emojiSource
    every { signalStore.settings.isPreferSystemEmoji } returns true
    every { signalStore.settings.messageFontSize } returns 16
    every { signalStore.settings.isIncognitoKeyboardEnabled } returns false
    every { signalStore.account.isRegistered } returns true
    themedContext = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.TextSecure_LightTheme)
    labs = mockk(relaxed = true)
    every { SignalStore.labs } returns labs
  }

  @After
  fun tearDown() {
    unmockkObject(EmojiSource)
  }

  @Test
  fun `main toolbar overflow menu uses Starred messages label without Labs suffix`() {
    every { labs.starredMessages } returns true
    var starredClicked = false
    val callback = mockk<MainToolbarCallback>(relaxed = true) {
      every { onStarredMessagesClick() } answers { starredClicked = true }
    }

    composeTestRule.setContent {
      SignalTheme(isDarkMode = false, incognitoKeyboardEnabled = false) {
        Column {
          ChatDropdownItems(
            state = MainToolbarState(),
            callback = callback,
            onOptionSelected = {}
          )
        }
      }
    }

    composeTestRule.onNodeWithText("Starred messages").assertIsDisplayed().performClick()
    assertTrue(starredClicked)
    assertTrue(composeTestRule.onAllNodesWithText("Starred messages (Labs)").fetchSemanticsNodes().isEmpty())
  }

  @Test
  fun `main toolbar overflow menu hides Starred messages when labs flag is disabled`() {
    every { labs.starredMessages } returns false
    val callback = mockk<MainToolbarCallback>(relaxed = true)

    composeTestRule.setContent {
      SignalTheme(isDarkMode = false, incognitoKeyboardEnabled = false) {
        Column {
          ChatDropdownItems(
            state = MainToolbarState(),
            callback = callback,
            onOptionSelected = {}
          )
        }
      }
    }

    assertTrue(composeTestRule.onAllNodesWithText("Starred messages").fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText("Starred messages (Labs)").fetchSemanticsNodes().isEmpty())
  }

  @Test
  fun `inline unstar button is visible in Starred mode and invokes unstar without triggering item click`() {
    val item = inflateConversationItem()
    var itemClicked = false
    val unstarredIds = mutableListOf<Long>()
    val listener = StarredMessageClickListener(
      onItemClick = { itemClicked = true },
      onQuoteClick = {},
      onUnstarMessage = { unstarredIds += it },
      context = themedContext
    )
    item.setEventListener(listener)
    item.setOnClickListener { listener.onItemClick(item.getMultiselectPartForLatestTouch()) }

    bindItem(item, messageId = 77L, displayMode = ConversationItemDisplayMode.Starred)

    val wrapper = item.findViewById<View>(R.id.conversation_item_starred_source_wrapper)
    val unstarButton = item.findViewById<ImageButton>(R.id.conversation_item_starred_unstar_button)

    assertNotNull(wrapper)
    assertNotNull(unstarButton)
    assertEquals(View.VISIBLE, wrapper.visibility)
    assertEquals(View.VISIBLE, unstarButton.visibility)
    assertEquals(
      themedContext.getString(R.string.CollieStarredMessages__unstar),
      unstarButton.contentDescription.toString()
    )
    assertEquals("Unstar", unstarButton.contentDescription.toString())
    val expectedTouchTargetPx = (48 * themedContext.resources.displayMetrics.density).toInt()
    assertTrue(unstarButton.layoutParams.width >= expectedTouchTargetPx)
    assertTrue(unstarButton.layoutParams.height >= expectedTouchTargetPx)

    unstarButton.performClick()

    assertEquals(listOf(77L), unstarredIds)
    assertEquals(false, itemClicked)
  }

  @Test
  fun `inline unstar button is not shown in Standard display mode and hides when recycled from Starred mode`() {
    val item = inflateConversationItem()
    val listener = mockk<ConversationAdapterV2.ItemClickListener>(relaxed = true)
    item.setEventListener(listener)

    bindItem(item, messageId = 10L, displayMode = ConversationItemDisplayMode.Standard)
    assertNull(item.findViewById<View>(R.id.conversation_item_starred_unstar_button))

    bindItem(item, messageId = 11L, displayMode = ConversationItemDisplayMode.Starred)
    val unstarButton = item.findViewById<ImageButton>(R.id.conversation_item_starred_unstar_button)
    assertNotNull(unstarButton)
    assertEquals(View.VISIBLE, unstarButton.visibility)

    item.unbind()
    unstarButton.performClick()
    verify(exactly = 0) { listener.onUnstarMessageClicked(any()) }

    bindItem(item, messageId = 11L, displayMode = ConversationItemDisplayMode.Starred)
    assertEquals(View.VISIBLE, unstarButton.visibility)

    bindItem(item, messageId = 12L, displayMode = ConversationItemDisplayMode.Standard)
    assertEquals(View.GONE, item.findViewById<View>(R.id.conversation_item_starred_source_wrapper).visibility)
    assertEquals(View.GONE, unstarButton.visibility)
    unstarButton.performClick()
    verify(exactly = 0) { listener.onUnstarMessageClicked(any()) }
  }

  @Test
  fun `reattaching cached Starred ConversationItem restores inline unstar listener without rebinding`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val container = FrameLayout(activity)
    activity.setContentView(container)

    val item = inflateConversationItem()
    val listener = mockk<ConversationAdapterV2.ItemClickListener>(relaxed = true)
    item.setEventListener(listener)

    bindItem(item, messageId = 88L, displayMode = ConversationItemDisplayMode.Starred)
    val unstarButton = item.findViewById<ImageButton>(R.id.conversation_item_starred_unstar_button)
    assertNotNull(unstarButton)

    container.addView(item)
    container.removeView(item)

    unstarButton.performClick()
    verify(exactly = 0) { listener.onUnstarMessageClicked(any()) }

    container.addView(item)
    unstarButton.performClick()
    verify(exactly = 1) { listener.onUnstarMessageClicked(88L) }

    container.removeView(item)
    bindItem(item, messageId = 89L, displayMode = ConversationItemDisplayMode.Standard)
    container.addView(item)
    unstarButton.performClick()
    verify(exactly = 1) { listener.onUnstarMessageClicked(any()) }
  }

  @Test
  fun `v2 bridges expose inline unstar button and ViewHolder toggles visibility and click forwarding by display mode`() {
    val inflater = LayoutInflater.from(themedContext)
    val textOnlyBridge = V2ConversationItemTextOnlyIncomingBinding.inflate(inflater).bridge()
    val mediaBridge = V2ConversationItemMediaIncomingBinding.inflate(inflater).bridge()

    val mediaUnstar = mediaBridge.textBridge.starredSourceUnstarButton
    assertNotNull(mediaUnstar)
    assertEquals(View.GONE, mediaUnstar!!.visibility)
    assertEquals("Unstar", mediaUnstar.contentDescription.toString())

    val textUnstar = textOnlyBridge.starredSourceUnstarButton
    assertNotNull(textUnstar)
    assertEquals(View.GONE, textUnstar!!.visibility)
    assertEquals("Unstar", textUnstar.contentDescription.toString())

    val clickListener = mockk<ConversationAdapterV2.ItemClickListener>(relaxed = true)
    var currentDisplayMode: ConversationItemDisplayMode = ConversationItemDisplayMode.Starred
    val v2Context = mockk<V2ConversationContext>(relaxed = true) {
      every { displayMode } answers { currentDisplayMode }
      every { this@mockk.clickListener } returns clickListener
      every { requestManager } returns mockk<RequestManager>(relaxed = true)
      every { selectedItems } returns emptySet()
    }

    val holder = V2ConversationItemTextOnlyViewHolder<DummyMappingModel>(textOnlyBridge, v2Context)
    holder.conversationMessage = createConversationMessage(messageId = 91L)

    holder.presentStarredSource()
    assertEquals(View.VISIBLE, textOnlyBridge.starredSourceWrapper?.visibility)
    assertEquals(View.VISIBLE, textUnstar.visibility)

    textUnstar.performClick()
    verify(exactly = 1) { clickListener.onUnstarMessageClicked(91L) }

    currentDisplayMode = ConversationItemDisplayMode.Standard
    holder.presentStarredSource()
    assertEquals(View.GONE, textOnlyBridge.starredSourceWrapper?.visibility)
    assertEquals(View.GONE, textUnstar.visibility)

    textUnstar.performClick()
    verify(exactly = 1) { clickListener.onUnstarMessageClicked(91L) }
  }

  private class DummyMappingModel : org.thoughtcrime.securesms.util.adapter.mapping.MappingModel<DummyMappingModel> {
    override fun areItemsTheSame(newItem: DummyMappingModel): Boolean = true
    override fun areContentsTheSame(newItem: DummyMappingModel): Boolean = true
  }

  private fun inflateConversationItem(): ConversationItem {
    return LayoutInflater.from(themedContext)
      .inflate(R.layout.conversation_item_received_text_only, null, false) as ConversationItem
  }

  private fun createConversationMessage(messageId: Long): ConversationMessage {
    val senderLive = mockk<LiveRecipient>(relaxed = true)
    val sender = mockk<Recipient>(relaxed = true) {
      every { id } returns RecipientId.from(1L)
      every { live() } returns senderLive
      every { resolve() } returns this
      every { getShortDisplayName(any()) } returns "Alice"
      every { getDisplayName(any()) } returns "Alice"
      every { isGroup } returns false
      every { isReleaseNotes } returns false
      every { isSelf } returns false
      every { chatColors } returns ChatColors.forColor(ChatColors.Id.BuiltIn, 0xFF3A76F0.toInt())
      every { contactPhoto } returns null
      every { getFallbackAvatar() } returns FallbackAvatar.Transparent
      every { badges } returns emptyList()
    }
    every { senderLive.get() } returns sender
    val threadRecipientLive = mockk<LiveRecipient>(relaxed = true)
    val threadRecipient = mockk<Recipient>(relaxed = true) {
      every { id } returns RecipientId.from(2L)
      every { live() } returns threadRecipientLive
      every { resolve() } returns this
      every { getShortDisplayName(any()) } returns "Book Club"
      every { getDisplayName(any()) } returns "Book Club"
      every { isGroup } returns true
      every { isReleaseNotes } returns false
      every { isSelf } returns false
      every { chatColors } returns ChatColors.forColor(ChatColors.Id.BuiltIn, 0xFF3A76F0.toInt())
      every { contactPhoto } returns null
      every { getFallbackAvatar() } returns FallbackAvatar.Transparent
      every { badges } returns emptyList()
    }
    every { threadRecipientLive.get() } returns threadRecipient
    val messageRecord = mockk<MmsMessageRecord>(relaxed = true) {
      every { id } returns messageId
      every { fromRecipient } returns sender
      every { toRecipient } returns threadRecipient
      every { isOutgoing } returns false
      every { isStarred } returns true
      every { isSecure } returns true
      every { isPending } returns false
      every { isFailed } returns false
      every { isUpdate } returns false
      every { isRemoteDelete } returns false
      every { isRateLimited } returns false
      every { isMms } returns true
      every { isViewOnce } returns false
      every { slideDeck } returns SlideDeck()
      every { sharedContacts } returns emptyList()
      every { linkPreviews } returns emptyList()
      every { quote } returns null
      every { storyType } returns StoryType.NONE
      every { parentStoryId } returns null
      every { giftBadge } returns null
      every { payment } returns null
      every { call } returns null
      every { poll } returns null
      every { body } returns "Hello starred world"
      every { getDisplayBody(any()) } returns android.text.SpannableString("Hello starred world")
      every { dateSent } returns 1_700_000_000_000L
      every { dateReceived } returns 1_700_000_000_000L
      every { timestamp } returns 1_700_000_000_000L
      every { reactions } returns emptyList()
      every { messageExtras } returns null
    }
    val multiselectPart = mockk<MultiselectPart>(relaxed = true) {
      every { getMessageRecord() } returns messageRecord
    }
    return mockk<ConversationMessage>(relaxed = true) {
      every { this@mockk.messageRecord } returns messageRecord
      every { this@mockk.threadRecipient } returns threadRecipient
      every { deletedByRecipient } returns null
      every { memberLabel } returns null
      every { hasStyleLinks() } returns false
      every { getDisplayBody(any()) } returns android.text.SpannableString("Hello starred world")
      every { hasBeenQuoted() } returns false
      every { hasBeenScheduled() } returns false
      every { bottomButton } returns null
      every { multiselectCollection } returns MultiselectCollection.Single(multiselectPart)
    }
  }

  private fun bindItem(
    item: ConversationItem,
    messageId: Long,
    displayMode: ConversationItemDisplayMode
  ) {
    val conversationMessage = createConversationMessage(messageId)
    val threadRecipient = conversationMessage.threadRecipient
    val lifecycleOwner = mockk<LifecycleOwner>(relaxed = true)
    val requestManager = mockk<RequestManager>(relaxed = true)
    val colorizer = mockk<Colorizer>(relaxed = true)

    item.bind(
      lifecycleOwner,
      conversationMessage,
      Optional.empty(),
      Optional.empty(),
      requestManager,
      Locale.US,
      emptySet(),
      threadRecipient,
      null,
      false,
      false,
      true,
      false,
      colorizer,
      displayMode
    )
  }
}
