package org.thoughtcrime.securesms;

import android.os.Build;

import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.fragment.app.FragmentActivity;

import org.signal.core.util.ServiceUtil;
import org.signal.core.util.logging.Log;

/**
 * Prompts for the device screen lock when Android Keystore stays locked on an already unlocked
 * device. Verifying the device PIN, pattern, or password reloads UnlockedDeviceRequired keys;
 * biometrics are not offered because they do not reliably reload them.
 */
final class PassphraseKeystoreUnlockPrompt {

  private static final String TAG = Log.tag(PassphraseKeystoreUnlockPrompt.class);

  private BiometricPrompt.AuthenticationCallback callback;
  private boolean                                confirmed;

  /**
   * Registers the BiometricPrompt callback during activity creation so results still reach the
   * recreated activity if a configuration change occurs while the credential screen is open.
   */
  void attach(@NonNull FragmentActivity activity,
              @NonNull Runnable onConfirmed,
              @NonNull Runnable onNotConfirmed)
  {
    callback = new BiometricPrompt.AuthenticationCallback() {
      @Override
      public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
        if (activity.isFinishing() || activity.isDestroyed()) {
          return;
        }
        // Ask only once per attempt, so a Keystore that stays locked cannot cause a loop.
        confirmed = true;
        onConfirmed.run();
      }

      @Override
      public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
        Log.w(TAG, "Screen lock was not confirmed: " + errorCode);
        if (!activity.isFinishing() && !activity.isDestroyed()) {
          onNotConfirmed.run();
        }
      }
    };
    new BiometricPrompt(activity, callback);
  }

  void reset() {
    confirmed = false;
  }

  boolean tryUnlock(@NonNull FragmentActivity activity) {
    if (callback == null || !canPrompt(activity)) {
      return false;
    }

    Log.i(TAG, "Keystore is locked while the device is unlocked. Asking for the screen lock.");

    BiometricPrompt.PromptInfo promptInfo = new BiometricPrompt.PromptInfo.Builder()
        .setTitle(activity.getString(R.string.PassphrasePromptActivity_confirm_screen_lock))
        .setSubtitle(activity.getString(R.string.PassphrasePromptActivity_confirm_screen_lock_explanation))
        .setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        .build();

    // Rebind the shared BiometricViewModel callback in case BiometricDialogFragment replaced it.
    new BiometricPrompt(activity, callback).authenticate(promptInfo);
    return true;
  }

  private boolean canPrompt(@NonNull FragmentActivity activity) {
    return Build.VERSION.SDK_INT >= 35 &&
           !confirmed &&
           !activity.getSupportFragmentManager().isStateSaved() &&
           !ServiceUtil.getKeyguardManager(activity).isDeviceLocked() &&
           BiometricManager.from(activity).canAuthenticate(BiometricManager.Authenticators.DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS;
  }
}
