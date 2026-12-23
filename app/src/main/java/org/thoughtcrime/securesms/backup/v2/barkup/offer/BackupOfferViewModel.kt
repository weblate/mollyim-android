/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupHttpException
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupPairing
import org.thoughtcrime.securesms.components.settings.app.backups.local.BackupBlocker
import org.thoughtcrime.securesms.components.settings.app.backups.local.usesOnDeviceBackupsScreen
import org.signal.appsettings.routes.AppSettingsRoute
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException

/** One backup request on screen. Everything it knows, also the typed number, lives in memory only. */
internal class BackupOfferViewModel(private val context: Context, private val gate: BackupOfferGate = BackupOffers.gate) : ViewModel() {
  companion object {
    private val TAG = Log.tag(BackupOfferViewModel::class)
  }

  sealed interface State {
    data object Loading : State

    data class Asking(
      val address: String,
      val tunnel: String?,
      val replaces: String?,
      val number: String = "",
      val triesLeft: Int? = null,
      val connecting: Boolean = false
    ) : State {
      val canConnect: Boolean get() = !connecting && number.length == BackupOfferGate.CODE_LENGTH
    }

    /** Nothing to answer, or not yet. */
    data class Message(@StringRes val text: Int) : State
    data object Connected : State
  }

  private val internalState = MutableStateFlow<State>(State.Loading)
  val state: StateFlow<State> = internalState

  private var offerId: String? = null
  private var expiresAt = 0L
  private var attempt: BackupOfferGate.Attempt? = null

  init {
    viewModelScope.launch {
      gate.changes.collect {
        val asking = internalState.value as? State.Asking ?: return@collect
        val id = offerId ?: return@collect
        if (!asking.connecting && !gate.isWaiting(id)) {
          end(if (System.currentTimeMillis() / 1000 >= expiresAt) BackupOfferGate.Ended.EXPIRED else BackupOfferGate.Ended.GONE)
        }
      }
    }
  }

  /** The screen for [id] became visible. */
  fun onVisible(id: String) {
    if (attempt != null) return
    val previous = internalState.value
    if (id == offerId && (previous is State.Message || previous is State.Connected)) return
    if (id != offerId) onHidden()

    val typed = (previous as? State.Asking)?.takeIf { id == offerId }
    offerId = id
    when (val opened = gate.open(id, viewer = this)) {
      is BackupOfferGate.Opened.Unavailable -> end(opened.why)
      is BackupOfferGate.Opened.Showing -> {
        expiresAt = opened.request.expiresAt
        val blocker = whatToDoFirst()
        if (blocker != null) {
          internalState.value = State.Message(blocker)
          gate.decline(id)
        } else {
          internalState.value = State.Asking(opened.request.address, opened.request.tunnel, currentServer(), typed?.number.orEmpty(), typed?.triesLeft)
        }
      }
    }
  }

  fun onHidden() {
    offerId?.let { gate.hide(it, viewer = this) }
  }

  fun onNumberChanged(entry: String) {
    val asking = internalState.value as? State.Asking ?: return
    if (!asking.connecting) internalState.value = asking.copy(number = entry.filter { it in '0'..'9' }.take(BackupOfferGate.CODE_LENGTH))
  }

  fun onDecline() {
    offerId?.let(gate::decline)
  }

  fun onConnect() {
    val asking = internalState.value as? State.Asking ?: return
    val id = offerId ?: return
    if (!asking.canConnect) return
    when (val answer = gate.confirm(id, asking.number)) {
      BackupOfferGate.Confirmation.NotSixDigits -> Unit
      is BackupOfferGate.Confirmation.WrongNumber -> internalState.value = asking.copy(number = "", triesLeft = answer.triesLeft)
      is BackupOfferGate.Confirmation.Unavailable -> end(answer.why)
      is BackupOfferGate.Confirmation.Accepted -> {
        attempt = answer.attempt
        internalState.value = asking.copy(number = "", triesLeft = null, connecting = true)
        viewModelScope.launch { connect(answer.attempt) }
      }
    }
  }

  private suspend fun connect(current: BackupOfferGate.Attempt) {
    try {
      val pairing = SignalStore.collieBarkup.beginPairing(current.owner.account)
      coroutineScope {
        val connection = async {
          BarkupPairing.connect(
            context = context,
            offer = current.offer,
            attempt = pairing,
            checkBeforeNetwork = { gate.checkBeforeNetwork(current) },
            guardStore = { store -> gate.finish(current, store) }
          )
        }
        // Stops the request to the server as soon as the attempt is cancelled. That can happen on the main thread and with
        // the lock held, so closing the connection is left to another thread.
        val watcher = launch(Dispatchers.IO) {
          current.awaitCancelled()
          connection.cancel()
        }
        connection.await()
        watcher.cancel()
      }
      internalState.value = State.Connected
    } catch (e: CancellationException) {
      currentCoroutineContext().ensureActive()
      end(BackupOfferGate.Ended.GONE)
    } catch (e: BackupOfferGate.AttemptEnded) {
      end(e.why)
    } catch (e: IOException) {
      Log.w(TAG, "Could not connect to the offered computer: ${e.javaClass.simpleName}")
      internalState.value = State.Message(
        when {
          e is BarkupHttpException && e.status == 403 -> R.string.BarkupOffer__used
          e is SocketException || e is InterruptedIOException || e is UnknownHostException -> R.string.BarkupOffer__unreachable
          else -> R.string.BarkupOffer__failed
        }
      )
    } finally {
      gate.cancel(current)
      attempt = null
    }
  }

  override fun onCleared() {
    attempt?.let(gate::cancel)
    onHidden()
  }

  private fun end(why: BackupOfferGate.Ended) {
    internalState.value = State.Message(
      when (why) {
        BackupOfferGate.Ended.GONE -> R.string.BarkupOffer__gone
        BackupOfferGate.Ended.EXPIRED -> R.string.BarkupOffer__expired
        BackupOfferGate.Ended.WRONG_NUMBERS -> R.string.BarkupOffer__wrong_numbers
      }
    )
  }

  private fun whatToDoFirst(): Int? = when (BackupBlocker.current(context)) {
    BackupBlocker.UNREGISTERED -> R.string.BarkupOffer__first_register
    BackupBlocker.UPDATE_REQUIRED -> R.string.BarkupOffer__first_update
    null -> if (AppSettingsRoute.BackupsRoute.Local().usesOnDeviceBackupsScreen()) null else R.string.BarkupOffer__first_new_format
  }

  private fun currentServer(): String? {
    val api = CollieRemoteArchiveJob.account()?.let(SignalStore.collieBarkup::enrollment)?.api ?: return null
    return api.newBuilder().encodedPath("/").build().toString().removeSuffix("/")
  }
}
