/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import org.signal.core.util.logging.Log
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.glide.decryptableuri.DecryptableUri
import org.signal.remoteconfig.RemoteConfig
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.attachments.UriAttachment
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.conversation.v2.items.V2ConversationItemThumbnail
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.util.Environment
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class IsolatedConversationThumbnailInstrumentedTest {
  companion object {
    private const val TAG = "IsolatedThumbBench"
  }

  @get:Rule
  val harness = SignalActivityRule(othersCount = 1)

  private var previousV2Media: Boolean? = null
  private var previousIsolateMedia: Boolean? = null
  private val previousUnderTest = RemoteConfig.underTest
  private val previousInstrumentation = Environment.IS_INSTRUMENTATION

  @Before
  fun enableExistingV2MediaRenderer() {
    assumeTrue(CollieFlags.isolatedImageThumbnails)
    RemoteConfig.underTest = false
    Environment.IS_INSTRUMENTATION = false
    check(RemoteConfig.internalUser) { "V2 media renderer requires an internal debug build" }
    previousV2Media = SignalStore.internal.useConversationItemV2Media
    previousIsolateMedia = SignalStore.settings.isolateMediaDecodingEnabled
    SignalStore.internal.useConversationItemV2Media = true
    SignalStore.settings.isolateMediaDecodingEnabled = true
  }

  @After
  fun restoreMediaRenderer() {
    previousV2Media?.let { SignalStore.internal.useConversationItemV2Media = it }
    previousIsolateMedia?.let { SignalStore.settings.isolateMediaDecodingEnabled = it }
    Environment.IS_INSTRUMENTATION = previousInstrumentation
    RemoteConfig.underTest = previousUnderTest
    IsolatedThumbnailDecoder.invalidateCache()
  }

  @Test
  fun incomingPngRendersInTheV2ConversationAndBenchmarksLatency() {
    val color = 0xff20a050.toInt()
    val size = 160
    val encoded = encodeSolidPng(size, size, color)
    val stored = insertIncomingAttachment(encoded, size, size)
    val uri = checkNotNull(stored.uri)

    // 1. End-to-end V2 conversation rendering check.
    val sender = harness.others.single()
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
    val intent = Intent(harness.context, MainActivity::class.java).apply {
      action = ConversationIntents.ACTION
      putExtras(ConversationIntents.createBuilder(harness.context, sender, -1L).blockingGet().build())
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
      harness.context.startActivity(intent)
      val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 15_000)) { "Conversation did not launch" }
      try {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        var pixel: Int? = null
        var lastObserved = "no thumbnail view"
        while (pixel == null && SystemClock.elapsedRealtime() < deadline) {
          instrumentation.runOnMainSync {
            val view = activity.window.decorView.findThumbnail()
            lastObserved = "view=${view != null}, drawable=${view?.drawable?.javaClass?.simpleName}, locked=${KeyCachingService.isLocked()}"
            val bitmap = (view?.drawable as? BitmapDrawable)?.bitmap
            pixel = bitmap?.getPixel(bitmap.width / 2, bitmap.height / 2)
          }
          if (pixel == null) Thread.sleep(50)
        }
        assertEquals(color, checkNotNull(pixel) { "Incoming thumbnail did not render ($lastObserved)" })
      } finally {
        instrumentation.runOnMainSync { activity.finish() }
      }
    } finally {
      instrumentation.removeMonitor(monitor)
    }

    // 2. Focused latency benchmark: pre-warmed uncached decode vs repeated session-cache hit.
    val decoder = IsolatedThumbnailDecoder(harness.context)
    val model = IsolatedThumbnailModel(
      source = DecryptableUri(uri, 0L, "image/png"),
      maxWidth = 400,
      maxHeight = 400,
      lockGeneration = KeyCachingService.getLockGeneration(),
      allowCache = true
    )

    IsolatedThumbnailDecoder.invalidateCache()
    IsolatedThumbnailDecoder.prewarm(harness.context)
    Thread.sleep(500)

    val prewarmedUncachedTimes = mutableListOf<Long>()
    repeat(5) {
      IsolatedThumbnailDecoder.invalidateCache()
      val t0 = SystemClock.elapsedRealtimeNanos()
      val bmp = decoder.decode(model, isCancelled = { false })
      val elapsedUs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000L
      assertEquals(color, bmp.getPixel(bmp.width / 2, bmp.height / 2))
      bmp.recycle()
      prewarmedUncachedTimes.add(elapsedUs)
      // Give async spare replenishment a short window between distinct uncached requests.
      Thread.sleep(300)
    }

    // Repeated cached requests (5 runs after populating session cache).
    val cachedTimes = mutableListOf<Long>()
    repeat(5) {
      val t0 = SystemClock.elapsedRealtimeNanos()
      val bmp = decoder.decode(model, isCancelled = { false })
      val elapsedUs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000L
      assertEquals(color, bmp.getPixel(bmp.width / 2, bmp.height / 2))
      bmp.recycle()
      cachedTimes.add(elapsedUs)
    }

    val prewarmedMedianMs = prewarmedUncachedTimes.sorted()[prewarmedUncachedTimes.size / 2] / 1000.0
    val cachedMedianMs = cachedTimes.sorted()[cachedTimes.size / 2] / 1000.0
    Log.i(
      TAG,
      "BENCH_RESULT prewarmed_uncached_median_ms=$prewarmedMedianMs prewarmed_all_us=$prewarmedUncachedTimes cached_median_ms=$cachedMedianMs cached_all_us=$cachedTimes"
    )
    assertTrue("Expected cached median < 20ms, was $cachedMedianMs ms", cachedMedianMs < 20.0)
  }

  private fun insertIncomingAttachment(encoded: ByteArray, width: Int, height: Int) = run {
    val uri = AppDependencies.blobs.forData(encoded).createForSingleSessionInMemory()
    val attachment = UriAttachment(
      dataUri = uri,
      contentType = "image/png",
      transferState = AttachmentTable.TRANSFER_PROGRESS_DONE,
      size = encoded.size.toLong(),
      width = width,
      height = height,
      fileName = "thumbnail.png",
      fastPreflightId = null,
      voiceNote = false,
      borderless = false,
      videoGif = false,
      quote = false,
      quoteTargetContentType = null,
      caption = null,
      stickerLocator = null,
      blurHash = null,
      audioHash = null,
      transformProperties = null,
      uuid = null
    )
    val sender = harness.others.single()
    SignalDatabase.recipients.setProfileSharing(sender, true)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(sender))
    val now = System.currentTimeMillis()
    val messageId = SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(
        type = MessageType.NORMAL,
        from = sender,
        sentTimeMillis = now,
        serverTimeMillis = now,
        receivedTimeMillis = now,
        attachments = listOf(attachment)
      ),
      threadId
    ).get().messageId
    SignalDatabase.attachments.getAttachmentsForMessage(messageId).single()
  }

  private fun encodeSolidPng(width: Int, height: Int, color: Int): ByteArray {
    val source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    return try {
      source.eraseColor(color)
      ByteArrayOutputStream().use { output ->
        check(source.compress(Bitmap.CompressFormat.PNG, 100, output))
        output.toByteArray()
      }
    } finally {
      source.recycle()
    }
  }

  private fun View.findThumbnail(): V2ConversationItemThumbnail? {
    if (this is V2ConversationItemThumbnail) return this
    if (this is ViewGroup) {
      for (index in 0 until childCount) {
        getChildAt(index).findThumbnail()?.let { return it }
      }
    }
    return null
  }
}
