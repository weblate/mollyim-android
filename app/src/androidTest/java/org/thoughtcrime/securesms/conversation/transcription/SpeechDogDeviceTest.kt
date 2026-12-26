/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.conversation.transcription

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import im.collie.speechdog.ipc.v1.ITranscriptionCallback
import im.collie.speechdog.ipc.v1.ITranscriptionService
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.UriAttachmentBuilder
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Requires the pinned development companion with a ready model and a public ADTS fixture. */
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

  private fun policyForInstalled(context: Context): SpeechDogPolicy {
    val info = context.packageManager.getPackageInfo(SpeechDogIdentity.PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
    val certBytes = requireNotNull(info.signingInfo).apkContentsSigners.single().toByteArray()
    val signer = MessageDigest.getInstance("SHA-256").digest(certBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    return SpeechDogPolicy(signer, info.longVersionCode)
  }

  private class Probe : SpeechDogBinding.Listener {
    val ready = CountDownLatch(1)
    val delivered = CountDownLatch(1)
    val disconnected = CountDownLatch(1)

    override fun onReady(info: SpeechDogServiceInfo) { if (info.modelReady) ready.countDown() }
    override fun onResultAvailable(sessionId: Long) { delivered.countDown() }
    override fun onError(sessionId: Long, code: Int) = Unit
    override fun onDisconnected() { disconnected.countDown() }
  }

  /** Run with the test-only broker built without a debug caller pin. */
  @Test fun rejectedCallerCannotTransferAudio() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("offlineVoiceFixture") == "denied")
    val context = harness.context
    val verified = requireNotNull(SpeechDogIdentity(context, SpeechDogPolicy.configured()).service())
    val connected = CountDownLatch(1)
    val remote = AtomicReference<ITranscriptionService>()
    val connection = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        remote.set(ITranscriptionService.Stub.asInterface(binder))
        connected.countDown()
      }
      override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    val intent = Intent(SpeechDogIdentity.ACTION_TRANSCRIBE).setComponent(verified.component)
    assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
    try {
      assertTrue(connected.await(30, TimeUnit.SECONDS))
      val broker = requireNotNull(remote.get())
      assertThrows(SecurityException::class.java) { broker.getServiceInfo() }
      val received = AtomicBoolean()
      val callback = object : ITranscriptionCallback.Stub() {
        override fun onResult(id: Long, text: String?) { received.set(true) }
        override fun onError(id: Long, error: Int) { received.set(true) }
        override fun onSegment(id: Long, sequence: Long, startMs: Long, endMs: Long, text: String?) { received.set(true) }
      }
      // Both reader descriptors share one pipe. The rejected call must leave every byte untouched.
      val canary = byteArrayOf(1, 2, 3, 4)
      val (reader, writer) = ParcelFileDescriptor.createPipe()
      ParcelFileDescriptor.AutoCloseInputStream(reader).use { input ->
        ParcelFileDescriptor.AutoCloseOutputStream(writer).use { it.write(canary) }
        assertThrows(SecurityException::class.java) { broker.transcribe(1, reader, "audio/aac", Bundle(), callback) }
        assertArrayEquals(canary, input.readBytes())
      }
      assertFalse(received.get())

      // Check the opposite trust boundary too. Collie must not read audio for an unapproved provider.
      val unapproved = SpeechDogIdentity(context, SpeechDogPolicy("0".repeat(64)))
      assertTrue(unapproved.status() is SpeechDogInstallStatus.WrongKey)
      val source = canary.inputStream()
      SpeechDogBinding(context, unapproved, Runnable::run, Probe()).use { binding ->
        assertFalse(binding.bind())
        assertEquals(0L, binding.transcribe(source))
        assertEquals(canary.size, source.available())
      }
    } finally {
      context.unbindService(connection)
    }
  }

  @Test fun cancellationAndBrokerDeathRevokeStreamsBeforeFreshRecognition() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("offlineVoiceFixture") == "true")
    val context = harness.context
    val identity = SpeechDogIdentity(context, SpeechDogPolicy.configured())
    val service = requireNotNull(identity.service())
    val app = context.packageManager.getApplicationInfo(service.component.packageName, 0)
    check(app.flags and ApplicationInfo.FLAG_TEST_ONLY != 0 && !service.unofficialAllowed)
    val executor = Executors.newSingleThreadExecutor()
    fun exercise(stopProvider: Boolean): Probe {
      val listener = Probe()
      val started = CountDownLatch(1)
      val released = CountDownLatch(1)
      val source = object : InputStream() {
        override fun read(): Int {
          started.countDown()
          check(released.await(60, TimeUnit.SECONDS))
          return -1
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = read()
        override fun close() { released.countDown() }
      }
      SpeechDogBinding(context, identity, executor, listener).use { binding ->
        assertTrue(binding.bind() && listener.ready.await(30, TimeUnit.SECONDS))
        val id = binding.transcribe(source)
        assertTrue(id > 0 && started.await(30, TimeUnit.SECONDS))
        if (stopProvider) {
          val command = "am force-stop ${service.component.packageName}"
          val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
          ParcelFileDescriptor.AutoCloseInputStream(output).use { assertEquals("", it.bufferedReader().readText().trim()) }
          assertTrue("Provider death missed", listener.disconnected.await(30, TimeUnit.SECONDS))
          assertFalse(binding.isUsable())
        } else {
          assertTrue("Remote cancellation failed", binding.cancel())
        }
        assertTrue("Audio source still open", released.await(30, TimeUnit.SECONDS))
        assertNull(binding.takeResult(id))
      }
      return listener
    }
    try {
      val cancelled = exercise(stopProvider = false)
      val disconnected = exercise(stopProvider = true)
      val listener = Probe()
      SpeechDogBinding(context, identity, executor, listener).use { binding ->
        assertTrue("Broker did not restart", binding.bind() && listener.ready.await(30, TimeUnit.SECONDS))
        val file = File(requireNotNull(context.getExternalFilesDir(null)), "speech.aac")
        val id = binding.transcribe(file.inputStream())
        assertTrue(id > 0 && listener.delivered.await(120, TimeUnit.SECONDS))
        assertTrue(binding.takeResult(id)?.contains("country", ignoreCase = true) == true)
        assertNull(binding.takeResult(id))
        assertEquals("Cancelled request delivered a result", 1L, cancelled.delivered.count)
        assertEquals("Dead broker delivered a stale result", 1L, disconnected.delivered.count)
      }
    } finally {
      executor.shutdownNow()
    }
  }

  @Test fun brokerRejectsCancellationWithoutTeardownEvidence() {
    val connected = CountDownLatch(1)
    val firstResult = CountDownLatch(1)
    val releaseFirst = CountDownLatch(1)
    val secondResult = CountDownLatch(1)
    val failed = AtomicBoolean()
    val remote = AtomicReference<ITranscriptionService>()
    val callback = object : ITranscriptionCallback.Stub() {
      override fun onResult(id: Long, text: String?) {
        if (id == 1L) { firstResult.countDown(); releaseFirst.await(30, TimeUnit.SECONDS) }
        if (id == 2L) secondResult.countDown()
      }
      override fun onError(id: Long, error: Int) { failed.set(true); firstResult.countDown(); secondResult.countDown() }
      override fun onSegment(id: Long, sequence: Long, startMs: Long, endMs: Long, text: String?) { }
    }
    val connection = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, binder: IBinder) { remote.set(ITranscriptionService.Stub.asInterface(binder)); connected.countDown() }
      override fun onServiceDisconnected(name: ComponentName) { }
    }
    val context = harness.context
    val verified = requireNotNull(SpeechDogIdentity(context, policyForInstalled(context)).service())
    val intent = Intent(SpeechDogIdentity.ACTION_TRANSCRIBE).setComponent(verified.component)
    assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
    try {
      assertTrue(connected.await(30, TimeUnit.SECONDS))
      val service = requireNotNull(remote.get())
      val info = SpeechDogServiceInfo.fromBundle(service.getServiceInfo())
      assertNotNull(info)
      assertTrue(info!!.modelReady)
      val fixture = File(requireNotNull(context.getExternalFilesDir(null)), "speech.aac")
      fun submit(id: Long): Long = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY).use {
        service.transcribe(id, it, "audio/aac", Bundle(), callback)
      }
      assertEquals(1L, submit(1))
      assertTrue(firstResult.await(120, TimeUnit.SECONDS))
      assertTrue(!failed.get())
      service.cancel(1, callback)
      assertEquals(2L, submit(2))
      releaseFirst.countDown()
      assertTrue(secondResult.await(120, TimeUnit.SECONDS))
      assertTrue(!failed.get())
    } finally { releaseFirst.countDown(); context.unbindService(connection) }
  }

  @Test fun vaultLockRevokesAnActiveTransfer() {
    val context = harness.context
    val policy = policyForInstalled(context)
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
      override fun onReady(info: SpeechDogServiceInfo) { pendingReady.countDown() }
      override fun onResultAvailable(sessionId: Long) { pendingResult.countDown() }
      override fun onError(sessionId: Long, code: Int) { }
      override fun onDisconnected() { }
    }
    val activeListener = object : SpeechDogBinding.Listener {
      override fun onReady(info: SpeechDogServiceInfo) { activeReady.countDown() }
      override fun onResultAvailable(sessionId: Long) { }
      override fun onError(sessionId: Long, code: Int) { }
      override fun onDisconnected() { activeClosed.countDown() }
    }
    val freshListener = object : SpeechDogBinding.Listener {
      override fun onReady(info: SpeechDogServiceInfo) { freshReady.countDown() }
      override fun onResultAvailable(sessionId: Long) { freshId.set(sessionId); freshResult.countDown() }
      override fun onError(sessionId: Long, code: Int) { freshResult.countDown() }
      override fun onDisconnected() { }
    }
    val executor = Executors.newSingleThreadExecutor()
    fun binding(listener: SpeechDogBinding.Listener) = SpeechDogBinding(context, SpeechDogIdentity(context, policy), executor, listener)
    val pendingBinding = binding(pendingListener)
    val activeBinding = binding(activeListener)
    val freshBinding = binding(freshListener)
    val fixture = File(requireNotNull(context.getExternalFilesDir(null)), "speech.aac")
    val keeperReady = CountDownLatch(1)
    val keeper = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, binder: IBinder) { keeperReady.countDown() }
      override fun onServiceDisconnected(name: ComponentName) { }
    }
    val service = requireNotNull(SpeechDogIdentity(context, policy).service())
    var keeperBound = false
    val blocked = object : InputStream() {
      override fun read(): Int { readStarted.countDown(); sourceClosed.await(30, TimeUnit.SECONDS); return -1 }
      override fun read(bytes: ByteArray, offset: Int, length: Int): Int = read()
      override fun close() { sourceClosed.countDown() }
    }
    try {
      keeperBound = context.bindService(Intent(SpeechDogIdentity.ACTION_TRANSCRIBE).setComponent(service.component), keeper, Context.BIND_AUTO_CREATE)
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
    val policy = policyForInstalled(context)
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
      override fun onReady(info: SpeechDogServiceInfo) { ready.countDown() }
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
    val binding = SpeechDogBinding(context, SpeechDogIdentity(context, policy), executor, listener)
    val secondReady = CountDownLatch(1)
    val secondConnected = AtomicBoolean()
    val secondListener = object : SpeechDogBinding.Listener {
      override fun onReady(info: SpeechDogServiceInfo) { secondConnected.set(true); secondReady.countDown() }
      override fun onResultAvailable(sessionId: Long) { }
      override fun onError(sessionId: Long, code: Int) { }
      override fun onDisconnected() { secondReady.countDown() }
    }
    val second = SpeechDogBinding(context, SpeechDogIdentity(context, policy), executor, secondListener)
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
