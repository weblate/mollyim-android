/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.messages.incomingmessageobserver

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.recipients.RecipientId
import org.signal.libsignal.net.RequestResult
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.network.api.AttachmentApi
import org.signal.network.api.AttachmentUploadResult
import org.signal.network.service.CdnService
import org.thoughtcrime.securesms.attachments.PointerAttachment
import org.thoughtcrime.securesms.crypto.ReentrantSessionLock
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.impl.SealedSenderConstraint
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.net.SignalNetwork
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.sms.MessageSender
import org.thoughtcrime.securesms.testing.incomingmessageobserver.IncomingMessageObserverAssertions.recipientId
import org.thoughtcrime.securesms.testing.incomingmessageobserver.IncomingMessageObserverRule
import org.thoughtcrime.securesms.util.NetworkUtil
import org.whispersystems.signalservice.api.crypto.SignalSessionBuilder
import org.whispersystems.signalservice.api.messages.SignalServiceAttachmentPointer
import org.whispersystems.signalservice.api.messages.SignalServiceAttachmentRemoteId
import org.whispersystems.signalservice.api.messages.SignalServiceAttachmentStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Optional
import java.util.UUID
import kotlin.random.Random
import kotlin.time.Duration.Companion.days

/** Sends replies through the real database, jobs and encryption with a fake server, and waits for "sent". */
@RunWith(AndroidJUnit4::class)
class MediaReplySendTest {

  @get:Rule
  val rule = IncomingMessageObserverRule(peerCount = 5)

  private var sentTime = System.currentTimeMillis()
  private var expiresIn = 0L

  @Before
  fun fakeUploads() {
    val attachmentApi = mockk<AttachmentApi>()
    every { attachmentApi.getAttachmentV4UploadForm(any()) } returns RequestResult.Success(mockk(relaxed = true))
    val cdn = mockk<CdnService>()
    coEvery { cdn.uploadAttachment(any(), any(), any(), any(), any(), any(), any()) } answers {
      val stream = args.filterIsInstance<SignalServiceAttachmentStream>().single()
      val bytes = stream.inputStream.readBytes()
      RequestResult.Success(
        AttachmentUploadResult(
          remoteId = SignalServiceAttachmentRemoteId.V4("uploaded-${Random.nextInt()}"),
          cdnNumber = 3,
          key = secondArg(),
          digest = Random.nextBytes(32),
          incrementalDigest = null,
          incrementalDigestChunkSize = 0,
          dataSize = bytes.size.toLong(),
          uploadTimestamp = System.currentTimeMillis(),
          blurHash = stream.blurHash.orElse(null),
          audioHash = null
        )
      )
    }
    // Android 15 reports no network to a test process that has no visible screen.
    mockkStatic(NetworkUtil::class)
    every { NetworkUtil.isConnected(any()) } returns true
    SealedSenderConstraint.refresh()
    SignalNetwork.init(object : SignalNetwork() {
      override val attachmentApi = attachmentApi
      override val cdnService = cdn
    })
  }

  @After
  fun restore() {
    SignalNetwork.init(SignalNetwork())
    unmockkStatic(NetworkUtil::class)
  }

  @Test
  fun oneToOneTextReply() = assertSent(reply(rule.peers[0].recipientId(), media = null))

  @Test
  fun oneToOneImageReply() = assertSent(reply(rule.peers[0].recipientId(), media = IMAGE), IMAGE)

  // A quoted video is stored as a JPEG preview that keeps the video's content type.
  @Test
  fun oneToOneVideoReply() = assertSent(reply(rule.peers[0].recipientId(), media = VIDEO), VIDEO)

  @Test
  fun repliesWithLinkedDevice() {
    addLinkedDevice()
    SignalStore.account.isMultiDevice = true
    try {
      val group = rule.testGroup.recipientId
      for (chat in listOf(rule.peers[0].recipientId(), group)) {
        for (timer in listOf(0L, 1.days.inWholeMilliseconds)) {
          expiresIn = timer
          assertSent(reply(chat, media = null), null)
          assertSent(reply(chat, media = IMAGE), IMAGE)
          assertSent(reply(chat, media = VIDEO), VIDEO)
        }
      }
    } finally {
      SignalStore.account.isMultiDevice = false
      SignalDatabase.sessions.deleteAllFor(SignalStore.account.requireAci(), SignalStore.account.requireAci().toString())
    }
  }

  @Test
  fun secondReplyToTheSameImage() {
    val peer = rule.peers[0].recipientId()
    val original = receive(peer, media = IMAGE)
    assertSent(reply(peer, original), IMAGE)
    assertSent(reply(peer, original), IMAGE)
  }

  @Test
  fun oneToOneTextReplyWithTimer() {
    expiresIn = 1.days.inWholeMilliseconds
    assertSent(reply(rule.peers[0].recipientId(), media = null))
  }

  @Test
  fun oneToOneImageReplyWithTimer() {
    expiresIn = 1.days.inWholeMilliseconds
    assertSent(reply(rule.peers[0].recipientId(), media = IMAGE), IMAGE)
  }

  private fun reply(chat: RecipientId, media: String?): Long = reply(chat, receive(chat, media))

  /** Also checks that the quoted media's preview was stored and uploaded, so "sent" can't come from skipping it. */
  private fun assertSent(messageId: Long, media: String?) {
    assertSent(messageId)
    if (media == null) return
    val quote = SignalDatabase.attachments.getAttachmentsForMessage(messageId).filter { it.quote }
    assertTrue("Quote preview of $media missing: $quote", quote.size == 1 && quote[0].contentType == media)
    assertTrue("Quote preview of $media has no data", quote[0].hasData)
    assertTrue("Quote preview of $media was not uploaded", !quote[0].remoteLocation.isNullOrEmpty())
  }

