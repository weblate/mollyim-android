package org.thoughtcrime.securesms

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.hardware.biometrics.BiometricManager
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.biometric.BiometricPrompt
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowToast
import org.signal.core.ui.CoreUiDependencies
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.crypto.DeviceLockedException
import org.thoughtcrime.securesms.crypto.InvalidPassphraseException
import org.thoughtcrime.securesms.crypto.PassphrasePersistenceUncertainException
import org.thoughtcrime.securesms.crypto.PassphraseStorageException
import org.thoughtcrime.securesms.crypto.UnrecoverableKeyException
import org.thoughtcrime.securesms.logsubmit.SubmitDebugLogActivity
import org.thoughtcrime.securesms.testutil.EmptyLogger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PassphrasePromptActivityRecoveryTest {

  private lateinit var context: Application
  private val controllers = mutableListOf<ActivityController<PassphrasePromptActivity>>()

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    ShadowToast.reset()
    context = ApplicationProvider.getApplicationContext()
    CoreUiDependencies.testInject(
      context,
      object : CoreUiDependencies.Provider {
        override fun provideBackupBaseDirName(): String = "Collie"
        override fun provideIsIncognitoKeyboardEnabled(): Boolean = false
        override fun provideIsScreenSecurityEnabled(): Boolean = true
      }
    )
    val preferences = context.getSharedPreferences("passphrase-prompt-recovery-test", Context.MODE_PRIVATE)
    preferences.edit().clear().commit()
    PlainTextKeyValueStore.init(preferences, 0)
  }

  @After
  fun tearDown() {
    controllers.asReversed().forEach { it.close() }
    controllers.clear()
    shadowOf(Looper.getMainLooper()).idle()
  }

  private fun launchPrompt(nextIntent: Intent? = null): ActivityController<PassphrasePromptActivity> {
    val intent = Intent(context, PassphrasePromptActivity::class.java).apply {
      if (nextIntent != null) {
        putExtra("next_intent", nextIntent)
      }
    }
    return Robolectric.buildActivity(PassphrasePromptActivity::class.java, intent)
      .setup()
      .also { controllers += it }
  }

  private fun setScreenLockPromptAvailable(activity: PassphrasePromptActivity, available: Boolean) {
    val biometricManager = activity.getSystemService(BiometricManager::class.java)
    Shadow.extract<ShadowBiometricManager>(biometricManager)
      .setAuthenticatorType(if (available) BiometricManager.Authenticators.DEVICE_CREDENTIAL else BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED)
  }

  @Test
  fun `unrecoverable key shows inline recovery panel instead of toast and persists while typing`() {
    val activity = launchPrompt().get()

    activity.showPassphraseFailure(UnrecoverableKeyException())

    assertEquals(0, ShadowToast.shownToastCount())

    val recoveryContainer = activity.findViewById<View>(R.id.passphrase_recovery_container)
    val recoveryMessage = activity.findViewById<TextView>(R.id.passphrase_recovery_message)
    val retryButton = activity.findViewById<View>(R.id.passphrase_recovery_retry_button)
    val debugLogButton = activity.findViewById<View>(R.id.passphrase_recovery_debug_log_button)
    val contactSupportButton = activity.findViewById<View>(R.id.passphrase_recovery_contact_support_button)
    val passphraseInput = activity.findViewById<EditText>(R.id.passphrase_input)

    assertEquals(View.VISIBLE, recoveryContainer.visibility)
    assertEquals(
      activity.getString(R.string.PassphrasePromptActivity_key_unavailable),
      recoveryMessage.text.toString()
    )
    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, recoveryMessage.accessibilityLiveRegion)
    assertEquals(View.VISIBLE, retryButton.visibility)
    assertEquals(View.VISIBLE, debugLogButton.visibility)
    assertEquals(View.VISIBLE, contactSupportButton.visibility)
    assertTrue(retryButton.isEnabled)
    assertTrue(debugLogButton.isEnabled)
    assertTrue(contactSupportButton.isEnabled)

    passphraseInput.setText("typing-after-error")
    assertEquals(View.VISIBLE, recoveryContainer.visibility)
  }

  @Test
  fun `try again clears error hides recovery panel and refocuses input`() {
    val activity = launchPrompt().get()
    val passphraseInput = activity.findViewById<EditText>(R.id.passphrase_input)
    val passphraseLayout = activity.findViewById<TextInputLayout>(R.id.passphrase_layout)
    val recoveryContainer = activity.findViewById<View>(R.id.passphrase_recovery_container)
    val recoveryMessage = activity.findViewById<TextView>(R.id.passphrase_recovery_message)
    val retryButton = activity.findViewById<View>(R.id.passphrase_recovery_retry_button)

    passphraseInput.setText("entered-passphrase")
    activity.showPassphraseFailure(UnrecoverableKeyException())
    assertEquals(View.VISIBLE, recoveryContainer.visibility)

    retryButton.performClick()

    assertEquals(View.GONE, recoveryContainer.visibility)
    assertEquals("", recoveryMessage.text.toString())
    assertNull(passphraseLayout.error)
    assertEquals("", passphraseInput.text.toString())
    assertTrue(passphraseInput.isEnabled)
    assertTrue(passphraseInput.hasFocus())
  }

  @Test
  fun `submit debug log button launches SubmitDebugLogActivity without forwarding next_intent`() {
    val routedIntent = Intent(context, MainActivity::class.java)
    val activity = launchPrompt(nextIntent = routedIntent).get()

    activity.showPassphraseFailure(UnrecoverableKeyException())
    activity.findViewById<View>(R.id.passphrase_recovery_debug_log_button).performClick()

    val launched = shadowOf(activity).nextStartedActivity
    assertNotNull(launched)
    assertEquals(SubmitDebugLogActivity::class.java.name, launched.component?.className)
    assertFalse("SubmitDebugLogActivity must not receive next_intent from locked prompt", launched.hasExtra("next_intent"))
  }

  @Test
  fun `contact support button launches support email chooser`() {
    @Suppress("DEPRECATION")
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
    @Suppress("DEPRECATION")
    packageInfo.signatures = arrayOf(Signature(byteArrayOf(1, 2, 3, 4)))
    shadowOf(context.packageManager).installPackage(packageInfo)

    val activity = launchPrompt().get()

    activity.showPassphraseFailure(UnrecoverableKeyException())
    activity.findViewById<View>(R.id.passphrase_recovery_contact_support_button).performClick()

    val launched = shadowOf(activity).nextStartedActivity
    assertNotNull(launched)
    assertEquals(Intent.ACTION_CHOOSER, launched.action)
    @Suppress("DEPRECATION")
    val emailIntent = launched.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
    assertNotNull(emailIntent)
    assertEquals(Intent.ACTION_SENDTO, emailIntent?.action)
    assertEquals(
      activity.getString(R.string.PassphrasePromptActivity_signal_android_lock_screen),
      emailIntent?.getStringExtra(Intent.EXTRA_SUBJECT)
    )
  }

  @Test
  fun `storage and persistence uncertain failures show inline recovery actions`() {
    val activity = launchPrompt().get()
    val recoveryContainer = activity.findViewById<View>(R.id.passphrase_recovery_container)
    val recoveryMessage = activity.findViewById<TextView>(R.id.passphrase_recovery_message)

    activity.showPassphraseFailure(PassphraseStorageException("write failed"))
    assertEquals(View.VISIBLE, recoveryContainer.visibility)
    assertEquals(
      activity.getString(R.string.PassphrasePromptActivity_persistence_failed),
      recoveryMessage.text.toString()
    )

    activity.showPassphraseFailure(PassphrasePersistenceUncertainException("state uncertain"))
    assertEquals(View.VISIBLE, recoveryContainer.visibility)
    assertEquals(
      activity.getString(R.string.PassphrasePromptActivity_persistence_uncertain),
      recoveryMessage.text.toString()
    )
  }

  @Test
  fun `invalid passphrase and device locked keep recovery panel hidden`() {
    val activity = launchPrompt().get()
    val recoveryContainer = activity.findViewById<View>(R.id.passphrase_recovery_container)
    val passphraseLayout = activity.findViewById<TextInputLayout>(R.id.passphrase_layout)

    activity.showPassphraseFailure(UnrecoverableKeyException())
    assertEquals(View.VISIBLE, recoveryContainer.visibility)

    activity.showPassphraseFailure(InvalidPassphraseException())
    assertEquals(View.GONE, recoveryContainer.visibility)
    assertEquals(
      activity.getString(R.string.PassphrasePromptActivity_invalid_passphrase_exclamation),
      passphraseLayout.error.toString()
    )

    activity.showPassphraseFailure(UnrecoverableKeyException())
    assertEquals(View.VISIBLE, recoveryContainer.visibility)

    val keyguard = shadowOf(activity.getSystemService(KeyguardManager::class.java))
    keyguard.setIsDeviceLocked(true)
    activity.showPassphraseFailure(DeviceLockedException())
    assertEquals(View.GONE, recoveryContainer.visibility)
    assertEquals(
      activity.getString(R.string.PassphrasePromptActivity_device_must_be_unlocked),
      passphraseLayout.error.toString()
    )

    keyguard.setIsDeviceLocked(false)
    setScreenLockPromptAvailable(activity, false)
    activity.showPassphraseFailure(DeviceLockedException())
    assertEquals(
      activity.getString(R.string.PassphrasePromptActivity_device_must_be_unlocked_again),
      passphraseLayout.error.toString()
    )
  }

  @Test
  fun `key locked on an unlocked phone asks for the screen lock and keeps the typed passphrase`() {
    val activity = launchPrompt().get()
    val passphraseLayout = activity.findViewById<TextInputLayout>(R.id.passphrase_layout)
    val passphraseInput = activity.findViewById<EditText>(R.id.passphrase_input)
    setScreenLockPromptAvailable(activity, true)
    passphraseInput.setText("typed passphrase")

    activity.showPassphraseFailure(DeviceLockedException())
    shadowOf(Looper.getMainLooper()).idle()

    assertNull(passphraseLayout.error)
    assertEquals("typed passphrase", passphraseInput.text.toString())
    assertNotNull(activity.supportFragmentManager.findFragmentByTag("androidx.biometric.BiometricFragment"))
  }

  @Test
  fun `locked phone does not ask for the screen lock inside the app`() {
    val activity = launchPrompt().get()
    setScreenLockPromptAvailable(activity, true)
    shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(true)

    activity.showPassphraseFailure(DeviceLockedException())
    shadowOf(Looper.getMainLooper()).idle()

    assertNull(activity.supportFragmentManager.findFragmentByTag("androidx.biometric.BiometricFragment"))
  }

  @Test
  fun `screen lock error still reaches recovery after another BiometricPrompt replaces the callback`() {
    val activity = launchPrompt().get()
    val passphraseLayout = activity.findViewById<TextInputLayout>(R.id.passphrase_layout)
    val passphraseInput = activity.findViewById<EditText>(R.id.passphrase_input)
    setScreenLockPromptAvailable(activity, true)
    passphraseLayout.isEnabled = false
    passphraseInput.setText("typed passphrase")

    // Simulate BiometricDialogFragment replacing the shared BiometricViewModel callback before unlock fails.
    BiometricPrompt(activity, object : BiometricPrompt.AuthenticationCallback() {})

    activity.showPassphraseFailure(DeviceLockedException())
    shadowOf(Looper.getMainLooper()).idle()

    val fragment = requireNotNull(activity.supportFragmentManager.findFragmentByTag("androidx.biometric.BiometricFragment"))
    fragment.javaClass
      .getDeclaredMethod("onAuthenticationError", Int::class.javaPrimitiveType, CharSequence::class.java)
      .apply { isAccessible = true }
      .invoke(fragment, BiometricPrompt.ERROR_USER_CANCELED, "Cancelled")
    shadowOf(Looper.getMainLooper()).idle()

    assertTrue(passphraseLayout.isEnabled)
    assertEquals("", passphraseInput.text.toString())
    assertEquals(
      activity.getString(R.string.PassphrasePromptActivity_device_must_be_unlocked_again),
      passphraseLayout.error.toString()
    )
  }

  @Test
  fun `state-saved activity falls back to locked message instead of suppressing failure`() {
    val controller = launchPrompt()
    val activity = controller.get()
    val passphraseLayout = activity.findViewById<TextInputLayout>(R.id.passphrase_layout)
    setScreenLockPromptAvailable(activity, true)

    controller.pause().saveInstanceState(android.os.Bundle())
    activity.showPassphraseFailure(DeviceLockedException())
    shadowOf(Looper.getMainLooper()).idle()

    assertNull(activity.supportFragmentManager.findFragmentByTag("androidx.biometric.BiometricFragment"))
    assertEquals(
      activity.getString(R.string.PassphrasePromptActivity_device_must_be_unlocked_again),
      passphraseLayout.error.toString()
    )
  }

  @Test
  fun `onStop clears passphrase input while preserving recovery panel`() {
    val controller = launchPrompt()
    val activity = controller.get()
    val passphraseInput = activity.findViewById<EditText>(R.id.passphrase_input)
    val recoveryContainer = activity.findViewById<View>(R.id.passphrase_recovery_container)

    activity.showPassphraseFailure(UnrecoverableKeyException())
    passphraseInput.setText("sensitive-passphrase")

    controller.pause().stop()

    assertEquals("", passphraseInput.text.toString())
    assertEquals(View.VISIBLE, recoveryContainer.visibility)
  }

  @Test
  fun `recovery failure clears passphrase input focus`() {
    val activity = launchPrompt().get()
    val passphraseInput = activity.findViewById<EditText>(R.id.passphrase_input)
    passphraseInput.requestFocus()
    assertTrue(passphraseInput.hasFocus())

    activity.showPassphraseFailure(UnrecoverableKeyException())

    assertFalse(passphraseInput.hasFocus())
  }

  @Test
  fun `saved instance state restores visible recovery message without saving passphrase input`() {
    val controller = launchPrompt()
    val activity = controller.get()
    val passphraseInput = activity.findViewById<EditText>(R.id.passphrase_input)

    passphraseInput.setText("super-secret-passphrase")
    activity.showPassphraseFailure(UnrecoverableKeyException())

    val outState = Bundle()
    controller.pause().stop().saveInstanceState(outState)

    val expectedMessage = activity.getString(R.string.PassphrasePromptActivity_key_unavailable)
    assertEquals(expectedMessage, outState.getString("passphrase_recovery_message"))
    for (key in outState.keySet()) {
      assertFalse(
        "Saved state key $key must not contain passphrase text",
        outState.get(key)?.toString()?.contains("super-secret-passphrase") == true
      )
    }

    val restoredController = Robolectric.buildActivity(PassphrasePromptActivity::class.java)
      .create(outState)
      .start()
      .restoreInstanceState(outState)
      .resume()
      .visible()
      .also { controllers += it }
    val restoredActivity = restoredController.get()

    val restoredContainer = restoredActivity.findViewById<View>(R.id.passphrase_recovery_container)
    val restoredMessage = restoredActivity.findViewById<TextView>(R.id.passphrase_recovery_message)
    val restoredInput = restoredActivity.findViewById<EditText>(R.id.passphrase_input)

    assertEquals(View.VISIBLE, restoredContainer.visibility)
    assertEquals(expectedMessage, restoredMessage.text.toString())
    assertEquals("", restoredInput.text.toString())
  }

  @Test
  fun `saved instance state omits recovery message when recovery panel is hidden`() {
    val controller = launchPrompt()
    val outState = Bundle()

    controller.pause().stop().saveInstanceState(outState)

    assertNull(outState.getString("passphrase_recovery_message"))
  }
}
