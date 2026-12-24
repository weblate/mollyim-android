package org.thoughtcrime.securesms.crypto;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.security.keystore.UserNotAuthenticatedException;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.ProviderException;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, application = Application.class, sdk = 35)
public final class PassphraseKeyLockedTest {

  @Test
  public void keystoreLockReportedWithoutACauseRequiresDeviceUnlock() {
    assertTrue(MasterSecretUtil.requiresDeviceUnlock(new UserNotAuthenticatedException()));
    assertTrue(MasterSecretUtil.requiresDeviceUnlock(new AssertionError(new UserNotAuthenticatedException())));
  }

  @Test
  public void otherKeyFailuresDoNotRequireDeviceUnlock() {
    assertFalse(MasterSecretUtil.requiresDeviceUnlock(null));
    assertFalse(MasterSecretUtil.requiresDeviceUnlock(new InvalidKeyException("Keystore operation failed")));
  }

  @Test
  public void deriveKeyFailsBeforeArgonWhenDeviceLockCheckDeniesUse() {
    // Leaving params unset means reaching Argon2 would throw NullPointerException instead.
    PassphraseBasedKdf kdf = new PassphraseBasedKdf();
    kdf.setHmacKey(new SecretKeySpec(new byte[] { 1, 2, 3, 4 }, "HmacSHA256"));
    kdf.setHmacKeyUseDenied(failure -> failure == null);

    assertThrows(PassphraseBasedKdf.HmacKeyUnavailableException.class,
                 () -> kdf.deriveKey("passphrase".toCharArray(), "salt".getBytes(StandardCharsets.US_ASCII)));
  }

  @Test
  public void deriveKeyFailsBeforeArgonWhenKeystoreInitReportsLockedKey() {
    ProviderException lockedKey = new ProviderException("Keystore locked", new UserNotAuthenticatedException());
    // Leaving params unset proves the Mac.init probe fails before Argon2 runs.
    PassphraseBasedKdf kdf = new PassphraseBasedKdf();
    kdf.setHmacKey(new SecretKey() {
      @Override public String getAlgorithm() { return "HmacSHA256"; }
      @Override public String getFormat() { return "RAW"; }
      @Override public byte[] getEncoded() { throw lockedKey; }
    });
    kdf.setHmacKeyUseDenied(failure -> failure != null && MasterSecretUtil.requiresDeviceUnlock(failure));

    PassphraseBasedKdf.HmacKeyUnavailableException failure = assertThrows(
        PassphraseBasedKdf.HmacKeyUnavailableException.class,
        () -> kdf.deriveKey("passphrase".toCharArray(), "salt".getBytes(StandardCharsets.US_ASCII)));
    assertSame(lockedKey, failure.getCause());
  }
}
