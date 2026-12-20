/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.components.voice

import android.app.Application
import android.net.Uri
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.core.os.bundleOf
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import assertk.assertThat
import assertk.assertions.isGreaterThan
import assertk.assertions.isEqualTo
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Before
import org.junit.After
import org.thoughtcrime.securesms.flags.CollieFlags
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class VoiceNoteMediaControllerGenerationTest {
  @Before fun setUp() { mockkObject(CollieFlags); every { CollieFlags.voiceTranscription } returns true }
  @After fun tearDown() { unmockkObject(CollieFlags) }

  @Test
  fun `scoped intent invalidates delayed tap even before playback starts`() {
    for (stop in listOf(false, true)) {
      val activity = mockk<FragmentActivity>(relaxed = true)
      every { activity.lifecycle } returns mockk<Lifecycle>(relaxed = true)
      val controller = VoiceNoteMediaController(activity, true)
      val a = Uri.parse("content://voice/a")
      val b = Uri.parse("content://voice/b")
      val beforeA = controller.playbackToken(a)
      val beforeB = controller.playbackToken(b)
      if (stop) controller.stopPlaybackAndReset(a) else controller.pausePlayback(a)
      assertThat(controller.playbackToken(a)).isEqualTo(beforeA.first to beforeA.second + 1)
      assertThat(controller.playbackToken(b)).isEqualTo(beforeB)
    }
  }

  @Test
  fun `ordinary play supersedes a pending transcript timestamp`() {
    val activity = mockk<FragmentActivity>(relaxed = true)
    every { activity.lifecycle } returns mockk<Lifecycle>(relaxed = true)
    val controller = VoiceNoteMediaController(activity, true)
    val pendingTimestampGeneration = controller.playbackGeneration

    controller.startConsecutivePlayback(Uri.parse("content://voice/1"), 1L, 0.0)

    assertThat(controller.playbackGeneration).isGreaterThan(pendingTimestampGeneration)
  }
  @Test
  fun `dispatching queued playback does not supersede a later timestamp request`() {
    val activity = mockk<FragmentActivity>(relaxed = true)
    every { activity.lifecycle } returns mockk<Lifecycle>(relaxed = true)
    val controller = VoiceNoteMediaController(activity, true)
    val uri = Uri.parse("content://voice/1")
    controller.startConsecutivePlayback(uri, 1L, 0.0)
    val timestampGeneration = controller.playbackGeneration
    val dispatch = VoiceNoteMediaController::class.java.getDeclaredMethod("dispatchPlayback", VoiceNoteMediaController.PlaybackItem::class.java)
    dispatch.isAccessible = true
    dispatch.invoke(controller, VoiceNoteMediaController.PlaybackItem(uri, 1L, -1, 0.0, false))
    assertThat(controller.playbackGeneration).isEqualTo(timestampGeneration)
  }

  @Test
  fun `resume before connection replaces older queued playback`() {
    val activity = mockk<FragmentActivity>(relaxed = true)
    every { activity.lifecycle } returns mockk<Lifecycle>(relaxed = true)
    val controller = VoiceNoteMediaController(activity, true)
    val newer = Uri.parse("content://voice/2")
    controller.startConsecutivePlayback(Uri.parse("content://voice/1"), 1L, 0.0)
    controller.resumePlayback(newer, 2L)
    val field = VoiceNoteMediaController::class.java.getDeclaredField("queuedPlayback").apply { isAccessible = true }
    assertThat((field.get(controller) as VoiceNoteMediaController.PlaybackItem).audioSlideUri).isEqualTo(newer)
  }

  @Test
  fun `pause or stop clears queued playback before controller connects`() {
    val uri = Uri.parse("content://voice/1")
    val controls = listOf<Pair<Boolean, (VoiceNoteMediaController) -> Unit>>(true to { it.pausePlayback() }, false to { it.pausePlayback(uri) }, false to { it.stopPlaybackAndReset(uri) })
    for ((global, cancel) in controls) {
      val activity = mockk<FragmentActivity>(relaxed = true)
      every { activity.lifecycle } returns mockk<Lifecycle>(relaxed = true)
      val controller = VoiceNoteMediaController(activity, true)
      controller.startConsecutivePlayback(uri, 1L, 0.0)
      val generation = controller.playbackGeneration
      cancel(controller)
      val field = VoiceNoteMediaController::class.java.getDeclaredField("queuedPlayback").apply { isAccessible = true }
      assertThat(field.get(controller)).isEqualTo(null)
      assertThat(controller.playbackGeneration).isEqualTo(generation + if (global) 1L else 0L)
    }
  }

  @Test
  fun `pause and stop target the pending note while another note remains current`() {
    val uri = Uri.parse("content://voice/new")
    for (stop in listOf(false, true)) {
      val activity = mockk<FragmentActivity>(relaxed = true)
      every { activity.lifecycle } returns mockk<Lifecycle>(relaxed = true)
      val controller = VoiceNoteMediaController(activity, true)
      val media = mockk<MediaController>(relaxed = true)
      every { media.currentMediaItem } returns MediaItem.Builder().setUri("content://voice/old").setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse("content://voice/old")).build()).build()
      VoiceNoteMediaController::class.java.getDeclaredField("mediaControllerProperty").apply { isAccessible = true }.set(controller, media)
      controller.startConsecutivePlayback(uri, 1L, 0.0)
      if (stop) {
        controller.stopPlaybackAndReset(uri)
      } else {
        controller.pausePlayback(uri)
      }
      val action = if (stop) VoiceNotePlayerCallback.ACTION_STOP else VoiceNotePlayerCallback.ACTION_PAUSE
      verify(exactly = 1) { media.sendCustomCommand(match { it.customAction == action }, match { it.getLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION) == 1L && it.getLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION) == 2L && it.getString(VoiceNoteMediaController.EXTRA_URI) == uri.toString() }) }
      verify(exactly = 0) { media.stop() }
      verify(exactly = 0) { media.pause() }
    }
  }

  @Test
  fun `scoped controls leave unrelated pending play generation unchanged`() {
    for (stop in listOf(false, true)) {
      val activity = mockk<FragmentActivity>(relaxed = true)
      every { activity.lifecycle } returns mockk<Lifecycle>(relaxed = true)
      val controller = VoiceNoteMediaController(activity, true)
      val media = mockk<MediaController>(relaxed = true)
      val a = Uri.parse("content://voice/a")
      val b = Uri.parse("content://voice/b")
      every { media.currentMediaItem } returns MediaItem.Builder().setUri(a).setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(a).build()).build()
      VoiceNoteMediaController::class.java.getDeclaredField("mediaControllerProperty").apply { isAccessible = true }.set(controller, media)
      controller.startSinglePlaybackAt(b, 2L, 500L)
      val generation = controller.playbackGeneration
      if (stop) controller.stopPlaybackAndReset(a) else controller.pausePlayback(a)
      assertThat(controller.playbackGeneration).isEqualTo(generation)
    }
  }

  @Test
  fun `stable pause and stop continue using player commands`() {
    every { CollieFlags.voiceTranscription } returns false
    val activity = mockk<FragmentActivity>(relaxed = true)
    every { activity.lifecycle } returns mockk<Lifecycle>(relaxed = true)
    val controller = VoiceNoteMediaController(activity, true)
    val media = mockk<MediaController>(relaxed = true)
    val uri = Uri.parse("content://voice/current")
    every { media.currentMediaItem } returns MediaItem.Builder().setUri(uri).setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build()).build()
    VoiceNoteMediaController::class.java.getDeclaredField("mediaControllerProperty").apply { isAccessible = true }.set(controller, media)
    controller.pausePlayback(uri)
    controller.stopPlaybackAndReset(uri)
    verify(exactly = 1) { media.pause() }
    verify(exactly = 1) { media.stop() }
    verify(exactly = 0) { media.sendCustomCommand(any(), any()) }
  }

  @Test
  fun `timestamp requests carry target and generation in one service command`() {
    val activity = mockk<FragmentActivity>(relaxed = true)
    every { activity.lifecycle } returns mockk<Lifecycle>(relaxed = true)
    val controller = VoiceNoteMediaController(activity, true)
    val media = mockk<MediaController>(relaxed = true)
    val uri = Uri.parse("content://voice/1")
    VoiceNoteMediaController::class.java.getDeclaredField("mediaControllerProperty").apply { isAccessible = true }.set(controller, media)
    val commands = mutableListOf<android.os.Bundle>()
    every { media.sendCustomCommand(any(), capture(commands)) } returns mockk(relaxed = true)
    controller.startSinglePlaybackAt(uri, 1L, 1000L)
    controller.startSinglePlaybackAt(uri, 1L, 4200L)
    assertThat(commands.size).isEqualTo(2)
    assertThat(commands.last().getString(VoiceNoteMediaController.EXTRA_URI)).isEqualTo(uri.toString())
    assertThat(commands.last().getLong(VoiceNoteMediaController.EXTRA_POSITION_MS)).isEqualTo(4200L)
    assertThat(commands.last().getLong(VoiceNoteMediaController.EXTRA_MESSAGE_ID)).isEqualTo(1L)
    assertThat(commands.first().getLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION)).isEqualTo(1L)
    assertThat(commands.last().getLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION)).isEqualTo(2L)
    verify(exactly = 0) { media.seekTo(any<Long>()) }
    verify(exactly = 0) { media.addMediaItem(any<MediaItem>()) }
    verify(exactly = 0) { media.play() }
  }
}
