/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated

import android.content.Context
import android.graphics.Bitmap
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.data.DataFetcher
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey
import org.signal.glide.decryptableuri.DecryptableUri
import org.thoughtcrime.securesms.service.KeyCachingService
import java.io.IOException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference

/** Explicit request type for JPEG and PNG conversation thumbnails routed through the isolated decoder. */
data class IsolatedThumbnailModel(
  val source: DecryptableUri,
  val maxWidth: Int,
  val maxHeight: Int,
  val lockGeneration: Long,
  val allowCache: Boolean = true
) {
  override fun equals(other: Any?): Boolean = other is IsolatedThumbnailModel &&
    source.uri == other.source.uri &&
    source.thumbnailTimeUs == other.source.thumbnailTimeUs &&
    source.contentType == other.source.contentType &&
    maxWidth == other.maxWidth &&
    maxHeight == other.maxHeight &&
    lockGeneration == other.lockGeneration &&
    allowCache == other.allowCache

  override fun hashCode(): Int = listOf(
    source.uri,
    source.thumbnailTimeUs,
    source.contentType,
    maxWidth,
    maxHeight,
    lockGeneration,
    allowCache
  ).hashCode()
}

class IsolatedThumbnailModelLoader(
  private val decoder: IsolatedThumbnailDecoder
) : ModelLoader<IsolatedThumbnailModel, Bitmap> {
  override fun handles(model: IsolatedThumbnailModel): Boolean = true

  override fun buildLoadData(
    model: IsolatedThumbnailModel,
    width: Int,
    height: Int,
    options: Options
  ): ModelLoader.LoadData<Bitmap> = ModelLoader.LoadData(ObjectKey(model), Fetcher(model, decoder))

  class Factory(context: Context) : ModelLoaderFactory<IsolatedThumbnailModel, Bitmap> {
    private val decoder = IsolatedThumbnailDecoder(context.applicationContext)

    override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<IsolatedThumbnailModel, Bitmap> =
      IsolatedThumbnailModelLoader(decoder)

    override fun teardown() = Unit
  }

  private class Fetcher(
    private val model: IsolatedThumbnailModel,
    private val decoder: IsolatedThumbnailDecoder
  ) : DataFetcher<Bitmap> {
    @Volatile private var cancelled = false
    private val activeCancelHook = AtomicReference<(() -> Unit)?>(null)
    private val activeTask = AtomicReference<Future<*>?>(null)

    override fun getDataClass(): Class<Bitmap> = Bitmap::class.java
    override fun getDataSource(): DataSource = DataSource.LOCAL

    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Bitmap>) {
      if (cancelled || vaultChanged()) {
        if (!cancelled) callback.onLoadFailed(IOException("Vault locked before thumbnail decode"))
        return
      }
      try {
        val future = decoder.submitAsync {
          try {
            val bitmap = decoder.decode(
              model = model,
              isCancelled = { cancelled || vaultChanged() },
              registerCancelHook = { hook ->
                activeCancelHook.set(hook)
                if (cancelled || vaultChanged()) {
                  activeCancelHook.getAndSet(null)?.invoke()
                }
              }
            )
            when {
              cancelled -> bitmap.recycle()
              vaultChanged() -> {
                bitmap.recycle()
                callback.onLoadFailed(IOException("Vault locked during thumbnail decode"))
              }
              else -> callback.onDataReady(bitmap)
            }
          } catch (e: Exception) {
            if (!cancelled) callback.onLoadFailed(e)
          } finally {
            activeCancelHook.set(null)
            activeTask.set(null)
          }
        }
        activeTask.set(future)
        if (cancelled) {
          future.cancel(true)
        }
      } catch (e: Exception) {
        if (!cancelled) callback.onLoadFailed(e)
      }
    }

    private fun vaultChanged(): Boolean = KeyCachingService.isLocked() || model.lockGeneration != KeyCachingService.getLockGeneration()

    override fun cancel() {
      cancelled = true
      activeTask.getAndSet(null)?.cancel(true)
      activeCancelHook.getAndSet(null)?.let { hook -> runCatching(hook) }
    }

    override fun cleanup() = Unit
  }
}
