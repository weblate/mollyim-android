/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.util;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StyleRes;

import org.thoughtcrime.securesms.R;

/**
 * Gives an Activity the user's chosen theme when it does not set one itself.
 * <p>
 * Only Activities declared with the common full-screen day/night style are covered. Transparent, always-dark and other
 * special windows keep the style from the manifest.
 */
public final class DefaultActivityTheme extends DynamicNoActionBarTheme {

  private DefaultActivityTheme() {}

  /** @return the theme to call {@link #onResume} on, or null when the Activity chose its own or needs none. */
  public static @Nullable DefaultActivityTheme applyIfUnset(@NonNull Activity activity) {
    if (DynamicTheme.isApplied(activity) || !covers(getManifestTheme(activity))) {
      return null;
    }

    DefaultActivityTheme theme = new DefaultActivityTheme();
    theme.onCreate(activity);
    return theme;
  }

  public static boolean covers(@StyleRes int manifestTheme) {
    return manifestTheme == R.style.Theme_Signal_DayNight_NoActionBar;
  }

  private static @StyleRes int getManifestTheme(@NonNull Activity activity) {
    try {
      ActivityInfo info = activity.getPackageManager().getActivityInfo(activity.getComponentName(), 0);
      return info.getThemeResource();
    } catch (PackageManager.NameNotFoundException e) {
      return 0;
    }
  }
}
