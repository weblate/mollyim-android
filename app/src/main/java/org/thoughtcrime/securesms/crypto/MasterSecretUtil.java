/**
 * Copyright (C) 2011 Whisper Systems
 * Copyright (C) 2013 Open Whisper Systems
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.thoughtcrime.securesms.crypto;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.app.KeyguardManager;
import android.security.KeyStoreException;
import android.security.keystore.UserNotAuthenticatedException;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.os.Build;

import org.signal.core.util.crypto.KeyStoreHelper;
import org.signal.core.util.logging.Log;
import org.signal.libsignal.protocol.InvalidKeyException;
import org.signal.libsignal.protocol.ecc.ECKeyPair;
import org.signal.libsignal.protocol.ecc.ECPrivateKey;
import org.signal.libsignal.protocol.ecc.ECPublicKey;
import org.signal.core.util.Base64;
import org.signal.core.util.Util;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.UnrecoverableEntryException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Helper class for generating and securely storing a MasterSecret.
 *
 * @author Moxie Marlinspike
 */

public class MasterSecretUtil {

  private static final String TAG = Log.tag(MasterSecretUtil.class);

  private static final char[] UNENCRYPTED_PASSPHRASE = "unencrypted".toCharArray();

  private static final String PREFERENCES_NAME = "MasterKeys";

  private static final String KEY_ALIAS_DEFAULT = "MollySecret";
  private static final String KEYSTORE_ALIASES_TO_RETIRE = "keystore_aliases_to_retire";
  private static final String KEYSTORE_UNLOCKED_DEVICE_REQUIRED = "keystore_unlocked_device_required";

  private static final Set<SharedPreferences> UNCERTAIN_PREFERENCES =
      Collections.newSetFromMap(new WeakHashMap<>());

  private static final String ASYMMETRIC_LOCAL_PUBLIC_DJB   = "asymmetric_master_secret_curve25519_public";
  private static final String ASYMMETRIC_LOCAL_PRIVATE_DJB  = "asymmetric_master_secret_curve25519_private";

  public static synchronized void changeMasterSecretPassphrase(Context context,
                                                               MasterSecret masterSecret,
                                                               char[] newPassphrase)
  {
    changeMasterSecretPassphrase(context, masterSecret, newPassphrase, null);
  }

