/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.exifinterface.media.ExifInterface
import org.signal.core.util.bitmaps.ImageSizeLimit
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Single-use isolated decoder service for one bounded JPEG/PNG thumbnail request.
 *
 * Runs with `android:isolatedProcess="true"` and `android:useAppZygote="true"`.
 * Enforces caller UID identity, single-request consumption, header/working-memory
 * bounds, and immediate process termination after completing or rejecting the request.
 */
class IsolatedThumbnailService : Service() {
  companion object {
    private const val MAX_INPUT_BYTES = 12 * 1024 * 1024
    private const val MAX_SOURCE_PIXELS = 100_000_000L
    private const val MAX_OUTPUT_PIXELS = ThumbnailPixelContract.MAX_OUTPUT_PIXELS
    private const val MAX_TARGET_DIMENSION = ThumbnailPixelContract.MAX_TARGET_DIMENSION
  }

  private val consumed = AtomicBoolean(false)

  private val binder = object : IIsolatedThumbnailDecoder.Stub() {
    override fun decode(
      input: ParcelFileDescriptor?,
      output: ParcelFileDescriptor?,
      maxWidth: Int,
      maxHeight: Int,
      advertisedContentType: String?
    ) {
      try {
        if (Binder.getCallingUid() != applicationInfo.uid) {
          throw SecurityException("Only the owning application may request a thumbnail")
        }
        if (!consumed.compareAndSet(false, true)) {
          throw IllegalStateException("Isolated thumbnail worker is single-use")
        }
        val safeInput = input ?: throw IllegalArgumentException("Missing input descriptor")
        val safeOutput = output ?: throw IllegalArgumentException("Missing output descriptor")
        decodeAndWrite(safeInput, safeOutput, maxWidth, maxHeight, advertisedContentType)
      } catch (e: Throwable) {
        val terminalRejection = e is IllegalArgumentException
        if (output != null) {
          runCatching {
            ParcelFileDescriptor.AutoCloseOutputStream(output).use { out ->
              ThumbnailPipeProtocol.writeError(out, terminalRejection = terminalRejection)
            }
          }
        }
      } finally {
        runCatching { input?.close() }
        runCatching { output?.close() }
        Process.killProcess(Process.myPid())
      }
    }
  }

  override fun onBind(intent: Intent?) = binder

  override fun onUnbind(intent: Intent?): Boolean {
    Process.killProcess(Process.myPid())
    return false
  }

  private fun decodeAndWrite(
    input: ParcelFileDescriptor,
    output: ParcelFileDescriptor,
    maxWidth: Int,
    maxHeight: Int,
    advertisedContentType: String?
  ) {
    require(maxWidth in 1..MAX_TARGET_DIMENSION && maxHeight in 1..MAX_TARGET_DIMENSION) {
      "Invalid thumbnail target"
    }

    val encoded = readBounded(input)
    var decoded: Bitmap? = null
    var resultBitmap: Bitmap? = null
    try {
      val detectedMime = ThumbnailEncodingContract.detectMimeType(encoded)
        ?: throw IllegalArgumentException("Unsupported image signature")
      if (advertisedContentType != null) {
        val expectedMime = ThumbnailEncodingContract.normalizeMimeType(advertisedContentType)
          ?: throw IllegalArgumentException("Unsupported advertised content type")
        require(detectedMime == expectedMime) { "Image type does not match metadata" }
      }
      require(ThumbnailEncodingContract.isComplete(encoded, detectedMime)) { "Truncated image content" }
      require(!ImageSizeLimit.exceedsLimit(encoded, fullResolution = false)) { "Image exceeds working memory limit" }

      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
      val actualMimeType = ThumbnailEncodingContract.normalizeMimeType(bounds.outMimeType)
      require(actualMimeType != null && actualMimeType == detectedMime) { "Unexpected decoder image type" }
      require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Invalid image dimensions" }
      require(bounds.outWidth.toLong() * bounds.outHeight.toLong() <= MAX_SOURCE_PIXELS) { "Image dimensions exceed limit" }

      val orientation = readOrientationIfPresent(encoded, actualMimeType)
      val swapsAxes = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
      val sampleSize = if (swapsAxes) {
        sampleSize(bounds.outHeight, bounds.outWidth, maxWidth, maxHeight)
      } else {
        sampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight)
      }

      val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
      decoded = BitmapFactory.decodeByteArray(encoded, 0, encoded.size, BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inPreferredColorSpace = srgb
        inScaled = false
      }) ?: throw IllegalArgumentException("Unable to decode image")

      val orientedWidth = if (swapsAxes) decoded.height else decoded.width
      val orientedHeight = if (swapsAxes) decoded.width else decoded.height

