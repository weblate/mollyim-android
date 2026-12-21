package org.thoughtcrime.securesms.components.voice

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.common.Timeline
import androidx.test.core.app.ApplicationProvider
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.thoughtcrime.securesms.flags.CollieFlags
import io.mockk.every
import io.mockk.slot
import io.mockk.mockk
import io.mockk.verify
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class VoiceNotePlayerCallbackTest {
  private val context: Context = ApplicationProvider.getApplicationContext()
  private val mediaAudioAttributes = AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).setUsage(C.USAGE_MEDIA).build()
  private val callAudioAttributes = AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).setUsage(C.USAGE_VOICE_COMMUNICATION).build()
  private val session = mockk<MediaSession>()
  private val controllerInfo = mockk<MediaSession.ControllerInfo>()
  private val player = mockk<VoiceNotePlayer>(relaxUnitFun = true)
  private val testSubject = VoiceNotePlayerCallback(context, player)
  private val targetUri = Uri.parse("content://voice/target")

  @Before
  fun setUp() {
    mockkObject(CollieFlags)
    every { CollieFlags.voiceTranscription } returns true
    every { controllerInfo.uid } returns android.os.Process.myUid()
    every { controllerInfo.isTrusted } returns true
    every { session.isMediaNotificationController(controllerInfo) } returns false
    every { player.playbackState } returns Player.STATE_READY
    every { player.currentMediaItemIndex } returns 0
    every { player.duration } returns C.TIME_UNSET
    every { player.currentMediaItem } returns item(targetUri, 1)
  }

  @After fun tearDown() { unmockkObject(CollieFlags) }

  private fun item(uri: Uri, id: Long): MediaItem = MediaItem.Builder()
    .setUri(uri)
    .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
    .setMediaMetadata(MediaMetadata.Builder().setExtras(Bundle().apply { putLong(VoiceNoteMediaItemFactory.EXTRA_MESSAGE_ID, id) }).build())
    .build()

  private fun request(uri: Uri, id: Long, generation: Long, single: Boolean = false, position: Long = 1200L): Bundle = Bundle().apply {
    putString(VoiceNoteMediaController.EXTRA_URI, uri.toString())
    putLong(VoiceNoteMediaController.EXTRA_MESSAGE_ID, id)
    putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, generation)
    putBoolean(VoiceNoteMediaController.EXTRA_PLAY_SINGLE, single)
    putLong(VoiceNoteMediaController.EXTRA_POSITION_MS, position)
  }

  private fun send(callback: VoiceNotePlayerCallback, args: Bundle) = callback.onCustomCommand(
    session, controllerInfo, SessionCommand(VoiceNotePlayerCallback.ACTION_PLAYBACK, Bundle.EMPTY), args
  )

  @Test
  fun `ordered controls obey generations and cancel pending loads`() {
    for (action in listOf(VoiceNotePlayerCallback.ACTION_PAUSE, VoiceNotePlayerCallback.ACTION_STOP)) {
      val tasks = mutableListOf<Runnable>()
      val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(item(targetUri, 1)) }
      val control = SessionCommand(action, Bundle.EMPTY)
      fun controlAt(generation: Long) = callback.onCustomCommand(session, controllerInfo, control, Bundle().apply { putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, generation) }).get()
      every { player.currentMediaItem } returns null
      send(callback, request(targetUri, 1, 1))
      controlAt(2)
      tasks.single().run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      verify(exactly = 0) { player.clearMediaItems() }
      every { player.currentMediaItem } returns item(targetUri, 1)
      send(callback, request(targetUri, 1, 4))
      controlAt(3)
      if (action == VoiceNotePlayerCallback.ACTION_PAUSE) verify(exactly = 1) { player.pause() } else verify(exactly = 1) { player.stop() }
      assertEquals(SessionResult.RESULT_ERROR_BAD_VALUE, callback.onCustomCommand(session, controllerInfo, control, Bundle()).get().resultCode)
      every { controllerInfo.uid } returns android.os.Process.myUid() + 1
      assertFalse(callback.onConnect(session, controllerInfo).availableSessionCommands.contains(control))
      assertEquals(SessionResult.RESULT_ERROR_PERMISSION_DENIED, controlAt(5).resultCode)
      every { controllerInfo.uid } returns android.os.Process.myUid()
      every { CollieFlags.voiceTranscription } returns false
      assertFalse(callback.onConnect(session, controllerInfo).availableSessionCommands.contains(control))
      assertEquals(SessionResult.RESULT_ERROR_PERMISSION_DENIED, controlAt(5).resultCode)
      every { CollieFlags.voiceTranscription } returns true
    }
  }

  @Test
  fun `scoped controls cancel only their target`() {
    for (action in listOf(VoiceNotePlayerCallback.ACTION_PAUSE, VoiceNotePlayerCallback.ACTION_STOP)) {
      val tasks = mutableListOf<Runnable>()
      val other = Uri.parse("content://voice/other")
      val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(item(targetUri, 1)) }
      every { player.currentMediaItem } returns item(other, 2)
      send(callback, request(targetUri, 1, 1))
      val args = Bundle().apply {
        putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, 2)
        putString(VoiceNoteMediaController.EXTRA_URI, targetUri.toString())
      }
      callback.onCustomCommand(session, controllerInfo, SessionCommand(action, Bundle.EMPTY), args).get()
      tasks.single().run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      verify(exactly = 0) { player.clearMediaItems() }
      verify(exactly = 0) { player.pause() }
      verify(exactly = 0) { player.stop() }
    }
  }

  @Test
  fun `scoped pause of current item preserves a different pending load`() {
    val tasks = mutableListOf<Runnable>()
    val other = Uri.parse("content://voice/other")
    val resolved = item(other, 2)
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(resolved) }
    every { player.currentMediaItem } returns item(targetUri, 1)
    every { player.mediaItemCount } returns 0
    mockkStatic(VoiceNoteMediaItemFactory::class)
    try {
      every { VoiceNoteMediaItemFactory.buildNextVoiceNoteMediaItem(resolved) } returns resolved
      send(callback, request(other, 2, 1))
      val args = Bundle().apply {
        putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, 2)
        putString(VoiceNoteMediaController.EXTRA_URI, targetUri.toString())
      }
      callback.onCustomCommand(session, controllerInfo, SessionCommand(VoiceNotePlayerCallback.ACTION_PAUSE, Bundle.EMPTY), args).get()
      tasks.single().run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      verify { player.pauseScoped() }
      verify { player.addMediaItems(listOf(resolved)) }
    } finally { unmockkStatic(VoiceNoteMediaItemFactory::class) }
  }

  @Test
  fun `removing a note cancels only its pending load`() {
    every { player.currentMediaItem } returns item(Uri.parse("content://voice/current"), 2)
    every { player.mediaItemCount } returns 0
    for (removed in listOf(targetUri, Uri.parse("content://voice/other"))) {
      val tasks = mutableListOf<Runnable>()
      val resolved = item(targetUri, 1)
      val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(resolved) }
      mockkStatic(VoiceNoteMediaItemFactory::class)
      try {
        every { VoiceNoteMediaItemFactory.buildNextVoiceNoteMediaItem(resolved) } returns resolved
        send(callback, request(targetUri, 1, 1))
        callback.cancelPendingPlayback(removed)
        tasks.single().run()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        verify(exactly = if (removed == targetUri) 0 else 1) { player.addMediaItems(listOf(resolved)) }
      } finally {
        unmockkStatic(VoiceNoteMediaItemFactory::class)
        io.mockk.clearMocks(player, answers = false)
      }
    }
  }

  @Test
  fun `real player scoped controls preserve unrelated load through cancellation hook`() {
    for (action in listOf(VoiceNotePlayerCallback.ACTION_PAUSE, VoiceNotePlayerCallback.ACTION_STOP)) {
      val tasks = mutableListOf<Runnable>()
      val other = Uri.parse("content://voice/other")
      val resolved = item(other, 2)
      val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
      every { delegate.currentMediaItem } returns item(targetUri, 1)
      every { delegate.mediaItemCount } returns 0
      val realPlayer = VoiceNotePlayer(context, delegate)
      val callback = VoiceNotePlayerCallback(context, realPlayer, java.util.concurrent.Executor { tasks.add(it) }) { listOf(resolved) }
      realPlayer.onPlaybackCancelled = { callback.cancelPendingPlayback() }
      mockkStatic(VoiceNoteMediaItemFactory::class)
      try {
        every { VoiceNoteMediaItemFactory.buildNextVoiceNoteMediaItem(resolved) } returns resolved
        send(callback, request(other, 2, 1))
        val args = Bundle().apply {
          putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, 1)
          putString(VoiceNoteMediaController.EXTRA_URI, targetUri.toString())
          putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1)
        }
        callback.onCustomCommand(session, controllerInfo, SessionCommand(action, Bundle.EMPTY), args).get()
        tasks.single().run()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        if (action == VoiceNotePlayerCallback.ACTION_PAUSE) verify { delegate.pause() } else verify { delegate.stop() }
        verify { delegate.addMediaItems(listOf(resolved)) }
      } finally { unmockkStatic(VoiceNoteMediaItemFactory::class) }
    }
  }

  @Test
  fun `scoped command arriving first does not suppress unrelated older global play`() {
    val a = targetUri
    val b = Uri.parse("content://voice/b")
    val tasks = mutableListOf<Runnable>()
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(item(b, 2)) }
    every { player.currentMediaItem } returns item(a, 1)
    val control = Bundle().apply {
      putString(VoiceNoteMediaController.EXTRA_URI, a.toString())
      putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, 1)
      putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1)
    }
    callback.onCustomCommand(session, controllerInfo, SessionCommand(VoiceNotePlayerCallback.ACTION_PAUSE, Bundle.EMPTY), control).get()
    send(callback, request(b, 2, 1).apply { putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1) })
    assertEquals(1, tasks.size)
  }

  @Test
  fun `older scoped control cannot override later global play`() {
    send(testSubject, request(targetUri, 1, 2).apply { putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 2) })
    val control = Bundle().apply {
      putString(VoiceNoteMediaController.EXTRA_URI, targetUri.toString())
      putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, 1)
      putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1)
    }
    testSubject.onCustomCommand(session, controllerInfo, SessionCommand(VoiceNotePlayerCallback.ACTION_PAUSE, Bundle.EMPTY), control).get()
    verify(exactly = 0) { player.pauseScoped() }
  }

  @Test
  fun `cancelled newer play still supersedes an older play of another note`() {
    val other = Uri.parse("content://voice/other")
    val tasks = mutableListOf<Runnable>()
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(item(other, 2)) }
    val control = Bundle().apply {
      putString(VoiceNoteMediaController.EXTRA_URI, targetUri.toString())
      putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, 2)
      putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 2)
    }
    callback.onCustomCommand(session, controllerInfo, SessionCommand(VoiceNotePlayerCallback.ACTION_PAUSE, Bundle.EMPTY), control).get()
    send(callback, request(targetUri, 1, 2).apply { putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1) })
    send(callback, request(other, 2, 1).apply { putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1) })
    assertTrue(tasks.isEmpty())
    verify(exactly = 0) { player.play() }
  }

  @Test
  fun `cancelled newer play invalidates an older load that arrived first`() {
    val other = Uri.parse("content://voice/other")
    val tasks = mutableListOf<Runnable>()
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(item(other, 2)) }
    val control = Bundle().apply {
      putString(VoiceNoteMediaController.EXTRA_URI, targetUri.toString())
      putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, 2)
      putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 2)
    }
    callback.onCustomCommand(session, controllerInfo, SessionCommand(VoiceNotePlayerCallback.ACTION_PAUSE, Bundle.EMPTY), control).get()
    send(callback, request(other, 2, 1).apply { putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1) })
    send(callback, request(targetUri, 1, 2).apply { putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1) })
    tasks.single().run()
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    verify(exactly = 0) { player.clearMediaItems() }
  }

  @Test
  fun `newer scoped command suppresses older play of same target`() {
    val control = Bundle().apply {
      putString(VoiceNoteMediaController.EXTRA_URI, targetUri.toString())
      putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, 1)
      putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 2)
    }
    testSubject.onCustomCommand(session, controllerInfo, SessionCommand(VoiceNotePlayerCallback.ACTION_PAUSE, Bundle.EMPTY), control).get()
    send(testSubject, request(targetUri, 1, 1).apply { putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1) })
    verify(exactly = 0) { player.play() }
  }

  @Test
  fun `untagged add remains available to Media3`() {
    val item = MediaItem.Builder().setUri(Uri.parse("content://voice/legacy")).build()
    assertEquals(listOf(item), testSubject.onAddMediaItems(session, controllerInfo, mutableListOf(item)).get())
  }

  @Test
  fun `ordinary Media3 play does not cancel a legacy playlist lookup`() {
    val tasks = mutableListOf<Runnable>()
    val resolved = item(targetUri, 1)
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(resolved) }
    val extras = Bundle().apply { putLong(VoiceNoteMediaController.EXTRA_MESSAGE_ID, 1) }
    val requested = MediaItem.Builder().setUri(targetUri).setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(targetUri).setExtras(extras).build()).build()
    every { player.mediaItemCount } returns 0
    mockkStatic(VoiceNoteMediaItemFactory::class)
    try {
      every { VoiceNoteMediaItemFactory.buildNextVoiceNoteMediaItem(resolved) } returns resolved
      callback.onAddMediaItems(session, controllerInfo, mutableListOf(requested))
      VoiceNoteSessionPlayer(player) { callback.cancelPendingPlayback() }.setPlayWhenReady(true)
      tasks.single().run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      verify { player.addMediaItems(listOf(resolved)) }
    } finally { unmockkStatic(VoiceNoteMediaItemFactory::class) }
  }

  @Test
  fun `newer request seeks actual current target and invalidates earlier pending load`() {
    val tasks = mutableListOf<Runnable>()
    val a = Uri.parse("content://voice/a")
    val b = Uri.parse("content://voice/b")
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(item(b, 2)) }
    every { player.currentMediaItem } returns item(a, 1)
    send(callback, request(b, 2, 1))
    send(callback, request(a, 1, 2))
    tasks.single().run()
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    verify { player.seekTo(1200L) }
    verify { player.play() }
    verify(exactly = 0) { player.clearMediaItems() }
  }

  @Test
  fun `older request arriving after newer request is ignored`() {
    val tasks = mutableListOf<Runnable>()
    val a = Uri.parse("content://voice/a")
    val b = Uri.parse("content://voice/b")
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(item(b, 2)) }
    every { player.currentMediaItem } returns item(a, 1)
    send(callback, request(a, 1, 2))
    send(callback, request(b, 2, 1))
    assertTrue(tasks.isEmpty())
    verify { player.seekTo(1200L) }
    verify(exactly = 0) { player.clearMediaItems() }
  }

  @Test
  fun `stale controller view loads target rather than seeking service current item`() {
    val tasks = mutableListOf<Runnable>()
    val a = Uri.parse("content://voice/a")
    val b = Uri.parse("content://voice/b")
    val resolved = item(a, 1)
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(resolved) }
    every { player.currentMediaItem } returns item(b, 2)
    every { player.mediaItemCount } returns 0
    mockkStatic(VoiceNoteMediaItemFactory::class)
    try {
      every { VoiceNoteMediaItemFactory.buildNextVoiceNoteMediaItem(resolved) } returns resolved
      send(callback, request(a, 1, 2))
      verify(exactly = 0) { player.seekTo(any<Long>()) }
      tasks.single().run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      verify { player.clearMediaItems() }
      verify { player.addMediaItems(listOf(resolved)) }
      verify { player.seekTo(0, 1200L) }
      verify { player.prepare() }
    } finally { unmockkStatic(VoiceNoteMediaItemFactory::class) }
  }

  @Test
  fun `resolved wrong identity cannot replace playback`() {
    val tasks = mutableListOf<Runnable>()
    val uri = Uri.parse("content://voice/a")
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(item(uri, 9)) }
    every { player.currentMediaItem } returns item(uri, 9)
    send(callback, request(uri, 1, 1))
    tasks.single().run()
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    verify(exactly = 0) { player.clearMediaItems() }
    verify(exactly = 0) { player.seekTo(any<Long>()) }
  }

  @Test
  fun `pending replacement does not cancel committed consecutive queue extension`() {
    val tasks = mutableListOf<Runnable>()
    val a = Uri.parse("content://voice/a")
    val b = Uri.parse("content://voice/b")
    val first = item(a, 1)
    val next = item(b, 2)
    var result = listOf(first)
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { result }
    every { player.currentMediaItem } returns null
    every { player.mediaItemCount } returns 0
    mockkStatic(VoiceNoteMediaItemFactory::class)
    try {
      every { VoiceNoteMediaItemFactory.buildNextVoiceNoteMediaItem(any()) } returns first
      send(callback, request(a, 1, 1))
      tasks.removeAt(0).run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      every { player.currentMediaItem } returns first
      every { player.mediaItemCount } returns 1
      every { player.getMediaItemAt(0) } returns first
      result = listOf(first, next)
      callback.loadMoreVoiceNotes()
      send(callback, request(b, 2, 2))
      send(callback, request(a, 1, 3))
      tasks.removeAt(0).run()
      tasks.removeAt(0).run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      verify(exactly = 1) { player.addMediaItems(1, listOf(next)) }
    } finally { unmockkStatic(VoiceNoteMediaItemFactory::class) }
  }

  @Test
  fun `resume keeps current position and ordinary play seeks progress`() {
    val uri = Uri.parse("content://voice/a")
    every { player.currentMediaItem } returns item(uri, 1)
    every { player.duration } returns 10000L
    val resume = request(uri, 1, 1).apply { putBoolean(VoiceNoteMediaController.EXTRA_RESUME, true) }
    send(testSubject, resume)
    verify(exactly = 0) { player.seekTo(any<Long>()) }
    val play = request(uri, 1, 2).apply {
      remove(VoiceNoteMediaController.EXTRA_POSITION_MS)
      putDouble(VoiceNoteMediaController.EXTRA_PROGRESS, 0.5)
    }
    send(testSubject, play)
    verify { player.seekTo(0, 5000L) }
    verify(exactly = 2) { player.play() }
  }

  @Test
  fun `scoped control invalidates only its own deferred seek`() {
    for (sameTarget in listOf(false, true)) {
      val currentPlayer = mockk<VoiceNotePlayer>(relaxUnitFun = true)
      val listener = slot<Player.Listener>()
      val other = Uri.parse("content://voice/other")
      every { currentPlayer.currentMediaItem } returns item(targetUri, 1)
      every { currentPlayer.currentMediaItemIndex } returns 0
      every { currentPlayer.playbackState } returns Player.STATE_BUFFERING
      every { currentPlayer.duration } returns 10_000L
      every { currentPlayer.addListener(capture(listener)) } returns Unit
      val callback = VoiceNotePlayerCallback(context, currentPlayer)
      send(callback, request(targetUri, 1, 1).apply {
        remove(VoiceNoteMediaController.EXTRA_POSITION_MS)
        putDouble(VoiceNoteMediaController.EXTRA_PROGRESS, 0.5)
        putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, 1)
      })
      val control = Bundle().apply {
        putString(VoiceNoteMediaController.EXTRA_URI, (if (sameTarget) targetUri else other).toString())
        putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, 1)
        putLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION, if (sameTarget) 2 else 1)
      }
      callback.onCustomCommand(session, controllerInfo, SessionCommand(VoiceNotePlayerCallback.ACTION_PAUSE, Bundle.EMPTY), control).get()
      every { currentPlayer.playbackState } returns Player.STATE_READY
      listener.captured.onPlaybackStateChanged(Player.STATE_READY)
      verify(exactly = if (sameTarget) 0 else 1) { currentPlayer.seekTo(0, 5_000L) }
    }
  }

  @Test
  fun `deferred seek ignores ready from a newer playback request`() {
    val listener = slot<Player.Listener>()
    every { player.addListener(capture(listener)) } returns Unit
    var current = true
    testSubject.seekWhenReady(2, targetUri, 1, 0.5) { current }
    current = false
    listener.captured.onPlaybackStateChanged(Player.STATE_READY)
    verify { player.removeListener(listener.captured) }
    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `deferred seek uses the ready duration for its own playback request`() {
    val listener = slot<Player.Listener>()
    every { player.addListener(capture(listener)) } returns Unit
    every { player.duration } returns 10_000L
    every { player.currentMediaItemIndex } returns 2
    every { player.playbackState } returns Player.STATE_BUFFERING
    testSubject.seekWhenReady(2, targetUri, 1, 0.5) { true }
    every { player.playbackState } returns Player.STATE_READY
    listener.captured.onPlaybackStateChanged(Player.STATE_READY)
    verify { player.removeListener(listener.captured) }
    verify { player.seekTo(2, 5_000L) }
  }

  @Test
  fun `stopped current item prepares before play`() {
    val uri = Uri.parse("content://voice/a")
    every { player.currentMediaItem } returns item(uri, 1)
    every { player.playbackState } returns Player.STATE_IDLE
    send(testSubject, request(uri, 1, 1))
    io.mockk.verifyOrder { player.seekTo(1200L); player.prepare(); player.play() }
  }

  @Test
  fun `buffering current item defers percentage until duration is known`() {
    val uri = Uri.parse("content://voice/a")
    val listener = slot<Player.Listener>()
    every { player.currentMediaItem } returns item(uri, 1)
    every { player.playbackState } returns Player.STATE_BUFFERING
    every { player.addListener(capture(listener)) } returns Unit
    send(testSubject, request(uri, 1, 1).apply { remove(VoiceNoteMediaController.EXTRA_POSITION_MS); putDouble(VoiceNoteMediaController.EXTRA_PROGRESS, 0.25) })
    verify(exactly = 0) { player.seekTo(any(), any()) }
    every { player.playbackState } returns Player.STATE_READY
    every { player.duration } returns 12_000L
    listener.captured.onPlaybackStateChanged(Player.STATE_READY)
    verify { player.seekTo(0, 3_000L) }
  }

  @Test
  fun `unknown duration waits for timeline update and uses selected item`() {
    val listener = slot<Player.Listener>()
    every { player.addListener(capture(listener)) } returns Unit
    every { player.currentMediaItemIndex } returns 2
    every { player.duration } returns C.TIME_UNSET
    testSubject.seekWhenReady(2, targetUri, 1, 0.5) { true }
    listener.captured.onPlaybackStateChanged(Player.STATE_READY)
    verify(exactly = 0) { player.seekTo(any(), any()) }
    every { player.duration } returns 8000L
    listener.captured.onTimelineChanged(Timeline.EMPTY, Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
    verify { player.seekTo(2, 4000L) }
  }

  @Test
  fun `pause and stop commands cancel an outstanding lookup even if already paused or stopped`() {
    for (stop in listOf(false, true)) {
      val tasks = mutableListOf<Runnable>()
      val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(item(targetUri, 1)) }
      every { player.currentMediaItem } returns null
      send(callback, request(targetUri, 1, 1))
      val sessionPlayer = VoiceNoteSessionPlayer(player) { callback.cancelPendingPlayback() }
      if (stop) sessionPlayer.stop() else sessionPlayer.setPlayWhenReady(false)
      tasks.single().run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      verify(exactly = 0) { player.clearMediaItems() }
      verify(exactly = 0) { player.playWhenReady = true }
    }
  }

  @Test
  fun `cancelled deferred seek cannot resume playback`() {
    val listener = slot<Player.Listener>()
    every { player.addListener(capture(listener)) } returns Unit
    every { player.playbackState } returns Player.STATE_BUFFERING
    send(testSubject, request(targetUri, 1, 1).apply { remove(VoiceNoteMediaController.EXTRA_POSITION_MS) })
    VoiceNoteSessionPlayer(player) { testSubject.cancelPendingPlayback() }.stop()
    every { player.playbackState } returns Player.STATE_READY
    every { player.duration } returns 10_000L
    listener.captured.onPlaybackStateChanged(Player.STATE_READY)
    verify { player.removeListener(listener.captured) }
    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `cancellation hook leaves stable requests unchanged`() {
    val listener = slot<Player.Listener>()
    every { player.addListener(capture(listener)) } returns Unit
    every { player.playbackState } returns Player.STATE_BUFFERING
    send(testSubject, request(targetUri, 1, 1).apply { remove(VoiceNoteMediaController.EXTRA_POSITION_MS); putDouble(VoiceNoteMediaController.EXTRA_PROGRESS, 0.5) })
    every { CollieFlags.voiceTranscription } returns false
    testSubject.cancelPendingPlayback()
    every { player.playbackState } returns Player.STATE_READY
    every { player.duration } returns 10_000L
    listener.captured.onPlaybackStateChanged(Player.STATE_READY)
    verify { player.seekTo(0, 5_000L) }
  }

  @Test
  fun `direct player pause and stop invoke cancellation even when repeated`() {
    val delegate = mockk<androidx.media3.exoplayer.ExoPlayer>(relaxed = true)
    val voicePlayer = VoiceNotePlayer(context, delegate)
    var cancellations = 0
    voicePlayer.onPlaybackCancelled = { cancellations++ }
    voicePlayer.pause()
    voicePlayer.pause()
    voicePlayer.stop()
    voicePlayer.stop()
    assertEquals(4, cancellations)
    verify(exactly = 2) { delegate.pause() }
    verify(exactly = 2) { delegate.stop() }
  }

  @Test
  fun `session play leaves pending starts alone while repeated pause and stop cancel`() {
    var cancellations = 0
    val sessionPlayer = VoiceNoteSessionPlayer(player) { cancellations++ }
    sessionPlayer.setPlayWhenReady(true)
    assertEquals(0, cancellations)
    sessionPlayer.setPlayWhenReady(false)
    sessionPlayer.setPlayWhenReady(false)
    sessionPlayer.stop()
    sessionPlayer.stop()
    assertEquals(4, cancellations)
  }

  @Test
  fun `deferred seek rejects replacement at same index with different uri or message`() {
    for (replacement in listOf(item(Uri.parse("content://voice/other"), 1), item(targetUri, 2))) {
      val listener = slot<Player.Listener>()
      every { player.addListener(capture(listener)) } returns Unit
      every { player.currentMediaItem } returns item(targetUri, 1)
      every { player.playbackState } returns Player.STATE_BUFFERING
      testSubject.seekWhenReady(0, targetUri, 1, 0.5) { true }
      every { player.currentMediaItem } returns replacement
      every { player.playbackState } returns Player.STATE_READY
      every { player.duration } returns 10_000L
      listener.captured.onPlaybackStateChanged(Player.STATE_READY)
      verify { player.removeListener(listener.captured) }
      verify(exactly = 0) { player.seekTo(any(), any()) }
    }
  }

  @Test
  fun `percentage replacement selects target before preparing`() {
    val tasks = mutableListOf<Runnable>()
    val a = item(Uri.parse("content://voice/a"), 1)
    val b = item(Uri.parse("content://voice/b"), 2)
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { listOf(a, b) }
    every { player.currentMediaItem } returns null
    every { player.mediaItemCount } returnsMany listOf(0, 3)
    every { player.getMediaItemAt(0) } returns a
    every { player.getMediaItemAt(1) } returns a
    every { player.getMediaItemAt(2) } returns b
    every { player.playbackState } returns Player.STATE_IDLE
    mockkStatic(VoiceNoteMediaItemFactory::class)
    try {
      every { VoiceNoteMediaItemFactory.buildNextVoiceNoteMediaItem(any()) } returns a
      every { VoiceNoteMediaItemFactory.buildEndVoiceNoteMediaItem(any()) } returns a
      send(callback, request(Uri.parse("content://voice/b"), 2, 1).apply { remove(VoiceNoteMediaController.EXTRA_POSITION_MS); putDouble(VoiceNoteMediaController.EXTRA_PROGRESS, 0.5) })
      tasks.single().run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      io.mockk.verifyOrder { player.seekTo(2, 0L); player.addListener(any()); player.prepare() }
    } finally { unmockkStatic(VoiceNoteMediaItemFactory::class) }
  }

  @Test
  fun `only app controller receives and may execute playback command`() {
    val command = SessionCommand(VoiceNotePlayerCallback.ACTION_PLAYBACK, Bundle.EMPTY)
    assertTrue(testSubject.onConnect(session, controllerInfo).availableSessionCommands.contains(command))
    every { controllerInfo.uid } returns android.os.Process.myUid() + 1
    assertFalse(testSubject.onConnect(session, controllerInfo).availableSessionCommands.contains(command))
    assertEquals(SessionResult.RESULT_ERROR_PERMISSION_DENIED, send(testSubject, Bundle()).get().resultCode)
    every { controllerInfo.uid } returns android.os.Process.myUid()
    every { session.isMediaNotificationController(controllerInfo) } returns true
    assertFalse(testSubject.onConnect(session, controllerInfo).availableSessionCommands.contains(command))
    assertEquals(SessionResult.RESULT_ERROR_PERMISSION_DENIED, send(testSubject, Bundle()).get().resultCode)
  }

  @Test
  fun `stable rejects ordered playback command`() {
    every { CollieFlags.voiceTranscription } returns false
    val command = SessionCommand(VoiceNotePlayerCallback.ACTION_PLAYBACK, Bundle.EMPTY)
    assertFalse(testSubject.onConnect(session, controllerInfo).availableSessionCommands.contains(command))
    assertEquals(SessionResult.RESULT_ERROR_PERMISSION_DENIED, send(testSubject, Bundle()).get().resultCode)
  }

  @Test
  fun `overlapping extensions append each voice note once`() {
    val tasks = mutableListOf<Runnable>()
    val a = item(Uri.parse("content://voice/a"), 1)
    val b = item(Uri.parse("content://voice/b"), 2)
    var result = listOf(a)
    val callback = VoiceNotePlayerCallback(context, player, java.util.concurrent.Executor { tasks.add(it) }) { result }
    val queue = mutableListOf<MediaItem>()
    every { player.currentMediaItem } answers { queue.firstOrNull() }
    every { player.mediaItemCount } answers { queue.size }
    every { player.getMediaItemAt(any()) } answers { queue[firstArg()] }
    every { player.clearMediaItems() } answers { queue.clear() }
    every { player.addMediaItems(any<List<MediaItem>>()) } answers { queue.addAll(firstArg()); Unit }
    every { player.addMediaItems(any<Int>(), any<List<MediaItem>>()) } answers { queue.addAll(firstArg(), secondArg()); Unit }
    mockkStatic(VoiceNoteMediaItemFactory::class)
    try {
      every { VoiceNoteMediaItemFactory.buildNextVoiceNoteMediaItem(any()) } returns a
      send(callback, request(Uri.parse("content://voice/a"), 1, 1))
      tasks.removeAt(0).run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      result = listOf(a, b)
      callback.loadMoreVoiceNotes()
      callback.loadMoreVoiceNotes()
      tasks.removeAt(0).run()
      tasks.removeAt(0).run()
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      assertEquals(1, queue.count { it.requestMetadata.mediaUri == b.requestMetadata.mediaUri })
    } finally { unmockkStatic(VoiceNoteMediaItemFactory::class) }
  }

  @Test
  fun `Given stream is media, When I onCommand for voice, then I expect the stream to switch to voice and continue playback`() {
    // GIVEN
    every { player.audioAttributes } returns mediaAudioAttributes

    val command = SessionCommand(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, Bundle.EMPTY)
    val extras = Bundle().apply { putInt(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, AudioManager.STREAM_VOICE_CALL) }
    val expected = callAudioAttributes

    // WHEN
    testSubject.onCustomCommand(session, controllerInfo, command, extras)

    // THEN
    verify { player.playWhenReady = false }
    verify { player.setAudioAttributes(expected, false) }
    verify { player.playWhenReady = true }
  }

  @Test
  fun `Given stream is voice, When I onCommand for media, then I expect the stream to switch to media and pause playback`() {
    // GIVEN
    every { player.audioAttributes } returns callAudioAttributes

    val command = SessionCommand(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, Bundle.EMPTY)
    val extras = Bundle().apply { putInt(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, AudioManager.STREAM_MUSIC) }
    val expected = mediaAudioAttributes

    // WHEN
    testSubject.onCustomCommand(session, controllerInfo, command, extras)

    // THEN
    verify { player.playWhenReady = false }
    verify { player.setAudioAttributes(expected, false) }
    verify(exactly = 0) { player.playWhenReady = true }
  }

  @Test
  fun `Given stream is voice, When I onCommand for voice, then I expect no change`() {
    // GIVEN
    every { player.audioAttributes } returns callAudioAttributes

    val command = SessionCommand(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, Bundle.EMPTY)
    val extras = Bundle().apply { putInt(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, AudioManager.STREAM_VOICE_CALL) }

    // WHEN
    testSubject.onCustomCommand(session, controllerInfo, command, extras)

    // THEN
    verify(exactly = 0) { player.playWhenReady = any() }
    verify(exactly = 0) { player.setAudioAttributes(any(), false) }
  }

  @Test
  fun `Given stream is media, When I onCommand for media, then I expect no change`() {
    // GIVEN
    every { player.audioAttributes } returns mediaAudioAttributes

    val command = SessionCommand(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, Bundle.EMPTY)
    val extras = Bundle().apply { putInt(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, AudioManager.STREAM_MUSIC) }

    // WHEN
    testSubject.onCustomCommand(session, controllerInfo, command, extras)

    // THEN
    verify(exactly = 0) { player.playWhenReady = any() }
    verify(exactly = 0) { player.setAudioAttributes(any(), any()) }
  }
}
