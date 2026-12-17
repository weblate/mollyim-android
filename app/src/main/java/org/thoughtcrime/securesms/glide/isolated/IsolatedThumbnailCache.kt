/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated

/**
 * Small, host-owned, byte-bounded session cache of validated raw ARGB pixels.
 *
 * Kept separate from Glide's memory cache so vault-lock invalidation is explicit and
 * Glide's active-resource release path cannot re-insert stale entries after lock.
 */
internal class IsolatedThumbnailCache(
  private val maxBytes: Int = DEFAULT_MAX_BYTES,
  private val isVaultLocked: () -> Boolean,
  private val currentLockGeneration: () -> Long
) {
  companion object {
    const val DEFAULT_MAX_BYTES = 8 * 1024 * 1024
  }

  data class CacheKey(
    val lockGeneration: Long,
    val uri: String,
    val thumbnailTimeUs: Long,
    val contentType: String,
    val contentRevision: String,
    val maxWidth: Int,
    val maxHeight: Int
  )

  class CopiedFrame(
    val width: Int,
    val height: Int,
    val pixels: IntArray
  )

  private class Entry(
    val width: Int,
    val height: Int,
    private val pixels: IntArray
  ) {
    val byteCount: Int get() = pixels.size * 4

    fun copyPixels(): IntArray = pixels.clone()

    fun clear() {
      pixels.fill(0)
    }
  }

  private val lock = Any()
  private val entries = LinkedHashMap<CacheKey, Entry>(32, 0.75f, true)
  private val terminalFailures = LinkedHashMap<CacheKey, Boolean>(32, 0.75f, true)
  private var currentBytes = 0
  private var cacheEpoch = 0L

  fun currentEpoch(): Long = synchronized(lock) { cacheEpoch }

  fun get(key: CacheKey): CopiedFrame? {
    synchronized(lock) {
      if (isVaultLocked() || key.lockGeneration != currentLockGeneration()) {
        clearLocked()
        return null
      }
      val entry = entries[key] ?: return null
      return CopiedFrame(entry.width, entry.height, entry.copyPixels())
    }
  }

  fun isTerminalFailure(key: CacheKey): Boolean {
    synchronized(lock) {
      if (isVaultLocked() || key.lockGeneration != currentLockGeneration()) {
        clearLocked()
        return false
      }
      return terminalFailures[key] == true
    }
  }

  fun recordTerminalFailure(key: CacheKey, expectedEpoch: Long? = null) {
    synchronized(lock) {
      if (isVaultLocked() || key.lockGeneration != currentLockGeneration()) {
        clearLocked()
        return
      }
      if (expectedEpoch != null && expectedEpoch != cacheEpoch) {
        return
      }
      terminalFailures[key] = true
      while (terminalFailures.size > 128) {
        val oldest = terminalFailures.entries.iterator().next().key
        terminalFailures.remove(oldest)
      }
    }
  }

  fun put(key: CacheKey, width: Int, height: Int, pixels: IntArray, expectedEpoch: Long? = null) {
    val sizeBytes = pixels.size * 4
    if (sizeBytes <= 0 || sizeBytes > maxBytes) return
    val entry = Entry(width, height, pixels.clone())
    synchronized(lock) {
      if (isVaultLocked() || key.lockGeneration != currentLockGeneration()) {
        entry.clear()
        clearLocked()
        return
      }
      if (expectedEpoch != null && expectedEpoch != cacheEpoch) {
        entry.clear()
        return
      }
      terminalFailures.remove(key)
      val previous = entries.put(key, entry)
      if (previous != null) {
        currentBytes -= previous.byteCount
        previous.clear()
      }
      currentBytes += entry.byteCount
      trimLocked()
    }
  }

  fun invalidateAll() {
    synchronized(lock) {
      clearLocked()
    }
  }

  fun sizeBytes(): Int = synchronized(lock) { currentBytes }

  private fun trimLocked() {
    val iterator = entries.entries.iterator()
    while (currentBytes > maxBytes && iterator.hasNext()) {
      val evicted = iterator.next().value
      iterator.remove()
      currentBytes -= evicted.byteCount
      evicted.clear()
    }
  }

  private fun clearLocked() {
    cacheEpoch++
    for (entry in entries.values) {
      entry.clear()
    }
    entries.clear()
    terminalFailures.clear()
    currentBytes = 0
  }
}
