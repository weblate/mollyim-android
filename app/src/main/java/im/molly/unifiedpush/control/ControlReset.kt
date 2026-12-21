package im.molly.unifiedpush.control

import android.content.Context
import im.molly.unifiedpush.UnifiedPushNotificationBuilder
import im.molly.unifiedpush.enrollment.PairingDistributorRegistration
import im.molly.unifiedpush.enrollment.PairingRegistrationGate
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.receiver.LockedPushState
import im.molly.unifiedpush.recovery.RemoteRecoveryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.signal.core.util.eventbus.EventBus
import org.signal.storage.keyvalue.KeyValuePersistenceException
import org.thoughtcrime.securesms.ApplicationContext
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.events.PushServiceEvent
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.UnifiedPushControlJob
import org.thoughtcrime.securesms.jobs.UnifiedPushHealthJob
import org.thoughtcrime.securesms.keyvalue.SettingsValues.ForceWebsocketMode
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.main.setup.SetupStatusRepository
import org.thoughtcrime.securesms.service.KeyCachingService
import org.unifiedpush.android.connector.UnifiedPush

object ControlReset {
  /**
   * The encrypted enrollment no longer applies (its linked device or server is gone): forgets the control record and
   * clears the flag the receiver reads while locked, so a recreated stock device is not refused plaintext wakes.
   * The replay state stays, because the contract forbids lowering its clock mark.
   */
  @JvmStatic
  fun discard(context: Context) {
    SignalStore.unifiedpush.clearControl()
    SignalStore.unifiedpush.commitV4ReceiverStates(null, null)
    LockedPushState.setEncryptedEnrollment(context, false)
    if (CollieFlags.remoteRecovery) {
      RemoteRecoveryStore.onAccountOrReceiverReset(context)
    }
  }

  /** A provider change discards its keys and epochs but never decreases a retained v3 import sequence. */
  @JvmStatic
  fun discardForServerChange(context: Context) {
    val cleared = SignalStore.unifiedpush.clearControlForServerChange()
    if (ReceiverControlState.parse(SignalStore.unifiedpush.v4ReceiverState) != null) {
      // The v4 key belongs to the paired bridge. Keep the receiver encrypted while the local
      // provider endpoint is reconciled with that bridge.
      LockedPushState.setEncryptedEnrollment(context, true)
    } else if (cleared) {
      LockedPushState.setEncryptedEnrollment(context, false)
    }
  }

  /** Explicit user recovery after server removal when the local control record is corrupt. */
  @JvmStatic
  fun recoverCorrupt(context: Context): Boolean {
    val cleared = SignalStore.unifiedpush.clearCorruptControlAfterServerRemoval()
    if (cleared) LockedPushState.setEncryptedEnrollment(context, false)
    return cleared
  }

  private sealed interface LinkedV4ResetOutcome {
    data object Skipped : LinkedV4ResetOutcome
    data object Cleared : LinkedV4ResetOutcome
    data class Failed(val failure: KeyValuePersistenceException) : LinkedV4ResetOutcome
  }