  private fun receive(chat: RecipientId, media: String?): MessageRecord {
    val from = rule.peers[0].recipientId()
    val group = Recipient.resolved(chat).groupId.orElse(null)
    val time = ++sentTime
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(chat))
    val message = IncomingMessage(
      type = MessageType.NORMAL,
      from = from,
      groupId = group,
      body = if (media != null) "" else "hello",
      sentTimeMillis = time,
      serverTimeMillis = time,
      receivedTimeMillis = time,
      expiresIn = expiresIn,
      attachments = if (media != null) listOf(pointer(media)) else emptyList()
    )
    val messageId = SignalDatabase.messages.insertMessageInbox(message, threadId).get().messageId
    if (media != null) {
      val attachment = SignalDatabase.attachments.getAttachmentsForMessage(messageId).single()
      SignalDatabase.attachments.finalizeAttachmentAfterDownload(messageId, attachment.attachmentId, ByteArrayInputStream(if (media == VIDEO) video() else photo()))
    }
    return SignalDatabase.messages.getMessageRecord(messageId)
  }

  private fun reply(chat: RecipientId, original: MessageRecord): Long {
    val time = ++sentTime
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(chat))
    val message = OutgoingMessage(
      threadRecipient = Recipient.resolved(chat),
      sentTimeMillis = time,
      body = "reply",
      expiresIn = expiresIn,
      isSecure = true,
      outgoingQuote = QuoteModel(
        id = original.dateSent,
        author = original.fromRecipient.id,
        text = original.body,
        missingState = QuoteMissingState.None,
        attachment = SignalDatabase.attachments.getAttachmentsForMessage(original.id).firstOrNull(),
        mentions = null,
        type = QuoteModel.Type.NORMAL,
        bodyRanges = null
      )
    )
    MessageSender.send(AppDependencies.application, message, threadId, MessageSender.SendType.SIGNAL, null, null)
    return SignalDatabase.messages.getMessageFor(time, Recipient.self().id)!!.id
  }

  private fun assertSent(messageId: Long) {
    val deadline = SystemClock.elapsedRealtime() + 20_000
    while (SystemClock.elapsedRealtime() < deadline) {
      if (SignalDatabase.messages.getMessageRecord(messageId).isSent) return
      Thread.sleep(100)
    }
    val record = SignalDatabase.messages.getMessageRecord(messageId)
    val jobs = AppDependencies.jobManager.find { it.factoryKey.contains("Send") || it.factoryKey.contains("Upload") }.map { "${it.factoryKey} attempt ${it.runAttempt}" }
    assertTrue("Still not sent (to ${record.toRecipient.id}, timer ${record.expiresIn}, quote media ${(record as? MmsMessageRecord)?.quote?.attachment != null}). Pending: ${record.isPending}, failed: ${record.isFailed}, jobs: $jobs", false)
  }

  /** Gives the app a session with a second device of the same account, so it sends copies of sent messages there. */
  private fun addLinkedDevice() {
    val store = AppDependencies.protocolStore.aci()
    val identity = store.identityKeyPair
    val preKey = ECKeyPair.generate()
    val signedPreKey = ECKeyPair.generate()
    val kyberPreKey = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
    val bundle = PreKeyBundle(
      registrationId = 1234,
      deviceId = 2,
      preKeyId = 1,
      preKeyPublic = preKey.publicKey,
      signedPreKeyId = 1,
      signedPreKeyPublic = signedPreKey.publicKey,
      signedPreKeySignature = identity.privateKey.calculateSignature(signedPreKey.publicKey.serialize()),
      identityKey = identity.publicKey,
      kyberPreKeyId = 1,
      kyberPreKeyPublic = kyberPreKey.publicKey,
      kyberPreKeySignature = identity.privateKey.calculateSignature(kyberPreKey.publicKey.serialize())
    )
    val self = SignalStore.account.requireAci().toString()
    SignalSessionBuilder(ReentrantSessionLock.INSTANCE, SessionBuilder(store, SignalProtocolAddress(self, 2), SignalProtocolAddress(self, 1))).process(bundle)
  }

  private fun photo(): ByteArray {
    val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.rgb(Random.nextInt(256), Random.nextInt(256), Random.nextInt(256)))
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
  }

  private fun video(): ByteArray = InstrumentationRegistry.getInstrumentation().context.assets.open("videos/theme_sample.mp4").use { it.readBytes() }

  private fun pointer(media: String) = PointerAttachment.forPointer(
    Optional.of(
      SignalServiceAttachmentPointer(
        cdnNumber = 3,
        remoteId = SignalServiceAttachmentRemoteId.V4("incoming-${Random.nextInt()}"),
        contentType = media,
        key = Random.nextBytes(64),
        size = Optional.of(1000),
        preview = Optional.empty(),
        width = 640,
        height = 480,
        digest = Optional.of(Random.nextBytes(32)),
        incrementalDigest = Optional.empty(),
        incrementalMacChunkSize = 0,
        fileName = Optional.empty(),
        voiceNote = false,
        isBorderless = false,
        isGif = false,
        caption = Optional.empty(),
        blurHash = Optional.empty(),
        uploadTimestamp = System.currentTimeMillis(),
        uuid = UUID.randomUUID()
      )
    )
  ).get()

  private companion object {
    const val IMAGE = "image/jpeg"
    const val VIDEO = "video/mp4"
  }
}