  public static synchronized void changeMasterSecretPassphrase(Context context,
                                                               MasterSecret masterSecret,
                                                               char[] newPassphrase,
                                                               PassphraseAttempt attempt)
  {
    SharedPreferences preferences = getSharedPreferences(context);
    ensurePassphrasePersistenceCertain(preferences);
    Map<String, ?> previousPreferences = snapshotPassphrasePreferences(preferences);
    String savedKeyStoreAlias = retrieve(context, "keystore_alias", KEY_ALIAS_DEFAULT);
    String keyStoreAlias = null;
    byte[] passphraseSalt = null;
    String serializedKdfParameters = null;
    long kdfElapsedMillis = 0;
    boolean keyStoreKeyCreated = false;
    boolean switchAuthorized = false;
    SecureSecretKeySpec secretKey = null;

    try {
      checkCancelled(attempt);
      if (isUnencryptedPassphrase(newPassphrase)) {
        secretKey = getUnencryptedKey();
      } else {
        PassphraseBasedKdf kdf = new PassphraseBasedKdf();

        System.gc();
        kdf.findParameters(Util.getSystemAvailableMemory(context) / 2);

        keyStoreAlias = UUID.randomUUID().toString();
        stageAliasForRetirement(preferences, keyStoreAlias);
        checkCancelled(attempt);
        kdf.setHmacKey(createPassphraseHmacKey(keyStoreAlias, hasStrongBox(context)));
        keyStoreKeyCreated = true;
        checkCancelled(attempt);
        configureHmacLockCheck(context, kdf);

        passphraseSalt = generateSalt();
        serializedKdfParameters = kdf.getParameters();
        kdfElapsedMillis = kdf.getElapsedTimeMillis();
        secretKey = derivePassphraseKey(context, kdf, newPassphrase, passphraseSalt);
      }

      byte[] encryptionIV = generateIV();
      byte[] combinedSecrets = Util.combine(masterSecret.getEncryptionKey().getEncoded(),
                                            masterSecret.getMacKey().getEncoded());
      byte[] encryptedMasterSecret;
      try {
        encryptedMasterSecret = encrypt(encryptionIV, combinedSecrets, secretKey);
      } finally {
        Arrays.fill(combinedSecrets, (byte) 0);
        secretKey.destroy();
        secretKey = null;
      }

      checkCancelled(attempt);
      SharedPreferences.Editor prefs = preferences.edit();
      prefs.putString("encryption_iv", Base64.encodeWithPadding(encryptionIV));
      prefs.putString("master_secret", Base64.encodeWithPadding(encryptedMasterSecret));
      prefs.putBoolean("passphrase_initialized", true);
      prefs.putBoolean("keystore_initialized", keyStoreAlias != null);
      prefs.putString("keystore_alias", keyStoreAlias);
      prefs.putBoolean(KEYSTORE_UNLOCKED_DEVICE_REQUIRED, keyStoreAlias != null && supportsUnlockedDeviceRequirement());
      if (passphraseSalt != null) {
        prefs.putString("passphrase_salt", Base64.encodeWithPadding(passphraseSalt));
        prefs.putString("kdf_parameters", serializedKdfParameters);
        prefs.putLong("kdf_elapsed", kdfElapsedMillis);
      }

      Set<String> aliasesToRetire = retrieveAliasesToRetire(preferences);
      if (keyStoreAlias != null) {
        aliasesToRetire.remove(keyStoreAlias);
      }
      if (savedKeyStoreAlias != null && !savedKeyStoreAlias.equals(keyStoreAlias)) {
        aliasesToRetire.add(savedKeyStoreAlias);
      }
      writeAliasesToRetire(prefs, aliasesToRetire);

      Runnable deviceUnlockGate = deviceUnlockGate(context, keyStoreAlias);
      if (attempt != null) {
        if (!attempt.authorizeDurableSwitch(deviceUnlockGate)) {
          throw new CancellationException("Passphrase attempt was cancelled before save");
        }
      } else if (deviceUnlockGate != null) {
        deviceUnlockGate.run();
      }
      switchAuthorized = true;
      if (!prefs.commit()) {
        boolean restored = restorePreferencesSynchronously(preferences, previousPreferences, keyStoreAlias);
        if (restored) {
          throw new PassphraseStorageException("Passphrase wrapper was not saved; the previous wrapper was restored");
        }
        throw new PassphrasePersistenceUncertainException("Passphrase save could not be durably reconciled");
      }

      retirePreviousKeyStoreAlias(context);
    } catch (RuntimeException | Error e) {
      if (!switchAuthorized && keyStoreKeyCreated) {
        deleteKeyStoreEntryBestEffort(keyStoreAlias);
      }
      throw e;
    } finally {
      if (secretKey != null) {
        secretKey.destroy();
      }
    }
  }

  public static synchronized MasterSecret changeMasterSecretPassphrase(Context context,
                                                                       char[] originalPassphrase,
                                                                       char[] newPassphrase)
      throws InvalidPassphraseException, UnrecoverableKeyException
  {
    return changeMasterSecretPassphrase(context, originalPassphrase, newPassphrase, new PassphraseAttempt());
  }

  public static synchronized MasterSecret changeMasterSecretPassphrase(Context context,
                                                                       char[] originalPassphrase,
                                                                       char[] newPassphrase,
                                                                       PassphraseAttempt attempt)
      throws InvalidPassphraseException, UnrecoverableKeyException
  {
    if (attempt == null) {
      attempt = new PassphraseAttempt();
    }
    MasterSecret masterSecret = getMasterSecretInternal(context,
                                                        originalPassphrase,
                                                        false,
                                                        attempt);
    boolean changed = false;
    try {
      changeMasterSecretPassphrase(context, masterSecret, newPassphrase, attempt);
      checkCancelled(attempt);
      changed = true;
      return masterSecret;
    } finally {
      if (!changed) {
        masterSecret.destroy();
      }
    }
  }

