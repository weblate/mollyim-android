package org.thoughtcrime.securesms.util;

import android.content.Context;
import android.content.SharedPreferences;

import org.thoughtcrime.securesms.BuildConfig;
import org.thoughtcrime.securesms.account.AccountStorage;

public class SecurePreferenceManager {

  public static SharedPreferences getSecurePreferences(Context context) {
    return AccountStorage.getLegacySecurePreferences(context);
  }

  public static String getSecurePreferencesName() {
    return BuildConfig.APPLICATION_ID;
  }
}
