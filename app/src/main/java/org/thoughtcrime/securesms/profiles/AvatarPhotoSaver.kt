/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.profiles

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.attachments.AttachmentSaver
import org.thoughtcrime.securesms.contacts.avatars.ContactPhoto
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.util.MediaUtil
import org.thoughtcrime.securesms.util.SaveAttachmentUtil
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Saves an expanded profile or group photo to device storage using the standard [AttachmentSaver] flow
 * (warning dialog, storage permission on API <= 28, progress indicator, and MediaStore write).
 */
object AvatarPhotoSaver {

  private val TAG = Log.tag(AvatarPhotoSaver::class)
  private const val BUFFER_SIZE = 8192

  private val saveInProgress = AtomicBoolean(false)

  @JvmStatic
  fun saveFromActivity(activity: FragmentActivity, contactPhoto: ContactPhoto?) {
    if (!CollieFlags.saveProfilePhotos || contactPhoto == null) {
      return
    }

    activity.lifecycleScope.launch {
      save(activity, contactPhoto)
    }
  }

  suspend fun save(
    activity: FragmentActivity,
    contactPhoto: ContactPhoto,
    nowMillis: Long = System.currentTimeMillis()
  ) {
    if (!CollieFlags.saveProfilePhotos) {
      return
    }

    if (!saveInProgress.compareAndSet(false, true)) {
      return
    }

    try {
      val host = AttachmentSaver.ActivityHost(activity)
      val bytes = readPhotoBytes(activity.applicationContext, contactPhoto)
      if (bytes == null || bytes.isEmpty()) {
        Log.w(TAG, "Unable to read avatar photo bytes for saving.")
        host.showSaveResult(SaveAttachmentUtil.SaveAttachmentsResult.NoLongerAvailable)
        return
      }

      val mimeType = detectImageMimeType(bytes)
      val timestamp = nowMillis.coerceAtLeast(1L)
      val fileName = buildFileName(mimeType, timestamp)
      val blobUri = AppDependencies.blobs
        .forData(bytes)
        .withMimeType(mimeType)
        .createForSingleSessionInMemory()

      try {
        val attachment = SaveAttachmentUtil.SaveAttachment(
          uri = blobUri,
          contentType = mimeType,
          date = timestamp,
          fileName = fileName
        )
        AttachmentSaver(host).saveAttachments(setOf(attachment))
      } finally {
        AppDependencies.blobs.delete(activity.applicationContext, blobUri)
      }
    } finally {
      saveInProgress.set(false)
    }
  }

  private suspend fun readPhotoBytes(context: Context, contactPhoto: ContactPhoto): ByteArray? = withContext(Dispatchers.IO) {
    try {
      contactPhoto.openInputStream(context)?.use { stream ->
        readBoundedBytes(stream, AvatarHelper.AVATAR_DOWNLOAD_FAILSAFE_MAX_SIZE)
      }
    } catch (e: IOException) {
      Log.w(TAG, "Failed to open avatar photo stream.", e)
      null
    }
  }

  @VisibleForTesting
  internal fun readBoundedBytes(inputStream: InputStream, maxBytes: Long): ByteArray? {
    if (maxBytes <= 0L) {
      return null
    }

    val output = ByteArrayOutputStream()
    val buffer = ByteArray(BUFFER_SIZE)
    var total = 0L

    while (true) {
      val read = inputStream.read(buffer)
      if (read == -1) {
        break
      }
      total += read
      if (total > maxBytes) {
        Log.w(TAG, "Avatar photo stream exceeded max allowed size ($maxBytes bytes).")
        return null
      }
      output.write(buffer, 0, read)
    }

    return output.toByteArray().takeIf { it.isNotEmpty() }
  }

  @VisibleForTesting
  internal fun detectImageMimeType(bytes: ByteArray): String {
    return when {
      bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte() -> MediaUtil.IMAGE_JPEG

      bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() &&
        bytes[5] == 0x0A.toByte() &&
        bytes[6] == 0x1A.toByte() &&
        bytes[7] == 0x0A.toByte() -> MediaUtil.IMAGE_PNG

      bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte() -> MediaUtil.IMAGE_WEBP

      bytes.size >= 6 &&
        bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() &&
        (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
        bytes[5] == 'a'.code.toByte() -> MediaUtil.IMAGE_GIF

      else -> MediaUtil.IMAGE_JPEG
    }
  }

  @VisibleForTesting
  internal fun buildFileName(mimeType: String, timestampMillis: Long): String {
    val extension = when (mimeType) {
      MediaUtil.IMAGE_PNG -> "png"
      MediaUtil.IMAGE_WEBP -> "webp"
      MediaUtil.IMAGE_GIF -> "gif"
      else -> "jpg"
    }
    val formatter = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss-SSS", Locale.US)
    return "collie-avatar-${formatter.format(Date(timestampMillis))}.$extension"
  }
}