  public static MasterSecret getMasterSecret(Context context, char[] passphrase)
      throws InvalidPassphraseException, UnrecoverableKeyException
  {
    return getMasterSecret(context, passphrase, new PassphraseAttempt());
  }

  public static synchronized MasterSecret getMasterSecret(Context context,
                                                          char[] passphrase,
                                                          PassphraseAttempt attempt)
      throws InvalidPassphraseException, UnrecoverableKeyException
  {
    return getMasterSecretInternal(context,
                                   passphrase,
                                   true,
                                   attempt == null ? new PassphraseAttempt() : attempt);
  }

  private static MasterSecret getMasterSecretInternal(Context context,
                                                      char[] passphrase,
                                                      boolean allowMigration,
                                                      PassphraseAttempt attempt)
      throws InvalidPassphraseException, UnrecoverableKeyException
  {
    SharedPreferences preferences = getSharedPreferences(context);
    ensurePassphrasePersistenceCertain(preferences);

    if (attempt == null) {
      attempt = new PassphraseAttempt();
    }
    checkCancelled(attempt);
    if (allowMigration) {
      retirePreviousKeyStoreAlias(context);
    }

    SecureSecretKeySpec secretKey;

    byte[]  passphraseSalt        = retrieve(context, "passphrase_salt");
    String  serializedParams      = retrieve(context, "kdf_parameters", "");
    byte[]  encryptedMasterSecret = retrieve(context, "master_secret");
    byte[]  encryptionIV          = retrieve(context, "encryption_iv");
    boolean hasKeyStoreSecret     = retrieve(context, "keystore_initialized", false);
    boolean hasUnlockedDeviceRequiredKey = retrieve(context, KEYSTORE_UNLOCKED_DEVICE_REQUIRED, false);
    String  keyStoreAlias         = retrieve(context, "keystore_alias", KEY_ALIAS_DEFAULT);

    if (isUnencryptedPassphrase(passphrase)) {
      secretKey = getUnencryptedKey();
    } else {
      if (hasKeyStoreSecret && supportsUnlockedDeviceRequirement() && isDeviceLocked(context)) {
        throw new DeviceLockedException();
      }

      PassphraseBasedKdf kdf = new PassphraseBasedKdf();

      kdf.setParameters(serializedParams);

      if (hasKeyStoreSecret) {
        try {
          kdf.setHmacKey(KeyStoreHelper.getKeyStoreEntryHmac(keyStoreAlias));
        } catch (UnrecoverableEntryException e) {
          if (supportsUnlockedDeviceRequirement() && requiresDeviceUnlock(e)) {
            throw new DeviceLockedException(e);
          }
          throw new UnrecoverableKeyException(e);
        } catch (AssertionError e) {
          if (supportsUnlockedDeviceRequirement() && requiresDeviceUnlock(e)) {
            throw new DeviceLockedException(e);
          }
          throw e;
        }
      }

      configureHmacLockCheck(context, kdf);
      secretKey = derivePassphraseKey(context, kdf, passphrase, passphraseSalt);
      if (hasKeyStoreSecret && supportsUnlockedDeviceRequirement() && isDeviceLocked(context)) {
        secretKey.destroy();
        throw new DeviceLockedException();
      }
    }

    try {
      checkCancelled(attempt);
      byte[] combinedSecrets  = decrypt(encryptionIV, encryptedMasterSecret, secretKey);
      byte[] encryptionSecret = Util.split(combinedSecrets, 32, 32)[0];
      byte[] macSecret        = Util.split(combinedSecrets, 32, 32)[1];

      Arrays.fill(combinedSecrets, (byte) 0);

      MasterSecret masterSecret = new MasterSecret(encryptionSecret, macSecret);

      Arrays.fill(encryptionSecret, (byte) 0);
      Arrays.fill(macSecret, (byte) 0);

      boolean returned = false;
      try {
        if (allowMigration && !hasKeyStoreSecret && !isUnencryptedPassphrase(passphrase)) {
          // OS upgraded to API 23 or above
          Log.i(TAG, "KeyStore is available. Forcing master secret re-encryption to use it.");
          changeMasterSecretPassphrase(context, masterSecret, passphrase, attempt);
        } else if (allowMigration && hasKeyStoreSecret && !hasUnlockedDeviceRequiredKey &&
                   supportsUnlockedDeviceRequirement() && !isUnencryptedPassphrase(passphrase)) {
          migratePassphraseKey(context, masterSecret, passphrase, passphraseSalt, serializedParams, attempt);
        }

        checkCancelled(attempt);
        returned = true;
        return masterSecret;
      } finally {
        if (!returned) {
          masterSecret.destroy();
        }
      }
    } catch (BadPaddingException bpe) {
      throw new InvalidPassphraseException(bpe);
    } finally {
      secretKey.destroy();
    }
  }

