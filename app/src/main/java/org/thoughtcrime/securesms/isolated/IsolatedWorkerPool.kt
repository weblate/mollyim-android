/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.isolated

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-use isolated service pool with API 29+ pre-warming via [Context.bindIsolatedService].
 *
 * Security invariants:
 * - Every worker instance is strictly single-use: once claimed by a request (regardless of
 *   success, failure, cancellation, or timeout), it is permanently retired and never reused.
 * - At most one unused spare is pre-warmed while the vault is unlocked; no attachment bytes
 *   are sent until a worker is exclusively assigned to a valid unlocked request.
 * - Vault lock, backgrounding, or memory trim immediately unbinds and discards all spares
 *   and active leases.
 * - On API 27-28 (without bindIsolatedService), waits for prior Binder death before rebinding.
 */
class IsolatedWorkerPool<T : Any>(
  context: Context,
  private val serviceClass: Class<*>,
  private val asInterface: (IBinder) -> T,
  private val isEnabled: () -> Boolean,
  private val isVaultLocked: () -> Boolean,
  private val currentLockGeneration: () -> Long,
  private val bindExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "isolated-worker-bind").apply { isDaemon = true }
  }
) {
  private val appContext: Context = context.applicationContext
  private val poolLock = Any()
  private val instanceCounter = AtomicLong(1L)

  private var spare: WorkerLease<T>? = null
  private val activeLeases = HashSet<WorkerLease<T>>()
  private var lastLegacyLease: WorkerLease<T>? = null
  private var foregroundAllowed: Boolean = true
  private var spareEpoch: Long = 0L

  fun setForeground(foreground: Boolean) {
    val oldSpare = synchronized(poolLock) {
      foregroundAllowed = foreground
      if (!foreground) {
        spareEpoch++
        val s = spare
        spare = null
        s
      } else {
        null
      }
    }
    oldSpare?.retire()
  }

  /**
   * Asynchronously pre-warms at most one unused isolated worker on API 29+ while unlocked and foregrounded.
   */
  fun prewarm() {
    if (Build.VERSION.SDK_INT < 29) return
    if (!isEnabled() || isVaultLocked()) return
    val expectedEpoch = synchronized(poolLock) {
      if (!foregroundAllowed) return
      spareEpoch
    }
    bindExecutor.execute {
      if (!isEnabled() || isVaultLocked()) return@execute
      val generation = currentLockGeneration()
      if (isVaultLocked()) return@execute

      synchronized(poolLock) {
        if (!foregroundAllowed || spareEpoch != expectedEpoch) return@execute
        val currentSpare = spare
        if (currentSpare != null) {
          if (currentSpare.lockGeneration == generation && !currentSpare.isDeadOrFailed()) {
            return@execute
          }
          spare = null
          currentSpare.retire()
        }
        if (isVaultLocked() || generation != currentLockGeneration()) return@execute
        runCatching {
          spare = bindNewWorkerLocked(generation)
        }
      }
    }
  }

  /**
   * Claims a fresh, never-used isolated worker exclusively for [handle].
   */
  @Throws(IOException::class)
  fun acquire(
    handle: IsolatedRequestRegistry.RequestHandle,
    bindDeadlineElapsedMs: Long,
    replenishSpare: Boolean = true
  ): WorkerLease<T> {
    if (!isEnabled() || isVaultLocked() || handle.isCancelled()) {
      throw IOException("Isolated worker unavailable")
    }

    if (Build.VERSION.SDK_INT < 29) {
      awaitLegacyRetirement(handle, bindDeadlineElapsedMs)
    }

    val lease: WorkerLease<T> = synchronized(poolLock) {
      if (isVaultLocked() || handle.lockGeneration != currentLockGeneration() || handle.isCancelled()) {
        throw IOException("Isolated worker request rejected")
      }

      val claimedSpare = if (Build.VERSION.SDK_INT >= 29) {
        val candidate = spare
        spare = null
        if (candidate != null && candidate.lockGeneration == handle.lockGeneration && !candidate.isDeadOrFailed()) {
          candidate
        } else {
          candidate?.retire()
          null
        }
      } else {
        null
      }

      val assigned = claimedSpare ?: bindNewWorkerLocked(handle.lockGeneration)
      activeLeases.add(assigned)
      if (Build.VERSION.SDK_INT < 29) {
        lastLegacyLease = assigned
      }
      assigned
    }

    handle.addCancelHook {
      lease.cancelWait()
      retireLease(lease)
    }

    if (replenishSpare && Build.VERSION.SDK_INT >= 29) {
      bindExecutor.execute { prewarm() }
    }

    try {
      lease.awaitConnected(handle, bindDeadlineElapsedMs)
      if (handle.isCancelled() || isVaultLocked() || handle.lockGeneration != currentLockGeneration()) {
        retireLease(lease)
        throw IOException("Isolated worker request cancelled after bind")
      }
      return lease
    } catch (e: IOException) {
      retireLease(lease)
      throw e
    } catch (e: RuntimeException) {
      retireLease(lease)
      throw IOException("Failed to bind isolated worker", e)
    }
  }

  fun retireLease(lease: WorkerLease<T>) {
    synchronized(poolLock) {
      activeLeases.remove(lease)
      if (spare === lease) {
        spare = null
      }
    }
    lease.retire()
  }

  /**
   * Discards only the unused spare (e.g. on app backgrounding or memory trim).
   */
  fun discardSpare() {
    val oldSpare = synchronized(poolLock) {
      spareEpoch++
      val s = spare
      spare = null
      s
    }
    oldSpare?.retire()
  }

  /**
   * Discards the unused spare and forcibly retires all active leases (e.g. on vault lock).
   */
  fun revokeAll() {
    val toRetire = synchronized(poolLock) {
      spareEpoch++
      val list = ArrayList<WorkerLease<T>>(activeLeases.size + 1)
      spare?.let { list.add(it) }
      spare = null
      list.addAll(activeLeases)
      activeLeases.clear()
      list
    }
    for (lease in toRetire) {
      lease.cancelWait()
      lease.retire()
    }
  }

  private fun awaitLegacyRetirement(
    handle: IsolatedRequestRegistry.RequestHandle,
    deadlineElapsedMs: Long
  ) {
    val previous = synchronized(poolLock) { lastLegacyLease } ?: return
    if (previous.isProcessDead()) return
    val waiting = AtomicBoolean(true)
    val currentThread = Thread.currentThread()
    handle.addCancelHook {
      if (waiting.get()) {
        currentThread.interrupt()
      }
    }
    val remainingMs = deadlineElapsedMs - SystemClock.elapsedRealtime()
    if (remainingMs <= 0L) {
      waiting.set(false)
      throw IOException("Timed out waiting for previous isolated worker to exit")
    }
    val exited = try {
      previous.awaitProcessDeath(remainingMs)
    } catch (e: InterruptedException) {
      if (!handle.isCancelled()) {
        Thread.currentThread().interrupt()
      }
      throw IOException("Interrupted waiting for previous isolated worker to exit", e)
    } finally {
      waiting.set(false)
    }
    if (!exited || handle.isCancelled()) {
      throw IOException("Previous isolated worker did not exit cleanly")
    }
  }

  private fun bindNewWorkerLocked(lockGeneration: Long): WorkerLease<T> {
    val instanceName = "w_${instanceCounter.getAndIncrement()}"
    val lease = WorkerLease(
      appContext = appContext,
      lockGeneration = lockGeneration,
      instanceName = instanceName,
      asInterface = asInterface,
      onUnexpectedDeath = { deadLease ->
        val detachedSpare = synchronized(poolLock) {
          if (spare === deadLease) {
            spare = null
            true
          } else {
            false
          }
        }
        if (detachedSpare) {
          deadLease.retire()
        }
      }
    )

    val intent = Intent(appContext, serviceClass)
    val bound = if (Build.VERSION.SDK_INT >= 29) {
      appContext.bindIsolatedService(
        intent,
        Context.BIND_AUTO_CREATE,
        instanceName,
        bindExecutor,
        lease.connection
      )
    } else {
      appContext.bindService(intent, lease.connection, Context.BIND_AUTO_CREATE)
    }

    if (!bound) {
      runCatching { appContext.unbindService(lease.connection) }
      lease.failBind(IOException("Unable to bind isolated service ($instanceName)"))
      throw IOException("Unable to bind isolated service")
    }
    lease.markBound()
    return lease
  }

  class WorkerLease<T : Any> internal constructor(
    private val appContext: Context,
    val lockGeneration: Long,
    val instanceName: String,
    private val asInterface: (IBinder) -> T,
    private val onUnexpectedDeath: (WorkerLease<T>) -> Unit
  ) : Closeable {
    private val connected = CompletableFuture<T>()
    private val bound = AtomicBoolean(false)
    private val retired = AtomicBoolean(false)
    private val processDead = CountDownLatch(1)
    @Volatile private var rawBinder: IBinder? = null

    private val deathRecipient = IBinder.DeathRecipient {
      processDead.countDown()
      connected.completeExceptionally(IOException("Isolated worker process died"))
      onUnexpectedDeath(this)
    }

    internal val connection = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, service: IBinder) {
        if (retired.get()) {
          processDead.countDown()
          runCatching { appContext.unbindService(this) }
          return
        }
        rawBinder = service
        try {
          service.linkToDeath(deathRecipient, 0)
        } catch (e: Exception) {
          processDead.countDown()
          connected.completeExceptionally(IOException("Isolated worker died during bind", e))
          onUnexpectedDeath(this@WorkerLease)
          return
        }
        if (retired.get()) {
          runCatching { service.unlinkToDeath(deathRecipient, 0) }
          processDead.countDown()
          runCatching { appContext.unbindService(this) }
          return
        }
        connected.complete(asInterface(service))
      }

      override fun onServiceDisconnected(name: ComponentName) {
        val binder = rawBinder
        if (binder == null || !binder.isBinderAlive) {
          processDead.countDown()
        }
        connected.completeExceptionally(IOException("Isolated worker disconnected"))
        onUnexpectedDeath(this@WorkerLease)
      }

      override fun onBindingDied(name: ComponentName) {
        val binder = rawBinder
        if (binder == null || !binder.isBinderAlive) {
          processDead.countDown()
        }
        connected.completeExceptionally(IOException("Isolated worker binding died"))
        onUnexpectedDeath(this@WorkerLease)
      }

      override fun onNullBinding(name: ComponentName) {
        processDead.countDown()
        connected.completeExceptionally(IOException("Isolated worker returned null binding"))
        onUnexpectedDeath(this@WorkerLease)
      }
    }

    internal fun markBound() {
      bound.set(true)
    }

    internal fun failBind(error: Throwable) {
      processDead.countDown()
      connected.completeExceptionally(error)
    }

    internal fun cancelWait() {
      connected.completeExceptionally(IOException("Isolated worker bind cancelled"))
    }

    fun isDeadOrFailed(): Boolean = retired.get() || processDead.count == 0L || connected.isCompletedExceptionally

    fun isProcessDead(): Boolean = processDead.count == 0L

    @Throws(InterruptedException::class)
    fun awaitProcessDeath(timeoutMs: Long): Boolean = processDead.await(timeoutMs, TimeUnit.MILLISECONDS)

    @Throws(IOException::class)
    fun awaitConnected(handle: IsolatedRequestRegistry.RequestHandle, deadlineElapsedMs: Long): T {
      val remainingMs = deadlineElapsedMs - SystemClock.elapsedRealtime()
      if (remainingMs <= 0L) {
        throw IOException("Timed out binding isolated worker")
      }
      if (handle.isCancelled()) {
        throw IOException("Isolated worker bind cancelled")
      }
      return try {
        connected.get(remainingMs, TimeUnit.MILLISECONDS)
      } catch (e: TimeoutException) {
        throw IOException("Timed out binding isolated worker", e)
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("Interrupted binding isolated worker", e)
      } catch (e: ExecutionException) {
        val cause = e.cause
        if (cause is IOException) throw cause
        throw IOException("Isolated worker bind failed", cause ?: e)
      }
    }

    fun serviceOrThrow(): T {
      if (!connected.isDone || connected.isCompletedExceptionally) {
        throw IOException("Isolated worker is not connected")
      }
      return connected.getNow(null) ?: throw IOException("Isolated worker unavailable")
    }

    fun retire() {
      if (!retired.compareAndSet(false, true)) return
      connected.completeExceptionally(IOException("Isolated worker retired"))
      val hadBinder = rawBinder != null
      if (bound.compareAndSet(true, false)) {
        runCatching { appContext.unbindService(connection) }
      }
      if (!hadBinder) {
        processDead.countDown()
      }
    }

    override fun close() {
      retire()
    }
  }
}
