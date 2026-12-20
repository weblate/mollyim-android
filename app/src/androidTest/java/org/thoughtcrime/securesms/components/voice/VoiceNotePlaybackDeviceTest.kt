/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.components.voice

import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.UriAttachmentBuilder
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class VoiceNotePlaybackDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)
  private val instrumentation = InstrumentationRegistry.getInstrumentation()

  @Test fun serviceGatesOrderedPlaybackAndSeeksStoredNotes() {
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(harness.others.single()))
    val first = insert(thread, 1)
    val second = insert(thread, 2)
    val future = AtomicReference<com.google.common.util.concurrent.ListenableFuture<MediaController>>()
    var controller: MediaController? = null
    try {
      instrumentation.runOnMainSync {
        val token = SessionToken(harness.context, ComponentName(harness.context, VoiceNotePlaybackService::class.java))
        future.set(MediaController.Builder(harness.context, token).buildAsync())
      }
      val media = future.get().get(20, TimeUnit.SECONDS)
      controller = media
      val command = SessionCommand(VoiceNotePlayerCallback.ACTION_PLAYBACK, Bundle.EMPTY)
      instrumentation.runOnMainSync {
        assertEquals(CollieFlags.voiceTranscription, media.availableSessionCommands.contains(command))
      }
      if (!CollieFlags.voiceTranscription) return

      fun request(id: Long, generation: Long, position: Long? = null) {
        val record = SignalDatabase.messages.getMessageRecordOrNull(id)!!.withAttachments() as MmsMessageRecord
        val uri: Uri = requireNotNull(record.slideDeck.audioSlide!!.uri)
        val args = Bundle().apply {
          putString(VoiceNoteMediaController.EXTRA_URI, uri.toString())
          putLong(VoiceNoteMediaController.EXTRA_MESSAGE_ID, id)
          putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, generation)
          putBoolean(VoiceNoteMediaController.EXTRA_PLAY_SINGLE, true)
          position?.let { putLong(VoiceNoteMediaController.EXTRA_POSITION_MS, it) }
        }
        instrumentation.runOnMainSync { media.sendCustomCommand(command, args) }
      }
      fun currentId(): Long = media.currentMediaItem?.mediaMetadata?.extras?.getLong(VoiceNoteMediaItemFactory.EXTRA_MESSAGE_ID, -1) ?: -1
      fun awaitState(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        do {
          var ready = false
          instrumentation.runOnMainSync { ready = condition() }
          if (ready) return
          SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError(message)
      }
      request(first, 1)
      awaitState("First stored note did not start") { currentId() == first && media.playbackState == Player.STATE_READY && media.isPlaying }
      val seekPosition = AtomicReference<Player.PositionInfo>()
      val seekListener = object : Player.Listener {
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
          if (reason == Player.DISCONTINUITY_REASON_SEEK) seekPosition.set(newPosition)
        }
      }
      instrumentation.runOnMainSync { media.addListener(seekListener) }
      request(first, 2, 4_000)
      awaitState("Timestamp seek did not report the requested position") {
        seekPosition.get()?.let { it.mediaItem?.mediaMetadata?.extras?.getLong(VoiceNoteMediaItemFactory.EXTRA_MESSAGE_ID, -1) == first && it.positionMs == 4_000L } == true
      }
      instrumentation.runOnMainSync { media.removeListener(seekListener) }
      request(second, 4, 3_000)
      request(first, 3, 1_000)
      awaitState("Newest stored note did not win") { currentId() == second && media.playbackState == Player.STATE_READY && media.currentPosition in 3_000..5_000 }
      instrumentation.runOnMainSync { assertTrue(media.isPlaying) }

      val secondUri = requireNotNull((SignalDatabase.messages.getMessageRecordOrNull(second)!!.withAttachments() as MmsMessageRecord).slideDeck.audioSlide!!.uri)
      fun playArgs(generation: Long) = Bundle().apply {
        putString(VoiceNoteMediaController.EXTRA_URI, secondUri.toString())
        putLong(VoiceNoteMediaController.EXTRA_MESSAGE_ID, second)
        putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, generation)
        putBoolean(VoiceNoteMediaController.EXTRA_RESUME, true)
      }
      fun controlArgs(generation: Long) = Bundle().apply {
        putLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION, generation)
        putString(VoiceNoteMediaController.EXTRA_URI, secondUri.toString())
      }
      var generation = 5L
      for (action in listOf(VoiceNotePlayerCallback.ACTION_PAUSE, VoiceNotePlayerCallback.ACTION_STOP)) {
        val control = SessionCommand(action, Bundle.EMPTY)
        val lastResult = AtomicReference<com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.SessionResult>>()
        val precedingResult = AtomicReference<com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.SessionResult>>()
        val firstGeneration = generation
        instrumentation.runOnMainSync { lastResult.set(media.sendCustomCommand(control, controlArgs(firstGeneration))) }
        assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, lastResult.get().get(20, TimeUnit.SECONDS).resultCode)
        awaitState("Initial $action did not take effect") { if (action == VoiceNotePlayerCallback.ACTION_STOP) media.playbackState == Player.STATE_IDLE && !media.isPlaying else !media.playWhenReady }
        instrumentation.runOnMainSync {
          precedingResult.set(media.sendCustomCommand(control, controlArgs(firstGeneration + 1)))
          lastResult.set(media.sendCustomCommand(command, playArgs(firstGeneration + 2)))
        }
        assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, precedingResult.get().get(20, TimeUnit.SECONDS).resultCode)
        assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, lastResult.get().get(20, TimeUnit.SECONDS).resultCode)
        awaitState("Play after $action did not win") { currentId() == second && media.isPlaying }
        instrumentation.runOnMainSync {
          precedingResult.set(media.sendCustomCommand(command, playArgs(firstGeneration + 3)))
          lastResult.set(media.sendCustomCommand(control, controlArgs(firstGeneration + 4)))
        }
        assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, precedingResult.get().get(20, TimeUnit.SECONDS).resultCode)
        assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, lastResult.get().get(20, TimeUnit.SECONDS).resultCode)
        awaitState("$action after play did not win") { if (action == VoiceNotePlayerCallback.ACTION_STOP) media.playbackState == Player.STATE_IDLE && !media.isPlaying else !media.playWhenReady }
        generation += 5
      }
    } finally {
      controller?.let { media -> instrumentation.runOnMainSync { media.stop(); media.clearMediaItems(); media.release() } }
      SignalDatabase.messages.deleteMessage(first)
      SignalDatabase.messages.deleteMessage(second)
    }
  }

  private fun insert(thread: Long, offset: Long): Long {
    // Ten seconds of 16-bit mono PCM. ExoPlayer detects the WAV header from stored bytes.
    val sampleRate = 8_000
    val dataSize = sampleRate * 10 * 2
    val audio = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
      put("RIFF".toByteArray()); putInt(36 + dataSize); put("WAVEfmt ".toByteArray())
      putInt(16); putShort(1); putShort(1); putInt(sampleRate); putInt(sampleRate * 2)
      putShort(2); putShort(16); put("data".toByteArray()); putInt(dataSize)
    }.array()
    val uri = AppDependencies.blobs.forData(audio).withMimeType("audio/aac").createForSingleSessionInMemory()
    val attachment = UriAttachmentBuilder.build(1, uri, "audio/aac", AttachmentTable.TRANSFER_PROGRESS_DONE, audio.size.toLong(), voiceNote = true)
    val now = System.currentTimeMillis() + offset
    return SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(type = MessageType.NORMAL, from = harness.others.single(), sentTimeMillis = now, serverTimeMillis = now, receivedTimeMillis = now, attachments = listOf(attachment)), thread
    ).get().messageId
  }
}
