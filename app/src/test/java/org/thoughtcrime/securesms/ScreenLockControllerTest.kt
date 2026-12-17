package org.thoughtcrime.securesms

import android.app.Application
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ScreenLockControllerTest {
  @Before
  fun setup() {
    ScreenLockController.enableAutoLock(false)
  }

  @After
  fun reset() {
    ScreenLockController.enableAutoLock(false)
  }

  @Test
  fun pendingLockClearsWhenResumedWithinGracePeriod() {
    startPendingLock(5_000)
    assertTrue(ScreenLockController.lockScreenAtStart)
    assertFalse(ScreenLockController.shouldLockScreenAtStart())
    assertFalse(ScreenLockController.lockScreenAtStart)
  }

  @Test
  fun pendingLockRemainsAfterGracePeriod() {
    startPendingLock(5_000)
    shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
    assertTrue(ScreenLockController.shouldLockScreenAtStart())
  }

  @Test
  fun pendingLockClearsAtGraceDeadline() {
    startPendingLock(5_000)
    shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
    assertFalse(ScreenLockController.shouldLockScreenAtStart())
  }

  @Test
  fun pendingLockRemainsImmediatelyAfterGraceDeadline() {
    startPendingLock(5_000)
    shadowOf(Looper.getMainLooper()).idleFor(5_001, TimeUnit.MILLISECONDS)
    assertTrue(ScreenLockController.shouldLockScreenAtStart())
  }

  @Test
  fun subsequentBackgroundDoesNotExtendPendingGracePeriod() {
    startPendingLock(5_000)
    shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
    startPendingLock(5_000)
    shadowOf(Looper.getMainLooper()).idleFor(1_001, TimeUnit.MILLISECONDS)
    assertTrue(ScreenLockController.shouldLockScreenAtStart())
  }

  @Test
  fun immediateLockRemainsLocked() {
    ScreenLockController.enableAutoLock(true)
    assertTrue(ScreenLockController.shouldLockScreenAtStart())
  }

  @Test
  fun explicitLockOverridesPendingGracePeriod() {
    startPendingLock(5_000)
    ScreenLockController.lockScreenAtStart = true
    assertTrue(ScreenLockController.shouldLockScreenAtStart())
  }

  @Test
  fun explicitLockAfterReturnWithinGracePeriodStaysLocked() {
    startPendingLock(5_000)
    assertFalse(ScreenLockController.shouldLockScreenAtStart())
    ScreenLockController.lockScreenAtStart = true
    assertTrue(ScreenLockController.shouldLockScreenAtStart())
  }

  private fun startPendingLock(timeout: Int) {
    ScreenLockController::class.java.getDeclaredMethod("startScreenLock", Int::class.javaPrimitiveType).apply {
      isAccessible = true
      invoke(ScreenLockController, timeout)
    }
  }
}
