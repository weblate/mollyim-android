/*
 * Copyright 2026 Collie Messenger
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.mediapreview

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.SurfaceHolder
import android.view.ViewTreeObserver
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.ColorStateListDrawable
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.google.android.material.shape.MaterialShapeDrawable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.media.TransformProperties
import org.signal.core.ui.util.ThemeUtil
import org.signal.mediaviewer.MediaViewerScreenTestTags
import org.signal.mediaviewer.MediaViewerState
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.signal.video.VideoPlayer
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.attachments.UriAttachment
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageTestHelper
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mediaviewer.MediaViewerActivity
import org.thoughtcrime.securesms.mediaviewer.MediaViewerViewModel
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.util.DynamicTheme
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import org.signal.core.ui.R as CoreUiR
import org.signal.uicomponents.R as UiComponentsR
import org.signal.video.R as VideoR

/** Real media decoding, activity recreation, and screenshots on Android 15; no account/network media. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class MediaThemeRuntimeTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 0)

  @get:Rule
  val animations = DisableAnimationsRule()

  @get:Rule
  val compose = createEmptyComposeRule()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context get() = harness.context
  private val messageIds = mutableListOf<Long>()
  private lateinit var previousTheme: SettingsValues.Theme
  private var previousDynamicColors = false
  private var previousScreenSecurity = true
  private var previousBiometricLock = false
  private var previousAutoLock = false
  private var previousLockAtStart = false
  private var previousNightMode = AppCompatDelegate.MODE_NIGHT_UNSPECIFIED
  private var pausedVideo: VideoPlayer? = null
  private var videoTrace: VideoTrace? = null

  @Before
  fun setUp() {
    previousTheme = SignalStore.settings.theme
    previousDynamicColors = SignalStore.settings.isDynamicColorsEnabled
    previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    previousBiometricLock = PlainTextKeyValueStore.biometricScreenLockEnabled
    previousAutoLock = ScreenLockController.autoLock
    previousLockAtStart = ScreenLockController.lockScreenAtStart
    previousNightMode = AppCompatDelegate.getDefaultNightMode()
    assertTrue("Dynamic Colors must be available on this test device", DynamicTheme.isDynamicColorsAvailable())

    SignalStore.settings.isScreenSecurityEnabled = false
    PlainTextKeyValueStore.biometricScreenLockEnabled = false
    ScreenLockController.enableAutoLock(false)
    ScreenLockController.lockScreenAtStart = false
  }

  @After
  fun tearDown() {
    instrumentation.runOnMainSync {
      SignalStore.settings.setTheme(previousTheme, previousDynamicColors)
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      PlainTextKeyValueStore.biometricScreenLockEnabled = previousBiometricLock
      ScreenLockController.enableAutoLock(previousAutoLock)
      ScreenLockController.lockScreenAtStart = previousLockAtStart
      AppCompatDelegate.setDefaultNightMode(previousNightMode)
    }
    messageIds.forEach { SignalDatabase.messages.deleteMessage(it) }
    pausedVideo = null
  }

  @Test
  fun composeImageUpdatesItsLightPaletteWithoutRestarting() {
    assertComposePaletteRoundTrip(Sample.IMAGE, SettingsValues.Theme.LIGHT)
  }

  @Test
  fun composeVideoUpdatesItsDarkPaletteWithoutRestarting() {
    val trace = VideoTrace()
    val monitor = ActivityLifecycleMonitorRegistry.getInstance()
    videoTrace = trace
    instrumentation.runOnMainSync { monitor.addLifecycleCallback(trace) }
    try {
      assertComposePaletteRoundTrip(Sample.VIDEO, SettingsValues.Theme.DARK)
    } finally {
      instrumentation.runOnMainSync {
        monitor.removeLifecycleCallback(trace)
        trace.close()
      }
      videoTrace = null
      instrumentation.addResults(Bundle().apply {
        putString("mediaSurfaceTrace", "\nMedia surface trace (elapsed realtime ns)\n${trace.output()}\n")
      })
    }
  }

  private fun assertComposePaletteRoundTrip(sample: Sample, appTheme: SettingsValues.Theme) {
    selectTheme(appTheme, dynamic = false)
    val processId = Process.myPid()
    val intent = mediaIntent(sample, MediaViewerActivity::class.java)
    val dark = appTheme == SettingsValues.Theme.DARK
    ActivityScenario.launch<MediaViewerActivity>(intent).use { scenario ->
      var previousActivity: Activity? = null
      for ((index, dynamic) in listOf(false, true, false).withIndex()) {
        val captureName = "media-compose-${sample.name.lowercase()}-$index-dynamic-$dynamic"
        if (index > 0) {
          changeRetainedPalette(scenario, appTheme, dynamic)
        }
        val activity = awaitReady(scenario, dynamic, captureName, composeContent = true) { media ->
          val state = ViewModelProvider(media)[MediaViewerViewModel::class.java].state.value
          decodedMediaReady(media, sample) &&
            state.loadState == MediaViewerState.LoadState.MEDIA_READY &&
            state.currentCaption?.text == CAPTION &&
            (sample == Sample.VIDEO || state.chromeVisible)
        }
        assertSame(harness.application, activity.application)
        assertEquals(processId, Process.myPid())
        if (previousActivity != null) assertNotSame(previousActivity, activity)

        val surface = if (dynamic) {
          ContextCompat.getColor(activity, if (dark) android.R.color.system_surface_dark else android.R.color.system_surface_light)
        } else {
          Color.parseColor(if (dark) "#24130D" else "#FFF8F0")
        }
        scenario.onActivity { media ->
          assertEquals(if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO, media.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
          assertTrue(ThemeUtil.getThemedBoolean(media, android.R.attr.windowIsTranslucent))
          assertEquals(Color.TRANSPARENT, ThemeUtil.getThemedColor(media, android.R.attr.windowBackground))
          assertEquals(surface, backgroundColor(media.findViewById(R.id.background_scrim)))
        }
        // Recreated videos can resume playing and auto-hide the controls before awaitReady
        // observes the new palette. Prove the decoded RGB frame and pause first, then reveal
        // the controls through the actual video page if playback already hid them.
        if (sample == Sample.VIDEO) {
          captureDecodedMedia(activity, "$captureName-before-chrome", sample, composeContent = true).recycle()
          ensurePausedVideoChromeVisible(scenario)
        }
        compose.onNodeWithTag(if (sample == Sample.VIDEO) MediaViewerScreenTestTags.PAGE_VIDEO else MediaViewerScreenTestTags.PAGE_IMAGE).assertIsDisplayed()
        compose.onNodeWithTag(MediaViewerScreenTestTags.CAPTION).assertIsDisplayed()
        if (sample == Sample.VIDEO) {
          compose.onNodeWithTag(MediaViewerScreenTestTags.PLAY_PAUSE_BUTTON).assertIsDisplayed()
        }
        val toolbarY = compose.onNodeWithTag(MediaViewerScreenTestTags.BACK_BUTTON).fetchSemanticsNode().boundsInWindow.center.y.toInt()
        val captionY = compose.onNodeWithTag(MediaViewerScreenTestTags.CAPTION).fetchSemanticsNode().boundsInWindow.center.y.toInt()
        assertScreenshot(activity, captureName, sample, surface, intArrayOf(toolbarY, captionY), composeContent = true)
        previousActivity = activity
      }
    }
  }

  @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
  private fun ensurePausedVideoChromeVisible(scenario: ActivityScenario<MediaViewerActivity>) {
    compose.waitUntil(5_000) {
      var paused = false
      scenario.onActivity { activity ->
        val video = findVideoPlayer(activity)
        val player = video?.findViewById<PlayerView>(VideoR.id.video_view)?.player
        paused = video === pausedVideo && player != null && !player.playWhenReady && !player.isPlaying
      }
      paused
    }
    compose.waitForIdle()
    var chromeVisible = false
    scenario.onActivity { activity ->
      chromeVisible = ViewModelProvider(activity)[MediaViewerViewModel::class.java].state.value.chromeVisible
    }
    if (!chromeVisible) {
      compose.onNodeWithTag(MediaViewerScreenTestTags.PAGE_VIDEO).performTouchInput { click(center) }
    }
    compose.waitUntil(5_000) {
      var visible = false
      scenario.onActivity { activity ->
        visible = ViewModelProvider(activity)[MediaViewerViewModel::class.java].state.value.chromeVisible
      }
      visible
    }
  }

  @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
  private inner class VideoTrace : ActivityLifecycleCallback {
    private val events = mutableListOf<String>()
    private val observers = mutableMapOf<Activity, ViewTreeObserver.OnPreDrawListener>()
    private var player: ExoPlayer? = null
    private var observedOutput: String? = null
    private var holder: SurfaceHolder? = null
    private val surfaceLifecycle = object : SurfaceHolder.Callback {
      override fun surfaceCreated(holder: SurfaceHolder) {
        record("surface-created ${surfaceIdentity(holder.surface)}")
      }

      override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        record("surface-changed ${surfaceIdentity(holder.surface)} size=${width}x$height format=$format")
      }

      override fun surfaceDestroyed(holder: SurfaceHolder) {
        record("surface-destroyed ${surfaceIdentity(holder.surface)}")
      }
    }
    private val playback = object : Player.Listener {
      override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        record("discontinuity reason=$reason fromMs=${oldPosition.positionMs} toMs=${newPosition.positionMs} ${playbackState()}")
      }

      override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)) {
          record("playback ${playbackState()}")
        }
      }
    }

    private fun playbackState(): String {
      val current = player ?: return "player unavailable"
      return "state=${current.playbackState} positionMs=${current.currentPosition} durationMs=${current.duration} playWhenReady=${current.playWhenReady} isPlaying=${current.isPlaying}"
    }

    fun recordPause(phase: String) {
      record("test-pause $phase ${playbackState()}")
    }

    private val firstFrame = object : AnalyticsListener {
      override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
        record("first-frame output=${surfaceIdentity(output)} rendererElapsedMs=$renderTimeMs")
      }
    }

    override fun onActivityLifecycleChanged(activity: Activity, stage: Stage) {
      if (activity !is MediaViewerActivity) return
      record("activity=${System.identityHashCode(activity)} stage=$stage")
      when (stage) {
        Stage.CREATED -> {
          val listener = ViewTreeObserver.OnPreDrawListener {
            observe(activity)
            true
          }
          observers[activity] = listener
          activity.window.decorView.viewTreeObserver.addOnPreDrawListener(listener)
        }
        Stage.DESTROYED -> removeObserver(activity)
        else -> Unit
      }
    }

    fun observe(activity: Activity): String {
      val video = findVideoPlayer(activity)
      val view = video?.findViewById<PlayerView>(VideoR.id.video_view)
      val nextPlayer = view?.player as? ExoPlayer
      val nextHolder = (view?.videoSurfaceView as? SurfaceView)?.holder
      if (nextHolder !== holder) {
        holder?.removeCallback(surfaceLifecycle)
        holder = nextHolder
        holder?.addCallback(surfaceLifecycle)
      }
      val surface = nextHolder?.surface
      val description = "activity=${System.identityHashCode(activity)} player=${System.identityHashCode(nextPlayer)} surface=${surfaceIdentity(surface)}"
      if (description != observedOutput) {
        record("observed-output $description")
        observedOutput = description
      }
      if (nextPlayer !== player) {
        player?.removeListener(playback)
        player?.removeAnalyticsListener(firstFrame)
        player = nextPlayer
        player?.addAnalyticsListener(firstFrame)
        player?.addListener(playback)
        if (nextPlayer != null) record("listener attached; earlier first-frame events unknown")
      }
      return description
    }

    private fun surfaceIdentity(output: Any?): String =
      if (output is Surface) "${System.identityHashCode(output)} valid=${output.isValid}" else "unknown"

    private fun removeObserver(activity: Activity) {
      observers.remove(activity)?.let { activity.window.decorView.viewTreeObserver.removeOnPreDrawListener(it) }
    }

    fun close() {
      observers.keys.toList().forEach(::removeObserver)
      player?.removeAnalyticsListener(firstFrame)
      player?.removeListener(playback)
      holder?.removeCallback(surfaceLifecycle)
      record("trace teardown")
    }

    @Synchronized
    fun record(event: String) {
      events += "${SystemClock.elapsedRealtimeNanos()} $event"
    }

    @Synchronized
    fun output(): String = events.joinToString("\n")
  }

  private fun selectTheme(theme: SettingsValues.Theme, dynamic: Boolean) {
    instrumentation.runOnMainSync {
      SignalStore.settings.setTheme(theme, dynamic)
      DynamicTheme.setDefaultDayNightMode(context)
    }
  }

  private fun <T : Activity> changeRetainedPalette(scenario: ActivityScenario<T>, theme: SettingsValues.Theme, dynamic: Boolean) {
    scenario.moveToState(Lifecycle.State.CREATED)
    instrumentation.runOnMainSync { SignalStore.settings.setTheme(theme, dynamic) }
    scenario.moveToState(Lifecycle.State.RESUMED)
  }

  private fun <T : Activity> awaitReady(scenario: ActivityScenario<T>, dynamic: Boolean, captureName: String, composeContent: Boolean = false, ready: (T) -> Boolean): T {
    val deadline = SystemClock.uptimeMillis() + 20_000
    var lastState = "Activity not observed"
    while (SystemClock.uptimeMillis() < deadline) {
      // The Compose test clock only drives recomposition when the test synchronizes with it.
      if (composeContent) compose.waitForIdle()
      var found: T? = null
      scenario.onActivity { activity ->
        val appliedDynamic = ThemeUtil.getThemedBoolean(activity, CoreUiR.attr.dynamic_colors)
        val mediaReady = ready(activity)
        lastState = "dynamic=$appliedDynamic, ready=$mediaReady" + if (activity is MediaViewerActivity) {
          ", ${ViewModelProvider(activity)[MediaViewerViewModel::class.java].state.value}"
        } else {
          ""
        }
        if (appliedDynamic == dynamic && mediaReady) {
          found = activity
        }
      }
      found?.let {
        instrumentation.waitForIdleSync()
        return it
      }
      SystemClock.sleep(50)
    }
    instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
      try {
        saveScreenshot(bitmap, "$captureName-readiness-failure")
      } finally {
        bitmap.recycle()
      }
    }
    error("Media did not decode and display the requested palette (dynamic=$dynamic): $lastState")
  }

  @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
  private fun decodedMediaReady(activity: Activity, sample: Sample): Boolean {
    if (sample == Sample.IMAGE) {
      return activity.findViewById<SubsamplingScaleImageView>(UiComponentsR.id.subsampling_image_view)?.isImageLoaded == true
    }
    val video = findVideoPlayer(activity) ?: return false
    val player = video.findViewById<PlayerView>(VideoR.id.video_view)?.player
    // A thumbnail or a player stuck on its initial paused frame must not satisfy readiness.
    return video.duration > 0 && player?.playbackState == Player.STATE_READY && player.isPlaying
  }

  private fun mediaIntent(sample: Sample, activityClass: Class<out Activity>): Intent {
    val bytes = instrumentation.context.assets.open(sample.asset).use { it.readBytes() }
    val uri = AppDependencies.blobs.forData(bytes).withMimeType(sample.mimeType).createForSingleSessionInMemory()
    val attachment = UriAttachment(
      dataUri = uri,
      contentType = sample.mimeType,
      transferState = AttachmentTable.TRANSFER_PROGRESS_DONE,
      size = bytes.size.toLong(),
      width = sample.width,
      height = sample.height,
      fileName = sample.asset.substringAfterLast('/'),
      fastPreflightId = null,
      voiceNote = false,
      borderless = false,
      videoGif = false,
      quote = false,
      quoteTargetContentType = null,
      caption = CAPTION,
      stickerLocator = null,
      blurHash = null,
      audioHash = null,
      transformProperties = TransformProperties.empty()
    )
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(harness.self)
    val messageId = MessageTestHelper.insert(
      OutgoingMessage(
        threadRecipient = harness.self,
        sentTimeMillis = System.currentTimeMillis(),
        body = CAPTION,
        isSecure = true,
        attachments = listOf(attachment)
      ),
      threadId
    )
    messageIds += messageId
    SignalDatabase.messages.markAsSent(messageId, true)
    val stored = SignalDatabase.attachments.getAttachmentsForMessage(messageId).single()
    val record = checkNotNull(SignalDatabase.media.getViewableGalleryMediaForAttachment(threadId, stored.attachmentId.id))
    val intent = MediaIntentFactory.intentFromMediaRecord(context, record, leftIsRecent = false, allMediaInRail = false)
    val args = MediaIntentFactory.requireArguments(intent.extras!!).skipSharedElementTransition(true)
    // Exercise both real viewer implementations irrespective of the rollout flag.
    return MediaIntentFactory.create(context, args).setClass(context, activityClass)
  }

  private fun backgroundColor(view: View): Int = when (val background = view.background) {
    is ColorDrawable -> background.color
    is ColorStateListDrawable -> background.colorStateList.defaultColor
    is MaterialShapeDrawable -> background.fillColor!!.defaultColor
    else -> error("Unexpected background $background")
  }

  private fun assertScreenshot(activity: Activity, name: String, sample: Sample, surface: Int, sampleYs: IntArray, chromeUnderlayY: Int? = null, composeContent: Boolean = false) {
    val bitmap = captureDecodedMedia(activity, name, sample, composeContent)
    try {
      saveScreenshot(bitmap, name)
      val chrome = if (chromeUnderlayY != null) {
        // The legacy video SurfaceView can cover the letterbox with black. Sample the clear
        // letterbox below the toolbar and composite the exact 222-alpha chrome over it.
        val underlay = bitmap.getPixel(bitmap.width - 2, chromeUnderlayY)
        assertTrue("Letterbox must use the themed backdrop or the black video surface", underlay == surface || underlay == Color.BLACK)
        ColorUtils.compositeColors(ColorUtils.setAlphaComponent(surface, 222), underlay)
      } else {
        surface
      }
      // Landscape fixtures leave the toolbar and caption over the backdrop. Sample their clear
      // right edge to check the rendered chrome as well as the View/resource assertions above.
      for (y in sampleYs) {
        assertTrue("Chrome must lie within the captured screen", y in 0 until bitmap.height)
        val actual = bitmap.getPixel(bitmap.width - 2, y)
        assertEquals(Color.red(chrome).toDouble(), Color.red(actual).toDouble(), 2.0)
        assertEquals(Color.green(chrome).toDouble(), Color.green(actual).toDouble(), 2.0)
        assertEquals(Color.blue(chrome).toDouble(), Color.blue(actual).toDouble(), 2.0)
      }
    } finally {
      bitmap.recycle()
    }
  }

  private fun captureDecodedMedia(activity: Activity, name: String, sample: Sample, composeContent: Boolean): Bitmap {
    val deadline = SystemClock.uptimeMillis() + 5_000
    while (true) {
      // A decoded bitmap can be ready before its next draw. Keep driving Compose while waiting
      // for the fixture itself to appear; a load-state or caption alone cannot prove rendering.
      if (composeContent) compose.waitForIdle()
      instrumentation.waitForIdleSync()
      var points = emptyList<PatternPoint>()
      var sampledVideo: VideoPlayer? = null
      var sampledOutput: String? = null
      instrumentation.runOnMainSync {
        if (sample == Sample.VIDEO) {
          sampledVideo = findVideoPlayer(activity)
          sampledOutput = videoTrace?.observe(activity)
        }
        points = fixturePoints(activity, sample)
      }
      val captureStarted = SystemClock.elapsedRealtimeNanos()
      val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
      val pixels = points.map { point ->
        if (point.x in 0 until bitmap.width && point.y in 0 until bitmap.height) bitmap.getPixel(point.x, point.y) else Color.TRANSPARENT
      }
      if (sample == Sample.VIDEO) {
        videoTrace?.record("capture $name startedNs=$captureStarted $sampledOutput pixels=${pixels.map(Integer::toHexString)}")
      }
      // Both fixtures have red, green, and blue vertical bands. Check two interior rows so a
      // blank frame, placeholder, or covering dialog cannot pass. Channel dominance is stable
      // across SDR video color conversion; exact theme/chrome RGB assertions remain separate.
      val fixtureVisible = points.size == 6 && points.indices.all { index ->
        val channels = intArrayOf(Color.red(pixels[index]), Color.green(pixels[index]), Color.blue(pixels[index]))
        channels[points[index].dominantChannel] >= 192 && channels.indices.all { channel ->
          channel == points[index].dominantChannel || channels[channel] <= 64
        }
      }
      if (fixtureVisible) {
        var pausedCurrentVideo = sample != Sample.VIDEO
        if (sample == Sample.VIDEO) {
          instrumentation.runOnMainSync {
            val video = findVideoPlayer(activity)
            if (video != null && video === sampledVideo) {
              if (pausedVideo !== video) {
                // Freeze only after this surface has displayed the fixture. Every frame is identical.
                videoTrace?.recordPause("before")
                video.pause()
                videoTrace?.recordPause("after")
                pausedVideo = video
              } else {
                pausedCurrentVideo = true
              }
            }
          }
        }
        // Re-capture after pausing so the saved screenshot still proves the frame is visible.
        if (pausedCurrentVideo) return bitmap
      }
      if (SystemClock.uptimeMillis() >= deadline) {
        try {
          if (sample == Sample.VIDEO) {
            videoTrace?.let { trace ->
              runCatching { probeVideoSurface(activity, name, points, trace) }
                .onFailure { trace.record("direct-copy $name error=${it.javaClass.simpleName}") }
            }
          }
          saveScreenshot(bitmap, "$name-frame-failure")
        } finally {
          bitmap.recycle()
        }
        error("The ${sample.name.lowercase()} fixture's RGB bands were not visible: ${points.zip(pixels).joinToString { (point, color) -> "$point=${Integer.toHexString(color)}" }}")
      }
      bitmap.recycle()
      SystemClock.sleep(50)
    }
  }

  @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
  private fun probeVideoSurface(activity: Activity, name: String, points: List<PatternPoint>, trace: VideoTrace) {
    val finished = CountDownLatch(1)
    val timedOut = AtomicBoolean()
    instrumentation.runOnMainSync {
      val view = findVideoPlayer(activity)?.findViewById<PlayerView>(VideoR.id.video_view)?.videoSurfaceView as? SurfaceView
      if (view == null || !view.holder.surface.isValid || view.width == 0 || view.height == 0) {
        trace.record("direct-copy $name unavailable")
        finished.countDown()
        return@runOnMainSync
      }

      val origin = IntArray(2)
      view.getLocationOnScreen(origin)
      val width = view.width
      val height = view.height
      val source = trace.observe(activity)
      val copy = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
      trace.record("direct-copy $name requested $source")
      try {
        PixelCopy.request(view, copy, { result ->
          try {
            if (timedOut.get()) return@request
            val surface = view.holder.surface
            val current = "surface=${System.identityHashCode(surface)} valid=${surface.isValid}"
            val samples = if (result == PixelCopy.SUCCESS) {
              points.map { point ->
                val x = point.x - origin[0]
                val y = point.y - origin[1]
                if (x in 0 until width && y in 0 until height) {
                  Integer.toHexString(copy.getPixel(x * copy.width / width, y * copy.height / height))
                } else {
                  "outside"
                }
              }
            } else {
              emptyList()
            }
            trace.record("direct-copy $name result=$result source={$source} current={$current} pixels=$samples")
          } catch (error: RuntimeException) {
            trace.record("direct-copy $name callback error=${error.javaClass.simpleName}")
          } finally {
            copy.recycle()
            finished.countDown()
          }
        }, Handler(Looper.getMainLooper()))
      } catch (error: RuntimeException) {
        copy.recycle()
        trace.record("direct-copy $name request error=${error.javaClass.simpleName}")
        finished.countDown()
      }
    }
    if (!finished.await(1, TimeUnit.SECONDS)) {
      timedOut.set(true)
      trace.record("direct-copy $name callback timeout")
    }
  }

  private fun fixturePoints(activity: Activity, sample: Sample): List<PatternPoint> {
    val location = IntArray(2)
    val points = mutableListOf<PatternPoint>()
    if (sample == Sample.IMAGE) {
      val image = activity.findViewById<SubsamplingScaleImageView>(UiComponentsR.id.subsampling_image_view) ?: return emptyList()
      if (!image.isShown || !image.isImageLoaded) return emptyList()
      image.getLocationOnScreen(location)
      for (row in listOf(0.25f, 0.75f)) {
        for (channel in 0..2) {
          val point = image.sourceToViewCoord(sample.width * (channel + 0.5f) / 3f, sample.height * row) ?: return emptyList()
          points += PatternPoint(location[0] + point.x.roundToInt(), location[1] + point.y.roundToInt(), channel)
        }
      }
    } else {
      val frame = findVideoPlayer(activity)?.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return emptyList()
      if (!frame.isShown || frame.width == 0 || frame.height == 0) return emptyList()
      frame.getLocationOnScreen(location)
      for (row in listOf(0.25f, 0.75f)) {
        for (channel in 0..2) {
          points += PatternPoint(location[0] + (frame.width * (channel + 0.5f) / 3f).roundToInt(), location[1] + (frame.height * row).roundToInt(), channel)
        }
      }
    }
    return points
  }

  private fun findVideoPlayer(activity: Activity): VideoPlayer? =
    (activity.window.decorView as ViewGroup).descendants.filterIsInstance<VideoPlayer>().firstOrNull { it.isShown }

  private data class PatternPoint(val x: Int, val y: Int, val dominantChannel: Int)

  private fun saveScreenshot(bitmap: Bitmap, name: String) {
    val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
      ?.let(::File) ?: File(context.getExternalFilesDir(null), "theme-regression")
    assertTrue(output.isDirectory || output.mkdirs())
    File(output, "$name.png").outputStream().use { stream ->
      assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
    }
  }

  private enum class Sample(val asset: String, val mimeType: String, val width: Int, val height: Int) {
    IMAGE("images/theme_sample.png", "image/png", 160, 90),
    // Keep playback longer than the 20s readiness and 5s capture windows. The one-second clip
    // can rewind before the first screenshot on hosted emulators. Repeat its packets without
    // re-encoding: ffmpeg -stream_loop 29 -i theme_sample.mp4 -c copy -movflags +faststart theme_palette.mp4
    VIDEO("videos/theme_palette.mp4", "video/mp4", 160, 90)
  }

  companion object {
    private const val CAPTION = "Theme regression media"
  }
}