      val scale = min(1f, min(maxWidth.toFloat() / orientedWidth, maxHeight.toFloat() / orientedHeight))
      val pixelCapScale = min(1f, kotlin.math.sqrt(MAX_OUTPUT_PIXELS.toDouble() / (orientedWidth.toLong() * orientedHeight.toLong())).toFloat())
      val finalScale = min(scale, pixelCapScale)
      val outputWidth = max(1, (orientedWidth * finalScale).toInt())
      val outputHeight = max(1, (orientedHeight * finalScale).toInt())
      require(outputWidth.toLong() * outputHeight.toLong() <= MAX_OUTPUT_PIXELS) { "Thumbnail dimensions exceed limit" }

      val isIdentityOrientation = orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED
      val alreadyMatchesContract = isIdentityOrientation &&
        decoded.width == outputWidth &&
        decoded.height == outputHeight &&
        decoded.config == Bitmap.Config.ARGB_8888 &&
        decoded.colorSpace == srgb

      resultBitmap = if (alreadyMatchesContract) {
        decoded
      } else {
        val target = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888, true, srgb)
        target.setHasAlpha(decoded.hasAlpha())
        val matrix = buildTransformMatrix(decoded.width, decoded.height, outputWidth, outputHeight, orientation)
        Canvas(target).drawBitmap(decoded, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
        target
      }

      val pixelCount = Math.multiplyExact(outputWidth, outputHeight)
      val byteCount = Math.multiplyExact(pixelCount, 4)
      val rowInts = IntArray(outputWidth)
      val rowBytes = ByteArray(Math.multiplyExact(outputWidth, 4))
      try {
        BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(output), 32 * 1024).use { stream ->
          ThumbnailPipeProtocol.writeOkHeader(
            output = stream,
            width = outputWidth,
            height = outputHeight,
            rowBytes = outputWidth * 4,
            byteCount = byteCount,
            mimeType = actualMimeType
          )
          for (y in 0 until outputHeight) {
            resultBitmap.getPixels(rowInts, 0, outputWidth, 0, y, outputWidth, 1)
            var dst = 0
            for (x in 0 until outputWidth) {
              val argb = rowInts[x]
              rowBytes[dst++] = (argb ushr 24).toByte()
              rowBytes[dst++] = (argb ushr 16).toByte()
              rowBytes[dst++] = (argb ushr 8).toByte()
              rowBytes[dst++] = argb.toByte()
            }
            stream.write(rowBytes)
          }
          stream.flush()
        }
      } finally {
        rowInts.fill(0)
        rowBytes.fill(0)
      }
    } finally {
      encoded.fill(0)
      if (resultBitmap != null && resultBitmap !== decoded) {
        resultBitmap.recycle()
      }
      decoded?.recycle()
    }
  }

  private fun readOrientationIfPresent(encoded: ByteArray, mimeType: String): Int {
    if (mimeType == "image/gif" || mimeType == "image/bmp") {
      return ExifInterface.ORIENTATION_NORMAL
    }
    if (mimeType == "image/png" && !ThumbnailEncodingContract.pngHasExifChunk(encoded)) {
      return ExifInterface.ORIENTATION_NORMAL
    }
    return runCatching {
      ExifInterface(ByteArrayInputStream(encoded))
        .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
  }

  private fun readBounded(input: ParcelFileDescriptor): ByteArray {
    ParcelFileDescriptor.AutoCloseInputStream(input).use { stream ->
      val bytes = ClearableByteArrayOutputStream()
      val buffer = ByteArray(16 * 1024)
      try {
        while (true) {
          val remaining = MAX_INPUT_BYTES - bytes.size()
          val count = stream.read(buffer, 0, min(buffer.size, remaining + 1))
          if (count < 0) break
          require(bytes.size() + count <= MAX_INPUT_BYTES) { "Image input exceeds byte limit" }
          bytes.write(buffer, 0, count)
        }
        return bytes.toByteArray()
      } finally {
        bytes.clear()
        buffer.fill(0)
      }
    }
  }

  private class ClearableByteArrayOutputStream : ByteArrayOutputStream() {
    fun clear() {
      buf.fill(0)
      reset()
    }
  }

  private fun sampleSize(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Int {
    var sample = 1
    while (width / sample > maxWidth * 2 || height / sample > maxHeight * 2 ||
      (width.toLong() / sample) * (height.toLong() / sample) > MAX_OUTPUT_PIXELS * 4
    ) {
      sample = Math.multiplyExact(sample, 2)
    }
    return sample
  }

  private fun buildTransformMatrix(
    srcWidth: Int,
    srcHeight: Int,
    dstWidth: Int,
    dstHeight: Int,
    orientation: Int
  ): Matrix {
    val orientationMatrix = Matrix().apply {
      when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
          setRotate(90f)
          postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
          setRotate(270f)
          postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(270f)
      }
    }
    val mapped = RectF(0f, 0f, srcWidth.toFloat(), srcHeight.toFloat())
    orientationMatrix.mapRect(mapped)
    orientationMatrix.postTranslate(-mapped.left, -mapped.top)
    orientationMatrix.postScale(
      dstWidth.toFloat() / mapped.width(),
      dstHeight.toFloat() / mapped.height()
    )
    return orientationMatrix
  }
}
