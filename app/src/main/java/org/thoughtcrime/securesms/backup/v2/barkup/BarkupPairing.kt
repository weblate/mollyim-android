/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.LocalBackupListener
import java.io.IOException

/** Connects this phone to a computer. The scanned, pasted and pushed offers all end up here. */
internal object BarkupPairing {

  /**
   * Uses [offer] once and turns on backups to its server. An earlier connection stays until the new server has accepted
   * the token and the new connection is stored.
   *
   * @param checkBeforeNetwork Runs before each connection attempt. It throws to stop.
   * @param guardStore Runs the action it gets, which stores the connection, or returns false to discard the answer.
   */
  suspend fun connect(
    context: Context,
    offer: BarkupOffer,
    attempt: CollieBarkupValues.PairingAttempt,
    checkBeforeNetwork: () -> Unit = {},
    guardStore: (() -> Boolean) -> Boolean = { store -> store() }
  ) {
    val credentials = BarkupClient(offer.api, checkActive = checkBeforeNetwork, privateRoutes = offer.privateRoutes).redeemCancellable(offer)
    withContext(Dispatchers.IO) {
      currentCoroutineContext().ensureActive()
      var replaced: String? = null
      val stored = guardStore {
        replaced = SignalStore.collieBarkup.enrollment(attempt.account)?.id
        SignalStore.collieBarkup.enable(attempt, offer.api, credentials) { CollieRemoteArchiveJob.account() }
      }
      if (!stored) throw IOException("Barkup pairing was interrupted")
      replaced?.let(CollieRemoteArchiveJob::discardWork)
      CollieRemoteArchiveJob.enqueue()
      LocalBackupListener.schedule(context.applicationContext)
    }
  }
}