  private static void migratePassphraseKey(Context context,
                                           MasterSecret masterSecret,
                                           char[] passphrase,
                                           byte[] passphraseSalt,
                                           String serializedParams,
                                           PassphraseAttempt attempt)
  {
    checkCancelled(attempt);
    if (isDeviceLocked(context)) {
      throw new DeviceLockedException();
    }

    SharedPreferences preferences = getSharedPreferences(context);
    Map<String, ?> previousPreferences = snapshotPassphrasePreferences(preferences);
    String previousAlias = retrieve(context, "keystore_alias", KEY_ALIAS_DEFAULT);
    String replacementAlias = UUID.randomUUID().toString();
    boolean keyStoreKeyCreated = false;
    boolean switchAuthorized = false;
    SecureSecretKeySpec replacementKey = null;

    try {
      stageAliasForRetirement(preferences, replacementAlias);
      checkCancelled(attempt);

      PassphraseBasedKdf kdf = new PassphraseBasedKdf();
      kdf.setParameters(serializedParams);
      kdf.setHmacKey(createPassphraseHmacKey(replacementAlias, hasStrongBox(context)));
      keyStoreKeyCreated = true;
      checkCancelled(attempt);
      configureHmacLockCheck(context, kdf);
      replacementKey = derivePassphraseKey(context, kdf, passphrase, passphraseSalt);
      checkCancelled(attempt);

      byte[] encryptionIV = generateIV();
      byte[] encryptionSecret = masterSecret.getEncryptionKey().getEncoded().clone();
      byte[] macSecret = masterSecret.getMacKey().getEncoded().clone();
      byte[] combinedSecrets = Util.combine(encryptionSecret, macSecret);
      Arrays.fill(encryptionSecret, (byte) 0);
      Arrays.fill(macSecret, (byte) 0);

      byte[] encryptedMasterSecret;
      byte[] verifiedSecrets = null;
      try {
        encryptedMasterSecret = encrypt(encryptionIV, combinedSecrets, replacementKey);
        verifiedSecrets = decrypt(encryptionIV, encryptedMasterSecret, replacementKey);
        if (!Arrays.equals(combinedSecrets, verifiedSecrets)) {
          throw new AssertionError("Replacement passphrase wrapper did not verify");
        }
      } catch (BadPaddingException e) {
        throw new AssertionError("Replacement passphrase wrapper did not verify", e);
      } finally {
        Arrays.fill(combinedSecrets, (byte) 0);
        if (verifiedSecrets != null) {
          Arrays.fill(verifiedSecrets, (byte) 0);
        }
      }

      if (isDeviceLocked(context)) {
        throw new DeviceLockedException();
      }
      checkCancelled(attempt);

      SharedPreferences.Editor editor = preferences.edit();
      editor.putString("encryption_iv", Base64.encodeWithPadding(encryptionIV));
      editor.putString("master_secret", Base64.encodeWithPadding(encryptedMasterSecret));
      editor.putBoolean("passphrase_initialized", true);
      editor.putBoolean("keystore_initialized", true);
      editor.putString("keystore_alias", replacementAlias);
      editor.putBoolean(KEYSTORE_UNLOCKED_DEVICE_REQUIRED, true);
      Set<String> aliasesToRetire = retrieveAliasesToRetire(preferences);
      aliasesToRetire.remove(replacementAlias);
      if (previousAlias != null && !previousAlias.equals(replacementAlias)) {
        aliasesToRetire.add(previousAlias);
      }
      writeAliasesToRetire(editor, aliasesToRetire);

      if (isDeviceLocked(context)) {
        throw new DeviceLockedException();
      }
      if (!attempt.authorizeDurableSwitch(deviceUnlockGate(context, replacementAlias))) {
        throw new CancellationException("Passphrase attempt was cancelled before save");
      }
      switchAuthorized = true;
      if (!editor.commit()) {
        boolean restored = restorePreferencesSynchronously(preferences, previousPreferences, replacementAlias);
        if (restored) {
          throw new PassphraseStorageException("Passphrase migration was not saved; the previous wrapper was restored");
        }
        throw new PassphrasePersistenceUncertainException("Passphrase migration could not be durably reconciled");
      }

      // The alias is recorded with the wrapper switch. If this process stops here, the next
      // explicit unlock retries deletion without falling back to the old key.
      retirePreviousKeyStoreAlias(context);
    } catch (RuntimeException | Error e) {
      if (!switchAuthorized && keyStoreKeyCreated) {
        deleteKeyStoreEntryBestEffort(replacementAlias);
      }
      throw e;
    } finally {
      if (replacementKey != null) {
        replacementKey.destroy();
      }
    }
  }

