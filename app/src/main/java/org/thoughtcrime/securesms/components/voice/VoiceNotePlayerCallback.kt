/*
 * Copyright 2023 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.voice

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.annotation.WorkerThread
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaItem.LocalConfiguration
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.signal.core.util.ThreadUtil
import org.signal.core.util.concurrent.SimpleTask
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.database.NoSuchMessageException
import org.thoughtcrime.securesms.database.SignalDatabase.Companion.messages
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.util.hasAudio
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * See [VoiceNotePlaybackService].
 */
@OptIn(UnstableApi::class)
class VoiceNotePlayerCallback @JvmOverloads constructor(val context: Context, val player: VoiceNotePlayer, private val executor: Executor = Executors.newSingleThreadExecutor(), private val consecutiveLoader: ((Long) -> List<MediaItem>)? = null) : MediaSession.Callback {
  companion object {
    const val ACTION_PLAYBACK = "org.thoughtcrime.securesms.voice.PLAYBACK"
    const val ACTION_PAUSE = "org.thoughtcrime.securesms.voice.PAUSE"
    const val ACTION_STOP = "org.thoughtcrime.securesms.voice.STOP"
    private val SUPPORTED_ACTIONS = Player.Commands.Builder()
      .addAll(
        Player.COMMAND_PLAY_PAUSE,
        Player.COMMAND_PREPARE,
        Player.COMMAND_STOP,
        Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS,
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_NEXT,
        Player.COMMAND_SEEK_TO_MEDIA_ITEM,
        Player.COMMAND_SEEK_BACK,
        Player.COMMAND_SEEK_FORWARD,
        Player.COMMAND_SET_SPEED_AND_PITCH,
        Player.COMMAND_SET_REPEAT_MODE,
        Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
        Player.COMMAND_GET_TIMELINE,
        Player.COMMAND_GET_METADATA,
        Player.COMMAND_SET_PLAYLIST_METADATA,
        Player.COMMAND_SET_MEDIA_ITEM,
        Player.COMMAND_CHANGE_MEDIA_ITEMS,
        Player.COMMAND_GET_AUDIO_ATTRIBUTES,
        Player.COMMAND_GET_TEXT,
        Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
        Player.COMMAND_RELEASE
      )
      .build()

    private val CUSTOM_COMMANDS = SessionCommands.Builder()
      .add(SessionCommand(VoiceNotePlaybackService.ACTION_NEXT_PLAYBACK_SPEED, Bundle.EMPTY))
      .add(SessionCommand(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, Bundle.EMPTY))
      .build()
    private val APP_COMMANDS = CUSTOM_COMMANDS.buildUpon()
      .add(SessionCommand(ACTION_PLAYBACK, Bundle.EMPTY))
      .add(SessionCommand(ACTION_PAUSE, Bundle.EMPTY))
      .add(SessionCommand(ACTION_STOP, Bundle.EMPTY))
      .build()
    private const val DEFAULT_PLAYBACK_SPEED = 1f
    private const val LIMIT: Long = 5
  }

  private val TAG = Log.tag(VoiceNotePlayerCallback::class.java)
  private val customLayout: List<CommandButton> = mutableListOf<CommandButton>().apply {
    add(CommandButton.Builder().setPlayerCommand(Player.COMMAND_PLAY_PAUSE).build())
    add(CommandButton.Builder().setPlayerCommand(Player.COMMAND_STOP).build())
  }
  private var canLoadMore = false
  private var latestUri = Uri.EMPTY
  private var orderedPlaylist = false
  private var playbackRequest = 0L
  private val targetRequests = mutableMapOf<Uri, Long>()
  private var pendingPlaybackUri: Uri? = null
  private var gatedPlaybackActive = false
  private var playlistGeneration = 0L
  private val controllerGenerations = mutableMapOf<MediaSession.ControllerInfo, Long>()
  private val controllerTargetGenerations = mutableMapOf<MediaSession.ControllerInfo, MutableMap<Uri, Long>>()

  fun cancelPendingPlayback() {
    if (CollieFlags.voiceTranscription && gatedPlaybackActive) {
      playbackRequest++
      pendingPlaybackUri = null
    }
  }

  fun cancelPendingPlayback(uri: Uri) {
    targetRequests[uri] = (targetRequests[uri] ?: 0L) + 1
    if (pendingPlaybackUri == uri) pendingPlaybackUri = null
  }

