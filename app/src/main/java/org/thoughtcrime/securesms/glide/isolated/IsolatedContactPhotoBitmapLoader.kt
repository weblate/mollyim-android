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
import org.thoughtcrime.securesms.contacts.avatars.ContactPhoto
import org.thoughtcrime.securesms.service.KeyCachingService
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference

/** Explicit Glide model for raw avatar bytes (e.g. group invite previews) decoded in the isolated worker. */
class IsolatedByteArrayImageModel(
  val bytes: ByteArray,
  val lockGeneration: Long
) {
  override fun equals(other: Any?): Boolean = other is IsolatedByteArrayImageModel &&
    lockGeneration == other.lockGeneration &&
    bytes.contentEquals(other.bytes)

  override fun hashCode(): Int = 31 * lockGeneration.hashCode() + bytes.contentHashCode()
}

class IsolatedByteArrayImageLoader(
  private val decoder: IsolatedThumbnailDecoder
) : ModelLoader<IsolatedByteArrayImageModel, Bitmap> {
  override fun handles(model: IsolatedByteArrayImageModel): Boolean = IsolatedThumbnailDecoder.isEnabled()

  override fun buildLoadData(
    model: IsolatedByteArrayImageModel,
    width: Int,
    height: Int,
    options: Options
  ): ModelLoader.LoadData<Bitmap> = ModelLoader.LoadData(ObjectKey(model), Fetcher(model, width, height, decoder))

  class Factory(context: Context) : ModelLoaderFactory<IsolatedByteArrayImageModel, Bitmap> {
    private val decoder = IsolatedThumbnailDecoder(context.applicationContext)

    override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<IsolatedByteArrayImageModel, Bitmap> =
      IsolatedByteArrayImageLoader(decoder)

    override fun teardown() = Unit
  }

  private class Fetcher(
    private val model: IsolatedByteArrayImageModel,
    private val width: Int,
    private val height: Int,
    private val decoder: IsolatedThumbnailDecoder
  ) : DataFetcher<Bitmap> {
    @Volatile private var cancelled = false
    private val activeCancelHook = AtomicReference<(() -> Unit)?>(null)
    private val activeTask = AtomicReference<Future<*>?>(null)

    override fun getDataClass(): Class<Bitmap> = Bitmap::class.java
    override fun getDataSource(): DataSource = DataSource.LOCAL

    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Bitmap>) {
      if (cancelled || vaultChanged()) {
        if (!cancelled) callback.onLoadFailed(IOException("Vault locked before avatar decode"))
        return
      }
      try {
        val future = decoder.submitAsync {
          try {
            val bitmap = decoder.decodeStream(
              streamProvider = { ByteArrayInputStream(model.bytes) },
              requestedWidth = width,
              requestedHeight = height,
              expectedMimeType = null,
              lockGeneration = model.lockGeneration,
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
                callback.onLoadFailed(IOException("Vault locked during avatar decode"))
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

/**
 * Routes contact and group avatar decoding through the isolated media worker when
 * "Isolate media decoding" is enabled in Collie Hardening settings.
 */
class IsolatedContactPhotoBitmapLoader(
  private val context: Context,
  private val decoder: IsolatedThumbnailDecoder
) : ModelLoader<ContactPhoto, Bitmap> {

  override fun handles(model: ContactPhoto): Boolean = IsolatedThumbnailDecoder.isEnabled()

  override fun buildLoadData(
    model: ContactPhoto,
    width: Int,
    height: Int,
    options: Options
  ): ModelLoader.LoadData<Bitmap> {
    val lockGeneration = KeyCachingService.getLockGeneration()
    return ModelLoader.LoadData(model, Fetcher(context, model, width, height, lockGeneration, decoder))
  }

  class Factory(context: Context) : ModelLoaderFactory<ContactPhoto, Bitmap> {
    private val appContext = context.applicationContext
    private val decoder = IsolatedThumbnailDecoder(appContext)

    override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<ContactPhoto, Bitmap> =
      IsolatedContactPhotoBitmapLoader(appContext, decoder)

    override fun teardown() = Unit
  }

  private class Fetcher(
    private val context: Context,
    private val contactPhoto: ContactPhoto,
    private val width: Int,
    private val height: Int,
    private val lockGeneration: Long,
    private val decoder: IsolatedThumbnailDecoder
  ) : DataFetcher<Bitmap> {
    @Volatile private var cancelled = false
    private val activeCancelHook = AtomicReference<(() -> Unit)?>(null)
    private val activeTask = AtomicReference<Future<*>?>(null)

    override fun getDataClass(): Class<Bitmap> = Bitmap::class.java
    override fun getDataSource(): DataSource = DataSource.LOCAL

    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Bitmap>) {
      if (cancelled || vaultChanged()) {
        if (!cancelled) callback.onLoadFailed(IOException("Vault locked before avatar decode"))
        return
      }
      try {
        val future = decoder.submitAsync {
          try {
            val bitmap = decoder.decodeStream(
              streamProvider = { contactPhoto.openInputStream(context) },
              requestedWidth = width,
              requestedHeight = height,
              expectedMimeType = null,
              lockGeneration = lockGeneration,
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
                callback.onLoadFailed(IOException("Vault locked during avatar decode"))
              }
              else -> callback.onDataReady(bitmap)
            }
          } catch (e: FileNotFoundException) {
            if (!cancelled) callback.onDataReady(null)
          } catch (e: IOException) {
            if (!cancelled) {
              if (e.cause is FileNotFoundException) {
                callback.onDataReady(null)
              } else {
                callback.onLoadFailed(e)
              }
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

    private fun vaultChanged(): Boolean = KeyCachingService.isLocked() || lockGeneration != KeyCachingService.getLockGeneration()

    override fun cancel() {
      cancelled = true
      activeTask.getAndSet(null)?.cancel(true)
      activeCancelHook.getAndSet(null)?.let { hook -> runCatching(hook) }
    }

    override fun cleanup() = Unit
  }
}
