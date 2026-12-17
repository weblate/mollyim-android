/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import org.signal.core.util.PartAuthorityUris
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.isolated.IsolatedRequestRegistry
import org.thoughtcrime.securesms.isolated.IsolatedWorkerPool
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.PartAuthority
import org.thoughtcrime.securesms.mms.PartUriParser
import org.thoughtcrime.securesms.service.KeyCachingService
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Host adapter for process-isolated JPEG/PNG conversation thumbnails.
 *
 * Decrypts through the existing attachment layer, uses a single-use pre-warmed isolated
 * worker over a oneway dual-pipe contract, validates bounded raw pixels, and serves
 * repeated unlocked views from a small host-owned session cache.
 */
class IsolatedThumbnailDecoder(private val context: Context) {
  companion object {
    // Deliberate worker memory-exhaustion bound (CWE-400); no host-side fallback.
    private const val MAX_INPUT_BYTES = 12L * 1024 * 1024
    private const val SLOT_WAIT_TIMEOUT_MS = 2_000L
    private const val BIND_TIMEOUT_MS = 5_000L
    private const val DECODE_TIMEOUT_MS = 5_000L

    private val maxConcurrentWorkers: Int = if (Build.VERSION.SDK_INT >= 29) 2 else 1

    private val registry = IsolatedRequestRegistry(
      maxConcurrent = maxConcurrentWorkers,
      isVaultLocked = { KeyCachingService.isLocked() },
      currentLockGeneration = { KeyCachingService.getLockGeneration() }
    )

    private val sessionCache = IsolatedThumbnailCache(
      isVaultLocked = { KeyCachingService.isLocked() },
      currentLockGeneration = { KeyCachingService.getLockGeneration() }
    )

    private val poolLock = Any()
    @Volatile private var workerPool: IsolatedWorkerPool<IIsolatedThumbnailDecoder>? = null
    @Volatile private var appForeground = true

    private val decodeExecutor = concurrentExecutor("thumbnail-decode", maxConcurrentWorkers * 2)
    private val inputExecutor = concurrentExecutor("thumbnail-input", maxConcurrentWorkers)
    private val readerExecutor = concurrentExecutor("thumbnail-pixels", maxConcurrentWorkers)

    private fun concurrentExecutor(name: String, threads: Int) = ThreadPoolExecutor(
      threads,
      threads,
      15L,
      TimeUnit.SECONDS,
      LinkedBlockingQueue(),
      { task -> Thread(task, name).apply { isDaemon = true } }
    ).apply {
      allowCoreThreadTimeOut(true)
    }

    private fun getOrCreatePool(context: Context): IsolatedWorkerPool<IIsolatedThumbnailDecoder> {
      workerPool?.let { return it }
      return synchronized(poolLock) {
        workerPool ?: IsolatedWorkerPool(
          context = context.applicationContext,
          serviceClass = IsolatedThumbnailService::class.java,
          asInterface = { binder -> IIsolatedThumbnailDecoder.Stub.asInterface(binder) },
          isEnabled = { isEnabled() },
          isVaultLocked = { KeyCachingService.isLocked() },
          currentLockGeneration = { KeyCachingService.getLockGeneration() }
        ).also {
          it.setForeground(appForeground)
          workerPool = it
        }
      }
    }

    @JvmStatic
    fun isEnabled(): Boolean = CollieFlags.isolatedImageThumbnails && SignalStore.settings.isolateMediaDecodingEnabled

    @JvmStatic
    fun onPreferenceChanged(context: Context, enabled: Boolean) {
      if (enabled && isEnabled()) {
        prewarm(context)
      } else {
        sessionCache.invalidateAll()
        workerPool?.discardSpare()
      }
    }

    @JvmStatic
    fun prewarm(context: Context) {
      if (!isEnabled() || KeyCachingService.isLocked() || !appForeground) return
      getOrCreatePool(context).prewarm()
    }

    @JvmStatic
    fun onVaultLocked() {
      sessionCache.invalidateAll()
      registry.revokeAll()
      workerPool?.revokeAll()
    }

    @JvmStatic
    fun onAppBackgrounded() {
      synchronized(poolLock) {
        appForeground = false
        workerPool?.setForeground(false)
      }
    }

    @JvmStatic
    fun onAppForegrounded() {
      synchronized(poolLock) {
        appForeground = true
        workerPool?.setForeground(true)
      }
    }

    @JvmStatic
    fun onTrimMemory() {
      sessionCache.invalidateAll()
      workerPool?.discardSpare()
    }

    @JvmStatic
    fun invalidateCache() {
      sessionCache.invalidateAll()
    }
  }

