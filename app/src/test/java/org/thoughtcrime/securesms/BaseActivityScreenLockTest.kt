package org.thoughtcrime.securesms

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.signal.core.ui.CoreUiDependencies
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.biometric.BiometricDialogFragment
import org.thoughtcrime.securesms.testutil.EmptyLogger
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BaseActivityScreenLockTest {

  class TestActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
      setTheme(androidx.appcompat.R.style.Theme_AppCompat)
      super.onCreate(savedInstanceState)
    }
  }

  private lateinit var controller: ActivityController<TestActivity>

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    val context = ApplicationProvider.getApplicationContext<Application>()
    CoreUiDependencies.testInject(
      context,
      object : CoreUiDependencies.Provider {
        override fun provideBackupBaseDirName(): String = "Collie"
        override fun provideIsIncognitoKeyboardEnabled(): Boolean = false
        override fun provideIsScreenSecurityEnabled(): Boolean = true
      }
    )
    PlainTextKeyValueStore.init(context.getSharedPreferences("base-activity-screen-lock-test", Context.MODE_PRIVATE), 0)

    ScreenLockController.enableAutoLock(true)
    ScreenLockController.lockScreenAtStart = false
    controller = Robolectric.buildActivity(TestActivity::class.java).setup()
  }

  @After
  fun tearDown() {
    controller.close()
    ScreenLockController.enableAutoLock(false)
  }

  @Test
  fun returningWithinGracePeriodDoesNotPrompt() {
    background()
    idleFor(4)

    returnToForeground()

    assertEquals(0, biometricDialogCount())
  }

  @Test
  fun returningAfterGracePeriodPrompts() {
    background()
    idleFor(6)

    returnToForeground()

    assertEquals(1, biometricDialogCount())
  }

  @Test
  fun returningAfterExplicitLockPrompts() {
    background()
    ScreenLockController.lockScreenAtStart = true

    returnToForeground()

    assertEquals(1, biometricDialogCount())
  }

  /** Stops the activity and starts the pending lock that the app-background callback would start. */
  private fun background() {
    controller.pause().stop()
    ScreenLockController::class.java.getDeclaredMethod("startScreenLock", Int::class.javaPrimitiveType).apply {
      isAccessible = true
      invoke(ScreenLockController, 5_000)
    }
  }

  private fun returnToForeground() {
    controller.restart().start().resume().postResume().topActivityResumed(true)
    controller.get().supportFragmentManager.executePendingTransactions()
  }

  private fun biometricDialogCount(): Int = controller.get().supportFragmentManager.fragments.count { it is BiometricDialogFragment }

  private fun idleFor(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)
}
