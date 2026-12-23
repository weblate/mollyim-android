/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.preferences

import android.content.ActivityNotFoundException
import android.graphics.Typeface
import android.text.SpannableString
import android.text.style.StyleSpan
import androidx.preference.Preference
import androidx.preference.PreferenceGroup
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags

/**
 * A shortcut in the SOCKS5 settings to InviZible, whose Tor port matches the SOCKS5 defaults.
 *
 * InviZible also takes a start request by broadcast, but Android 12 and later stop it from starting Tor that way
 * unless it is exempt from battery optimization. Opening the app needs no setup.
 */
object InviZiblePreference {
  /** The F-Droid build. */
  const val PACKAGE = "pan.alexander.tordnscrypt.stable"

  @JvmStatic
  fun addTo(group: PreferenceGroup) {
    if (!CollieFlags.inviZibleProxy) return
    val context = group.context
    val launchIntent = context.packageManager.getLaunchIntentForPackage(PACKAGE) ?: return
    val label = context.getString(R.string.CollieInviZible__open)

    group.addPreference(
      Preference(context).apply {
        key = "open_invizible"
        isPersistent = false
        title = SpannableString(label).apply { setSpan(StyleSpan(Typeface.ITALIC), 0, length, 0) }
        setSummary(R.string.CollieInviZible__open_summary)
        setOnPreferenceClickListener { row ->
          try {
            context.startActivity(launchIntent)
          } catch (_: ActivityNotFoundException) {
            // InviZible was uninstalled while this screen was open.
            group.removePreference(row)
          }
          true
        }
      }
    )
  }
}
