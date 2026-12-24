package org.thoughtcrime.securesms.crypto;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.signal.core.util.Hex;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

@RunWith(AndroidJUnit4.class)
public final class PassphraseBasedKdfInstrumentationTest {
  @Test
  public void derivesKnownLegacyKey() throws Exception {
    assertDerivedKey(kdf(), "f45aadc28713fd312a2d16ccf70da503f1307702040435789d53f6b9506c9c1d");
  }

  @Test
  public void derivesKnownHmacKey() throws Exception {
    PassphraseBasedKdf kdf = kdf();
    kdf.setHmacKey(new SecretKeySpec(new byte[] {1, 2, 3, 4}, "HmacSHA256"));
    assertDerivedKey(kdf, "7df88d5a46da8a82254e6580536c2c167090d2b9f0be18cef610a41e0ec21aa5");
  }

  @Test
  public void secureSecretKeySpecTakesOwnershipCopy() {
    byte[] source = {1, 2, 3, 4};
    SecureSecretKeySpec key = new SecureSecretKeySpec(source, "AES");
    Arrays.fill(source, (byte) 0);
    assertArrayEquals(new byte[] {1, 2, 3, 4}, key.getEncoded());
    assertNotSame(source, key.getEncoded());
  }

  @Test
  public void invalidHmacKeyFailsBeforeReturningDerivedKey() {
    PassphraseBasedKdf kdf = kdf();
    kdf.setHmacKey(new SecretKey() {
      @Override public String getAlgorithm() { return "invalid"; }
      @Override public String getFormat() { return "RAW"; }
      @Override public byte[] getEncoded() { return null; }
    });
    AssertionError failure = assertThrows(AssertionError.class,
                                          () -> kdf.deriveKey("password".toCharArray(), salt()));
    assertTrue(failure.getCause() instanceof InvalidKeyException);
  }

  @Test
  public void lockCheckRunsAfterArgonBeforeHmac() {
    PassphraseBasedKdf kdf = kdf();
    kdf.setHmacKey(new SecretKeySpec(new byte[] {1, 2, 3, 4}, "HmacSHA256"));
    AtomicInteger calls = new AtomicInteger();
    kdf.setHmacKeyUseDenied(failure -> calls.incrementAndGet() > 1);

    PassphraseBasedKdf.HmacKeyUnavailableException failure = assertThrows(
        PassphraseBasedKdf.HmacKeyUnavailableException.class,
        () -> kdf.deriveKey("password".toCharArray(), salt()));
    assertTrue(failure.getCause() == null);
    assertTrue(calls.get() == 2);
  }

  private static void assertDerivedKey(PassphraseBasedKdf kdf, String expectedHex) throws Exception {
    byte[] salt = salt();
    SecureSecretKeySpec key = kdf.deriveKey("password".toCharArray(), salt);
    try {
      assertArrayEquals(Hex.fromStringCondensed(expectedHex), key.getEncoded());
      assertArrayEquals(salt(), salt);
    } finally {
      key.destroy();
    }
  }

  private static byte[] salt() {
    return "somesalt".getBytes(StandardCharsets.US_ASCII);
  }

  private static PassphraseBasedKdf kdf() {
    PassphraseBasedKdf kdf = new PassphraseBasedKdf();
    kdf.setParameters(new PassphraseBasedKdf.Params(2, 65536, 1).serialize());
    return kdf;
  }
}
