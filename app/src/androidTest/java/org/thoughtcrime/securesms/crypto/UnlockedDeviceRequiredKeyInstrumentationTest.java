package org.thoughtcrime.securesms.crypto;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.KeyguardManager;
import android.os.Build;
import android.security.KeyStoreException;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.signal.core.util.crypto.KeyStoreHelper;

import java.security.GeneralSecurityException;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.SecretKey;

/** Exercises Android Keystore enforcement, not just the key-generation parameters. */
@RunWith(AndroidJUnit4.class)
public final class UnlockedDeviceRequiredKeyInstrumentationTest {

  private static final String TAG = "UnlockedDeviceKeyTest";

  @Test
  public void sameHmacKeyIsDeniedWhileLockedAndWorksAfterUnlock() throws Exception {
    Assume.assumeTrue("Unlocked-device-required policy is enabled from API 35", Build.VERSION.SDK_INT >= 35);
    KeyguardManager keyguard = InstrumentationRegistry.getInstrumentation()
        .getTargetContext().getSystemService(KeyguardManager.class);
    Assume.assumeNotNull(keyguard);
    Assume.assumeTrue("Configure a secure lock screen on the API 35 test emulator", keyguard.isKeyguardSecure());

    String alias = "passphrase-unlocked-test-" + UUID.randomUUID();
    String genericAlias = "generic-hmac-test-" + UUID.randomUUID();
    try {
      KeyStoreHelper.createKeyStoreEntryHmac(alias, false, true);
      KeyStoreHelper.createKeyStoreEntryHmac(genericAlias, false);
      SecretKey restrictedKey = KeyStoreHelper.getKeyStoreEntryHmac(alias);
      SecretKey genericKey = KeyStoreHelper.getKeyStoreEntryHmac(genericAlias);
      byte[] beforeLock = hmac(restrictedKey);
      byte[] genericBeforeLock = hmac(genericKey);
      assertTrue("Test device must not start locked", !keyguard.isDeviceLocked());

      Log.i(TAG, "WAITING_FOR_DEVICE_LOCK");
      waitForLockState(keyguard, true);
      Log.i(TAG, "DEVICE_LOCK_STATE_CONFIRMED: secure=" + keyguard.isKeyguardSecure() +
                 ", keyguardLocked=" + keyguard.isKeyguardLocked() +
                 ", deviceLocked=" + keyguard.isDeviceLocked());

      Throwable lockedFailure = waitForKeyState(restrictedKey, true);
      assertTrue("Restricted HMAC unexpectedly worked while locked", lockedFailure != null);
      Log.i(TAG, "LOCKED_KEY_FAILURE: " + causeChain(lockedFailure));
      assertTrue("Expected Android to report a locked-device denial, got " + lockedFailure,
                 requiresDeviceUnlock(lockedFailure));
      assertTrue("PassphraseKey creation and use must share the typed lock-denial classifier",
                 MasterSecretUtil.requiresDeviceUnlock(lockedFailure));
      assertArrayEquals(genericBeforeLock, hmac(genericKey));

      Log.i(TAG, "LOCKED_DEVICE_DENIAL_CONFIRMED");
      Log.i(TAG, "WAITING_FOR_DEVICE_UNLOCK");
      waitForLockState(keyguard, false);
      waitForKeyState(restrictedKey, false);

      assertArrayEquals(beforeLock, hmac(restrictedKey));
      assertArrayEquals(genericBeforeLock, hmac(genericKey));
      Log.i(TAG, "UNLOCKED_DEVICE_USE_CONFIRMED");
    } finally {
      KeyStoreHelper.deleteKeyStoreEntry(alias);
      KeyStoreHelper.deleteKeyStoreEntry(genericAlias);
    }
  }

  private static byte[] hmac(SecretKey key) throws GeneralSecurityException {
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(key);
    return mac.doFinal("unlock policy".getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private static String causeChain(Throwable failure) {
    StringBuilder result = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (result.length() > 0) {
        result.append(" <- ");
      }
      result.append(cause.getClass().getName());
      if (cause.getMessage() != null) {
        result.append(": ").append(cause.getMessage());
      }
    }
    return result.toString();
  }

  private static boolean requiresDeviceUnlock(Throwable failure) {
    if (Build.VERSION.SDK_INT < 33) {
      return false;
    }

    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof KeyStoreException && ((KeyStoreException) cause).requiresUserAuthentication()) {
        return true;
      }
    }

    return false;
  }

  /** Android reports the new lock state just before it tells the key store. Returns the last failure, or null if the key works. */
  private static Throwable waitForKeyState(SecretKey key, boolean denied) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5_000;
    while (true) {
      Throwable failure = null;
      try {
        hmac(key);
      } catch (Throwable t) {
        failure = t;
      }
      if ((failure != null) == denied || System.currentTimeMillis() >= deadline) {
        return failure;
      }
      Thread.sleep(50);
    }
  }

  private static void waitForLockState(KeyguardManager keyguard, boolean locked) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 180_000;
    while (keyguard.isDeviceLocked() != locked && System.currentTimeMillis() < deadline) {
      Thread.sleep(100);
    }
    assertTrue("Device lock state did not become " + locked, keyguard.isDeviceLocked() == locked);
  }
}
