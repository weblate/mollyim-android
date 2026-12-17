/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class IsolatedThumbnailCacheTest {
  @Test
  fun servesClonedPixelsAndInvalidatesOnLockOrGenerationChange() {
    var locked = false
    var generation = 1L
    val cache = IsolatedThumbnailCache(
      maxBytes = 1024,
      isVaultLocked = { locked },
      currentLockGeneration = { generation }
    )

    val key = IsolatedThumbnailCache.CacheKey(
      lockGeneration = 1L,
      uri = "content://org.thoughtcrime.securesms/part/1",
      thumbnailTimeUs = 0L,
      contentType = "image/png",
      contentRevision = "part:/data/1:100:abc",
      maxWidth = 64,
      maxHeight = 64
    )
    val pixels = intArrayOf(0x11223344, 0x55667788, 0x01020304, 0x05060708)
    cache.put(key, 2, 2, pixels)

    val hit = cache.get(key)
    assertNotNull(hit)
    val copy = hit!!.pixels
    assertArrayEquals(pixels, copy)

    // Mutating caller copy does not mutate cache contents.
    copy.fill(0)
    assertArrayEquals(pixels, cache.get(key)!!.pixels)

    // Negative cache remembers terminal rejections for the current generation/revision and clears on generation bump.
    val badKey = key.copy(uri = "content://org.thoughtcrime.securesms/part/999")
    assertEquals(false, cache.isTerminalFailure(badKey))
    cache.recordTerminalFailure(badKey)
    assertEquals(true, cache.isTerminalFailure(badKey))

    // Revision change (attachment replacement under same URI) misses.
    val replacedKey = key.copy(contentRevision = "part:/data/2:100:def")
    assertNull(cache.get(replacedKey))

    // Generation bump invalidates and clears both positive and negative caches.
    generation = 2L
    assertNull(cache.get(key))
    assertEquals(false, cache.isTerminalFailure(badKey))
    assertEquals(0, cache.sizeBytes())

    // Putting while locked is rejected.
    locked = true
    val gen2Key = key.copy(lockGeneration = 2L)
    cache.put(gen2Key, 2, 2, pixels)
    assertEquals(0, cache.sizeBytes())
  }

  @Test
  fun enforcesByteBudgetWithLruEviction() {
    val cache = IsolatedThumbnailCache(
      maxBytes = 32,
      isVaultLocked = { false },
      currentLockGeneration = { 1L }
    )

    val k1 = IsolatedThumbnailCache.CacheKey(1L, "u1", 0L, "image/png", "r1", 2, 2)
    val k2 = IsolatedThumbnailCache.CacheKey(1L, "u2", 0L, "image/png", "r2", 2, 2)
    val k3 = IsolatedThumbnailCache.CacheKey(1L, "u3", 0L, "image/png", "r3", 2, 2)

    cache.put(k1, 2, 2, IntArray(4) { 1 }) // 16 bytes
    cache.put(k2, 2, 2, IntArray(4) { 2 }) // 32 bytes total
    assertNotNull(cache.get(k1)) // Refresh k1 as MRU

    cache.put(k3, 2, 2, IntArray(4) { 3 }) // Evicts k2
    assertNotNull(cache.get(k1))
    assertNull(cache.get(k2))
    assertNotNull(cache.get(k3))
    assertEquals(32, cache.sizeBytes())
  }

  @Test
  fun dropsStaleEpochWritesAfterInvalidateAll() {
    val cache = IsolatedThumbnailCache(
      maxBytes = 1024,
      isVaultLocked = { false },
      currentLockGeneration = { 1L }
    )

    val k1 = IsolatedThumbnailCache.CacheKey(1L, "u1", 0L, "image/png", "r1", 2, 2)
    val k2 = IsolatedThumbnailCache.CacheKey(1L, "u2", 0L, "image/png", "r2", 2, 2)
    val staleEpoch = cache.currentEpoch()

    cache.invalidateAll()

    cache.put(k1, 2, 2, IntArray(4) { 9 }, expectedEpoch = staleEpoch)
    cache.recordTerminalFailure(k2, expectedEpoch = staleEpoch)
    assertNull(cache.get(k1))
    assertEquals(false, cache.isTerminalFailure(k2))
    assertEquals(0, cache.sizeBytes())

    val freshEpoch = cache.currentEpoch()
    cache.put(k1, 2, 2, IntArray(4) { 7 }, expectedEpoch = freshEpoch)
    assertNotNull(cache.get(k1))
  }
}
