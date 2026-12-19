package im.molly.unifiedpush.enrollment

import android.content.Context
import im.molly.unifiedpush.components.settings.app.notifications.updateMollySocket
import im.molly.unifiedpush.control.ImportIntent
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.model.MollySocket
import im.molly.unifiedpush.receiver.LockedPushState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.KeyCachingService
import org.signal.core.util.concurrent.SignalDispatchers
import org.unifiedpush.android.connector.UnifiedPush
import org.json.JSONArray
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext

/** Binds a user-confirmed disclosure to the account and configuration that the screen actually displayed. */
object RelayDisclosure {

  internal data class Configuration(
    val manual: Boolean,
    val url: String?,
    val vapid: String?,
    val deliveryMethod: NotificationDeliveryMethod,
    val distributor: String?,
  )

  class Snapshot internal constructor(
    internal val generation: Long,
    internal val account: UnifiedPushAccountTransition.AccountContext,
    internal val configuration: Configuration,
    internal val intents: List<ImportIntent>,
  ) {
    override fun toString() = "RelayDisclosure.Snapshot(generation=$generation)"
  }

  /** A fresh process can match a pending import to its original account and route without its old generation. */
  internal fun pairingScopeDigest(snapshot: Snapshot): String {
    val account = snapshot.account
    val config = snapshot.configuration
    val fields = JSONArray(listOf(
      account.accountId, account.localDeviceId, account.endpoint, account.endpointP256dh, account.endpointAuth,
      account.instance, config.manual, config.url, config.vapid, config.deliveryMethod.name, config.distributor,
    )).toString().toByteArray(Charsets.UTF_8)
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(fields))
  }

  /** Contains no password or endpoint keys. Ordinary endpoint registration may advance the lifecycle generation. */
  data class RefreshAuthorization internal constructor(
    val processId: String,
    val accountId: String,
    val localDeviceId: Int,
    val manual: Boolean,
    val url: String?,
    val vapid: String?,
    val deliveryMethod: NotificationDeliveryMethod,
  ) {
    override fun toString() = "RelayDisclosure.RefreshAuthorization(localDeviceId=$localDeviceId)"
  }

  /** Capture alongside the rendered settings state, never at a delayed positive-button callback. */
  fun capture(context: Context = AppDependencies.application): Snapshot? = synchronized(UnifiedPushLifecycle.monitor) {
    if (!UnifiedPushLifecycle.isReadyLocked() || KeyCachingService.isLocked() || SignalStore.account.isUnauthorizedReceived) return@synchronized null
    val account = UnifiedPushAccountTransition.captureContextLocked() ?: return@synchronized null
    Snapshot(
      generation = UnifiedPushLifecycle.currentGeneration(),
      account = account,
      configuration = configuration(context),
      intents = SignalStore.unifiedpush.controlStateRead.stateOrNull?.intents?.toList() ?: emptyList(),
    )
  }

  fun runIfCurrent(snapshot: Snapshot?, action: () -> Unit): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    if (snapshot == null || !matchesLocked(snapshot, requireReadyGeneration = true)) return@synchronized false
    action()
    true
  }

  /** Rechecks the same consented account and settings while a coordinated lifecycle transition is in progress. */
  internal fun matchesDuringTransition(snapshot: Snapshot?): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    snapshot != null && matchesLocked(snapshot, requireReadyGeneration = false)
  }

  /** Drain credentialed work before changing its destination; a stale or cancelled dialog commits nothing. */
  suspend fun selectRelay(
    snapshot: Snapshot?,
    relay: MollySocket,
    deliveryMethod: NotificationDeliveryMethod? = null,
  ): RefreshAuthorization? = selectRelay(snapshot, relay, deliveryMethod, currentCoroutineContext())

  private suspend fun selectRelay(
    snapshot: Snapshot?,
    relay: MollySocket,
    deliveryMethod: NotificationDeliveryMethod?,
    caller: CoroutineContext,
  ): RefreshAuthorization? {
    if (snapshot == null || !runIfCurrent(snapshot) {}) return null
    // Once admitted, even a cancelled screen must finish the transition and clear its incomplete marker.
    return withContext(NonCancellable) {
      try {
        UnifiedPushAccountTransition.withTransition(expectedGeneration = snapshot.generation) {
          synchronized(UnifiedPushLifecycle.monitor) {
            if (!caller.isActive || !matchesLocked(snapshot, requireReadyGeneration = false)) {
              null
            } else {
              val old = snapshot.configuration
              val oldUrl = old.url?.toHttpUrlOrNull()?.toString() ?: old.url
              val newUrl = (relay as? MollySocket.WebServer)?.url
              val destinationChanged = old.manual != (relay is MollySocket.AirGapped) ||
                oldUrl != (newUrl?.toHttpUrlOrNull()?.toString() ?: newUrl) || old.vapid != relay.vapid
              // The receiver records and applies endpoints under the same monitor. Invalidate a
              // buffered endpoint before changing its destination, including after a restart.
              if (destinationChanged && !LockedPushState.discardPending(AppDependencies.application)) return@synchronized null
              if (destinationChanged) {
                val values = SignalStore.unifiedpush
                LockedPushState.peekPairingConfirmation(AppDependencies.application)?.let {
                  LockedPushState.clearPairingConfirmation(AppDependencies.application, it.sessionId)
                }
                val pairing = values.pairingEndpointBinding
                if (pairing != null) {
                  if (UnifiedPush.getSavedDistributor(AppDependencies.application) == pairing.distributorId) {
                    runCatching {
                      val context = AppDependencies.application
                      UnifiedPush.unregisterApp(context, pairing.instance)
                      if (UnifiedPush.getSavedDistributor(context) == null) {
                        UnifiedPush.saveDistributor(context, pairing.distributorId)
                      }
                    }
                  }
                  values.setEndpointRegistration(null, null, null, null)
                  LockedPushState.setProtectedPairingRoute(AppDependencies.application, null, null)
                }
              }
              SignalStore.unifiedpush.updateMollySocket(relay)
              if (deliveryMethod != null) SignalStore.settings.preferredNotificationMethod = deliveryMethod
              refreshAuthorizationLocked(snapshot.account)
            }
          }
        }
      } catch (_: UnifiedPushLifecycle.StaleLifecycleGenerationException) {
        null
      }
    }
  }

  /** Schedule the authorized refresh after a committed selection, independent of UI readiness. */
  suspend fun selectRelayAndSchedule(
    snapshot: Snapshot?,
    relay: MollySocket,
    deliveryMethod: NotificationDeliveryMethod? = null,
    onCurrent: (RefreshAuthorization) -> Unit,
  ): Boolean {
    val caller = currentCoroutineContext()
    return withContext(NonCancellable) {
      val authorization = withContext(SignalDispatchers.IO) { selectRelay(snapshot, relay, deliveryMethod, caller) }
      authorization != null && scheduleRefreshIfCurrent(authorization, onCurrent)
    }
  }

  internal fun scheduleRefreshIfCurrent(
    authorization: RefreshAuthorization,
    schedule: (RefreshAuthorization) -> Unit,
  ): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    if (!matchesRefreshLocked(authorization)) return@synchronized false
    // The refresh job retries while the lifecycle is unready and rechecks this authorization.
    schedule(authorization)
    true
  }

  /** Check inside the refresh job's lease admission, using the same monitor as account and relay changes. */
  fun matchesRefreshLocked(authorization: RefreshAuthorization): Boolean {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    val values = SignalStore.unifiedpush
    return authorization.processId == UnifiedPushLifecycle.processInstanceId() &&
      !KeyCachingService.isLocked() && !SignalStore.account.isUnauthorizedReceived &&
      SignalStore.account.isRegistered && SignalStore.account.aci?.toString() == authorization.accountId &&
      SignalStore.account.deviceId == authorization.localDeviceId &&
      values.airGapped == authorization.manual && values.mollySocketUrl == authorization.url &&
      values.vapidPublicKey == authorization.vapid && SignalStore.settings.preferredNotificationMethod == authorization.deliveryMethod
  }

  fun isCurrentAuthorization(authorization: RefreshAuthorization): Boolean = synchronized(UnifiedPushLifecycle.monitor) {
    matchesRefreshLocked(authorization)
  }

  /** A short, cancellable UI continuation; the caller executes this on Main and keeps the effect in [action]. */
  suspend fun completeSelection(authorization: RefreshAuthorization, action: () -> Unit): Boolean {
    val caller = currentCoroutineContext()
    repeat(100) {
      val completed = synchronized(UnifiedPushLifecycle.monitor) {
        caller.ensureActive()
        when {
          !matchesRefreshLocked(authorization) -> false
          !UnifiedPushLifecycle.isReadyLocked() -> null
          else -> {
            action()
            true
          }
        }
      }
      if (completed != null) return completed
      delay(50)
    }
    return false
  }

  /** Match the exporter's static Class → instance → lifecycle order before checking or publishing anything. */
  fun <T> exportIfCurrent(snapshot: Snapshot?, action: () -> T): T =
    synchronized(EnrollmentExporter::class.java) {
      synchronized(EnrollmentExporter) {
        synchronized(UnifiedPushLifecycle.monitor) {
          if (snapshot == null || !matchesLocked(snapshot, requireReadyGeneration = true)) throw EnrollmentFile.Invalid("disclosure_changed")
          action()
        }
      }
    }

  private fun matchesLocked(snapshot: Snapshot, requireReadyGeneration: Boolean): Boolean {
    check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
    return (!requireReadyGeneration || UnifiedPushLifecycle.isCurrentGeneration(snapshot.generation)) &&
      !UnifiedPushLifecycle.hasPendingInvalidationLocked() && !KeyCachingService.isLocked() &&
      !SignalStore.account.isUnauthorizedReceived && UnifiedPushAccountTransition.contextStillMatchesLocked(snapshot.account) &&
      configuration(AppDependencies.application) == snapshot.configuration
  }

  private fun configuration(context: Context) = Configuration(
    manual = SignalStore.unifiedpush.airGapped,
    url = SignalStore.unifiedpush.mollySocketUrl,
    vapid = SignalStore.unifiedpush.vapidPublicKey,
    deliveryMethod = SignalStore.settings.preferredNotificationMethod,
    distributor = UnifiedPush.getSavedDistributor(context),
  )

  private fun refreshAuthorizationLocked(account: UnifiedPushAccountTransition.AccountContext) = RefreshAuthorization(
    processId = UnifiedPushLifecycle.processInstanceId(),
    accountId = account.accountId,
    localDeviceId = account.localDeviceId,
    manual = SignalStore.unifiedpush.airGapped,
    url = SignalStore.unifiedpush.mollySocketUrl,
    vapid = SignalStore.unifiedpush.vapidPublicKey,
    deliveryMethod = SignalStore.settings.preferredNotificationMethod,
  )
}
