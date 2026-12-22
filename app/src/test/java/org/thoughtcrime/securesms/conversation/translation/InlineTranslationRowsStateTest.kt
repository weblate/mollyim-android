/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.app.Application
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.LinearLayoutCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.util.ThemeUtil
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.v2.items.ShrinkWrapLinearLayout
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.StoryType
import org.thoughtcrime.securesms.databinding.CollieInlineTranslationBlockBinding
import org.thoughtcrime.securesms.mms.SlideDeck
import com.google.android.material.R as MaterialR

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class InlineTranslationRowsStateTest {

  private val testDispatcher = UnconfinedTestDispatcher()
  private lateinit var appContext: Application
  private lateinit var lifecycleOwner: TestLifecycleOwner
  private lateinit var recycler: RecyclerView

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    appContext = ApplicationProvider.getApplicationContext()
    lifecycleOwner = TestLifecycleOwner()
    recycler = RecyclerView(appContext)
  }

  @After
  fun tearDown() {
    if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) {
      lifecycleOwner.moveTo(Lifecycle.State.DESTROYED)
    }
    Dispatchers.resetMain()
  }

  @Test
  fun selectionReplacementKeepsSurroundingTextAndExactUndoRange() {
    val draft = "👋 Hello everyone"
    val selection = DraftSelection(draft, 8, 3)
    assertEquals("Hello", selection.body)
    assertEquals(DraftReplacement(draft, "👋 Hola everyone", 8, 3), selection.replace("Hola"))
    assertEquals(draft, DraftSelection(draft, 3, 3).body)
  }

  @Test
  fun chatPhrasesAndAmbiguousMessagesUseOnlyEnabledLanguages() {
    val profiles = appContext.assets.open("translation_profiles.txt").bufferedReader().useLines { lines ->
      lines.associate { line -> line.substringBefore(' ') to line.substringAfter(' ').split(' ').toSet() }
    }
    val languages = setOf("en", "es", "de", "fr")
    val examples = mapOf(
      "es" to listOf(
        "¿Vienes a cenar?", "¿A qué hora llegas?", "Estoy en casa", "Nos vemos en diez minutos",
        "Te quiero", "Hasta luego", "Vale", "Gracias por tu ayuda",
        "Me llamas cuando puedas", "Ya voy", "Sí", "Buenas noches",
        "¿Puedes venir mañana?", "¿Ya comiste?", "Te echo de menos", "Hablamos más tarde",
        "Estoy llegando"
      ),
      "en" to listOf(
        "Where are you?", "I am home", "I will be there soon", "See you tomorrow",
        "Are you free tonight?", "Thank you", "Can you pick me up?", "Good night",
        "Yes", "Sounds good", "Are we still meeting for lunch?", "Can I call you later?",
        "I’ll be there in five minutes", "My train is late", "I’m running late"
      ),
      "de" to listOf(
        "Wie geht es dir?", "Gute Nacht", "Bis morgen", "Ich bin gleich da",
        "Wir sehen uns später", "Danke schön", "Wo bist du gerade?", "Können wir später telefonieren?",
        "Ich komme etwas später", "Wir treffen uns um acht", "Alles klar?"
      ),
      "fr" to listOf(
        "Ça va ?", "À tout à l’heure", "Tu es où ?", "Je suis en route",
        "Bonne nuit", "À demain", "Est-ce que tu viens ce soir ?", "On se voit demain",
        "Je t’appelle plus tard", "Tu peux m’aider ?", "Je suis en retard"
      ),
      null to listOf(
        "OK", "No", "super", "Pizza",
        "Alex", "Taxi", "Google", "👍",
        "1234", "Paris", "LOL", "haha",
        "Café", "Hotel", "Menu", "Radio",
        "Berlin", "merci thanks", "hola hello", "👍🏽",
        "❤️", "https://example.com", "12:30", "OK!",
        "LOL 😂", "😊😊", "Anna", "2026-12-20",
        "🚕"
      )
    )
    for ((language, phrases) in examples) {
      for (phrase in phrases) {
        for (prior in listOf(null, "es", "fr")) {
          assertEquals("$phrase (previous language $prior)", language, TranslationHints.detect(phrase, languages, profiles, prior))
        }
      }
    }
  }

  @Test
  fun unsureDetectionStillTranslatesFromTheLikeliestLanguage() {
    val route = TranslationDirection("es", "en")
    assertEquals("es", TranslationHints.assumedSource("Taxi", null, route))
    assertEquals("fr", TranslationHints.assumedSource("Taxi", "fr", route))
    assertEquals("es", TranslationHints.assumedSource("Taxi", "en", route))
    assertEquals(null, TranslationHints.assumedSource("OK!", "fr", route))
  }

  @Test
  fun constrainedDetectionAndSuppression() {
    val data = appContext.assets.open("translation_profiles.txt").bufferedReader().useLines { lines ->
      lines.associate { line -> line.substringBefore(' ') to line.substringAfter(' ').split(' ').toSet() }
    }
    val languages = setOf("en", "es", "de", "fr")
    for ((phrase, expected) in mapOf("Hola!" to "es", "Buenos días" to "es", "See you tonight" to "en", "Merci beaucoup" to "fr", "Ich liebe dich" to "de", "No" to null)) {
      assertEquals(phrase, expected, TranslationHints.detect(phrase, languages, data))
    }
    assertFalse(TranslationHints.hasWords("123 😂 https://example.com"))
    assertTrue(TranslationHints.unchanged("Okay!", " okay. "))
    assertFalse(TranslationHints.unchanged("I can go", "I can't go"))
    assertFalse(TranslationHints.unchanged("10.50", "1050"))
  }

  @Test
  fun hideTranslationPersistsAcrossPreDrawAndScrollOffUntilOptOutOrDirectionChange() {
    var direction: TranslationDirection? = TranslationDirection("es", "en")
    var onScreen = true
    var calls = 0
    val output = RecordingRowView()
    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(42L),
      threadId = 7L,
      foregroundHost = { true },
      translateRunner = { _, _, _, _ ->
        calls++
        "Good morning."
      },
      isCurrentInDb = { true },
      isRowOnScreen = { onScreen },
      readDirection = { direction },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    val rowView = View(appContext)
    rows.bind(rowView, output, incomingRecord(id = 10L, threadId = 7L, body = "Buenos días."))
    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)

    rows.onPreDraw()
    assertEquals(1, calls)
    assertEquals(InlineTranslationUiState.Translated("Good morning.", source = "es"), output.lastState)

    output.tapHideOrCancel()
    assertEquals(InlineTranslationUiState.Translated("Good morning.", collapsed = true, source = "es"), output.lastState)

    // Subsequent redraws and scrolling off/back on-screen must keep the message hidden.
    rows.onPreDraw()
    onScreen = false
    rows.onPreDraw()
    onScreen = true
    rows.onPreDraw()
    assertEquals(1, calls)
    assertEquals(InlineTranslationUiState.Translated("Good morning.", collapsed = true, source = "es"), output.lastState)

    output.tapHideOrCancel()
    assertEquals(InlineTranslationUiState.Translated("Good morning.", source = "es"), output.lastState)
    rows.unbind(rowView)
    rows.bind(rowView, output, incomingRecord(id = 10L, threadId = 7L, body = "Buenos días."))
    assertEquals(InlineTranslationUiState.Translated("Good morning.", source = "es"), output.lastState)
    rows.onWindowFocusChanged(false)
    rows.onWindowFocusChanged(true)
    rows.onPreDraw()
    assertEquals(1, calls)

    // Changing direction clears per-message dismissals and translates again.
    direction = TranslationDirection("es", "de", TranslationMode.VIA_ENGLISH)
    rows.onPreDraw()
    assertEquals(2, calls)
    assertEquals(InlineTranslationUiState.Translated("Good morning.", source = "es"), output.lastState)

    // Turning off then turning back on also clears dismissals.
    output.tapHideOrCancel()
    assertEquals(InlineTranslationUiState.Translated("Good morning.", collapsed = true, source = "es"), output.lastState)
    direction = null
    rows.onPreDraw()
    direction = TranslationDirection("es", "de", TranslationMode.VIA_ENGLISH)
    rows.onPreDraw()
    assertEquals(3, calls)
    assertEquals(InlineTranslationUiState.Translated("Good morning.", source = "es"), output.lastState)
  }

  @Test
  fun cancelWhilePendingHidesAndPreventsRetranslation() {
    val deferred = CompletableDeferred<String?>()
    var calls = 0
    val output = RecordingRowView()
    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(43L),
      threadId = 8L,
      foregroundHost = { true },
      translateRunner = { _, _, _, _ ->
        calls++
        deferred.await()
      },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { TranslationDirection("es", "en") },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    val rowView = View(appContext)
    rows.bind(rowView, output, incomingRecord(id = 11L, threadId = 8L, body = "Buenos días."))
    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)

    rows.onPreDraw()
    testDispatcher.scheduler.advanceTimeBy(201)
    assertEquals(InlineTranslationUiState.Pending, output.lastState)
    assertEquals(1, calls)

    output.tapHideOrCancel()
    assertEquals(InlineTranslationUiState.Hidden, output.lastState)

    deferred.complete("Good morning.")
    rows.onPreDraw()
    assertEquals(1, calls)
    assertEquals(InlineTranslationUiState.Hidden, output.lastState)
    assertFalse(output.history.contains(InlineTranslationUiState.Unavailable))
  }

  @Test
  fun errorTransitionsToUnavailableWithoutLoopingAndRetrySucceeds() {
    var calls = 0
    val output = RecordingRowView()
    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(44L),
      threadId = 9L,
      foregroundHost = { true },
      translateRunner = { _, _, _, _ ->
        calls++
        if (calls == 1) null else "Good morning."
      },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { TranslationDirection("es", "en") },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    val rowView = View(appContext)
    rows.bind(rowView, output, incomingRecord(id = 12L, threadId = 9L, body = "Buenos días."))
    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)

    rows.onPreDraw()
    assertEquals(1, calls)
    assertEquals(InlineTranslationUiState.Unavailable, output.lastState)

    // Repeated redraws must NOT loop retries.
    rows.onPreDraw()
    rows.onPreDraw()
    assertEquals(1, calls)
    assertEquals(InlineTranslationUiState.Unavailable, output.lastState)
    assertTrue("Background auto-translation must not trigger TalkBack announcements", output.announcedStates.isEmpty())

    // Retry clears failure and translates cleanly with an explicit accessibility announcement.
    output.tapRetry()
    assertEquals(2, calls)
    assertEquals(InlineTranslationUiState.Translated("Good morning.", source = "es"), output.lastState)
    assertEquals(listOf(InlineTranslationUiState.Translated("Good morning.", source = "es")), output.announcedStates)
  }

  @Test
  fun dismissOnUnavailableHidesMessageAndPreventsRetranslation() {
    var calls = 0
    val output = RecordingRowView()
    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(45L),
      threadId = 10L,
      foregroundHost = { true },
      translateRunner = { _, _, _, _ ->
        calls++
        null
      },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { TranslationDirection("es", "en") },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    val rowView = View(appContext)
    rows.bind(rowView, output, incomingRecord(id = 13L, threadId = 10L, body = "Buenos días."))
    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)

    rows.onPreDraw()
    assertEquals(InlineTranslationUiState.Unavailable, output.lastState)

    output.tapDismiss()
    assertEquals(InlineTranslationUiState.Hidden, output.lastState)

    rows.onPreDraw()
    assertEquals(1, calls)
    assertEquals(InlineTranslationUiState.Hidden, output.lastState)
  }

  @Test
  fun optOutFocusLossAndDeletedMessageNeverShowUnavailable() {
    var direction: TranslationDirection? = TranslationDirection("es", "en")
    var hasFocus = true
    var stillInDb = true
    val pendingOptOut = CompletableDeferred<String?>()
    val pendingFocusLoss = CompletableDeferred<String?>()
    val output = RecordingRowView()
    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(46L),
      threadId = 11L,
      foregroundHost = { true },
      translateRunner = { _, message, _, _ ->
        when (message.id) {
          14L -> pendingOptOut.await()
          16L -> pendingFocusLoss.await()
          else -> null
        }
      },
      isCurrentInDb = { stillInDb },
      isRowOnScreen = { true },
      readDirection = { direction },
      hasWindowFocus = { hasFocus },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    val rowView = View(appContext)
    rows.bind(rowView, output, incomingRecord(id = 14L, threadId = 11L, body = "Buenos días."))
    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)

    // 1. Opt-out while pending must retire silently to Hidden.
    rows.onPreDraw()
    testDispatcher.scheduler.advanceTimeBy(201)
    assertEquals(InlineTranslationUiState.Pending, output.lastState)
    direction = null
    rows.onPreDraw()
    pendingOptOut.complete(null)
    assertEquals(InlineTranslationUiState.Hidden, output.lastState)
    assertFalse(output.history.contains(InlineTranslationUiState.Unavailable))

    // 2. Deleted/edited message in DB returning null must stay Hidden, never Unavailable.
    direction = TranslationDirection("es", "en")
    stillInDb = false
    rows.bind(rowView, output, incomingRecord(id = 15L, threadId = 11L, body = "Buenas tardes."))
    rows.onPreDraw()
    assertEquals(InlineTranslationUiState.Hidden, output.lastState)
    assertFalse(output.history.contains(InlineTranslationUiState.Unavailable))

    // 3. Focus loss while active/pending must retire silently to Hidden.
    stillInDb = true
    hasFocus = true
    rows.bind(rowView, output, incomingRecord(id = 16L, threadId = 11L, body = "Buenas noches."))
    rows.onPreDraw()
    testDispatcher.scheduler.advanceTimeBy(201)
    assertEquals(InlineTranslationUiState.Pending, output.lastState)
    hasFocus = false
    rows.onWindowFocusChanged(false)
    pendingFocusLoss.complete(null)
    assertEquals(InlineTranslationUiState.Hidden, output.lastState)
    assertFalse(output.history.contains(InlineTranslationUiState.Unavailable))
  }

  @Test
  fun recycledReboundViewHolderIsolatesStaleCallbacksAndInFlightWork() {
    val messageADeferred = CompletableDeferred<String?>()
    var messageBCalls = 0
    val output = RecordingRowView()
    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(47L),
      threadId = 12L,
      foregroundHost = { true },
      translateRunner = { _, message, _, _ ->
        when (message.id) {
          20L -> messageADeferred.await()
          21L -> {
            messageBCalls++
            "Good evening."
          }
          else -> null
        }
      },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { TranslationDirection("es", "en") },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    val rowView = View(appContext)
    rows.bind(rowView, output, incomingRecord(id = 20L, threadId = 12L, body = "Buenos días."))
    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)

    rows.onPreDraw()
    testDispatcher.scheduler.advanceTimeBy(201)
    assertEquals(InlineTranslationUiState.Pending, output.lastState)
    val staleDismissA = output.currentHideOrCancel
    val staleRetryA = output.currentRetry
    val staleDismissErrorA = output.currentDismiss

    // Recycle and rebind the same ViewHolder view to message B.
    rows.bind(rowView, output, incomingRecord(id = 21L, threadId = 12L, body = "Buenas noches."))
    rows.onPreDraw()
    assertEquals(1, messageBCalls)
    assertEquals(InlineTranslationUiState.Translated("Good evening.", source = "es"), output.lastState)

    // Completing stale in-flight work or invoking stale callbacks from message A must NOT affect message B.
    messageADeferred.complete("Good morning.")
    staleDismissA()
    staleRetryA()
    staleDismissErrorA()

    assertEquals(1, messageBCalls)
    assertEquals(InlineTranslationUiState.Translated("Good evening.", source = "es"), output.lastState)
  }

  @Test
  fun pauseClearsPrivateTranslationsAndResumeRequestsFreshResults() {
    var callsA = 0
    var callsB = 0
    val outputA = RecordingRowView()
    val outputB = RecordingRowView()
    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(48L),
      threadId = 13L,
      foregroundHost = { true },
      translateRunner = { _, message, _, _ ->
        when (message.id) {
          30L -> {
            callsA++
            "Good morning."
          }
          31L -> {
            callsB++
            "Good evening."
          }
          else -> null
        }
      },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { TranslationDirection("es", "en") },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    val viewA = View(appContext)
    val viewB = View(appContext)
    rows.bind(viewA, outputA, incomingRecord(id = 30L, threadId = 13L, body = "Buenos días."))
    rows.bind(viewB, outputB, incomingRecord(id = 31L, threadId = 13L, body = "Buenas noches."))
    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)

    rows.onPreDraw()
    assertEquals(1, callsA)
    assertEquals(1, callsB)
    assertEquals(InlineTranslationUiState.Translated("Good morning.", source = "es"), outputA.lastState)
    assertEquals(InlineTranslationUiState.Translated("Good evening.", source = "es"), outputB.lastState)

    // Hide message A while leaving message B translated.
    outputA.tapHideOrCancel()
    assertEquals(InlineTranslationUiState.Translated("Good morning.", collapsed = true, source = "es"), outputA.lastState)

    // Pausing clears private translation results.
    lifecycleOwner.moveTo(Lifecycle.State.STARTED)
    assertEquals(InlineTranslationUiState.Hidden, outputA.lastState)
    assertEquals(InlineTranslationUiState.Hidden, outputB.lastState)

    // Resuming re-translates both rows after the private cache was cleared.
    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)
    rows.onPreDraw()
    assertEquals(2, callsA)
    assertEquals(2, callsB)
    assertEquals(InlineTranslationUiState.Translated("Good morning.", source = "es"), outputA.lastState)
    assertEquals(InlineTranslationUiState.Translated("Good evening.", source = "es"), outputB.lastState)
  }

  @Test
  fun resolveBubbleErrorColorMeetsWcagAaContrastOnDarkAndLightBubbles() {
    val lightError = 0xFFB3261E.toInt()
    val darkError = 0xFFF2B8B5.toInt()
    val lightText = 0xFF1B1B1B.toInt()
    val darkText = 0xFFFFFFFF.toInt()

    val darkWarmBubble = 0xFF3D241A.toInt()
    val darkNeutralBubble = 0xFF242424.toInt()
    val lightWarmBubble = 0xFFFCE9D0.toInt()

    for (baseError in listOf(lightError, darkError, 0xFFEF5350.toInt())) {
      val resolvedDarkWarm = resolveBubbleErrorColor(baseError, darkWarmBubble, darkText)
      assertTrue(
        "Expected >= 4.5:1 contrast on 0xFF3D241A for base #${Integer.toHexString(baseError)}",
        ColorUtils.calculateContrast(resolvedDarkWarm, darkWarmBubble) >= 4.5
      )

      val resolvedDarkNeutral = resolveBubbleErrorColor(baseError, darkNeutralBubble, darkText)
      assertTrue(
        "Expected >= 4.5:1 contrast on 0xFF242424 for base #${Integer.toHexString(baseError)}",
        ColorUtils.calculateContrast(resolvedDarkNeutral, darkNeutralBubble) >= 4.5
      )

      val resolvedLightWarm = resolveBubbleErrorColor(baseError, lightWarmBubble, lightText)
      assertTrue(
        "Expected >= 4.5:1 contrast on 0xFFFCE9D0 for base #${Integer.toHexString(baseError)}",
        ColorUtils.calculateContrast(resolvedLightWarm, lightWarmBubble) >= 4.5
      )
    }
  }

  @Test
  fun blockViewsRenderAllStatesApplyColorsAndRespectMultiselectGuard() {
    val themed = ContextThemeWrapper(appContext, com.google.android.material.R.style.Theme_Material3_Light)
    val binding = CollieInlineTranslationBlockBinding.inflate(LayoutInflater.from(themed))
    val block = InlineTranslationBlockViews(binding)

    val darkBubbleBg = 0xFF3D241A.toInt()
    block.applyBubbleColors(bodyTextColor = Color.WHITE, bubbleBackgroundColor = darkBubbleBg)
    assertEquals(Color.WHITE, binding.conversationItemTranslation.currentTextColor)
    assertEquals(
      resolveBubbleErrorColor(
        baseErrorColor = ThemeUtil.getThemedColor(themed, MaterialR.attr.colorError),
        bubbleBackgroundColor = darkBubbleBg,
        fallbackTextColor = Color.WHITE
      ),
      binding.conversationItemTranslationErrorLabel.currentTextColor
    )
    assertTrue(
      ColorUtils.calculateContrast(binding.conversationItemTranslationErrorLabel.currentTextColor, darkBubbleBg) >= 4.5
    )
    assertTrue(binding.conversationItemTranslationHide.background is RippleDrawable)
    assertTrue(binding.conversationItemTranslationRetry.background is RippleDrawable)
    assertTrue(binding.conversationItemTranslationDismiss.background is RippleDrawable)

    var hideClicks = 0
    var retryClicks = 0
    var dismissClicks = 0
    var blockedClicks = 0
    var interactive = true
    block.canInteract = { interactive }
    block.onInteractionBlocked = { blockedClicks++ }

    block.render(
      state = InlineTranslationUiState.Pending,
      onHideOrCancel = { hideClicks++ }
    )
    assertTrue(binding.root.isVisible)
    assertTrue(binding.conversationItemTranslationHeader.isVisible)
    assertEquals(themed.getString(R.string.InlineTranslation__header_translating), binding.conversationItemTranslationLabel.text.toString())
    assertEquals(themed.getString(R.string.InlineTranslation__cancel), binding.conversationItemTranslationHide.contentDescription.toString())
    assertFalse(binding.conversationItemTranslation.isVisible)
    assertFalse(binding.conversationItemTranslationError.isVisible)

    block.render(
      state = InlineTranslationUiState.Translated("Good morning."),
      onHideOrCancel = { hideClicks++ }
    )
    assertTrue(binding.root.isVisible)
    assertTrue(binding.conversationItemTranslationHeader.isVisible)
    assertFalse(binding.conversationItemTranslationLabel.isVisible)
    assertEquals(themed.getString(R.string.InlineTranslation__hide), binding.conversationItemTranslationHide.contentDescription.toString())
    assertTrue(binding.conversationItemTranslation.isVisible)
    assertEquals("Good morning.", binding.conversationItemTranslation.text.toString())
    assertFalse(binding.conversationItemTranslationError.isVisible)

    binding.conversationItemTranslationHide.performClick()
    assertEquals(1, hideClicks)

    interactive = false
    binding.conversationItemTranslationHide.performClick()
    assertEquals(1, hideClicks)
    assertEquals(1, blockedClicks)

    interactive = true
    block.render(
      state = InlineTranslationUiState.Unavailable,
      onRetry = { retryClicks++ },
      onDismiss = { dismissClicks++ }
    )
    assertTrue(binding.root.isVisible)
    assertFalse(binding.conversationItemTranslationHeader.isVisible)
    assertFalse(binding.conversationItemTranslation.isVisible)
    assertTrue(binding.conversationItemTranslationError.isVisible)
    assertEquals(themed.getString(R.string.InlineTranslation__error_unavailable), binding.conversationItemTranslationErrorLabel.text.toString())

    binding.conversationItemTranslationRetry.performClick()
    binding.conversationItemTranslationDismiss.performClick()
    assertEquals(1, retryClicks)
    assertEquals(1, dismissClicks)

    block.render(InlineTranslationUiState.Hidden)
    assertFalse(binding.root.isVisible)
    assertFalse(binding.conversationItemTranslationHide.hasOnClickListeners())
    assertFalse(binding.conversationItemTranslationRetry.hasOnClickListeners())
    assertFalse(binding.conversationItemTranslationDismiss.hasOnClickListeners())
    binding.conversationItemTranslationHide.performClick()
    binding.conversationItemTranslationRetry.performClick()
    binding.conversationItemTranslationDismiss.performClick()
    assertEquals(1, hideClicks)
    assertEquals(1, retryClicks)
    assertEquals(1, dismissClicks)
  }

  @Test
  fun shrinkWrapShortMessageTranslatedMeasuresHeaderDividerAndShrinkWraps() {
    val maxAvailableWidth = 900
    for (shortBody in listOf("Sí", "Buenos días.")) {
      val fixture = inflateBubbleFixture(bodyText = shortBody)
      fixture.block.render(InlineTranslationUiState.Translated("Good morning."))
      fixture.measureAndLayout(maxAvailableWidth)

      val container = fixture.binding.root
      val label = fixture.binding.conversationItemTranslationLabel
      val hideButton = fixture.binding.conversationItemTranslationHide
      val divider = fixture.binding.conversationItemTranslationDivider
      val header = fixture.binding.conversationItemTranslationHeader
      val translatedBody = fixture.binding.conversationItemTranslation

      assertTrue("Body '$shortBody' must have positive width", fixture.bodyView.measuredWidth > 0)
      assertFalse(label.isVisible)
      assertEquals(translatedBody.parent, hideButton.parent)
      assertTrue("Hide button must have positive width for '$shortBody'", hideButton.measuredWidth > 0)
      assertTrue("Translated body must have positive width for '$shortBody'", translatedBody.measuredWidth > 0)
      assertTrue(
        "Translation container (${container.measuredWidth}) must expand beyond short body (${fixture.bodyView.measuredWidth}) for '$shortBody'",
        container.measuredWidth > fixture.bodyView.measuredWidth
      )
      assertEquals("Divider must span full container width for '$shortBody'", container.measuredWidth, divider.measuredWidth)
      assertEquals(
        "Hide button must sit flush at trailing edge for '$shortBody'",
        container.width - container.paddingEnd,
        header.left + hideButton.right
      )
      assertTrue(
        "Short bubble must still shrink-wrap (${fixture.bubble.measuredWidth} < $maxAvailableWidth) for '$shortBody'",
        fixture.bubble.measuredWidth < maxAvailableWidth
      )
    }

    // Pending state on a short message must also shrink-wrap without inflating to maxAvailableWidth.
    val pendingFixture = inflateBubbleFixture(bodyText = "Sí")
    pendingFixture.block.render(InlineTranslationUiState.Pending)
    pendingFixture.measureAndLayout(maxAvailableWidth)
    assertTrue(pendingFixture.binding.conversationItemTranslationLabel.measuredWidth > 0)
    assertTrue(pendingFixture.binding.conversationItemTranslationHide.measuredWidth > 0)
    assertEquals(
      pendingFixture.binding.root.measuredWidth,
      pendingFixture.binding.conversationItemTranslationDivider.measuredWidth
    )
    assertEquals(
      pendingFixture.binding.root.width - pendingFixture.binding.root.paddingEnd,
      pendingFixture.binding.conversationItemTranslationHeader.left + pendingFixture.binding.conversationItemTranslationHide.right
    )
    assertTrue(
      "Pending short bubble must shrink-wrap (${pendingFixture.bubble.measuredWidth} < $maxAvailableWidth)",
      pendingFixture.bubble.measuredWidth < maxAvailableWidth
    )
  }

  @Test
  fun shrinkWrapWideMessageStretchesDividerAndHeaderToFullBubbleContentWidth() {
    val maxAvailableWidth = 900
    val wideBody = "This is a much longer incoming message body that spans nearly the full bubble width"
    val minWideBodyWidth = 420
    val states = listOf(
      InlineTranslationUiState.Translated("Short."),
      InlineTranslationUiState.Pending,
      InlineTranslationUiState.Unavailable
    )

    for (state in states) {
      val fixture = inflateBubbleFixture(bodyText = wideBody, minBodyWidth = minWideBodyWidth)
      fixture.block.render(state)
      fixture.measureAndLayout(maxAvailableWidth)

      val container = fixture.binding.root
      val containerLp = container.layoutParams as ViewGroup.MarginLayoutParams
      val contentWidth = fixture.bubble.measuredWidth -
        fixture.bubble.paddingLeft -
        fixture.bubble.paddingRight -
        containerLp.leftMargin -
        containerLp.rightMargin

      assertTrue("Wide body must drive bubble content width >= $minWideBodyWidth (was $contentWidth)", contentWidth >= minWideBodyWidth)
      assertEquals("Container must stretch to wide bubble content width for $state", contentWidth, container.measuredWidth)
      assertEquals(
        "Divider must span full wide bubble content width for $state",
        contentWidth,
        fixture.binding.conversationItemTranslationDivider.measuredWidth
      )

      when (state) {
        is InlineTranslationUiState.Translated,
        InlineTranslationUiState.Pending -> {
          val header = fixture.binding.conversationItemTranslationHeader
          val label = if (state == InlineTranslationUiState.Pending) fixture.binding.conversationItemTranslationLabel else fixture.binding.conversationItemTranslation
          val hideButton = fixture.binding.conversationItemTranslationHide
          assertTrue("Header label must have positive width for $state", label.measuredWidth > 0)
          assertTrue("Hide/Cancel button must have positive width for $state", hideButton.measuredWidth > 0)
          assertEquals(
            "Hide/Cancel button must align with trailing edge of wide bubble for $state",
            container.width - container.paddingEnd,
            header.left + hideButton.right
          )
        }

        InlineTranslationUiState.Unavailable -> {
          assertTrue("Error label must have positive width", fixture.binding.conversationItemTranslationErrorLabel.measuredWidth > 0)
          assertTrue("Retry button must have positive width", fixture.binding.conversationItemTranslationRetry.measuredWidth > 0)
          assertTrue("Dismiss button must have positive width", fixture.binding.conversationItemTranslationDismiss.measuredWidth > 0)
        }

        InlineTranslationUiState.Hidden -> Unit
      }
    }
  }

  @Test
  fun shrinkWrapShortMessageUnavailableKeepsErrorLabelAndActionsUnclipped() {
    val maxAvailableWidth = 900
    val fixture = inflateBubbleFixture(bodyText = "Sí")
    fixture.block.render(InlineTranslationUiState.Unavailable)
    fixture.measureAndLayout(maxAvailableWidth)

    val container = fixture.binding.root
    val errorContainer = fixture.binding.conversationItemTranslationError
    val errorLabel = fixture.binding.conversationItemTranslationErrorLabel
    val errorHeaderRow = errorLabel.parent as View
    val retryButton = fixture.binding.conversationItemTranslationRetry
    val dismissButton = fixture.binding.conversationItemTranslationDismiss
    val actionsRow = dismissButton.parent as View
    val divider = fixture.binding.conversationItemTranslationDivider

    assertTrue(
      "Translation container (${container.measuredWidth}) must expand beyond short body (${fixture.bodyView.measuredWidth})",
      container.measuredWidth > fixture.bodyView.measuredWidth
    )
    assertTrue("Error label must have positive width", errorLabel.measuredWidth > 0)
    assertTrue("Retry button must have positive width", retryButton.measuredWidth > 0)
    assertTrue("Dismiss button must have positive width", dismissButton.measuredWidth > 0)
    assertEquals("Divider must match container width", container.measuredWidth, divider.measuredWidth)
    assertTrue(
      "Error label must fit inside container without clipping (${errorContainer.left + errorHeaderRow.left + errorLabel.right} <= ${container.width})",
      errorContainer.left + errorHeaderRow.left + errorLabel.right <= container.width
    )
    assertTrue(
      "Dismiss button must fit inside container without clipping (${errorContainer.left + actionsRow.left + dismissButton.right} <= ${container.width})",
      errorContainer.left + actionsRow.left + dismissButton.right <= container.width
    )
    assertTrue(
      "Unavailable short bubble must still shrink-wrap (${fixture.bubble.measuredWidth} < $maxAvailableWidth)",
      fixture.bubble.measuredWidth < maxAvailableWidth
    )
  }

  private fun inflateBubbleFixture(bodyText: String, minBodyWidth: Int = 0): BubbleFixture {
    val themed = ContextThemeWrapper(appContext, com.google.android.material.R.style.Theme_Material3_Light)
    val bubble = ShrinkWrapLinearLayout(themed).apply {
      orientation = LinearLayoutCompat.VERTICAL
    }
    val horizontalMargin = themed.resources.getDimensionPixelSize(R.dimen.message_bubble_horizontal_padding)
    val topMargin = themed.resources.getDimensionPixelSize(R.dimen.message_bubble_top_padding)
    val bottomMargin = themed.resources.getDimensionPixelSize(R.dimen.message_bubble_bottom_padding)
    val bodyView = TextView(themed).apply {
      id = R.id.conversation_item_body
      text = bodyText
      textSize = 16f
      minimumWidth = minBodyWidth
      layoutParams = LinearLayoutCompat.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
      ).apply {
        marginStart = horizontalMargin
        marginEnd = horizontalMargin
        this.topMargin = topMargin
        this.bottomMargin = bottomMargin
      }
    }
    bubble.addView(bodyView)
    val binding = CollieInlineTranslationBlockBinding.inflate(LayoutInflater.from(themed), bubble, true)
    return BubbleFixture(bubble, bodyView, binding, InlineTranslationBlockViews(binding))
  }

  private class BubbleFixture(
    val bubble: ShrinkWrapLinearLayout,
    val bodyView: TextView,
    val binding: CollieInlineTranslationBlockBinding,
    val block: InlineTranslationBlockViews
  ) {
    fun measureAndLayout(maxAvailableWidth: Int) {
      val widthSpec = View.MeasureSpec.makeMeasureSpec(maxAvailableWidth, View.MeasureSpec.EXACTLY)
      val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
      bubble.measure(widthSpec, heightSpec)
      bubble.layout(0, 0, bubble.measuredWidth, bubble.measuredHeight)
    }
  }

  private fun incomingRecord(id: Long, threadId: Long, body: String): MmsMessageRecord = mockk(relaxed = true) {
    every { fromRecipient.id } returns RecipientId.from(50L)
    every { isPush } returns true
    every { isSecure } returns true
    every { isLatestRevision } returns true
    every { slideDeck } returns SlideDeck()
    every { quote } returns null
    every { sharedContacts } returns emptyList()
    every { linkPreviews } returns emptyList()
    every { messageRanges } returns null
    every { parentStoryId } returns null
    every { storyType } returns StoryType.NONE
    every { giftBadge } returns null
    every { payment } returns null
    every { call } returns null
    every { poll } returns null
    every { this@mockk.body } returns body
    every { this@mockk.id } returns id
    every { this@mockk.threadId } returns threadId
    every { dateSent } returns 100L
  }

  private class RecordingRowView : InlineTranslationRowView {
    val history = mutableListOf<InlineTranslationUiState>()
    val announcedStates = mutableListOf<InlineTranslationUiState>()
    var lastState: InlineTranslationUiState = InlineTranslationUiState.Hidden
      private set
    var currentHideOrCancel: () -> Unit = {}
      private set
    var currentRetry: () -> Unit = {}
      private set
    var currentDismiss: () -> Unit = {}
      private set

    override fun render(
      state: InlineTranslationUiState,
      onHideOrCancel: () -> Unit,
      onRetry: () -> Unit,
      onDismiss: () -> Unit,
      announceResult: Boolean
    ) {
      currentHideOrCancel = onHideOrCancel
      currentRetry = onRetry
      currentDismiss = onDismiss
      lastState = state
      history += state
      if (announceResult) {
        announcedStates += state
      }
    }

    fun tapHideOrCancel() = currentHideOrCancel()
    fun tapRetry() = currentRetry()
    fun tapDismiss() = currentDismiss()
  }

  private class TestLifecycleOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle = registry

    fun moveTo(state: Lifecycle.State) {
      registry.currentState = state
    }
  }
}
