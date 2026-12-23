package org.thoughtcrime.securesms.crypto;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.security.keystore.UserNotAuthenticatedException;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.security.InvalidKeyException;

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
}