  private static void configureHmacLockCheck(Context context, PassphraseBasedKdf kdf) {
    if (kdf.getHmacKey() != null && supportsUnlockedDeviceRequirement()) {
      kdf.setHmacKeyUseDenied(failure -> failure == null ? isDeviceLocked(context) : requiresDeviceUnlock(failure));
    }
  }

  private static Runnable deviceUnlockGate(Context context, @Nullable String alias) {
    if (alias == null || !supportsUnlockedDeviceRequirement()) {
      return null;
    }
    return () -> {
      if (isDeviceLocked(context)) {
        throw new DeviceLockedException();
      }
    };
  }

  private static SecretKey createPassphraseHmacKey(String alias, boolean useStrongBox) {
    try {
      return KeyStoreHelper.createKeyStoreEntryHmac(alias,
                                                    useStrongBox,
                                                    supportsUnlockedDeviceRequirement());
    } catch (RuntimeException | AssertionError failure) {
      if (supportsUnlockedDeviceRequirement() && requiresDeviceUnlock(failure)) {
        throw new DeviceLockedException(failure);
      }
      throw failure;
    }
  }

  private static SecureSecretKeySpec derivePassphraseKey(Context context,
                                                         PassphraseBasedKdf kdf,
                                                         char[] passphrase,
                                                         byte[] salt)
  {
    try {
      SecureSecretKeySpec key = kdf.deriveKey(passphrase, salt);
      if (kdf.getHmacKey() != null && supportsUnlockedDeviceRequirement() && isDeviceLocked(context)) {
        key.destroy();
        throw new DeviceLockedException();
      }
      return key;
    } catch (PassphraseBasedKdf.HmacKeyUnavailableException e) {
      throw new DeviceLockedException(e);
    }
  }

  static boolean requiresDeviceUnlock(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      // Android may report a locked Keystore as this exception alone, without a KeyStoreException cause.
      if (cause instanceof UserNotAuthenticatedException) {
        return true;
      }
      if (Build.VERSION.SDK_INT >= 33 && cause instanceof KeyStoreException && ((KeyStoreException) cause).requiresUserAuthentication()) {
        return true;
      }
    }

