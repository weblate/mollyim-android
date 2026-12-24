package org.thoughtcrime.securesms.crypto;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;

import org.thoughtcrime.securesms.R;

/** A passphrase-specific Keystore operation was denied because Android considers the device locked. */
public final class DeviceLockedException extends RuntimeException {
  public DeviceLockedException(Throwable cause) {
    super(cause);
  }

  public DeviceLockedException() {
    super();
  }

  /**
   * Keystore can stay locked after the lock screen is gone. Only entering the screen lock again
   * unlocks it, so "unlock your device" would not help someone who is already looking at the app.
   */
  public static @StringRes int getUserMessage(@NonNull Context context) {
    return MasterSecretUtil.isDeviceLocked(context) ? R.string.PassphrasePromptActivity_device_must_be_unlocked
                                                    : R.string.PassphrasePromptActivity_device_must_be_unlocked_again;
  }
}
