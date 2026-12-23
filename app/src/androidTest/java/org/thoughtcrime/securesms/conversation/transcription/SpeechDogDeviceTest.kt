/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.conversation.transcription

import android.content.pm.PackageManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import org.speechdog.ipc.v1.ITranscriptionCallback
import org.speechdog.ipc.v1.ITranscriptionService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.After
import org.junit.BeforeClass
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.database.UriAttachmentBuilder
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Requires the pinned development companion, its private model pack, and a public ADTS fixture. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class SpeechDogDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  @After fun awaitSourceCleanup() {
    assertTrue("source cleanup did not finish", SpeechDogSourceCleanupDispatcher.awaitIdle(30, TimeUnit.SECONDS))
  }

  companion object {
    @JvmStatic @BeforeClass fun requireFixture() {
      assumeTrue("Set speechDogFixtureTest=true with a provisioned development companion", InstrumentationRegistry.getArguments().getString("speechDogFixtureTest") == "true")
    }
  }

  @Test fun brokerRejectsCancellationWithoutTeardownEvidence() {
    val connected = CountDownLatch(1)
    val ready = CountDownLatch(1)
    val replacementReady = CountDownLatch(1)
    val handshakes = AtomicInteger()
    val firstResult = CountDownLatch(1)
    val releaseFirst = CountDownLatch(1)
    val secondResult = CountDownLatch(1)
    val failed = AtomicBoolean()
    val remote = AtomicReference<ITranscriptionService>()
    val callback = object : ITranscriptionCallback.Stub() {
      override fun onReady(challenge: Long) { if (challenge == 23L) { if (handshakes.incrementAndGet() == 1) ready.countDown() else replacementReady.countDown() } }
      override fun onResult(generation: Long, id: Long, text: String?) {
        if (id == 1L) { firstResult.countDown(); releaseFirst.await(30, TimeUnit.SECONDS) }
        if (id == 2L) secondResult.countDown()
      }
      override fun onError(generation: Long, id: Long, error: Int) { failed.set(true); firstResult.countDown(); secondResult.countDown() }
      override fun onSegment(generation: Long, id: Long, sequence: Long, startMs: Long, endMs: Long, text: String?) { }
    }
    val connection = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, binder: IBinder) { remote.set(ITranscriptionService.Stub.asInterface(binder)); connected.countDown() }
      override fun onServiceDisconnected(name: ComponentName) { }
    }
    val context = harness.context
    val intent = Intent().setComponent(ComponentName(SpeechDogIdentity.PACKAGE, "${SpeechDogIdentity.PACKAGE}.ipc.TranscriptionService"))
    assertTrue(context.bindService(intent, connection, android.content.Context.BIND_AUTO_CREATE))
    try {
      assertTrue(connected.await(30, TimeUnit.SECONDS))
      val service = requireNotNull(remote.get())
      val generation = service.handshake(23L, callback)
      assertTrue(ready.await(30, TimeUnit.SECONDS))
      service.confirmHandshake(23L, generation, callback)
      repeat(2) {
        var rejected = false
        try { service.cancel(generation, Long.MAX_VALUE, callback) } catch (_: IllegalStateException) { rejected = true }
        assertTrue("Unknown cancellation claimed teardown", rejected)
      }
      val fixture = File(requireNotNull(context.getExternalFilesDir(null)), "speech.aac")
      fun submit(gen: Long, id: Long): Long = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY).use {
        service.transcribe(gen, id, it, "audio/aac", callback)
      }
      assertTrue(submit(generation, 1) == 1L)
      assertTrue(firstResult.await(120, TimeUnit.SECONDS))
      assertTrue(!failed.get())
      service.cancel(generation, 1, callback)
      service.cancel(generation, 1, callback)
      assertEquals("broker accepted a reused request ID", 0L, submit(generation, 1))
      assertTrue("completed cancellation blocked resubmission", submit(generation, 2) == 2L)
      releaseFirst.countDown()
      assertTrue(secondResult.await(120, TimeUnit.SECONDS))
      assertTrue(!failed.get())
      service.closeHandshake(generation, callback)
      val replacement = service.handshake(23L, callback)
      assertTrue(replacement != generation)
      assertTrue(replacementReady.await(30, TimeUnit.SECONDS))
      service.confirmHandshake(23L, replacement, callback)
      assertEquals("old handshake submitted audio", 0L, submit(generation, 2))
      assertTrue(submit(replacement, 1) == 1L)
      var staleRejected = false
      try { service.cancel(generation, 1, callback) } catch (_: SecurityException) { staleRejected = true }
      assertTrue("old handshake cancelled replacement", staleRejected)
      service.closeHandshake(generation, callback)
      service.cancel(replacement, 1, callback)
      service.closeHandshake(replacement, callback)

    } finally { releaseFirst.countDown(); context.unbindService(connection) }
  }

  @Test fun vaultLockRevokesAnActiveTransfer() {
    val context = harness.context
    val info = context.packageManager.getPackageInfo(SpeechDogIdentity.PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
    fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val signer = hash(requireNotNull(info.signingInfo).apkContentsSigners.single().toByteArray())
    val apk = hash(File(requireNotNull(info.applicationInfo).sourceDir).readBytes())
    val pendingReady = CountDownLatch(1)
    val pendingResult = CountDownLatch(1)
    val activeReady = CountDownLatch(1)
    val activeClosed = CountDownLatch(1)
    val freshReady = CountDownLatch(1)
    val freshResult = CountDownLatch(1)
    val readStarted = CountDownLatch(1)
    val sourceClosed = CountDownLatch(1)
    val freshId = AtomicReference<Long>()
    val pendingListener = object : SpeechDogBinding.Listener {
      override fun onReady() { pendingReady.countDown() }
      override fun onResultAvailable(sessionId: Long) { pendingResult.countDown() }
      override fun onError(sessionId: Long, code: Int) { }
      override fun onDisconnected() { }
    }
    val activeListener = object : SpeechDogBinding.Listener {
      override fun onReady() { activeReady.countDown() }
      override fun onResultAvailable(sessionId: Long) { }
      override fun onError(sessionId: Long, code: Int) { }
      override fun onDisconnected() { activeClosed.countDown() }
    }
    val freshListener = object : SpeechDogBinding.Listener {
      override fun onReady() { freshReady.countDown() }
      override fun onResultAvailable(sessionId: Long) { freshId.set(sessionId); freshResult.countDown() }
      override fun onError(sessionId: Long, code: Int) { freshResult.countDown() }
      override fun onDisconnected() { }
    }
    val executor = Executors.newSingleThreadExecutor()
    fun binding(listener: SpeechDogBinding.Listener) = SpeechDogBinding(context, SpeechDogIdentity(context, SpeechDogPolicy(signer, setOf(apk), info.longVersionCode)), executor, listener)
    val pendingBinding = binding(pendingListener)
    val activeBinding = binding(activeListener)
    val freshBinding = binding(freshListener)
    val fixture = File(requireNotNull(context.getExternalFilesDir(null)), "speech.aac")
    val keeperReady = CountDownLatch(1)
    val keeper = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, binder: IBinder) { keeperReady.countDown() }
      override fun onServiceDisconnected(name: ComponentName) { }
    }
    val service = requireNotNull(SpeechDogIdentity(context, SpeechDogPolicy(signer, setOf(apk), info.longVersionCode)).service())
    var keeperBound = false
    val blocked = object : InputStream() {
      override fun read(): Int { readStarted.countDown(); sourceClosed.await(30, TimeUnit.SECONDS); return -1 }
      override fun read(bytes: ByteArray, offset: Int, length: Int): Int = read()
      override fun close() { sourceClosed.countDown() }
    }
    try {
      keeperBound = context.bindService(Intent().setComponent(service.component), keeper, Context.BIND_AUTO_CREATE)
      assertTrue("fixture service connection failed", keeperBound)
      assertTrue("fixture service did not connect", keeperReady.await(30, TimeUnit.SECONDS))
      assertTrue(pendingBinding.bind())
      assertTrue(pendingReady.await(30, TimeUnit.SECONDS))
      val id = pendingBinding.transcribe(fixture.inputStream())
      assertTrue(id > 0 && pendingResult.await(120, TimeUnit.SECONDS))
      assertTrue(activeBinding.bind())
      assertTrue(activeReady.await(30, TimeUnit.SECONDS))
      val activeId = activeBinding.transcribe(blocked)
      assertTrue(activeId > 0)
      assertTrue(readStarted.await(30, TimeUnit.SECONDS))
      InstrumentationRegistry.getInstrumentation().runOnMainSync { TranscriptionSessions.cancelAll() }
      assertTrue("source remained open after vault lock", sourceClosed.await(30, TimeUnit.SECONDS))
      assertTrue(activeClosed.await(30, TimeUnit.SECONDS))
      assertTrue("active remote cancellation did not return normally", activeBinding.awaitRemoteCancelReturn(activeId, 30, TimeUnit.SECONDS))
      assertTrue("source cleanup did not finish", SpeechDogSourceCleanupDispatcher.awaitIdle(30, TimeUnit.SECONDS))
      assertTrue(pendingBinding.takeResult(id) == null)
      assertTrue("locked binding accepted a new request", activeBinding.transcribe(InputStream.nullInputStream()) == 0L)
      TranscriptionSessions.onUnlock()
      assertTrue(freshBinding.bind())
      assertTrue(freshReady.await(30, TimeUnit.SECONDS))
      assertTrue(freshBinding.transcribe(fixture.inputStream()) > 0)
      assertTrue(freshResult.await(120, TimeUnit.SECONDS))
      assertTrue(freshId.get()?.let(freshBinding::takeResult)?.contains("country", ignoreCase = true) == true)
    } finally {
      TranscriptionSessions.onUnlock()
      pendingBinding.close(); activeBinding.close(); freshBinding.close()
      if (keeperBound) context.unbindService(keeper)
      executor.shutdownNow()
    }
  }

  @Test fun publicSpeechThroughBrokerAndWorker() {
    assertTrue(CollieFlags.voiceTranscription)
    val context = harness.context
    val info = context.packageManager.getPackageInfo(SpeechDogIdentity.PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
    val app = requireNotNull(info.applicationInfo)
    fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val signer = hash(requireNotNull(info.signingInfo).apkContentsSigners.single().toByteArray())
    val apk = File(app.sourceDir).inputStream().use { stream ->
      val digest = MessageDigest.getInstance("SHA-256")
      val buffer = ByteArray(16384)
      while (true) { val n = stream.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
      digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
    val ready = CountDownLatch(1)
    val arguments = InstrumentationRegistry.getArguments()
    val fixtureName = arguments.getString("speechDogFixture") ?: "speech.aac"
    val fixture = File(requireNotNull(context.getExternalFilesDir(null)), fixtureName)
    val encoded = fixture.readBytes()
    val uri = AppDependencies.blobs.forData(encoded).withMimeType("audio/aac").createForSingleSessionInMemory()
    val attachment = UriAttachmentBuilder.build(1, uri, "audio/aac", AttachmentTable.TRANSFER_PROGRESS_DONE, encoded.size.toLong(), voiceNote = true)
    val sender = harness.others.single()
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(sender))
    val now = System.currentTimeMillis()
    val messageId = SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(type = MessageType.NORMAL, from = sender, sentTimeMillis = now, serverTimeMillis = now, receivedTimeMillis = now, attachments = listOf(attachment)),
      threadId
    ).get().messageId
    val stored = SignalDatabase.attachments.getAttachmentsForMessage(messageId).single()
    val source = VoiceNoteSource.from(SignalDatabase.messages.getMessageRecordOrNull(messageId)!!.withAttachments())
    assertNotNull(source)
    assertTrue(source!!.isCurrent())
    source.open().use { assertArrayEquals(encoded, it.readBytes()) }
    encoded.fill(0)
    val openAudio = { SignalDatabase.attachments.getAttachmentStream(stored.attachmentId, 0) }
    val resubmit = arguments.getString("speechDogResubmit") == "true"
    val complete = CountDownLatch(if (resubmit) 2 else 1)
    val deliveries = AtomicInteger()
    val result = AtomicReference<String>()
    val allResultsValid = AtomicBoolean(true)
    val bindingRef = AtomicReference<SpeechDogBinding>()
    val executor = Executors.newSingleThreadExecutor()
    val listener = object : SpeechDogBinding.Listener {
      override fun onReady() { ready.countDown() }
      override fun onResultAvailable(sessionId: Long) {
        val text = bindingRef.get()?.takeResult(sessionId)
        if (text?.contains("country", ignoreCase = true) != true) allResultsValid.set(false)
        result.set(text)
        val delivered = deliveries.incrementAndGet()
        if (resubmit && delivered == 1) {
          val next = runCatching { bindingRef.get().transcribe(openAudio()) }.getOrDefault(0)
          if (next <= 0) { result.set(null); complete.countDown() }
        }
        complete.countDown()
      }
      override fun onError(sessionId: Long, code: Int) { allResultsValid.set(false); while (complete.count > 0) complete.countDown() }
      override fun onDisconnected() { allResultsValid.set(false); ready.countDown(); while (complete.count > 0) complete.countDown() }
    }
    val binding = SpeechDogBinding(context, SpeechDogIdentity(context, SpeechDogPolicy(signer, setOf(apk), info.longVersionCode)), executor, listener)
    val secondReady = CountDownLatch(1)
    val secondConnected = AtomicBoolean()
    val secondListener = object : SpeechDogBinding.Listener {
      override fun onReady() { secondConnected.set(true); secondReady.countDown() }
      override fun onResultAvailable(sessionId: Long) { }
      override fun onError(sessionId: Long, code: Int) { }
      override fun onDisconnected() { secondReady.countDown() }
    }
    val second = SpeechDogBinding(context, SpeechDogIdentity(context, SpeechDogPolicy(signer, setOf(apk), info.longVersionCode)), executor, secondListener)
    bindingRef.set(binding)
    try {
      assertTrue(binding.bind())
      assertTrue(ready.await(30, TimeUnit.SECONDS))
      assertTrue(second.bind())
      assertTrue(secondReady.await(30, TimeUnit.SECONDS))
      assertTrue(secondConnected.get())
      assertTrue(binding.transcribe(openAudio()) > 0)
      assertTrue(complete.await(if (fixtureName == "speech-10min.aac") 600 else 120, TimeUnit.SECONDS))
      val text = result.get()
      assertNotNull(text)
      assertTrue(allResultsValid.get())
      assertEquals(if (resubmit) 2 else 1, deliveries.get())
      assertTrue(text!!.contains("country", ignoreCase = true))
    } finally { second.close(); binding.close(); executor.shutdownNow(); SignalDatabase.messages.deleteMessage(messageId) }
  }
}