  private fun acceptGeneration(controller: MediaSession.ControllerInfo, extras: Bundle?): Boolean {
    if (extras == null || !extras.containsKey(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION)) return true
    val generation = extras.getLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION)
    if (generation < (controllerGenerations[controller] ?: Long.MIN_VALUE)) return false
    controllerGenerations[controller] = generation
    return true
  }

  private fun acceptTargetGeneration(controller: MediaSession.ControllerInfo, uri: Uri, extras: Bundle): Boolean {
    val generation = if (extras.containsKey(VoiceNoteMediaController.EXTRA_TARGET_GENERATION)) {
      extras.getLong(VoiceNoteMediaController.EXTRA_TARGET_GENERATION)
    } else {
      extras.getLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION)
    }
    val targets = controllerTargetGenerations.getOrPut(controller) { mutableMapOf() }
    if (generation < (targets[uri] ?: Long.MIN_VALUE)) return false
    targets[uri] = generation
    return true
  }

  override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
    controllerGenerations.remove(controller)
    controllerTargetGenerations.remove(controller)
    super.onDisconnected(session, controller)
  }

  override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
    return if (controller.isTrusted) {
      MediaSession.ConnectionResult.accept(if (CollieFlags.voiceTranscription && isAppController(session, controller)) APP_COMMANDS else CUSTOM_COMMANDS, SUPPORTED_ACTIONS)
    } else {
      Log.w(TAG, "Rejecting connection from non-trusted caller: ${controller.packageName}")
      MediaSession.ConnectionResult.reject()
    }
  }

  private fun isAppController(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
    controller.uid == Process.myUid() && !session.isMediaNotificationController(controller)

  override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
    if (customLayout.isNotEmpty() && controller.controllerVersion != 0) {
      session.setCustomLayout(controller, customLayout)
    }
  }

  override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> {
    mediaItems.forEach {
      val uri = it.localConfiguration?.uri
      if (uri != null) {
        onPrepareFromUri(uri, it.requestMetadata.extras)
      } else {
        throw UnsupportedOperationException("VoiceNotePlayerCallback does not support onPrepareFromMediaId/onPrepareFromSearch")
      }
    }
    return super.onAddMediaItems(mediaSession, controller, mediaItems)
  }

  private fun onPrepareFromUri(uri: Uri, extras: Bundle?, requireTarget: Boolean = false) {
    Log.d(TAG, "onPrepareFromUri: $uri")
    if (extras == null) {
      return
    }
    val messageId = extras.getLong(VoiceNoteMediaController.EXTRA_MESSAGE_ID)
    val threadId = extras.getLong(VoiceNoteMediaController.EXTRA_THREAD_ID)
    val progress = extras.getDouble(VoiceNoteMediaController.EXTRA_PROGRESS, 0.0)
    val positionMs = if (extras.containsKey(VoiceNoteMediaController.EXTRA_POSITION_MS)) extras.getLong(VoiceNoteMediaController.EXTRA_POSITION_MS).coerceAtLeast(0L) else null
    val singlePlayback = extras.getBoolean(VoiceNoteMediaController.EXTRA_PLAY_SINGLE, false)
    if (!requireTarget) {
      prepareLegacy(uri, extras)
      return
    }
    val request = ++playbackRequest
    val targetRequest = targetRequests[uri] ?: 0L
    pendingPlaybackUri = uri
    SimpleTask.run(
      executor,
      {
        if (singlePlayback) {
          if (messageId != -1L) {
            return@run loadMediaItemsForSinglePlayback(messageId)
          } else {
            return@run loadMediaItemsForDraftPlayback(threadId, uri)
          }
        } else {
          return@run loadMediaItemsForConsecutivePlayback(messageId)
        }
      }
    ) { mediaItems: List<MediaItem> ->
      val isCurrent = request == playbackRequest && targetRequest == (targetRequests[uri] ?: 0L)
      if (isCurrent) pendingPlaybackUri = null
      if (mediaItems.isNotEmpty() && isCurrent && (!requireTarget || mediaItems.any { matchesTarget(it, uri, messageId) })) {
        playlistGeneration++
        orderedPlaylist = true
        canLoadMore = false
        player.clearMediaItems()
        addItemsToPlaylist(mediaItems)
        canLoadMore = !singlePlayback
        val window = max(0, indexOfPlayerMediaItem(uri, if (requireTarget) messageId else null))
        player.playbackParameters = PlaybackParameters(DEFAULT_PLAYBACK_SPEED)
        if (positionMs != null) {
          player.seekTo(window, positionMs)
        } else {
          player.seekTo(window, 0L)
          seekWhenReady(window, uri, messageId, progress) { request == playbackRequest && targetRequest == (targetRequests[uri] ?: 0L) }
        }
        player.playWhenReady = true
        player.prepare()
      } else if (isCurrent) {
        Log.w(TAG, "Requested playback but no voice notes could be found.")
        ThreadUtil.postToMain {
          Toast.makeText(context, R.string.VoiceNotePlaybackPreparer__failed_to_play_voice_message, Toast.LENGTH_SHORT)
            .show()
        }
      }
    }
  }

  private fun prepareLegacy(uri: Uri, extras: Bundle) {
    gatedPlaybackActive = false
    pendingPlaybackUri = null
    val messageId = extras.getLong(VoiceNoteMediaController.EXTRA_MESSAGE_ID)
    val threadId = extras.getLong(VoiceNoteMediaController.EXTRA_THREAD_ID)
    val progress = extras.getDouble(VoiceNoteMediaController.EXTRA_PROGRESS, 0.0)
    val singlePlayback = extras.getBoolean(VoiceNoteMediaController.EXTRA_PLAY_SINGLE, false)
    canLoadMore = false
    orderedPlaylist = false
    val request = ++playbackRequest
    playlistGeneration++
    latestUri = uri
    SimpleTask.run(executor, {
      if (singlePlayback) {
        if (messageId != -1L) loadMediaItemsForSinglePlayback(messageId) else loadMediaItemsForDraftPlayback(threadId, uri)
      } else {
        loadMediaItemsForConsecutivePlayback(messageId)
      }
    }) { mediaItems: List<MediaItem> ->
      if (CollieFlags.voiceTranscription && request != playbackRequest) return@run
      player.clearMediaItems()
      if (mediaItems.isNotEmpty() && latestUri == uri) {
        addItemsToPlaylist(mediaItems)
        val window = max(0, indexOfPlayerMediaItem(uri, null))
        player.addListener(object : Player.Listener {
          override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (timeline.windowCount >= window) {
              player.playWhenReady = false
              player.playbackParameters = PlaybackParameters(DEFAULT_PLAYBACK_SPEED)
              player.seekTo(window, (player.duration * progress).toLong())
              player.playWhenReady = true
              player.removeListener(this)
            }
          }
        })
        player.addListener(object : Player.Listener {
          override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
              player.seekTo(window, (player.duration * progress).toLong())
              player.removeListener(this)
            }
          }
        })
        player.prepare()
        canLoadMore = !singlePlayback
      } else if (latestUri == uri) {
        Log.w(TAG, "Requested playback but no voice notes could be found.")
        ThreadUtil.postToMain { Toast.makeText(context, R.string.VoiceNotePlaybackPreparer__failed_to_play_voice_message, Toast.LENGTH_SHORT).show() }
      }
    }
  }

  internal fun seekWhenReady(window: Int, uri: Uri, messageId: Long, progress: Double, isCurrent: () -> Boolean) {
    val listener = object : Player.Listener {
      fun seekIfReady() {
        val target = player.currentMediaItem
        if (!isCurrent()) {
          player.removeListener(this)
        } else if (player.currentMediaItemIndex == window && target != null && !matchesTarget(target, uri, messageId)) {
          player.removeListener(this)
        } else if (player.currentMediaItemIndex == window && target != null && player.playbackState == Player.STATE_READY && player.duration != C.TIME_UNSET && player.duration >= 0) {
          player.removeListener(this)
          player.seekTo(window, (player.duration * progress).toLong())
        }
      }

      override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK || newPosition.mediaItemIndex != window) player.removeListener(this)
      }

      override fun onPlaybackStateChanged(playbackState: Int) = seekIfReady()
      override fun onTimelineChanged(timeline: Timeline, reason: Int) = seekIfReady()
    }
    player.addListener(listener)
    // An already prepared item may not emit another state or timeline change.
    listener.seekIfReady()
  }

  override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
    return when (customCommand.customAction) {
      VoiceNotePlaybackService.ACTION_NEXT_PLAYBACK_SPEED -> incrementPlaybackSpeed(args)
      VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM -> setAudioStream(args)
      ACTION_PAUSE, ACTION_STOP -> {
        if (!CollieFlags.voiceTranscription || !isAppController(session, controller)) return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_PERMISSION_DENIED))
        if (!args.containsKey(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION)) {
          Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
        } else {
          val target = args.getString(VoiceNoteMediaController.EXTRA_URI)?.let(Uri::parse)
          if (if (target == null) acceptGeneration(controller, args) else args.getLong(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION) >= (controllerGenerations[controller] ?: Long.MIN_VALUE) && acceptTargetGeneration(controller, target, args)) {
            if (target != null) cancelPendingPlayback(target)
            if (target == null) {
              playbackRequest++
              pendingPlaybackUri = null
            }
            if (target == null || player.currentMediaItem?.requestMetadata?.mediaUri == target) {
              if (target == null) {
                if (customCommand.customAction == ACTION_PAUSE) player.pause() else player.stop()
              } else {
                if (customCommand.customAction == ACTION_PAUSE) player.pauseScoped() else player.stopScoped()
              }
            }
          }
          Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
      }
      ACTION_PLAYBACK -> {
        if (!CollieFlags.voiceTranscription || !isAppController(session, controller)) return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_PERMISSION_DENIED))
        val uri = args.getString(VoiceNoteMediaController.EXTRA_URI)?.let(Uri::parse)
        if (uri == null || !args.containsKey(VoiceNoteMediaController.EXTRA_PLAYBACK_GENERATION) || !args.containsKey(VoiceNoteMediaController.EXTRA_MESSAGE_ID)) {
          Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
        } else {
          val globalAccepted = acceptGeneration(controller, args)
          val targetAccepted = globalAccepted && acceptTargetGeneration(controller, uri, args)
          if (globalAccepted && !targetAccepted) {
            // A later scoped cancellation suppresses this play, but the play still supersedes older requests.
            playbackRequest++
            pendingPlaybackUri = null
          } else if (targetAccepted) {
            gatedPlaybackActive = true
            val messageId = args.getLong(VoiceNoteMediaController.EXTRA_MESSAGE_ID)
            val current = player.currentMediaItem
            if (current != null && matchesTarget(current, uri, messageId)) {
              playbackRequest++
              pendingPlaybackUri = null
              if (!args.getBoolean(VoiceNoteMediaController.EXTRA_RESUME, false)) {
                if (args.containsKey(VoiceNoteMediaController.EXTRA_POSITION_MS)) {
                  player.seekTo(args.getLong(VoiceNoteMediaController.EXTRA_POSITION_MS).coerceAtLeast(0L))
                } else {
                  val request = playbackRequest
                  val targetRequest = targetRequests[uri] ?: 0L
                  seekWhenReady(player.currentMediaItemIndex, uri, messageId, args.getDouble(VoiceNoteMediaController.EXTRA_PROGRESS, 0.0)) { request == playbackRequest && targetRequest == (targetRequests[uri] ?: 0L) }
                }
              }
              if (player.playbackState == Player.STATE_IDLE) player.prepare()
              player.play()
            } else {
              onPrepareFromUri(uri, args, requireTarget = true)
            }
          }
          Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
      }
      else -> super.onCustomCommand(session, controller, customCommand, args)
    }
  }

  private fun matchesTarget(item: MediaItem, uri: Uri, messageId: Long): Boolean {
    val metadata = item.mediaMetadata.extras ?: return false
    return item.requestMetadata.mediaUri == uri &&
      metadata.containsKey(VoiceNoteMediaItemFactory.EXTRA_MESSAGE_ID) &&
      metadata.getLong(VoiceNoteMediaItemFactory.EXTRA_MESSAGE_ID) == messageId
  }

  private fun incrementPlaybackSpeed(extras: Bundle): ListenableFuture<SessionResult> {
    val speed = extras.getFloat(VoiceNotePlaybackService.ACTION_NEXT_PLAYBACK_SPEED, 1f)
    player.playbackParameters = PlaybackParameters(speed)
    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
  }

  private fun setAudioStream(extras: Bundle): ListenableFuture<SessionResult> {
    val newStreamType: Int = extras.getInt(VoiceNotePlaybackService.ACTION_SET_AUDIO_STREAM, AudioManager.STREAM_MUSIC)

    val currentStreamType = androidx.media3.common.util.Util.getStreamTypeForAudioUsage(player.audioAttributes.usage)
    if (newStreamType != currentStreamType) {
      val attributes = when (newStreamType) {
        AudioManager.STREAM_MUSIC -> AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).setUsage(C.USAGE_MEDIA).build()
        AudioManager.STREAM_VOICE_CALL -> AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).setUsage(C.USAGE_VOICE_COMMUNICATION).build()
        else -> throw AssertionError()
      }

      player.playWhenReady = false
      player.setAudioAttributes(attributes, false)
      if (newStreamType == AudioManager.STREAM_VOICE_CALL) {
        player.playWhenReady = true
      } else {
        Log.i(TAG, "Audio stream set to $newStreamType. Not playing when ready.")
      }
    }
    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
  }

  @MainThread
  private fun addItemsToPlaylist(mediaItems: List<MediaItem>) {
    var mediaItemsWithNextTone = mediaItems.flatMap { listOf(it, VoiceNoteMediaItemFactory.buildNextVoiceNoteMediaItem(it)) }.toMutableList()
    mediaItemsWithNextTone = mediaItemsWithNextTone.subList(0, mediaItemsWithNextTone.lastIndex).toMutableList()
    if (player.mediaItemCount == 0) {
      if (mediaItems.size > 1) {
        mediaItemsWithNextTone += VoiceNoteMediaItemFactory.buildEndVoiceNoteMediaItem(mediaItemsWithNextTone.last())
      }
      player.addMediaItems(mediaItemsWithNextTone)
    } else {
      player.addMediaItems(player.mediaItemCount, mediaItemsWithNextTone)
    }
  }

  private fun indexOfPlayerMediaItem(uri: Uri, messageId: Long?): Int {
    for (i in 0 until player.mediaItemCount) {
      val item = player.getMediaItemAt(i)
      val playbackProperties: LocalConfiguration? = item.localConfiguration
      if (if (messageId == null) playbackProperties?.uri == uri else matchesTarget(item, uri, messageId)) {
        return i
      }
    }
    return -1
  }

  fun loadMoreVoiceNotes() {
    if (!canLoadMore) {
      return
    }
    val currentMediaItem: MediaItem = player.currentMediaItem ?: return
    val messageId = currentMediaItem.mediaMetadata.extras!!.getLong(VoiceNoteMediaItemFactory.EXTRA_MESSAGE_ID)
    val currentPlaylist = List(player.mediaItemCount) { index -> player.getMediaItemAt(index) }.mapNotNull { it.requestMetadata.mediaUri }
    val playlist = playlistGeneration
    SimpleTask.run(
      executor,
      { loadMediaItemsForConsecutivePlayback(messageId).filterNot { it.requestMetadata.mediaUri in currentPlaylist } }
    ) { mediaItems: List<MediaItem> ->
      if (!orderedPlaylist) {
        if (mediaItems.isNotEmpty() && canLoadMore) addItemsToPlaylist(mediaItems)
      } else if (canLoadMore && playlist == playlistGeneration) {
        val queuedUris = (0 until player.mediaItemCount).mapNotNull { player.getMediaItemAt(it).requestMetadata.mediaUri }.toMutableSet()
        val newItems = mediaItems.filter { item -> item.requestMetadata.mediaUri?.let { queuedUris.add(it) } ?: true }
        if (newItems.isNotEmpty()) addItemsToPlaylist(newItems)
      }
    }
  }

  private fun loadMediaItemsForDraftPlayback(threadId: Long, draftUri: Uri): List<MediaItem> {
    return listOf<MediaItem>(VoiceNoteMediaItemFactory.buildMediaItem(context, threadId, draftUri))
  }

  private fun loadMediaItemsForSinglePlayback(messageId: Long): List<MediaItem> {
    return try {
      listOf(messages.getMessageRecord(messageId)).withAttachments().messageRecordsToVoiceNoteMediaItems()
    } catch (e: NoSuchMessageException) {
      Log.w(TAG, "Could not find message.", e)
      emptyList()
    }
  }

  @WorkerThread
  private fun loadMediaItemsForConsecutivePlayback(messageId: Long): List<MediaItem> {
    consecutiveLoader?.let { return it(messageId) }
    return try {
      messages.getMessagesAfterVoiceNoteInclusive(messageId, LIMIT).withAttachments().messageRecordsToVoiceNoteMediaItems()
    } catch (e: NoSuchMessageException) {
      Log.w(TAG, "Could not find message.", e)
      emptyList()
    }
  }

  private fun List<MessageRecord>.messageRecordsToVoiceNoteMediaItems(): List<MediaItem> {
    return this.takeWhile { it.hasAudio() }.mapNotNull { VoiceNoteMediaItemFactory.buildMediaItem(context, it) }
  }
}