  /**
   * Clears stale local v4 receiver, pairing, control, locked-push, and health-warning state on a linked device
   * so it can re-pair with a fresh `add_receiver` QR. Revoking the bridge itself remains a primary-phone action,
   * and encrypted-push replay history is always preserved.
   */
  suspend fun resetLinkedV4ReceiverLocally(context: Context): Boolean {
    val allowed = synchronized(UnifiedPushLifecycle.monitor) {
      !KeyCachingService.isLocked() && SignalStore.account.isLinkedDevice
    }
    if (!allowed) return false

    return withContext(NonCancellable) {
      val outcome = UnifiedPushAccountTransition.withTransition(
        readyAfter = { UnifiedPushAccountTransition.hasCoherentRegisteredContext() && !KeyCachingService.isLocked() },
      ) {
        synchronized(UnifiedPushLifecycle.monitor) {
          if (KeyCachingService.isLocked() || !SignalStore.account.isLinkedDevice) {
            return@synchronized LinkedV4ResetOutcome.Skipped
          }
          val values = SignalStore.unifiedpush
          val activeGate = PairingRegistrationGate.current()
          val savedConfirmation = LockedPushState.peekPairingConfirmation(context)
          val binding = values.pairingEndpointBinding
          val currentEndpointInstance = values.endpointInstance
          val protectedInstance = LockedPushState.protectedPairingInstance(context)
          val protectedDistributor = LockedPushState.protectedPairingDistributor(context)
          val savedDistributor = UnifiedPush.getSavedDistributor(context)
          val switchDeliveryToWebSocket =
            SignalStore.settings.preferredNotificationMethod == NotificationDeliveryMethod.UNIFIEDPUSH

          val instancesToUnregister = linkedSetOf<Pair<String, String>>()
          if (binding != null) {
            instancesToUnregister += binding.distributorId to binding.instance
          } else if (savedDistributor != null && (values.endpoint != null || currentEndpointInstance != null)) {
            instancesToUnregister += savedDistributor to (currentEndpointInstance ?: "default")
          }
          if (savedDistributor != null) {
            ReceiverControlState.parse(values.v4ReceiverState)?.instance
              ?.takeIf(PairingRegistrationGate::isPairingInstance)
              ?.let { instancesToUnregister += savedDistributor to it }
            ReceiverControlState.parse(values.v4PendingReceiverState)?.instance
              ?.takeIf(PairingRegistrationGate::isPairingInstance)
              ?.let { instancesToUnregister += savedDistributor to it }
          }
          if (protectedInstance != null && protectedDistributor != null) {
            instancesToUnregister += protectedDistributor to protectedInstance
          }
          if (savedConfirmation != null) {
            instancesToUnregister += savedConfirmation.distributor to savedConfirmation.instance
          }

          try {
            values.clearLocalV4RelayState(switchDeliveryToWebSocket = switchDeliveryToWebSocket)
          } catch (failure: KeyValuePersistenceException) {
            return@synchronized LinkedV4ResetOutcome.Failed(failure)
          }

          if (activeGate != null) {
            PairingRegistrationGate.cancel(activeGate.binding.instance)
            PairingDistributorRegistration.discard(context, activeGate.binding)
            instancesToUnregister.remove(activeGate.binding.distributorId to activeGate.binding.instance)
          }

          if (switchDeliveryToWebSocket &&
            SignalStore.settings.preferredNotificationMethod == NotificationDeliveryMethod.UNIFIEDPUSH
          ) {
            SignalStore.settings.preferredNotificationMethod = NotificationDeliveryMethod.WEBSOCKET
          }
          if (SignalStore.settings.forceWebsocketMode == ForceWebsocketMode.ENABLED_AUTOMATICALLY) {
            SignalStore.settings.forceWebsocketMode = ForceWebsocketMode.DISABLED_AUTOMATICALLY
          }

          LockedPushState.clearForLocalReset(context)
          if (CollieFlags.remoteRecovery) {
            RemoteRecoveryStore.onAccountOrReceiverReset(context)
          }

          for ((distributor, instance) in instancesToUnregister) {
            val currentSaved = UnifiedPush.getSavedDistributor(context)
            if (currentSaved == distributor) {
              runCatching { UnifiedPush.unregisterApp(context, instance) }
            } else {
              runCatching {
                UnifiedPush.unregisterApp(PairingDistributorRegistration.BroadcastContext(context, distributor), instance)
              }
            }
          }
          if (savedDistributor != null && UnifiedPush.getSavedDistributor(context) == null) {
            runCatching { UnifiedPush.saveDistributor(context, savedDistributor) }
          }
          LinkedV4ResetOutcome.Cleared
        }
      }

      when (outcome) {
        is LinkedV4ResetOutcome.Failed -> throw outcome.failure
        LinkedV4ResetOutcome.Skipped -> false
        LinkedV4ResetOutcome.Cleared -> {
          if (AppDependencies.isInitialized) {
            AppDependencies.jobManager.cancelAllInQueue(UnifiedPushControlJob.KEY)
            AppDependencies.jobManager.cancelAllInQueue(UnifiedPushHealthJob.KEY)
            runCatching { UnifiedPushNotificationBuilder(context).clearAlerts(clearRegistrationFailure = true) }
            (context.applicationContext as? ApplicationContext)?.let { app ->
              withContext(Dispatchers.Main.immediate) {
                app.updatePushNotificationServices()
              }
            }
            AppDependencies.resetNetwork(true)
            SetupStatusRepository.refresh()
          }
          EventBus.default.post(PushServiceEvent)
          true
        }
      }
    }
  }
}