    return false;
  }

  private static boolean supportsUnlockedDeviceRequirement() {
    return Build.VERSION.SDK_INT >= 35;
  }

  static boolean isDeviceLocked(Context context) {
    KeyguardManager keyguardManager = context.getSystemService(KeyguardManager.class);
    return keyguardManager != null && keyguardManager.isDeviceLocked();
  }

  private static void checkCancelled(PassphraseAttempt attempt) {
    if (attempt != null && attempt.isCancelled()) {
      throw new CancellationException("Passphrase attempt was cancelled");
    }
  }

  private static String getActiveKeyStoreAlias(SharedPreferences preferences) {
    if (!preferences.getBoolean("keystore_initialized", false)) {
      return null;
    }
    return preferences.getString("keystore_alias", KEY_ALIAS_DEFAULT);
  }

  private static Set<String> retrieveAliasesToRetire(SharedPreferences preferences) {
    Set<String> stored = preferences.getStringSet(KEYSTORE_ALIASES_TO_RETIRE, null);
    return stored == null ? new HashSet<>() : new HashSet<>(stored);
  }

  private static void writeAliasesToRetire(SharedPreferences.Editor editor, Set<String> aliases) {
    if (aliases.isEmpty()) {
      editor.remove(KEYSTORE_ALIASES_TO_RETIRE);
    } else {
      editor.putStringSet(KEYSTORE_ALIASES_TO_RETIRE, aliases);
    }
  }

  private static void stageAliasForRetirement(SharedPreferences preferences, String alias) {
    Set<String> aliases = retrieveAliasesToRetire(preferences);
    aliases.add(alias);
    if (!preferences.edit().putStringSet(KEYSTORE_ALIASES_TO_RETIRE, aliases).commit()) {
      throw new PassphraseStorageException("Could not stage a passphrase key alias");
    }
  }

  private static void retirePreviousKeyStoreAlias(Context context) {
    try {
      retirePreviousKeyStoreAliasInternal(context);
    } catch (RuntimeException | AssertionError e) {
      Log.w(TAG, "Could not reconcile passphrase key aliases", e);
    }
  }

  private static void retirePreviousKeyStoreAliasInternal(Context context) {
    SharedPreferences preferences = getSharedPreferences(context);
    Set<String> aliases = retrieveAliasesToRetire(preferences);
    if (aliases.isEmpty()) {
      return;
    }

    String activeAlias = getActiveKeyStoreAlias(preferences);
    Set<String> remaining = new HashSet<>();
    for (String alias : aliases) {
      if (alias.equals(activeAlias)) {
        continue;
      }
      try {
        KeyStoreHelper.deleteKeyStoreEntry(alias);
      } catch (RuntimeException | AssertionError e) {
        Log.w(TAG, "Could not retire an old passphrase key", e);
        remaining.add(alias);
      }
    }

    SharedPreferences.Editor editor = preferences.edit();
    writeAliasesToRetire(editor, remaining);
    if (!editor.commit()) {
      Log.w(TAG, "Could not persist passphrase key retirement state");
    }
  }

  private static boolean restorePreferencesSynchronously(SharedPreferences preferences,
                                                         Map<String, ?> previous,
                                                         @Nullable String stagedAlias)
  {
    Map<String, Object> expected = copyPassphrasePreferences(previous);
    if (stagedAlias != null) {
      Set<String> aliases = stringSetValue(expected.get(KEYSTORE_ALIASES_TO_RETIRE));
      aliases.add(stagedAlias);
      expected.put(KEYSTORE_ALIASES_TO_RETIRE, aliases);
    }

    SharedPreferences.Editor editor = preferences.edit();
    for (String key : passphrasePreferenceKeys()) {
      editor.remove(key);
    }
    for (Map.Entry<String, Object> entry : expected.entrySet()) {
      Object value = entry.getValue();
      if (value instanceof String) {
        editor.putString(entry.getKey(), (String) value);
      } else if (value instanceof Boolean) {
        editor.putBoolean(entry.getKey(), (Boolean) value);
      } else if (value instanceof Integer) {
        editor.putInt(entry.getKey(), (Integer) value);
      } else if (value instanceof Long) {
        editor.putLong(entry.getKey(), (Long) value);
      } else if (value instanceof Float) {
        editor.putFloat(entry.getKey(), (Float) value);
      } else if (value instanceof Set<?>) {
        @SuppressWarnings("unchecked") Set<String> strings = (Set<String>) value;
        editor.putStringSet(entry.getKey(), new HashSet<>(strings));
      }
    }
    boolean restored = editor.commit();
    boolean restorationConfirmed = restored && expected.equals(snapshotPassphrasePreferences(preferences));
    if (!restorationConfirmed) {
      markPassphrasePersistenceUncertain(preferences);
    }
    return restorationConfirmed;
  }

  private static void ensurePassphrasePersistenceCertain(SharedPreferences preferences) {
    synchronized (UNCERTAIN_PREFERENCES) {
      if (UNCERTAIN_PREFERENCES.contains(preferences)) {
        throw new PassphrasePersistenceUncertainException(
            "Passphrase persistence remains uncertain until preferences are reloaded after restart");
      }
    }
  }

  private static void markPassphrasePersistenceUncertain(SharedPreferences preferences) {
    synchronized (UNCERTAIN_PREFERENCES) {
      UNCERTAIN_PREFERENCES.add(preferences);
    }
  }

  private static Map<String, ?> snapshotPassphrasePreferences(SharedPreferences preferences) {
    Map<String, ?> allPreferences = preferences.getAll();
    Map<String, Object> snapshot = new HashMap<>();
    for (String key : passphrasePreferenceKeys()) {
      if (allPreferences.containsKey(key)) {
        Object value = allPreferences.get(key);
        snapshot.put(key, value instanceof Set<?> ? new HashSet<>((Set<?>) value) : value);
      }
    }
    return snapshot;
  }

  private static Map<String, Object> copyPassphrasePreferences(Map<String, ?> preferences) {
    Map<String, Object> copy = new HashMap<>();
    for (Map.Entry<String, ?> entry : preferences.entrySet()) {
      Object value = entry.getValue();
      copy.put(entry.getKey(), value instanceof Set<?> ? new HashSet<>((Set<?>) value) : value);
    }
    return copy;
  }

  @SuppressWarnings("unchecked")
  private static Set<String> stringSetValue(Object value) {
    return value instanceof Set<?> ? new HashSet<>((Set<String>) value) : new HashSet<>();
  }

  private static void deleteKeyStoreEntryBestEffort(String alias) {
    try {
      KeyStoreHelper.deleteKeyStoreEntry(alias);
    } catch (RuntimeException | AssertionError cleanupError) {
      Log.w(TAG, "Could not remove an unused passphrase key", cleanupError);
    }
  }

  private static String[] passphrasePreferenceKeys() {
    return new String[] {
        "passphrase_salt",
        "kdf_parameters",
        "kdf_elapsed",
        "encryption_iv",
        "master_secret",
        "passphrase_initialized",
        "keystore_initialized",
        "keystore_alias",
        KEYSTORE_UNLOCKED_DEVICE_REQUIRED,
        KEYSTORE_ALIASES_TO_RETIRE
    };
  }

  public static AsymmetricMasterSecret getAsymmetricMasterSecret(@NonNull  Context context,
                                                                 @Nullable MasterSecret masterSecret)
  {
    try {
      byte[] djbPublicBytes   = retrieve(context, ASYMMETRIC_LOCAL_PUBLIC_DJB);
      byte[] djbPrivateBytes  = retrieve(context, ASYMMETRIC_LOCAL_PRIVATE_DJB);

      MasterCipher masterCipher  = new MasterCipher(masterSecret);
      ECPublicKey  djbPublicKey  = masterCipher.decryptPublicKey(djbPublicBytes);
      ECPrivateKey djbPrivateKey = masterCipher.decryptPrivateKey(djbPrivateBytes);

      return new AsymmetricMasterSecret(djbPublicKey, djbPrivateKey);
    } catch (InvalidKeyException ike) {
      throw new SecurityException(ike);
    }
  }

  public static AsymmetricMasterSecret generateAsymmetricMasterSecret(Context context,
                                                                      MasterSecret masterSecret)
  {
    MasterCipher masterCipher = new MasterCipher(masterSecret);
    ECKeyPair    keyPair      = ECKeyPair.generate();

    if (!getSharedPreferences(context).edit()
        .putString(ASYMMETRIC_LOCAL_PUBLIC_DJB, Base64.encodeWithPadding(masterCipher.encryptPublicKey(keyPair.getPublicKey())))
        .putString(ASYMMETRIC_LOCAL_PRIVATE_DJB, Base64.encodeWithPadding(masterCipher.encryptPrivateKey(keyPair.getPrivateKey())))
        .commit()) {
      throw new AssertionError("failed to save preferences in MasterSecretUtil");
    }

    return new AsymmetricMasterSecret(keyPair.getPublicKey(), keyPair.getPrivateKey());
  }

  public static MasterSecret generateMasterSecret(Context context, char[] passphrase) {
    return generateMasterSecret(context, passphrase, null);
  }

  public static MasterSecret generateMasterSecret(Context context,
                                                  char[] passphrase,
                                                  PassphraseAttempt attempt)
  {
    byte[]       encryptionSecret = generateEncryptionSecret();
    byte[]       macSecret        = generateMacSecret();
    MasterSecret masterSecret     = new MasterSecret(encryptionSecret, macSecret);

    Arrays.fill(encryptionSecret, (byte) 0x00);
    Arrays.fill(macSecret, (byte)0x00);

    boolean stored = false;
    try {
      changeMasterSecretPassphrase(context, masterSecret, passphrase, attempt);
      checkCancelled(attempt);
      stored = true;
      return masterSecret;
    } finally {
      if (!stored) {
        masterSecret.destroy();
      }
    }
  }

  private static byte[] retrieve(Context context, String key) {
    SharedPreferences settings = getSharedPreferences(context);
    String encodedValue        = settings.getString(key, "");

    try {
      if (encodedValue == null) return new byte[0];
      else                      return Base64.decode(encodedValue);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static String retrieve(Context context, String key, String defaultValue) {
    SharedPreferences settings = getSharedPreferences(context);
    return settings.getString(key, defaultValue);
  }

  private static boolean retrieve(Context context, String key, boolean defaultValue) {
    SharedPreferences settings = getSharedPreferences(context);
    return settings.getBoolean(key, defaultValue);
  }

  private static long retrieve(Context context, String key, long defaultValue) {
    SharedPreferences settings = getSharedPreferences(context);
    return settings.getLong(key, defaultValue);
  }

  public static long getKdfElapsedTimeMillis(Context context) {
    return retrieve(context, "kdf_elapsed", 0);
  }

  public static boolean isPassphraseInitialized(Context context) {
    return retrieve(context, "passphrase_initialized", false);
  }

  public static boolean isKeyStoreInitialized(Context context) {
    return retrieve(context, "keystore_initialized", false);
  }

  public static char[] getUnencryptedPassphrase() {
    return UNENCRYPTED_PASSPHRASE.clone();
  }

  private static boolean isUnencryptedPassphrase(char[] passphrase) {
    return Arrays.equals(UNENCRYPTED_PASSPHRASE, passphrase);
  }

  private static SecureSecretKeySpec getUnencryptedKey() {
    return new SecureSecretKeySpec(new byte[32], "AES");
  }

  private static byte[] generateEncryptionSecret() {
    try {
      KeyGenerator generator = KeyGenerator.getInstance("AES");
      generator.init(256);

      SecretKey key = generator.generateKey();
      return key.getEncoded();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static byte[] generateMacSecret() {
    try {
      KeyGenerator generator = KeyGenerator.getInstance("HmacSHA256");

      SecretKey key = generator.generateKey();
      return key.getEncoded();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static byte[] generateSalt() {
    return Util.getSecretBytes(16);
  }

  private static byte[] generateIV() {
    return Util.getSecretBytes(12);
  }

  private static byte[] encrypt(byte[] iv, byte[] data, SecretKey secretKey) {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(128, iv));
      return cipher.doFinal(data);
    } catch (GeneralSecurityException e) {
      throw new AssertionError(e);
    }
  }

  private static byte[] decrypt(byte[] iv, byte[] data, SecretKey secretKey) throws BadPaddingException {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(128, iv));
      return cipher.doFinal(data);
    } catch (BadPaddingException bpe) {
      throw bpe;
    } catch (GeneralSecurityException e) {
      throw new AssertionError(e);
    }
  }

  private static boolean hasStrongBox(final Context context) {
    return Build.VERSION.SDK_INT >= 28 &&
           context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE);
  }

  private static SharedPreferences getSharedPreferences(@NonNull Context context) {
    return context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
  }
}
