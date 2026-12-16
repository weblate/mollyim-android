/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.messages

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEqualTo
import io.mockk.every
import io.mockk.mockk
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.database.select
import org.signal.core.util.readToSingleObject
import org.signal.core.util.requireInt
import org.signal.core.util.requireIntOrNull
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.remoteconfig.RemoteConfig
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.MessageTable.SyncMessageId
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageSourceKind
import org.thoughtcrime.securesms.keyvalue.RateLimitValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.whispersystems.signalservice.api.crypto.EnvelopeMetadata
import org.whispersystems.signalservice.internal.push.Content
import org.whispersystems.signalservice.internal.push.DataMessage
import org.whispersystems.signalservice.internal.push.Envelope
import org.whispersystems.signalservice.internal.push.SyncMessage

@Suppress("ClassName")
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class MessageSourceProvenanceAcquisitionTest {

  @get:Rule val recipients = RecipientTestRule(mockSignalStoreCompanion = true)

  @Test
  fun receivedTextStoresCipherMetadataDeviceId() {
    every { recipients.signalStore.misc.lastCdsForegroundSyncTime } returns System.currentTimeMillis()
    every { RemoteConfig.cdsForegroundSyncInterval } returns 3_600_000L
    val senderId = recipients.createRecipient("Sender")
    val sender = Recipient.resolved(senderId)
    val timestamp = 1_000L
    val envelope = Envelope(clientTimestamp = timestamp, serverTimestamp = timestamp + 1)
    val metadata = EnvelopeMetadata(
      sourceServiceId = sender.requireServiceId(),
      sourceE164 = null,
      sourceDeviceId = 7,
      sealedSender = false,
      groupId = null,
      destinationServiceId = recipients.selfAci,
      ciphertextMessageType = CiphertextMessage.WHISPER_TYPE
    )

    DataMessageProcessor.process(
      context = ApplicationProvider.getApplicationContext(),
      senderRecipient = sender,
      threadRecipient = sender,
      envelope = envelope,
      content = Content(dataMessage = DataMessage(body = "received", timestamp = timestamp)),
      metadata = metadata,
      receivedTime = timestamp + 2,
      earlyMessageCacheEntry = null,
      localMetrics = null,
      batchCache = OneTimeBatchCache()
    )

    val messageId = SignalDatabase.messages.getMessageFor(timestamp, senderId)!!.id
    assertSource(messageId, MessageSourceKind.INCOMING_CIPHER.databaseValue, 7)

    val loaded = MessageTable.withAttachmentData(SignalDatabase.messages.getMessageRecord(messageId))
    assertThat(loaded.sourceKind).isEqualTo(MessageSourceKind.INCOMING_CIPHER)
    assertThat(loaded.sourceDeviceId).isEqualTo(7)
    assertThat(loaded.verifiedSourceDeviceId).isEqualTo(7)
  }

  @Test
  fun ownAccountSentTranscriptStoresCipherMetadataDeviceId() {
    val rateLimit = mockk<RateLimitValues>()
    every { rateLimit.needsRecaptcha() } returns false
    every { SignalStore.rateLimit } returns rateLimit
    every { recipients.signalStore.misc.lastSyncMessageSeenTimeMs = any() } answers { Unit }
    val destination = Recipient.resolved(recipients.createRecipient("Destination"))
    val timestamp = 2_000L
    val sent = SyncMessage.Sent(
      timestamp = timestamp,
      destinationServiceId = destination.requireAci().toString(),
      message = DataMessage(body = "sent", timestamp = timestamp)
    )
    val envelope = Envelope(clientTimestamp = timestamp + 1, serverTimestamp = timestamp + 2)
    val metadata = EnvelopeMetadata(
      sourceServiceId = Recipient.self().requireServiceId(),
      sourceE164 = null,
      sourceDeviceId = 9,
      sealedSender = false,
      groupId = null,
      destinationServiceId = recipients.selfAci,
      ciphertextMessageType = CiphertextMessage.WHISPER_TYPE
    )

    SyncMessageProcessor.process(
      context = ApplicationProvider.getApplicationContext(),
      senderRecipient = Recipient.self(),
      threadRecipient = Recipient.self(),
      envelope = envelope,
      content = Content(syncMessage = SyncMessage(sent = sent)),
      metadata = metadata,
      earlyMessageCacheEntry = null,
      batchCache = OneTimeBatchCache()
    )

    val threadId = SignalDatabase.threads.getThreadIdIfExistsFor(destination.id)
    val messageId = checkNotNull(SignalDatabase.messages.getMessageIdOrNull(SyncMessageId(recipients.self, timestamp), threadId))
    assertSource(messageId, MessageSourceKind.SYNCED_SENT_TRANSCRIPT.databaseValue, 9)

    val loaded = MessageTable.withAttachmentData(SignalDatabase.messages.getMessageRecord(messageId))
    assertThat(loaded.sourceKind).isEqualTo(MessageSourceKind.SYNCED_SENT_TRANSCRIPT)
    assertThat(loaded.sourceDeviceId).isEqualTo(9)
    assertThat(loaded.verifiedSourceDeviceId).isEqualTo(9)
  }

  private fun assertSource(messageId: Long, expectedKind: Int, expectedDeviceId: Int?) {
    val source = checkNotNull(
      SignalDatabase.readableDatabase
        .select(MessageTable.SOURCE_KIND, MessageTable.SOURCE_DEVICE_ID)
        .from(MessageTable.TABLE_NAME)
        .where("${MessageTable.ID} = ?", messageId)
        .run()
        .readToSingleObject { it.requireInt(MessageTable.SOURCE_KIND) to it.requireIntOrNull(MessageTable.SOURCE_DEVICE_ID) }
    )

    assertThat(source.first).isEqualTo(expectedKind)
    assertThat(source.second).isEqualTo(expectedDeviceId)
  }
}
