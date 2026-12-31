/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.jobs

import im.molly.unifiedpush.control.ReceiverControlState
import im.molly.unifiedpush.recovery.RemoteErase
import im.molly.unifiedpush.recovery.RemoteEraseProtocol
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Tells the owner's computer about this phone's remote lock and erase pairing, or a change to it, through this
 * account's own CollieSocket device. Without a Signal account or a paired push receiver there is no such route, and
 * the user can copy the details from the settings screen instead.
 */
class RemoteEraseOfferJob private constructor(parameters: Parameters) : BaseJob(parameters) {

  private constructor() : this(
    Parameters.Builder()
      .setQueue(KEY)
      .addConstraint(NetworkConstraint.KEY)
      .setMaxAttempts(10)
      .setLifespan(TimeUnit.HOURS.toMillis(24))
      .build(),
  )

  override fun serialize(): ByteArray? = null

  override fun getFactoryKey(): String = KEY

  // The next unlock tries again.
  override fun onFailure() = Unit

  override fun onShouldRetry(e: Exception): Boolean = e is IOException

  public override fun onRun() {
    val pairing = RemoteErase.offerToSend(context) ?: return
    if (!SignalStore.account.isRegistered || SignalStore.account.isUnauthorizedReceived) return
    val receiver = ReceiverControlState.parse(SignalStore.unifiedpush.v4ReceiverState)
      ?.takeIf { it.confirmed && it.accountId == pairing.accountId } ?: return
    val offer = pairing.signedOffer() ?: return
    val frame = RemoteEraseProtocol.sealOffer(offer, pairing.accountId, receiver.bridgeDeviceId, receiver.receiverId, receiver.controlKey)
    if (!RemoteErase.isOfferStillCurrent(context, pairing)) return
    try {
      AppDependencies.signalServiceMessageSender.sendControlMessage(
        pairing.accountId,
        SignalStore.account.deviceId,
        receiver.bridgeDeviceId,
        frame,
      )
    } catch (e: Exception) {
      throw e as? IOException ?: IOException("Remote erase offer could not be sent", e)
    }
    RemoteErase.onOfferSent(pairing)
    Log.i(TAG, "Remote erase offer sent.")
  }

  class Factory : Job.Factory<RemoteEraseOfferJob> {
    override fun create(parameters: Parameters, serializedData: ByteArray?) = RemoteEraseOfferJob(parameters)
  }

  companion object {
    private val TAG = Log.tag(RemoteEraseOfferJob::class.java)
    const val KEY = "RemoteEraseOfferJob"

    fun enqueue() {
      AppDependencies.jobManager.cancelAllInQueue(KEY)
      AppDependencies.jobManager.add(RemoteEraseOfferJob())
    }
  }
}