  fun submitAsync(task: Runnable): Future<*> = decodeExecutor.submit(task)

  private data class DecodedFrame(
    val width: Int,
    val height: Int,
    val pixels: IntArray
  )

  @Throws(IOException::class)
  fun decode(
    model: IsolatedThumbnailModel,
    isCancelled: () -> Boolean,
    registerCancelHook: ((() -> Unit) -> Unit)? = null
  ): Bitmap {
    if (!isEnabled()) {
      throw IOException("Isolated media decoding is disabled")
    }
    if (isCancelled() || KeyCachingService.isLocked() || model.lockGeneration != KeyCachingService.getLockGeneration()) {
      throw IOException("Thumbnail request rejected: vault locked or cancelled")
    }

    val uri = model.source.uri
    if (!PartAuthority.isLocalUri(uri)) {
      throw IOException("Isolated thumbnail accepts local attachment content only")
    }

    val cacheKey = resolveCacheKey(model)
    return decodeInternal(
      streamProvider = { openAttachmentStream(uri) },
      maxWidth = model.maxWidth,
      maxHeight = model.maxHeight,
      expectedMimeType = model.source.contentType,
      lockGeneration = model.lockGeneration,
      cacheKey = cacheKey,
      revalidateCacheKey = if (cacheKey != null) ({ resolveCacheKey(model) }) else null,
      isCancelled = isCancelled,
      registerCancelHook = registerCancelHook
    )
  }

  /**
   * Decodes any host-opened image [InputStream] (avatars, link previews, stickers, media views)
   * through a single-use isolated worker without host-side image parsing.
   */
  @Throws(IOException::class)
  fun decodeStream(
    streamProvider: () -> InputStream,
    requestedWidth: Int,
    requestedHeight: Int,
    expectedMimeType: String? = null,
    lockGeneration: Long = KeyCachingService.getLockGeneration(),
    isCancelled: () -> Boolean = { false },
    registerCancelHook: ((() -> Unit) -> Unit)? = null
  ): Bitmap {
    if (!isEnabled()) {
      throw IOException("Isolated media decoding is disabled")
    }
    val clampedWidth = if (requestedWidth in 1..ThumbnailPixelContract.MAX_TARGET_DIMENSION) {
      requestedWidth
    } else {
      ThumbnailPixelContract.MAX_TARGET_DIMENSION
    }
    val clampedHeight = if (requestedHeight in 1..ThumbnailPixelContract.MAX_TARGET_DIMENSION) {
      requestedHeight
    } else {
      ThumbnailPixelContract.MAX_TARGET_DIMENSION
    }
    return decodeInternal(
      streamProvider = streamProvider,
      maxWidth = clampedWidth,
      maxHeight = clampedHeight,
      expectedMimeType = expectedMimeType,
      lockGeneration = lockGeneration,
      cacheKey = null,
      isCancelled = isCancelled,
      registerCancelHook = registerCancelHook
    )
  }

