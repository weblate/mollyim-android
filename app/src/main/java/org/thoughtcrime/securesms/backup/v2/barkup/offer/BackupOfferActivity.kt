/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.ui.viewModel
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.PassphraseRequiredActivity
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.util.DynamicNoActionBarTheme

/** Shows a computer's request to back up this phone, once the app is unlocked. Its intent holds the offer's ID and nothing else. */
class BackupOfferActivity : PassphraseRequiredActivity() {

  private val theme = DynamicNoActionBarTheme()
  private val viewModel: BackupOfferViewModel by viewModel { BackupOfferViewModel(applicationContext) }

  override fun onPreCreate() {
    theme.onCreate(this)
  }

  override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
    if (!CollieFlags.barkupRemoteBackup) {
      finish()
      return
    }

    setContent {
      val state by viewModel.state.collectAsStateWithLifecycle()

      BackHandler(enabled = (state as? BackupOfferViewModel.State.Asking)?.connecting == true) {}
      LaunchedEffect(state) {
        if (state == BackupOfferViewModel.State.Connected) {
          BackupOffers.showBarkupNext()
          applicationContext.startActivities(arrayOf(MainActivity.clearTop(this@BackupOfferActivity), AppSettingsActivity.backups(this@BackupOfferActivity)))
          finish()
        }
      }

      SignalTheme {
        BackupOfferScreen(
          state = state,
          onNumberChanged = viewModel::onNumberChanged,
          onConnect = viewModel::onConnect,
          onNotNow = {
            viewModel.onDecline()
            finish()
          },
          onClose = ::finish
        )
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
  }

  override fun onStart() {
    super.onStart()
    if (!isFinishing && CollieFlags.barkupRemoteBackup) viewModel.onVisible(intent.getStringExtra(OFFER_ID).orEmpty())
  }

  override fun onResume() {
    super.onResume()
    theme.onResume(this)
    // A new notification can replace the intent of an activity that is only paused.
    if (!isFinishing && CollieFlags.barkupRemoteBackup) viewModel.onVisible(intent.getStringExtra(OFFER_ID).orEmpty())
  }

  override fun onStop() {
    if (CollieFlags.barkupRemoteBackup) viewModel.onHidden()
    super.onStop()
  }

  companion object {
    private const val OFFER_ID = "offer_id"

    fun createIntent(context: Context, offerId: String): Intent {
      return Intent(context, BackupOfferActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(OFFER_ID, offerId)
    }
  }
}
