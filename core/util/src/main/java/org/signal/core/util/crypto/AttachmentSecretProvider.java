/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.core.util.crypto;


import android.content.Context;

import androidx.annotation.NonNull;

import java.security.SecureRandom;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * A provider that is responsible for creating or retrieving the AttachmentSecret model.
 * <p>
 * On modern Android, the serialized secrets are themselves encrypted using a key that lives
 * in the system KeyStore, for whatever that is worth.
 */
public class AttachmentSecretProvider {

  private static final Map<AttachmentSecretStore, AttachmentSecretProvider> PROVIDERS = new IdentityHashMap<>();

  public static AttachmentSecretProvider getInstance(@NonNull Context context, @NonNull AttachmentSecretStore secretStore) {
    if (secretStore instanceof ProviderOwner) {
      return ((ProviderOwner) secretStore).getAttachmentSecretProvider(context);
    }
    synchronized (PROVIDERS) {
      AttachmentSecretProvider provider = PROVIDERS.get(secretStore);
      if (provider == null) {
        Context appContext = context.getApplicationContext();
        provider = new AttachmentSecretProvider(appContext != null ? appContext : context, secretStore, KEYSTORE_SEALER);
        PROVIDERS.put(secretStore, provider);
      }
      return provider;
    }
  }

  public interface ProviderOwner {
    AttachmentSecretProvider getAttachmentSecretProvider(@NonNull Context context);
  }

  public interface Sealer {
    String seal(byte[] secret);
    byte[] unseal(String secret);
  }

  public static final Sealer KEYSTORE_SEALER = new Sealer() {
    public String seal(byte[] secret) { return KeyStoreHelper.seal(secret).serialize(); }
    public byte[] unseal(String secret) { return KeyStoreHelper.unseal(KeyStoreHelper.SealedData.fromString(secret)); }
  };

  private final Context               context;
  private final AttachmentSecretStore secretStore;

  private AttachmentSecret attachmentSecret;
  private final Sealer sealer;
  private boolean pendingEncryptedCommit;
  private boolean pendingLegacyClear;

  public AttachmentSecretProvider(@NonNull Context context, @NonNull AttachmentSecretStore secretStore, @NonNull Sealer sealer) {
    this.context = context;
    this.secretStore = secretStore;
    this.sealer = sealer;
  }

  /**
   * Because we need this store when we initialize the database, we have a separate method here to allow the app to pass in the concrete [AttachmentSecretStore]
   * so that we don't need to reply on [CoreUtilDependencies] which isn't initialized at the time.
   */
  public AttachmentSecret getOrCreateAttachmentSecret() {
    synchronized (secretStore) {
      if (attachmentSecret != null) return attachmentSecret;

      String unencryptedSecret = secretStore.getAttachmentUnencryptedSecret(context);
      String encryptedSecret   = secretStore.getAttachmentEncryptedSecret(context);

      if      (unencryptedSecret != null) attachmentSecret = getUnencryptedAttachmentSecret(context, unencryptedSecret);
      else if (encryptedSecret != null)   attachmentSecret = getEncryptedAttachmentSecret(encryptedSecret);
      else                                attachmentSecret = createAndStoreAttachmentSecret(context);

      return attachmentSecret;
    }
  }

  private AttachmentSecret getUnencryptedAttachmentSecret(@NonNull Context context, @NonNull String unencryptedSecret)
  {
    AttachmentSecret attachmentSecret = AttachmentSecret.fromString(unencryptedSecret);

    writeEncryptedSecret(sealer.seal(attachmentSecret.serialize().getBytes()));
    pendingLegacyClear = true;
    secretStore.setAttachmentUnencryptedSecret(context, null);
    pendingLegacyClear = false;

    return attachmentSecret;
  }

  private AttachmentSecret getEncryptedAttachmentSecret(@NonNull String serializedEncryptedSecret) {
    AttachmentSecret secret = AttachmentSecret.fromString(new String(sealer.unseal(serializedEncryptedSecret)));
    if (pendingEncryptedCommit) writeEncryptedSecret(serializedEncryptedSecret);
    if (pendingLegacyClear) {
      secretStore.setAttachmentUnencryptedSecret(context, null);
      pendingLegacyClear = false;
    }
    return secret;
  }

  private AttachmentSecret createAndStoreAttachmentSecret(@NonNull Context context) {
    SecureRandom random = new SecureRandom();
    byte[]       secret = new byte[32];
    random.nextBytes(secret);

    AttachmentSecret attachmentSecret = new AttachmentSecret(null, null, secret);
    storeAttachmentSecret(context, attachmentSecret);

    return attachmentSecret;
  }

  private void storeAttachmentSecret(@NonNull Context context, @NonNull AttachmentSecret attachmentSecret) {
    writeEncryptedSecret(sealer.seal(attachmentSecret.serialize().getBytes()));
  }

  private void writeEncryptedSecret(@NonNull String secret) {
    pendingEncryptedCommit = true;
    secretStore.setAttachmentEncryptedSecret(context, secret);
    pendingEncryptedCommit = false;
  }
}
