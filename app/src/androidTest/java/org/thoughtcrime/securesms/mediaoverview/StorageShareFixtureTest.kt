/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.mediaoverview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.MessageTestHelper
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.UriAttachmentBuilder
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class StorageShareFixtureTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)

  @Test
  fun ordinaryStoredImagesAreEligibleForSharing() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val args = InstrumentationRegistry.getArguments()
    val retainFixture = args.getString("storageShareCapture") == "true"
    val mixedTypes = args.getString("storageShareMixedTypes") == "true"
    val expiring = args.getString("storageShareExpiring") == "true"
    val files = listOf("sample_image.png", if (mixedTypes) "theme_sample.jpg" else "theme_sample.png")
    val attachments = files.mapIndexed { index, name ->
      val input = instrumentation.context.assets.open("images/" + name.replace(".jpg", ".png")).use { it.readBytes() }
      val contentType = if (name.endsWith(".jpg")) "image/jpeg" else "image/png"
      val bytes = if (contentType == "image/jpeg") {
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(input, 0, input.size))
        try {
          ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
            output.toByteArray()
          }
        } finally {
          bitmap.recycle()
        }
      } else {
        input
      }
      val uri = AppDependencies.blobs.forData(bytes).withMimeType(contentType).createForSingleSessionInMemory()
      UriAttachmentBuilder.build(
        id = index.toLong(),
        uri = uri,
        contentType = contentType,
        transferState = AttachmentTable.TRANSFER_PROGRESS_DONE,
        size = bytes.size.toLong(),
        fileName = name
      )
    }
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(harness.self)
    val messageId = MessageTestHelper.insert(
      OutgoingMessage(
        threadRecipient = harness.self,
        sentTimeMillis = System.currentTimeMillis(),
        body = "Offline storage sharing fixture",
        isSecure = true,
        expiresIn = if (expiring) 600_000L else 0L,
        attachments = attachments
      ),
      threadId
    )
    try {
      SignalDatabase.messages.markAsSent(messageId, true)
      val ids = SignalDatabase.attachments.getAttachmentsForMessage(messageId).map { it.attachmentId }
      val shareable = MediaActions.getShareableMedia(ids)
      assertEquals(if (expiring) emptySet() else files.toSet(), shareable.map { it.fileName }.toSet())
      if (!expiring && mixedTypes) {
        assertEquals(setOf("image/png", "image/jpeg"), shareable.map { it.contentType }.toSet())
      }
      if (!retainFixture && !expiring) {
        // Preserve the selected attachment IDs and simulate the database state after an edit.
        SignalDatabase.rawDatabase.execSQL("UPDATE ${MessageTable.TABLE_NAME} SET ${MessageTable.LATEST_REVISION_ID} = $messageId WHERE ${MessageTable.ID} = $messageId")
        assertEquals(ids.size, SignalDatabase.media.getMediaRecords(ids, emptyList()).size)
        assertEquals(emptyList<Any>(), MediaActions.getShareableMedia(ids))
      }
    } finally {
      if (!retainFixture) SignalDatabase.messages.deleteMessage(messageId)
    }
  }
}
