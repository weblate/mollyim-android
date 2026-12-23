/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.openActionBarOverflowOrOptionsMenu
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.hasSibling
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.collie.translation.ipc.v1.CapabilityChangeEvent
import org.collie.translation.ipc.v1.ITranslationCallback
import org.collie.translation.ipc.v1.SubmitAck
import org.collie.translation.ipc.v1.TranslationContract
import org.collie.translation.ipc.v1.TranslationRequest
import org.collie.translation.ipc.v1.TranslationResult
import org.collie.translation.ipc.v2.TranslationRequestV2
import org.collie.translation.ipc.v2.TranslationRouteMode
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.util.Hex
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.attachments.Attachment
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.components.settings.app.AppSettingsNavigationActivity
import org.thoughtcrime.securesms.components.settings.conversation.ConversationSettingsActivity
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.conversation.v2.ConversationAdapterV2
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.linkpreview.LinkPreview
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.testing.actions.scrollToDescendant
import java.security.MessageDigest
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

/** API 35 tests for the pinned development APKs and their supported provider states. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class InlineTranslationDeviceTest {
  @get:Rule
  val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  @Test
  fun originalStaysVisibleWhenOfflineTranslationIsEnabledAndTurnedOff() {
    assumeTrue("Run against the explicitly pinned development artifacts", CollieglotIdentity.configured)
    assertTrue("Install the approved Collieglot APK first", CollieglotIdentity(harness.context).service() != null)
    val fixture = routeFixture()
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val from = harness.others.single()
    val preferences = InlineTranslationPreferences(harness.context, from)
    assertNull(preferences.read())
    SignalDatabase.recipients.setProfileSharing(from, true)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(from))
    val now = System.currentTimeMillis()
    val disappearing = insert(from, threadId, now - 2, "Un mensaje temporal.", expiresIn = 60 * 60 * 1000)
    val viewOnce = insert(from, threadId, now - 1, "Un mensaje de una sola vista.", viewOnce = true)
    val ordinary = insert(from, threadId, now, fixture.original)
    SignalDatabase.threads.setRead(threadId)
    val capture = InstrumentationRegistry.getArguments().getString("collieglotCapture") == "true"
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled

    try {
      if (capture) instrumentation.runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = false }
      assertNull(InlineTranslationMessage.from(SignalDatabase.messages.getMessageRecord(disappearing)))
      assertNull(InlineTranslationMessage.from(SignalDatabase.messages.getMessageRecord(viewOnce)))
      val intent = ConversationIntents.createBuilder(harness.context, from, threadId).blockingGet().build()
      val original = withText(fixture.original)
      val translationBlock = allOf<View>(withId(R.id.conversation_item_translation_container), hasSibling(original))
      val translation = allOf<View>(withId(R.id.conversation_item_translation), isDescendantOfA(translationBlock))
      val headerLabel = allOf<View>(withId(R.id.conversation_item_translation_label), isDescendantOfA(translationBlock))
      val hideButton = allOf<View>(withId(R.id.conversation_item_translation_hide), isDescendantOfA(translationBlock))
      val device = UiDevice.getInstance(instrumentation)

      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        openConversation(scenario, intent)
        scrollToDescendant(R.id.conversation_item_recycler, original, timeoutMs = 20_000)
        onView(translationBlock).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(translation).check(matches(withEffectiveVisibility(Visibility.GONE)))
        assertFalse(device.hasObject(By.text(harness.context.getString(R.string.InlineTranslation__options))))
        if (capture) captureState("off")
      }

      enableDirectionThroughSettings(from, fixture.direction)
      assertEquals(fixture.direction, preferences.read())
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        openConversation(scenario, intent)
        scrollToDescendant(R.id.conversation_item_recycler, original, timeoutMs = 20_000)
        waitUntil("The visible message did not show an offline translation", 30_000) {
          var translated = false
          onView(translation).check { view, _ ->
            translated = allOf(isDisplayed(), withText(containsString(fixture.expected))).matches(view)
          }
          translated
        }
        assertTrue(
          "Active translation banner must appear below toolbar",
          device.wait(Until.hasObject(By.text(harness.context.getString(R.string.InlineTranslation__options))), 5_000L)
        )
        onView(original).check(matches(isDisplayed()))
        onView(headerLabel).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(hideButton).check(matches(allOf(isDisplayed(), withContentDescription(R.string.InlineTranslation__hide))))
        onView(allOf(withId(R.id.conversation_item_translation), isDisplayed())).check { view, error ->
          if (error != null) throw error
          val translated = view as TextView
          assertFalse("Translated text must not include legacy prefix", translated.text.toString().startsWith("Translation:"))
          val container = translated.parent.parent as View
          val bubble = container.parent as View
          val body = bubble.findViewById<TextView>(R.id.conversation_item_body)
          val footer = (bubble.parent as View).findViewById<TextView>(R.id.conversation_item_footer_date)
          assertEquals(body.currentTextColor, translated.currentTextColor)
          val translationPosition = IntArray(2).also(translated::getLocationOnScreen)
          val footerPosition = IntArray(2).also(footer::getLocationOnScreen)
          val lineBottom = translated.layout.getLineBottom(translated.lineCount - 1)
          assertTrue("The timestamp must sit below the translation text", translationPosition[1] + translated.totalPaddingTop + lineBottom <= footerPosition[1])
        }
        if (capture) captureState("translated")

        instrumentation.runOnMainSync { preferences.write(null) }
        onView(translationBlock).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(translation).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(original).check(matches(isDisplayed()))
        assertTrue(
          "Active translation banner must hide when turned off",
          device.wait(Until.gone(By.text(harness.context.getString(R.string.InlineTranslation__options))), 5_000L)
        )
      }
    } finally {
      instrumentation.runOnMainSync {
        preferences.write(null)
        if (capture) SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      }
      listOf(disappearing, viewOnce, ordinary).forEach { SignalDatabase.messages.deleteMessage(it) }
    }
  }

  @Test
  fun activeBannerHideTranslationUnavailableAndOptions() {
    assumeTrue("Run against the explicitly pinned development artifacts", CollieglotIdentity.configured)
    assertTrue("Install the approved Collieglot APK first", CollieglotIdentity(harness.context).service() != null)
    val fixture = routeFixture()
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val device = UiDevice.getInstance(instrumentation)
    val from = harness.others.single()
    val preferences = InlineTranslationPreferences(harness.context, from)
    assertNull(preferences.read())
    SignalDatabase.recipients.setProfileSharing(from, true)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(from))
    val now = System.currentTimeMillis()
    val firstId = insert(from, threadId, now - 1, fixture.original)
    val messages = mutableListOf(firstId)
    val capture = InstrumentationRegistry.getArguments().getString("collieglotCapture") == "true"
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled

    try {
      if (capture) instrumentation.runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = false }
      SignalDatabase.threads.setRead(threadId)
      enableDirectionThroughSettings(from, fixture.direction)
      assertEquals(fixture.direction, preferences.read())

      val intent = ConversationIntents.createBuilder(harness.context, from, threadId).blockingGet().build()
      val firstOriginal = allOf(withId(R.id.conversation_item_body), withText(fixture.original))
      val firstBlock = allOf<View>(withId(R.id.conversation_item_translation_container), hasSibling(firstOriginal))
      val firstTranslated = allOf<View>(withId(R.id.conversation_item_translation), isDescendantOfA(firstBlock))
      val firstHide = allOf<View>(withId(R.id.conversation_item_translation_hide), isDescendantOfA(firstBlock))

      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        openConversation(scenario, intent)
        scrollToDescendant(R.id.conversation_item_recycler, firstOriginal, timeoutMs = 20_000)

        // 1. Active banner + structured "Translated" inline block.
        waitUntil("The visible message did not render the structured translation block", 30_000) {
          var ready = false
          onView(firstTranslated).check { view, _ ->
            ready = allOf(isDisplayed(), withText(containsString(fixture.expected))).matches(view)
          }
          ready
        }
        assertTrue(
          "Active translation banner must be visible",
          device.wait(Until.hasObject(By.text(harness.context.getString(R.string.InlineTranslation__options))), 5_000L)
        )
        onView(allOf<View>(withId(R.id.conversation_item_translation_label), isDescendantOfA(firstBlock)))
          .check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(firstHide).check(matches(allOf(isDisplayed(), withContentDescription(R.string.InlineTranslation__hide))))
        if (capture) captureState("banner_and_translated")

        // 2. Per-message "Hide translation" hides the message block while banner remains active.
        onView(firstHide).perform(longClick())
        assertTrue(device.wait(Until.hasObject(By.text(harness.context.getString(android.R.string.copy))), 5_000L))
        assertTrue(device.hasObject(By.text(harness.context.getString(R.string.InlineTranslation__from, java.util.Locale.forLanguageTag(fixture.direction.source).displayName))))
        if (capture) captureState("translation_menu")
        device.pressBack()
        onView(firstHide).perform(click())
        if (capture) captureState("message_hidden")
        onView(firstHide).check(matches(withContentDescription(R.string.InlineTranslation__show)))
        onView(firstTranslated).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(firstHide).perform(click())
        onView(firstTranslated).check(matches(isDisplayed()))
        onView(firstOriginal).check(matches(isDisplayed()))
        assertTrue(
          "Banner must remain active after hiding one message's translation",
          device.hasObject(By.text(harness.context.getString(R.string.InlineTranslation__options)))
        )

        // 3. "Translation unavailable" + "Retry" / "Dismiss" error block and recovery.
        val failNext = java.util.concurrent.atomic.AtomicBoolean(true)
        scenario.onActivity { activity ->
          val rows = inlineRows(activity)
          val session = requireNotNull(rows.testField("session").get(rows) as? InlineTranslationSession)
          val activeSession = requireNotNull(session.testField("session").get(session))
          val caps = activeSession.testField("capabilities").get(activeSession) as InlineTranslationCapabilities
          val providerField = session.testField("provider")
          val real = providerField.get(session) as TranslationProviderConnection
          providerField.set(session, object : TranslationProviderConnection by real {
            override fun submitTranslation(request: TranslationRequest): SubmitAck? {
              if (failNext.get()) {
                return SubmitAck().apply {
                  statusCode = TranslationContract.STATUS_BUSY
                  capabilityEpoch = caps.capabilityEpoch
                  grantEpoch = caps.grantEpoch
                }
              }
              return real.submitTranslation(request)
            }
          })
        }

        val retrySentence = when (fixture.direction.source) {
          "es" -> "Buenas tardes."
          "de" -> "Guten Tag."
          else -> "Good afternoon."
        }
        val retryMessageId = insert(from, threadId, now, retrySentence)
        messages += retryMessageId
        val retryOriginal = allOf(withId(R.id.conversation_item_body), withText(retrySentence))
        val retryBlock = allOf<View>(withId(R.id.conversation_item_translation_container), hasSibling(retryOriginal))
        val retryError = allOf<View>(withId(R.id.conversation_item_translation_error), isDescendantOfA(retryBlock))
        val retryButton = allOf<View>(withId(R.id.conversation_item_translation_retry), isDescendantOfA(retryBlock))
        val dismissButton = allOf<View>(withId(R.id.conversation_item_translation_dismiss), isDescendantOfA(retryBlock))
        val retryTranslated = allOf<View>(withId(R.id.conversation_item_translation), isDescendantOfA(retryBlock))

        scrollToDescendant(R.id.conversation_item_recycler, retryOriginal, timeoutMs = 20_000)
        waitUntil("Unavailable error block did not appear on failed translation", 15_000) {
          var visible = false
          onView(retryError).check { view, _ ->
            visible = isDisplayed().matches(view)
          }
          visible
        }
        onView(allOf<View>(withId(R.id.conversation_item_translation_error_label), isDescendantOfA(retryBlock)))
          .check(matches(allOf(isDisplayed(), withText(R.string.InlineTranslation__error_unavailable))))
        onView(retryButton).check(matches(allOf(isDisplayed(), withText(R.string.InlineTranslation__retry))))
        onView(dismissButton).check(matches(allOf(isDisplayed(), withText(R.string.InlineTranslation__dismiss))))
        if (capture) captureState("unavailable")

        failNext.set(false)
        onView(retryButton).perform(click())
        waitUntil("Retry did not translate the message", 30_000) {
          var translated = false
          onView(retryTranslated).check { view, _ ->
            translated = isDisplayed().matches(view)
          }
          translated
        }
        onView(retryError).check(matches(withEffectiveVisibility(Visibility.GONE)))

        // 4. Reopen options, then explicitly switch translation off.
        openActionBarOverflowOrOptionsMenu(harness.context)
        val optionsMenu = checkNotNull(
          device.wait(Until.findObject(By.text(harness.context.getString(R.string.InlineTranslation__menu_options))), 5_000L)
        ) { "Options menu did not show Translation options while active" }
        if (capture) captureState("menu_options")
        optionsMenu.click()
        checkNotNull(device.wait(Until.findObject(By.text(harness.context.getString(R.string.InlineTranslation__enabled))), 5_000L)).click()
        device.findObject(By.text(harness.context.getString(android.R.string.ok))).click()

        assertTrue(
          "Active translation banner must disappear after tapping Turn off translation",
          device.wait(Until.gone(By.text(harness.context.getString(R.string.InlineTranslation__options))), 5_000L)
        )
        assertNull(preferences.read())
        onView(retryBlock).check(matches(withEffectiveVisibility(Visibility.GONE)))

        openActionBarOverflowOrOptionsMenu(harness.context)
        assertTrue(
          "Options menu must show Translate messages when inactive",
          device.wait(Until.hasObject(By.text(harness.context.getString(R.string.InlineTranslation__menu_translate))), 5_000L)
        )
        if (capture) captureState("menu_translate")
        device.pressBack()
      }
    } finally {
      instrumentation.runOnMainSync {
        preferences.write(null)
        if (capture) SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      }
      messages.forEach { SignalDatabase.messages.deleteMessage(it) }
    }
  }

  @Test
  fun visibleRowsAndSelectedReplyTranslateWithoutSending() {
    assumeTrue(CollieglotIdentity.configured)
    val context = harness.context
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val device = UiDevice.getInstance(instrumentation)
    val from = harness.others.single()
    val preferences = InlineTranslationPreferences(context, from)
    val capture = InstrumentationRegistry.getArguments().getString("collieglotCapture") == "true"
    val security = SignalStore.settings.isScreenSecurityEnabled
    SignalDatabase.recipients.setProfileSharing(from, true)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(from))
    val original = "Buenos días."
    val id = insert(from, threadId, System.currentTimeMillis(), original)
    try {
      if (capture) instrumentation.runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = false }
      SignalDatabase.threads.setRead(threadId)
      enableDirectionThroughSettings(from, TranslationDirection("es", "en"))
      instrumentation.runOnMainSync { preferences.write(null) }
      val intent = ConversationIntents.createBuilder(context, from, threadId).blockingGet().build()
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        openConversation(scenario, intent)
        scrollToDescendant(R.id.conversation_item_recycler, withText(original), timeoutMs = 20_000)
        if (capture) captureState("visible_before")
        instrumentation.runOnMainSync {
          preferences.save(TranslationDirection("es", "en"), setOf("auto", "preview"))
        }
        assertTrue("Visible row did not translate", device.wait(Until.hasObject(By.textContains("Good morning")), 30_000L))
        val count = SignalDatabase.messages.getMessageCountForThread(threadId)
        val draft = "Test: Good morning."
        fun editor(action: (android.widget.EditText) -> Unit) {
          scenario.onActivity { action(it.findViewById(R.id.embedded_text_editor)) }
        }
        editor {
          it.setText(draft)
          it.setSelection(6, draft.length)
        }
        val replace = By.desc(context.getString(R.string.InlineTranslation__replace))
        checkNotNull(device.wait(Until.findObject(replace), 30_000L)) { "No preview for selected text" }
        editor { assertEquals(draft, it.text.toString()) }
        if (capture) captureState("reply_preview")
        checkNotNull(device.findObject(replace)).click()
        val undo = By.text(context.getString(R.string.InlineTranslation__undo))
        checkNotNull(device.wait(Until.findObject(undo), 5_000L)) { "Undo missing" }
        editor { assertTrue(it.text.toString().startsWith("Test: Buenos días")) }
        if (capture) captureState("reply_undo")
        checkNotNull(device.findObject(undo)).click()
        editor {
          assertEquals(draft, it.text.toString())
          assertEquals(6, it.selectionStart)
          assertEquals(draft.length, it.selectionEnd)
          it.text.clear()
        }
        assertEquals("Preview and replacement must not send", count, SignalDatabase.messages.getMessageCountForThread(threadId))
      }
    } finally {
      instrumentation.runOnMainSync {
        preferences.write(null)
        SignalStore.settings.isScreenSecurityEnabled = security
      }
      SignalDatabase.messages.deleteMessage(id)
    }
  }

  /** Needs no provider. The translator is a stand-in, the conversation and its bubbles are real. */
  @Test
  fun repliesAndLinkPreviewsReceivedBeforeOptInTranslate() {
    val from = harness.others.single()
    SignalDatabase.recipients.setProfileSharing(from, true)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(from))
    val now = System.currentTimeMillis()
    val quote = QuoteModel(now - 9, from, "¿Vienes?", QuoteMissingState.None, null, null, QuoteModel.Type.NORMAL, null)
    val link = LinkPreview("https://example.com", "Restaurante", "", 0, Optional.empty<Attachment>())
    val texts = mapOf(
      "Sí." to "Yes, see you there in about ten minutes.",
      "Nos vemos en https://example.com" to "See you at https://example.com"
    )
    val messages = listOf(
      insert(from, threadId, now - 1, "Nos vemos en https://example.com", linkPreviews = listOf(link)),
      insert(from, threadId, now, "Sí.", quote = quote)
    )
    val security = SignalStore.settings.isScreenSecurityEnabled
    var direction: TranslationDirection? = null
    try {
      if (capturing) InstrumentationRegistry.getInstrumentation().runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = false }
      SignalDatabase.threads.setRead(threadId)
      val intent = ConversationIntents.createBuilder(harness.context, from, threadId).blockingGet().build()
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        openConversation(scenario, intent)
        scrollToDescendant(R.id.conversation_item_recycler, withText("Sí."), timeoutMs = 20_000)
        scenario.onActivity { activity ->
          val recycler = activity.findViewById<RecyclerView>(R.id.conversation_item_recycler)
          val adapter = (recycler.adapter as ConcatAdapter).adapters.filterIsInstance<ConversationAdapterV2>().single()
          adapter.inlineTranslationRows = InlineTranslationRows(
            recycler = recycler,
            owner = activity,
            recipientId = from,
            threadId = threadId,
            foregroundHost = { true },
            translateRunner = { _, message, _, _ -> texts[message.body] },
            readDirection = { direction },
            isEnabled = { true }
          )
          adapter.notifyDataSetChanged()
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        for (text in texts.values) onView(withText(text)).check(doesNotExist())
        if (capturing) captureState("media_before")

        scenario.onActivity {
          direction = TranslationDirection("es", "en")
          it.findViewById<View>(R.id.conversation_item_recycler).invalidate()
        }
        for ((original, translated) in texts) {
          waitUntil("\"$original\" was not translated", 10_000) {
            var bubble: View? = null
            scenario.onActivity { activity -> bubble = bubbleWith(activity, original) }
            bubble?.findViewById<TextView>(R.id.conversation_item_translation)?.let { it.isShown && it.text.toString() == translated } == true
          }
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        if (capturing) captureState("media_after")
        scenario.onActivity { activity ->
          for (original in texts.keys) {
            val bubble = requireNotNull(bubbleWith(activity, original))
            val block = bubble.findViewById<View>(R.id.conversation_item_translation_container)
            val footer = bubble.findViewById<View>(R.id.conversation_item_footer)
            assertTrue("The timestamp covers the translation of \"$original\"", footer.visibility != View.VISIBLE || footer.top >= block.bottom - block.paddingBottom - 5.dpIn(activity))
            assertTrue("The bubble clips the translation", block.right <= bubble.width)
          }
        }
      }
    } finally {
      InstrumentationRegistry.getInstrumentation().runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = security }
      messages.forEach { SignalDatabase.messages.deleteMessage(it) }
    }
  }

  @Test
  fun optionsKeepChangesUntilOk() {
    val context = harness.context
    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    val security = SignalStore.settings.isScreenSecurityEnabled
    val saves = mutableListOf<Pair<TranslationDirection?, Set<String>>>()
    val ready = listOf("de", "es", "fr").flatMap { listOf(TranslationDirection(it, "en"), TranslationDirection("en", it)) }
    fun tap(text: String) = checkNotNull(device.wait(Until.findObject(By.text(text)), 10_000L)) { "Missing $text" }.click()
    fun tap(text: Int) = tap(context.getString(text))
    try {
      if (capturing) InstrumentationRegistry.getInstrumentation().runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = false }
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        scenario.onActivity { activity ->
          val host = ComposeView(activity)
          activity.addContentView(host, ViewGroup.LayoutParams(1, 1))
          host.setContent {
            SignalTheme {
              InlineTranslationPickerDialogContent(
                saved = null,
                choices = ProviderChoices(CollieglotStatus.READY, ready, setupAvailable = true),
                locale = Locale.US,
                startEnabled = true,
                onSave = { direction, flags -> saves += direction to flags },
                onLaunchOnboarding = {},
                onRetry = {},
                onDismiss = {}
              )
            }
          }
        }
        assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.InlineTranslation__enabled))), 10_000L))
        if (capturing) captureState("options_main")
        tap(R.string.InlineTranslation__pair_from)
        assertTrue(device.wait(Until.hasObject(By.text("Spanish")), 5_000L))
        if (capturing) captureState("options_source")
        tap(R.string.InlineTranslation__detect)
        assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.InlineTranslation__detect_languages))), 5_000L))
        if (capturing) captureState("options_auto")
        tap(R.string.InlineTranslation__detect_languages)
        assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.InlineTranslation__assume))), 5_000L))
        if (capturing) captureState("options_detect")
        tap(R.string.InlineTranslation__back)
        assertTrue(saves.isEmpty())
        tap(android.R.string.ok)
        waitUntil("OK did not save", 5_000) { saves.isNotEmpty() }
        assertEquals(listOf(TranslationDirection("de", "en") to setOf("auto", "source-es", "source-fr")), saves)
      }
    } finally {
      InstrumentationRegistry.getInstrumentation().runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = security }
    }
  }

  private val capturing get() = InstrumentationRegistry.getArguments().getString("collieglotCapture") == "true"

  private fun Int.dpIn(context: Context) = (this * context.resources.displayMetrics.density).toInt() + 1

  private fun bubbleWith(activity: MainActivity, body: String): View? =
    activity.findViewById<RecyclerView>(R.id.conversation_item_recycler).children.firstNotNullOfOrNull { row ->
      row.findViewById<View>(R.id.body_bubble)?.takeIf { it.findViewById<TextView>(R.id.conversation_item_body)?.text?.toString() == body }
    }

  private fun openConversation(scenario: ActivityScenario<MainActivity>, intent: Intent) {
    scenario.onActivity { activity ->
      val previousIntent = activity.intent
      InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, Intent(intent))
      activity.intent = previousIntent
    }
    waitUntil("The synthetic conversation did not open", 20_000) {
      var isReady = false
      scenario.onActivity { activity ->
        isReady = activity.findViewById<View>(R.id.conversation_item_recycler)?.isShown == true
      }
      isReady
    }
  }

  private fun waitUntil(failure: String, timeoutMs: Long, condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    do {
      if (condition()) return
      SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    throw AssertionError(failure)
  }

  private fun captureState(state: String) {
    InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("collieglotCaptureState", state) })
    SystemClock.sleep(8_000)
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun optingOutDiscardsARealReplyArrivingBeforeAcknowledgement() {
    assumeTrue("Run against the explicitly pinned development artifacts", CollieglotIdentity.configured)
    assertTrue("Install the approved Collieglot APK first", CollieglotIdentity(harness.context).service() != null)
    val fixture = routeFixture()
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val from = harness.others.single()
    val preferences = InlineTranslationPreferences(harness.context, from)
    assertNull(preferences.read())
    SignalDatabase.recipients.setProfileSharing(from, true)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(from))
    val now = System.currentTimeMillis()
    val primer = insert(from, threadId, now - 1, fixture.original)
    val messages = mutableListOf(primer)
    val accepted = CountDownLatch(1)
    val replyReceived = CountDownLatch(1)
    val releaseAcknowledgement = CountDownLatch(1)
    val acknowledgementReturned = CountDownLatch(1)
    val calls = AtomicInteger()
    val submitted = AtomicReference<TranslationRequest>()

    try {
      SignalDatabase.threads.setRead(threadId)
      val intent = ConversationIntents.createBuilder(harness.context, from, threadId).blockingGet().build()
      val original = allOf(withId(R.id.conversation_item_body), withText(fixture.original))
      val translationBlock = allOf<View>(withId(R.id.conversation_item_translation_container), hasSibling(original))
      val translation = allOf<View>(withId(R.id.conversation_item_translation), isDescendantOfA(translationBlock))
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        openConversation(scenario, intent)
        scrollToDescendant(R.id.conversation_item_recycler, original, timeoutMs = 20_000)
        onView(translationBlock).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(translation).check(matches(withEffectiveVisibility(Visibility.GONE)))
      }

      enableDirectionThroughSettings(from, fixture.direction)
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        openConversation(scenario, intent)
        scrollToDescendant(R.id.conversation_item_recycler, original, timeoutMs = 20_000)
        waitUntil("The first message did not establish the live session", 30_000) {
          var translated = false
          onView(translation).check { view, _ ->
            translated = allOf(isDisplayed(), withText(containsString(fixture.expected))).matches(view)
          }
          translated
        }

        lateinit var rows: InlineTranslationRows
        lateinit var session: InlineTranslationSession
        scenario.onActivity { activity ->
          rows = inlineRows(activity)
          session = requireNotNull(rows.testField("session").get(rows) as? InlineTranslationSession)
          // Hold only the acknowledgement locally. Identity verification, submission and the
          // successful callback still go through the two Android app processes.
          val providerField = session.testField("provider")
          val real = providerField.get(session) as TranslationProviderConnection
          assertEquals(if (fixture.direction.mode == TranslationMode.VIA_ENGLISH) 2 else 1, real.version)
          providerField.set(session, object : TranslationProviderConnection by real {
            override fun submitTranslation(request: TranslationRequest): SubmitAck {
              calls.incrementAndGet()
              submitted.set(request)
              val pending = requireNotNull(session.testField("pending").get(session))
              val result = pending.testField("result").get(pending) as CompletableDeferred<*>
              result.invokeOnCompletion { replyReceived.countDown() }
              val ack = requireNotNull(real.submitTranslation(request))
              if (ack.statusCode == TranslationContract.STATUS_ACCEPTED) {
                accepted.countDown()
                try {
                  releaseAcknowledgement.await(5, TimeUnit.SECONDS)
                } finally {
                  acknowledgementReturned.countDown()
                }
              }
              return ack
            }
          })
        }

        messages += insert(from, threadId, now, fixture.original)
        SignalDatabase.messages.deleteMessage(primer)
        messages.remove(primer)
        assertTrue("The real provider must accept the request", accepted.await(15, TimeUnit.SECONDS))
        val request = requireNotNull(submitted.get())
        assertEquals(fixture.direction.source, request.sourceTag)
        assertEquals(fixture.direction.target, request.targetTag)
        assertEquals(fixture.original, request.text)
        assertTrue("The real callback did not arrive before the acknowledgement", replyReceived.await(2, TimeUnit.SECONDS))
        scenario.onActivity {
          assertSame("The submission must still be active", session, rows.testField("session").get(rows))
          val pending = requireNotNull(session.testField("pending").get(session))
          val result = pending.testField("result").get(pending) as CompletableDeferred<*>
          val output = requireNotNull(result.getCompleted() as? String)
          assertTrue("The held reply must contain a successful translation", output.contains(fixture.expected))
          if (fixture.direction.mode == TranslationMode.VIA_ENGLISH) assertFalse(output.contains("Good morning"))
          assertEquals(1L, acknowledgementReturned.count)
          preferences.write(null)
          assertNull(rows.testField("session").get(rows))
          releaseAcknowledgement.countDown()
        }
        assertTrue(acknowledgementReturned.await(5, TimeUnit.SECONDS))
        waitUntil("The retired submission did not finish", 5_000) { session.testField("pending").get(session) == null }
        scrollToDescendant(R.id.conversation_item_recycler, original, timeoutMs = 20_000)
        onView(translationBlock).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(translation).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(original).check(matches(isDisplayed()))
        assertEquals("The visible message must submit one request", 1, calls.get())
      }
    } finally {
      releaseAcknowledgement.countDown()
      instrumentation.runOnMainSync { preferences.write(null) }
      messages.forEach { SignalDatabase.messages.deleteMessage(it) }
    }
  }

  private fun Any.testField(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }

  private fun inlineRows(activity: MainActivity): InlineTranslationRows {
    val recycler = activity.findViewById<RecyclerView>(R.id.conversation_item_recycler)
    val adapter = (recycler.adapter as ConcatAdapter).adapters.filterIsInstance<ConversationAdapterV2>().single()
    return requireNotNull(adapter.inlineTranslationRows)
  }

  @Test
  fun unavailableOrWrongSignerProviderCannotBeBound() {
    val fixture = InstrumentationRegistry.getArguments().getString("collieglotIdentityFixture")
    assumeTrue("Set collieglotIdentityFixture to absent or wrong-signer", fixture != null)
    assertTrue("Use the pinned TrailBlazer APK", CollieglotIdentity.configured)
    assertTrue("Unknown provider fixture: $fixture", fixture == "absent" || fixture == "wrong-signer")

    val context = harness.context
    val info = try {
      context.packageManager.getPackageInfo(CollieglotIdentity.PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
    } catch (_: PackageManager.NameNotFoundException) {
      null
    }
    assertEquals("Fixture must have the expected package installation state", fixture == "wrong-signer", info != null)
    if (info != null) {
      val signer = requireNotNull(info.signingInfo?.apkContentsSigners?.singleOrNull())
      val actual = Hex.toStringCondensed(MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()))
      assertFalse("Fixture must have a different current signer", actual == BuildConfig.COLLIEGLOT_SIGNER_SHA256)
    }

    val identity = CollieglotIdentity(context)
    assertNull(identity.service())
    assertNull(identity.onboardingIntent())
  }

  @Test
  fun approvedProviderTranslatesASyntheticSentenceOverBinder() = runBlocking(Dispatchers.Main) {
    assumeTrue("Run against the explicitly pinned development artifacts", CollieglotIdentity.configured)
    val context = harness.context
    val endpoint = requireNotNull(CollieglotIdentity(context).service()) { "Install the pinned Collieglot APK" }
    val completion = CompletableDeferred<Pair<Int, TranslationResult>>()
    val callback = replyCallback(completion)

    CollieglotBinding(context, endpoint).use { binding ->
      val remote = requireNotNull(binding.open()) { "The pinned service did not bind" }
      val snapshot = requireNotNull(TranslationRpc.call { remote.getCapabilities(InlineTranslationCapabilities.VERSION) })
      assertEquals("Capability status", TranslationContract.STATUS_OK, snapshot.statusCode)
      val capabilities = requireNotNull(InlineTranslationCapabilities.parse(snapshot))
      assertTrue("Install the approved Spanish-to-English pack before running this test", TranslationDirection("es", "en") in capabilities.readyDirections)
      val session = requireNotNull(TranslationRpc.call { remote.openSession(callback, InlineTranslationCapabilities.VERSION) }) {
        "The provider did not return a session reply"
      }
      assertEquals("Open-session status", TranslationContract.STATUS_OK, session.statusCode)
      val token = requireNotNull(session.sessionToken)
      val requestId = UUID.randomUUID().toString()
      val request = syntheticRequest(token, requestId, "en")
      try {
        val ack = requireNotNull(TranslationRpc.call { remote.submitTranslation(request) }) { "The provider did not return an acknowledgement" }
        assertEquals("Submission status", TranslationContract.STATUS_ACCEPTED, ack.statusCode)
        val (senderUid, result) = withTimeout(35_000L) { completion.await() }
        assertEquals("Callback sender UID", endpoint.uid, senderUid)
        assertTrue("The terminal reply must match this request and session", capabilities.isReplyTo(result, token, requestId))
        assertEquals("Terminal status", TranslationContract.STATUS_OK, result.statusCode)
        assertTrue("The provider must translate the synthetic sentence", result.translatedText?.contains("Good morning") == true)
      } finally {
        TranslationRpc.finish { remote.closeSession(token) }
      }
    }
  }

  @Test
  fun endpointBoundSessionsRejectCallsOnTheOtherVersion() = runBlocking(Dispatchers.Main) {
    assumeTrue("Run against the explicitly pinned development artifacts", CollieglotIdentity.configured)
    val context = harness.context
    val endpoint = requireNotNull(CollieglotIdentity(context).service())
    val directReply = CompletableDeferred<Pair<Int, TranslationResult>>()
    val pivotReply = CompletableDeferred<Pair<Int, TranslationResult>>()
    CollieglotBinding(context, endpoint).use { directBinding ->
      val direct = requireNotNull(directBinding.open())
      CollieglotBinding(context, endpoint).use { pivotBinding ->
        val v2 = requireNotNull(pivotBinding.openV2())
        val directCaps = requireNotNull(TranslationRpc.call { direct.getCapabilities(1)?.let(InlineTranslationCapabilities::parse) })
        val pivotCaps = requireNotNull(TranslationRpc.call { v2.getCapabilities(2)?.let(InlineTranslationCapabilities::parse) })
        val direction = TranslationDirection("es", "de", TranslationMode.VIA_ENGLISH)
        assertFalse(directCaps.supports(direction))
        assertTrue("Install both verified legs first", pivotCaps.supports(direction))
        val directSession = requireNotNull(TranslationRpc.call { direct.openSession(replyCallback(directReply), 1) })
        val directToken = requireNotNull(directSession.sessionToken)
        try {
          val pivotSession = requireNotNull(TranslationRpc.call { v2.openSession(replyCallback(pivotReply), 2) })
          val pivotToken = requireNotNull(pivotSession.sessionToken)
          try {
            assertEquals(TranslationContract.STATUS_OK, directSession.statusCode)
            assertEquals(TranslationContract.STATUS_OK, pivotSession.statusCode)
            assertEquals(1, directSession.negotiatedProtocolVersion)
            assertEquals(2, pivotSession.negotiatedProtocolVersion)
            assertTrue(directToken != pivotToken)
            val directId = UUID.randomUUID().toString()
            val pivotId = UUID.randomUUID().toString()
            val directRequest = syntheticRequest(directToken, directId, "en")
            val pivotRequest = syntheticRequest(pivotToken, pivotId, "de")
            val invalid = TranslationContract.STATUS_SESSION_INVALID
            assertEquals(invalid, TranslationRpc.call { direct.submitTranslation(pivotRequest) }?.statusCode)
            assertEquals(invalid, TranslationRpc.call { v2.submitTranslation(directRequest.asV2(TranslationRouteMode.DIRECT)) }?.statusCode)
            assertEquals(invalid, TranslationRpc.call { direct.cancelRequest(pivotToken, pivotId) })
            assertEquals(invalid, TranslationRpc.call { v2.cancelRequest(directToken, directId) })
            assertEquals(Unit, TranslationRpc.call { direct.closeSession(pivotToken) })
            assertEquals(Unit, TranslationRpc.call { v2.closeSession(directToken) })

            assertEquals(TranslationContract.STATUS_ACCEPTED, TranslationRpc.call { direct.submitTranslation(directRequest) }?.statusCode)
            assertSuccessfulReply(directReply, endpoint, directCaps, directToken, directId, "Good morning")
            assertEquals(TranslationContract.STATUS_ACCEPTED, TranslationRpc.call { v2.submitTranslation(pivotRequest.asV2(TranslationRouteMode.VIA_ENGLISH)) }?.statusCode)
            assertSuccessfulReply(pivotReply, endpoint, pivotCaps, pivotToken, pivotId, "Guten Morgen")
          } finally {
            TranslationRpc.finish { v2.closeSession(pivotToken) }
          }
        } finally {
          TranslationRpc.finish { direct.closeSession(directToken) }
        }
      }
    }
  }

  @Test
  fun revokingAccessRetiresTheOldPivotSessionAfterRegrant() = runBlocking(Dispatchers.Main) {
    assumeTrue("Run against the explicitly pinned development artifacts", CollieglotIdentity.configured)
    val context = harness.context
    val endpoint = requireNotNull(CollieglotIdentity(context).service())
    val recipient = harness.others.single()
    val preferences = InlineTranslationPreferences(context, recipient)
    val previous = preferences.read()
    val direction = TranslationDirection("es", "de", TranslationMode.VIA_ENGLISH)
    val oldReply = CompletableDeferred<Pair<Int, TranslationResult>>()
    val oldReplyCount = AtomicInteger()

    try {
      withContext(Dispatchers.IO) { enableDirectionThroughSettings(recipient, direction) }
      CollieglotBinding(context, endpoint).use { binding ->
        val remote = requireNotNull(binding.openV2())
        val initialCaps = requireNotNull(TranslationRpc.call { remote.getCapabilities(2)?.let(InlineTranslationCapabilities::parse) })
        assertTrue(initialCaps.supports(direction))
        val oldCallback = replyCallback(oldReply) { oldReplyCount.incrementAndGet() }
        val initial = requireNotNull(TranslationRpc.call { remote.openSession(oldCallback, 2) })
        assertEquals(TranslationContract.STATUS_OK, initial.statusCode)
        val oldToken = requireNotNull(initial.sessionToken)
        val firstRequest = UUID.randomUUID().toString()
        val first = syntheticRequest(oldToken, firstRequest, "de").asV2(TranslationRouteMode.VIA_ENGLISH)
        try {
          assertEquals(TranslationContract.STATUS_ACCEPTED, TranslationRpc.call { remote.submitTranslation(first) }?.statusCode)
          assertSuccessfulReply(oldReply, endpoint, initialCaps, oldToken, firstRequest, "Guten Morgen")

          withContext(Dispatchers.IO) {
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            val launch = requireNotNull(context.packageManager.getLaunchIntentForPackage(CollieglotIdentity.PACKAGE))
            context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            fun providerButton(label: String) = By.pkg(CollieglotIdentity.PACKAGE).text(Pattern.compile(label, Pattern.CASE_INSENSITIVE))
            checkNotNull(device.wait(Until.findObject(providerButton("Translation app access")), 15_000L)).click()
            checkNotNull(device.wait(Until.findObject(providerButton("Revoke access")), 15_000L)).click()
            assertTrue(device.wait(Until.hasObject(By.pkg(CollieglotIdentity.PACKAGE).textContains("has not been granted access")), 15_000L))
          }

          val deniedId = UUID.randomUUID().toString()
          val denied = syntheticRequest(oldToken, deniedId, "de").asV2(TranslationRouteMode.VIA_ENGLISH)
          val revoked = TranslationContract.STATUS_GRANT_REVOKED
          val required = TranslationContract.STATUS_GRANT_REQUIRED
          assertEquals(revoked, TranslationRpc.call { remote.submitTranslation(denied) }?.statusCode)
          assertEquals(revoked, TranslationRpc.call { remote.cancelRequest(oldToken, deniedId) })
          assertEquals(required, TranslationRpc.call { remote.getCapabilities(2) }?.capabilities?.statusCode)
          val refused = requireNotNull(TranslationRpc.call { remote.openSession(oldCallback, 2) })
          assertEquals(required, refused.statusCode)
          assertNull(refused.sessionToken)

          withContext(Dispatchers.IO) { enableDirectionThroughSettings(recipient, direction) }
          val restored = requireNotNull(TranslationRpc.call { remote.getCapabilities(2)?.let(InlineTranslationCapabilities::parse) })
          assertTrue(restored.supports(direction))
          assertTrue(restored.readyDirections.containsAll(listOf(TranslationDirection("es", "en"), TranslationDirection("en", "de"))))
          assertEquals(revoked, TranslationRpc.call { remote.submitTranslation(denied) }?.statusCode)
          val newReply = CompletableDeferred<Pair<Int, TranslationResult>>()
          val fresh = requireNotNull(TranslationRpc.call { remote.openSession(replyCallback(newReply), 2) })
          assertEquals(TranslationContract.STATUS_OK, fresh.statusCode)
          val freshToken = requireNotNull(fresh.sessionToken)
          try {
            assertTrue(fresh.grantEpoch > initial.grantEpoch)
            assertFalse(oldToken == freshToken)
            val freshId = UUID.randomUUID().toString()
            val request = syntheticRequest(freshToken, freshId, "de").asV2(TranslationRouteMode.VIA_ENGLISH)
            assertEquals(TranslationContract.STATUS_ACCEPTED, TranslationRpc.call { remote.submitTranslation(request) }?.statusCode)
            assertSuccessfulReply(newReply, endpoint, restored, freshToken, freshId, "Guten Morgen")
            assertEquals("Denied work must not invoke a result callback", 1, oldReplyCount.get())
          } finally {
            TranslationRpc.finish { remote.closeSession(freshToken) }
          }
        } finally {
          TranslationRpc.finish { remote.closeSession(oldToken) }
        }
      }
    } finally {
      preferences.write(previous)
    }
  }

  @Test
  fun savedPivotBecomesUnavailableWhenALegIsRemoved() {
    val removed = InstrumentationRegistry.getArguments().getString("collieglotPivotRemoval")
    assumeTrue("Set collieglotPivotRemoval to source or target", removed != null)
    assertTrue(removed == "source" || removed == "target")
    val context = harness.context
    val endpoint = requireNotNull(CollieglotIdentity(context).service())
    val caps = runBlocking(Dispatchers.Main) {
      CollieglotBinding(context, endpoint).use { binding ->
        val remote = requireNotNull(binding.openV2())
        requireNotNull(TranslationRpc.call { remote.getCapabilities(2)?.let(InlineTranslationCapabilities::parse) })
      }
    }
    val direction = TranslationDirection("es", "de", TranslationMode.VIA_ENGLISH)
    assertFalse(caps.supports(direction))
    val remaining = if (removed == "source") TranslationDirection("en", "de") else TranslationDirection("es", "en")
    assertEquals(setOf(remaining), caps.readyDirections)

    val recipient = harness.others.single()
    val preferences = InlineTranslationPreferences(context, recipient)
    val previous = preferences.read()
    val intent = ConversationSettingsActivity.forRecipient(context, Recipient.resolved(recipient))
    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    try {
      preferences.write(direction)
      ActivityScenario.launch<ConversationSettingsActivity>(intent).use {
        findConversationSetting(device, context, context.getString(R.string.InlineTranslation__title)).click()
        assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.InlineTranslation__selected_unavailable))), 15_000L))
      }
      assertEquals(direction, preferences.read())
      assertSavedPivotDoesNotSubmit(recipient)
    } finally {
      preferences.write(previous)
    }
  }

  private fun assertSavedPivotDoesNotSubmit(recipient: RecipientId) {
    val context = harness.context
    SignalDatabase.recipients.setProfileSharing(recipient, true)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(recipient))
    val now = System.currentTimeMillis()
    val primer = insert(recipient, threadId, now - 1, "Buenos días.")
    val messages = mutableListOf(primer)
    val calls = AtomicInteger()
    try {
      SignalDatabase.threads.setRead(threadId)
      val intent = ConversationIntents.createBuilder(context, recipient, threadId).blockingGet().build()
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        openConversation(scenario, intent)
        scrollToDescendant(R.id.conversation_item_recycler, withText("Buenos días."), timeoutMs = 20_000)
        waitUntil("The saved via-English choice did not open its v2 session", 15_000) {
          var ready = false
          scenario.onActivity { activity ->
            val rows = inlineRows(activity)
            val session = rows.testField("session").get(rows) as? InlineTranslationSession
            if (session?.isCurrent() == true) {
              val providerField = session.testField("provider")
              val real = providerField.get(session) as TranslationProviderConnection
              assertEquals(2, real.version)
              providerField.set(session, object : TranslationProviderConnection by real {
                override fun submitTranslation(request: TranslationRequest): SubmitAck? {
                  calls.incrementAndGet()
                  return real.submitTranslation(request)
                }
              })
              ready = true
            }
          }
          ready
        }
        val next = insert(recipient, threadId, now, "Buenas tardes.")
        messages += next
        val original = allOf(withId(R.id.conversation_item_body), withText("Buenas tardes."))
        scrollToDescendant(R.id.conversation_item_recycler, original, timeoutMs = 20_000)
        waitUntil("The incoming message was not evaluated", 15_000) {
          var done = false
          scenario.onActivity { activity ->
            val rows = inlineRows(activity)
            val visibleRows = rows.testField("rows").get(rows) as Map<*, *>
            val row = visibleRows.values.filterNotNull().firstOrNull {
              (it.testField("message").get(it) as InlineTranslationMessage).id == next
            }
            done = (row?.testField("job")?.get(row) as? Job)?.isCompleted == true
          }
          done
        }
        assertEquals("A saved pivot with a missing leg cannot submit text", 0, calls.get())
        val block = allOf<View>(withId(R.id.conversation_item_translation_container), hasSibling(original))
        onView(allOf<View>(withId(R.id.conversation_item_translation), isDescendantOfA(block))).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(allOf<View>(withId(R.id.conversation_item_translation_error), isDescendantOfA(block))).check(matches(isDisplayed()))
        onView(allOf<View>(withId(R.id.conversation_item_translation_retry), isDescendantOfA(block))).check(matches(isDisplayed()))
        onView(allOf<View>(withId(R.id.conversation_item_translation_dismiss), isDescendantOfA(block))).check(matches(isDisplayed()))
        onView(original).check(matches(isDisplayed()))
      }
    } finally {
      messages.forEach { SignalDatabase.messages.deleteMessage(it) }
    }
  }

  private fun replyCallback(completion: CompletableDeferred<Pair<Int, TranslationResult>>, onResult: () -> Unit = {}) = object : ITranslationCallback.Stub() {
    override fun onTranslationResult(result: TranslationResult?) {
      if (result != null) {
        onResult()
        completion.complete(Binder.getCallingUid() to result)
      }
    }

    override fun onCapabilitiesChanged(event: CapabilityChangeEvent?) = Unit
  }

  private fun syntheticRequest(session: String, request: String, target: String) = TranslationRequest().apply {
    sessionToken = session
    requestToken = request
    detectionMode = TranslationContract.DETECTION_FIXED_SOURCE
    sourceTag = "es"
    targetTag = target
    text = "Buenos días."
  }

  private fun TranslationRequest.asV2(mode: Int) = TranslationRequestV2().apply {
    request = this@asV2
    routeMode = mode
  }

  private suspend fun assertSuccessfulReply(
    completion: CompletableDeferred<Pair<Int, TranslationResult>>,
    endpoint: VerifiedTranslationService,
    capabilities: InlineTranslationCapabilities,
    session: String,
    request: String,
    expected: String
  ) {
    val (uid, result) = withTimeout(35_000L) { completion.await() }
    assertEquals(endpoint.uid, uid)
    assertTrue(capabilities.isReplyTo(result, session, request))
    assertTrue("Expect a successful final translation", capabilities.output(result)?.contains(expected) == true)
  }

  @Test
  fun approvedProviderReportsTheInstalledRoutesAfterRemoval() {
    val fixture = InstrumentationRegistry.getArguments().getString("collieglotPackFixture")
    assumeTrue("Set collieglotPackFixture to removed, chinese-removed, german-pair, or empty", fixture != null)
    val removed = if (fixture == "chinese-removed") TranslationDirection("en", "zh-Hant") else TranslationDirection("es", "en")
    val germanPair = setOf(TranslationDirection("en", "de"), TranslationDirection("de", "en"))
    val remaining = when (fixture) {
      "removed" -> null
      "chinese-removed" -> germanPair + TranslationDirection("es", "en")
      "german-pair" -> germanPair
      "empty" -> emptySet()
      else -> error("Unknown pack fixture $fixture")
    }
    val context = harness.context
    val endpoint = requireNotNull(CollieglotIdentity(context).service()) { "Install the pinned Collieglot APK" }
    val capabilities = runBlocking(Dispatchers.Main) {
      CollieglotBinding(context, endpoint).use { binding ->
        val remote = requireNotNull(binding.open())
        val caps = requireNotNull(TranslationRpc.call { remote.getCapabilities(InlineTranslationCapabilities.VERSION) })
        requireNotNull(InlineTranslationCapabilities.parse(caps)) { "Approve TrailBlazer first" }
      }
    }

    assertFalse(removed in capabilities.readyDirections)
    if (remaining != null) assertEquals(remaining, capabilities.readyDirections)

    val recipient = harness.others.single()
    val preferences = InlineTranslationPreferences(context, recipient)
    val previous = preferences.read()
    val intent = ConversationSettingsActivity.forRecipient(context, Recipient.resolved(recipient))
    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    try {
      preferences.write(removed)
      ActivityScenario.launch<ConversationSettingsActivity>(intent).use {
        findConversationSetting(device, context, context.getString(R.string.InlineTranslation__title)).click()
        assertTrue(device.wait(Until.hasObject(By.text(context.getString(R.string.InlineTranslation__selected_unavailable))), 15_000L))
        if (fixture == "empty") {
          assertTrue(device.hasObject(By.text(context.getString(R.string.InlineTranslation__no_directions))))
        }
      }
      assertEquals(removed, preferences.read())
    } finally {
      preferences.write(previous)
    }
  }

  @Test
  fun collieSettingsAndChatPickerClarifyAuthorizationFlow() {
    assumeTrue("Run against the explicitly pinned development artifacts", CollieglotIdentity.configured)
    assertTrue("Install the approved Collieglot APK first", CollieglotIdentity(harness.context).service() != null)
    val context = harness.context
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val device = UiDevice.getInstance(instrumentation)
    val capture = InstrumentationRegistry.getArguments().getString("collieglotCapture") == "true"
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled

    fun saveScreenshot(fileName: String) {
      if (!capture) return
      instrumentation.waitForIdleSync()
      SystemClock.sleep(400)
      val bitmap = instrumentation.uiAutomation.takeScreenshot()
      try {
        val outDir = requireNotNull(context.getExternalFilesDir(null))
        FileOutputStream(File(outDir, fileName)).use { out ->
          check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
        }
      } finally {
        bitmap.recycle()
      }
    }

    fun revokeIfGranted() {
      val launch = requireNotNull(context.packageManager.getLaunchIntentForPackage(CollieglotIdentity.PACKAGE))
      context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
      fun providerButton(label: String) = By.pkg(CollieglotIdentity.PACKAGE).text(Pattern.compile(label, Pattern.CASE_INSENSITIVE))
      device.wait(Until.findObject(providerButton("Translation app access")), 10_000L)?.click()
      device.wait(Until.findObject(providerButton("Revoke access")), 5_000L)?.click()
      device.waitForIdle()
    }

    fun scrollToText(text: String): UiObject2 {
      val selector = By.pkg(context.packageName).text(text)
      device.wait(Until.hasObject(By.pkg(context.packageName)), 10_000L)
      device.wait(Until.findObject(selector), 3_000L)?.let { return it }
      repeat(12) {
        device.findObject(selector)?.let { return it }
        val scroller = device.findObject(By.pkg(context.packageName).scrollable(true))
          ?: device.findObject(By.scrollable(true))
          ?: return@repeat
        val moved = try {
          scroller.scroll(Direction.DOWN, 0.6f)
        } catch (_: androidx.test.uiautomator.StaleObjectException) {
          true
        }
        device.waitForIdle()
        if (!moved) return@repeat
      }
      return checkNotNull(device.wait(Until.findObject(selector), 5_000L)) { "Could not find \"$text\"" }
    }

    try {
      if (capture) instrumentation.runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = false }
      revokeIfGranted()

      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use {
        scrollToText("Collie").click()
        val offlineRow = scrollToText("Offline translation")
        val needsAccess = context.getString(R.string.InlineTranslation__status_needs_access)
        device.wait(Until.hasObject(By.textContains(needsAccess)), 2_000L)
        saveScreenshot("collie_settings_needs_access.png")

        offlineRow.click()
        assertTrue(
          "Collieglot setup dialog should explain permission is needed",
          device.wait(Until.hasObject(By.text(context.getString(R.string.InlineTranslation__auth_needed_title))), 10_000L)
        )
        assertTrue(
          "Collieglot setup dialog should expose Authorize in Collieglot",
          device.hasObject(By.text(context.getString(R.string.InlineTranslation__authorize_action)))
        )
        saveScreenshot("collie_settings_auth_dialog.png")
      }

      val recipient = harness.others.single()
      val convIntent = ConversationSettingsActivity.forRecipient(context, Recipient.resolved(recipient))
      ActivityScenario.launch<ConversationSettingsActivity>(convIntent).use {
        findConversationSetting(
          device = device,
          context = context,
          title = context.getString(R.string.InlineTranslation__title)
        ).click()

        assertTrue(
          "Per-chat picker should show permission needed before authorization",
          device.wait(Until.hasObject(By.text(context.getString(R.string.InlineTranslation__auth_needed_title))), 10_000L)
        )
        val authorizeButton = checkNotNull(
          device.wait(Until.findObject(By.text(context.getString(R.string.InlineTranslation__authorize_action))), 5_000L)
        )
        saveScreenshot("chat_picker_needs_access.png")

        authorizeButton.click()
        val allowAccess = By.pkg(CollieglotIdentity.PACKAGE).text(Pattern.compile("Allow access", Pattern.CASE_INSENSITIVE))
        checkNotNull(device.wait(Until.findObject(allowAccess), 15_000L)) {
          "Collieglot did not show Allow access prompt"
        }.click()

        val authorized = device.wait(
          Until.hasObject(By.text(context.getString(R.string.InlineTranslation__enabled))),
          15_000L
        ) || device.wait(
          Until.hasObject(By.text(context.getString(R.string.InlineTranslation__no_packs_title))),
          5_000L
        )
        assertTrue("Per-chat picker did not refresh into authorized state after Allow access", authorized)
        saveScreenshot("chat_picker_after_authorize.png")
      }

      ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(context)).use {
        scrollToText("Collie").click()
        val offlineRow = scrollToText("Offline translation")
        device.wait(Until.hasObject(By.textContains(context.getString(R.string.InlineTranslation__status_ready))), 2_000L)
        saveScreenshot("collie_settings_after_authorize.png")
        offlineRow.click()
        val setupAuthorized = device.wait(
          Until.hasObject(By.text(context.getString(R.string.InlineTranslation__setup_ready_title))),
          10_000L
        ) || device.wait(
          Until.hasObject(By.text(context.getString(R.string.InlineTranslation__no_packs_title))),
          5_000L
        )
        assertTrue("Settings -> Collie setup dialog should reflect authorized state after Allow access", setupAuthorized)
      }
    } finally {
      if (capture) instrumentation.runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity }
    }
  }

  private fun enableDirectionThroughSettings(from: RecipientId, pair: TranslationDirection) {
    val context = harness.context
    val intent = ConversationSettingsActivity.forRecipient(context, Recipient.resolved(from))
    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    val locale = context.resources.configuration.locales[0]
    val source = Locale.forLanguageTag(pair.source).getDisplayName(locale)
    val target = Locale.forLanguageTag(pair.target).getDisplayName(locale)
    val direction = By.text(context.getString(R.string.InlineTranslation__enabled))
    ActivityScenario.launch<ConversationSettingsActivity>(intent).use {
      findConversationSetting(
        device = device,
        context = context,
        title = context.getString(R.string.InlineTranslation__title),
        failureMessage = "The beta conversation settings did not expose incoming translation"
      ).click()

      val ready = device.wait(Until.findObject(direction), 5_000L) ?: run {
        checkNotNull(device.wait(Until.findObject(By.text(context.getString(R.string.InlineTranslation__authorize_action))), 10_000L)) {
          "The approved provider could not be opened for pairing"
        }.click()
        val allowAccess = By.pkg(CollieglotIdentity.PACKAGE).text(Pattern.compile("Allow access", Pattern.CASE_INSENSITIVE))
        checkNotNull(device.wait(Until.findObject(allowAccess), 10_000L)) {
          "Collieglot did not display the approval prompt. Install the fixture’s model before running."
        }.click()
        checkNotNull(device.wait(Until.findObject(direction), 15_000L)) {
          "Collieglot did not expose ${pair.source} to ${pair.target} after pairing"
        }
      }
      ready.click()
      for ((row, language) in listOf(R.string.InlineTranslation__pair_from to source, R.string.InlineTranslation__pair_to to target)) {
        checkNotNull(device.wait(Until.findObject(By.text(context.getString(row))), 5_000L)).click()
        assertTrue(device.wait(Until.gone(By.text(context.getString(android.R.string.ok))), 5_000L))
        checkNotNull(device.wait(Until.findObject(By.text(language)), 15_000L)).click()
      }
      checkNotNull(device.wait(Until.findObject(By.text(context.getString(android.R.string.ok))), 5_000L)).click()
      device.wait(Until.gone(By.text(context.getString(android.R.string.ok))), 5_000L)
    }
  }

  private fun findConversationSetting(
    device: UiDevice,
    context: Context,
    title: String,
    failureMessage: String = "Conversation settings did not expose \"$title\""
  ): UiObject2 {
    val selector = By.text(title)
    device.wait(Until.hasObject(By.text(context.getString(R.string.ConversationSettingsFragment__sounds_and_notifications))), 15_000L)
    device.findObject(selector)?.let { return it }
    val scroller = device.wait(Until.findObject(By.scrollable(true)), 5_000L)
    if (scroller != null) {
      repeat(12) {
        device.findObject(selector)?.let { return it }
        if (!scroller.scroll(Direction.DOWN, 0.6f)) {
          return@repeat
        }
        device.waitForIdle()
      }
    }
    return checkNotNull(device.wait(Until.findObject(selector), 5_000L)) { failureMessage }
  }

  private data class RouteFixture(val direction: TranslationDirection, val original: String, val expected: String)

  private fun routeFixture(): RouteFixture = when (val name = InstrumentationRegistry.getArguments().getString("collieglotDirectionFixture", "es-en")) {
    "es-de-via-en" -> RouteFixture(TranslationDirection("es", "de", TranslationMode.VIA_ENGLISH), "Buenos días.", "Guten Morgen")
    "es-en" -> RouteFixture(TranslationDirection("es", "en"), "Buenos días.", "Good morning")
    "en-de" -> RouteFixture(TranslationDirection("en", "de"), "Good morning.", "Guten Morgen")
    "de-en" -> RouteFixture(TranslationDirection("de", "en"), "Guten Morgen.", "Good morning")
    "en-zh-Hant" -> RouteFixture(TranslationDirection("en", "zh-Hant"), "The book is in the library.", "圖書館")
    else -> error("Unknown direction fixture $name")
  }

  private fun insert(from: RecipientId, threadId: Long, time: Long, body: String, expiresIn: Long = 0, viewOnce: Boolean = false, quote: QuoteModel? = null, linkPreviews: List<LinkPreview> = emptyList()): Long {
    val message = IncomingMessage(
      type = MessageType.NORMAL,
      from = from,
      sentTimeMillis = time,
      serverTimeMillis = time,
      receivedTimeMillis = time,
      body = body,
      expiresIn = expiresIn,
      isViewOnce = viewOnce,
      quote = quote,
      linkPreviews = linkPreviews
    )
    return SignalDatabase.messages.insertMessageInbox(message, threadId).get().messageId
  }
}