  @Throws(IOException::class)
  private fun decodeInternal(
    streamProvider: () -> InputStream,
    maxWidth: Int,
    maxHeight: Int,
    expectedMimeType: String?,
    lockGeneration: Long,
    cacheKey: IsolatedThumbnailCache.CacheKey?,
    revalidateCacheKey: (() -> IsolatedThumbnailCache.CacheKey?)? = null,
    isCancelled: () -> Boolean,
    registerCancelHook: ((() -> Unit) -> Unit)?
  ): Bitmap {
    if (isCancelled() || KeyCachingService.isLocked() || lockGeneration != KeyCachingService.getLockGeneration()) {
      throw IOException("Thumbnail request rejected: vault locked or cancelled")
    }

    val cacheEpoch = sessionCache.currentEpoch()

    if (cacheKey != null) {
      if (sessionCache.isTerminalFailure(cacheKey)) {
        throw ThumbnailPipeProtocol.TerminalDecodeRejectionException("Isolated thumbnail previously rejected")
      }
      val cached = sessionCache.get(cacheKey)
      if (cached != null) {
        if (isCancelled() || KeyCachingService.isLocked() || lockGeneration != KeyCachingService.getLockGeneration()) {
          cached.pixels.fill(0)
          throw IOException("Thumbnail request cancelled during cache lookup")
        }
        return createBitmapFromPixels(cached.width, cached.height, cached.pixels)
      }
    }

    var handle: IsolatedRequestRegistry.RequestHandle? = null
    var pool: IsolatedWorkerPool<IIsolatedThumbnailDecoder>? = null
    var lease: IsolatedWorkerPool.WorkerLease<IIsolatedThumbnailDecoder>? = null
    var inputPipe: Array<ParcelFileDescriptor>? = null
    var outputPipe: Array<ParcelFileDescriptor>? = null
    val inputStreamRef = AtomicReference<InputStream?>()
    val inputFailure = AtomicReference<Throwable?>()
    var inputFuture: Future<*>? = null
    var readFuture: Future<DecodedFrame>? = null

    try {
      val registered = registry.register(lockGeneration, isCancelled)
      handle = registered
      registerCancelHook?.invoke { registered.cancel() }
      val workerPool = getOrCreatePool(context)
      pool = workerPool

      val slotDeadline = SystemClock.elapsedRealtime() + SLOT_WAIT_TIMEOUT_MS
      registry.acquireSlot(registered, slotDeadline)

      if (registered.isCancelled()) {
        throw IOException("Thumbnail request cancelled")
      }

      val inPipe = ParcelFileDescriptor.createPipe()
      inputPipe = inPipe
      val outPipe = ParcelFileDescriptor.createPipe()
      outputPipe = outPipe

      registered.addCancelHook {
        runCatching { inputStreamRef.getAndSet(null)?.close() }
        runCatching { inPipe[0].close() }
        runCatching { inPipe[1].close() }
        runCatching { outPipe[0].close() }
        runCatching { outPipe[1].close() }
      }

      val bindDeadline = SystemClock.elapsedRealtime() + BIND_TIMEOUT_MS
      lease = workerPool.acquire(registered, bindDeadline)

      val decodeDeadline = SystemClock.elapsedRealtime() + DECODE_TIMEOUT_MS

      inputFuture = inputExecutor.submit {
        try {
          if (registered.isCancelled()) throw IOException("Thumbnail request cancelled")
          val stream = streamProvider()
          inputStreamRef.set(stream)
          if (registered.isCancelled()) {
            stream.close()
            throw IOException("Thumbnail request cancelled")
          }
          stream.use { src ->
            ParcelFileDescriptor.AutoCloseOutputStream(inPipe[1]).use { dst ->
              val buffer = ByteArray(16 * 1024)
              try {
                var total = 0L
                while (true) {
                  if (registered.isCancelled()) throw IOException("Thumbnail request cancelled")
                  val count = src.read(buffer)
                  if (count < 0) break
                  total += count
                  if (total > MAX_INPUT_BYTES) {
                    throw ThumbnailPipeProtocol.TerminalDecodeRejectionException("Thumbnail input exceeds byte limit")
                  }
                  dst.write(buffer, 0, count)
                }
                dst.flush()
              } finally {
                buffer.fill(0)
              }
            }
          }
        } catch (t: Throwable) {
          inputFailure.compareAndSet(null, t)
          registered.cancel()
          throw t
        } finally {
          runCatching { inputStreamRef.getAndSet(null)?.close() }
          runCatching { inPipe[1].close() }
        }
      }

      try {
        lease.serviceOrThrow().decode(
          inPipe[0],
          outPipe[1],
          maxWidth,
          maxHeight,
          expectedMimeType
        )
      } catch (e: Exception) {
        throw IOException("Failed to dispatch isolated thumbnail decode", e)
      } finally {
        // Close host's copies of worker-side endpoints so EOF propagates cleanly.
        runCatching { inPipe[0].close() }
        runCatching { outPipe[1].close() }
      }

      readFuture = readerExecutor.submit<DecodedFrame> {
        readValidatedFrame(outPipe[0], expectedMimeType, maxWidth, maxHeight, registered)
      }

      val remainingReadMs = decodeDeadline - SystemClock.elapsedRealtime()
      if (remainingReadMs <= 0L) {
        throw IOException("Isolated thumbnail decode timed out")
      }

      val frame = try {
        readFuture.get(remainingReadMs, TimeUnit.MILLISECONDS)
      } catch (e: TimeoutException) {
        registered.cancel()
        throw IOException("Isolated thumbnail decode timed out", e)
      } catch (e: InterruptedException) {
        registered.cancel()
        Thread.currentThread().interrupt()
        throw IOException("Isolated thumbnail decode interrupted", e)
      } catch (e: ExecutionException) {
        val cause = inputFailure.get() ?: e.cause ?: e
        if (cause is ThumbnailPipeProtocol.TerminalDecodeRejectionException && cacheKey != null) {
          sessionCache.recordTerminalFailure(cacheKey, cacheEpoch)
        }
        if (cause is IOException) throw cause
        throw IOException("Isolated thumbnail decode failed", cause)
      }

      try {
        val remainingInputMs = (decodeDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        inputFuture.get(remainingInputMs, TimeUnit.MILLISECONDS)
      } catch (e: TimeoutException) {
        frame.pixels.fill(0)
        throw IOException("Timed out finishing thumbnail input stream", e)
      } catch (e: InterruptedException) {
        frame.pixels.fill(0)
        Thread.currentThread().interrupt()
        throw IOException("Interrupted finishing thumbnail input stream", e)
      } catch (e: ExecutionException) {
        frame.pixels.fill(0)
        val cause = e.cause ?: e
        if (cause is ThumbnailPipeProtocol.TerminalDecodeRejectionException && cacheKey != null) {
          sessionCache.recordTerminalFailure(cacheKey, cacheEpoch)
        }
        if (cause is IOException) throw cause
        throw IOException("Unable to supply thumbnail bytes", cause)
      }

      if (registered.isCancelled() || KeyCachingService.isLocked() || lockGeneration != KeyCachingService.getLockGeneration()) {
        frame.pixels.fill(0)
        throw IOException("Vault locked or request cancelled before delivery")
      }

      if (cacheKey != null) {
        if (revalidateCacheKey != null && revalidateCacheKey() != cacheKey) {
          frame.pixels.fill(0)
          throw IOException("Attachment changed or deleted during thumbnail decode")
        }
        sessionCache.put(cacheKey, frame.width, frame.height, frame.pixels, cacheEpoch)
      }

      return createBitmapFromPixels(frame.width, frame.height, frame.pixels)
    } finally {
      handle?.cancel()
      runCatching { inputFuture?.cancel(true) }
      runCatching { readFuture?.cancel(true) }
      runCatching { inputStreamRef.getAndSet(null)?.close() }
      runCatching { inputPipe?.get(0)?.close() }
      runCatching { inputPipe?.get(1)?.close() }
      runCatching { outputPipe?.get(0)?.close() }
      runCatching { outputPipe?.get(1)?.close() }
      val activePool = pool
      if (lease != null && activePool != null) {
        activePool.retireLease(lease)
      }
      handle?.close()
    }
  }

  private fun resolveCacheKey(model: IsolatedThumbnailModel): IsolatedThumbnailCache.CacheKey? {
    if (!model.allowCache) return null
    val contentType = model.source.contentType ?: return null
    val uri = model.source.uri
    val segments = uri.pathSegments
    if (uri.scheme != "content" || uri.authority != PartAuthorityUris.authority || segments.size != 2) {
      // Never cache single-use blobs or non-attachment URIs.
      return null
    }
    val attachmentId = PartUriParser(uri).partId
    val info = SignalDatabase.attachments.getDataFileInfo(attachmentId) ?: return null
    val revision = when (segments[0]) {
      PartAuthorityUris.PATH_PART -> "part:${info.file.absolutePath}:${info.length}:${info.hashEnd ?: info.hashStart ?: ""}"
      PartAuthorityUris.PATH_THUMBNAIL -> {
        val thumbFile = info.thumbnailFile ?: return null
        "thumb:$thumbFile:${info.length}"
      }
      else -> return null
    }
    return IsolatedThumbnailCache.CacheKey(
      lockGeneration = model.lockGeneration,
      uri = uri.toString(),
      thumbnailTimeUs = model.source.thumbnailTimeUs,
      contentType = contentType,
      contentRevision = revision,
      maxWidth = model.maxWidth,
      maxHeight = model.maxHeight
    )
  }

  private fun openAttachmentStream(uri: Uri): InputStream {
    val segments = uri.pathSegments
    if (uri.scheme == "content" && uri.authority == PartAuthorityUris.authority && segments.size == 2) {
      val attachmentId = PartUriParser(uri).partId
      return when (segments[0]) {
        PartAuthorityUris.PATH_PART -> SignalDatabase.attachments.getAttachmentStream(attachmentId, 0)
        PartAuthorityUris.PATH_THUMBNAIL -> SignalDatabase.attachments.getAttachmentThumbnailStream(attachmentId, 0)
        else -> throw IOException("Unsupported attachment URI")
      }
    }

    val blobs = AppDependencies.blobs
    if (blobs.isAuthority(uri)) return blobs.getStream(context, uri)

    throw IOException("Unsupported local attachment URI")
  }

  private fun readValidatedFrame(
    outputReadEnd: ParcelFileDescriptor,
    expectedMimeType: String?,
    maxWidth: Int,
    maxHeight: Int,
    handle: IsolatedRequestRegistry.RequestHandle
  ): DecodedFrame {
    val buffered = BufferedInputStream(ParcelFileDescriptor.AutoCloseInputStream(outputReadEnd), 32 * 1024)
    buffered.use { stream ->
      val header = ThumbnailPipeProtocol.readValidatedHeader(
        input = stream,
        expectedMimeType = expectedMimeType,
        requestedWidth = maxWidth,
        requestedHeight = maxHeight
      )
      val data = DataInputStream(stream)
      val pixels = IntArray(Math.multiplyExact(header.width, header.height))
      val rowBytes = ByteArray(header.rowBytes)
      try {
        var pixelOffset = 0
        for (y in 0 until header.height) {
          if (handle.isCancelled() || Thread.currentThread().isInterrupted) {
            throw IOException("Thumbnail request cancelled")
          }
          data.readFully(rowBytes)
          var src = 0
          for (x in 0 until header.width) {
            pixels[pixelOffset++] = ((rowBytes[src].toInt() and 0xff) shl 24) or
              ((rowBytes[src + 1].toInt() and 0xff) shl 16) or
              ((rowBytes[src + 2].toInt() and 0xff) shl 8) or
              (rowBytes[src + 3].toInt() and 0xff)
            src += 4
          }
        }
        if (stream.read() != -1) {
          throw IOException("Isolated thumbnail worker returned extra pixel data")
        }
        return DecodedFrame(header.width, header.height, pixels)
      } catch (t: Throwable) {
        pixels.fill(0)
        throw t
      } finally {
        rowBytes.fill(0)
      }
    }
  }

  private fun createBitmapFromPixels(width: Int, height: Int, pixels: IntArray): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
      bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
      return bitmap
    } catch (e: Exception) {
      bitmap.recycle()
      throw e
    } finally {
      pixels.fill(0)
    }
  }
}
