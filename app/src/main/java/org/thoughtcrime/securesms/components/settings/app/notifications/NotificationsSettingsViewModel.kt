package org.thoughtcrime.securesms.components.settings.app.notifications

import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import im.molly.unifiedpush.UnifiedPushDefaultDistributorLinkActivity
import im.molly.unifiedpush.UnifiedPushDistributor
import im.molly.unifiedpush.enrollment.RelayDisclosure
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.model.MollySocket
import im.molly.unifiedpush.receiver.LockedPushState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import android.widget.Toast
import org.signal.core.util.concurrent.SignalDispatchers
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.ApplicationContext
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.jobs.UnifiedPushRefreshJob
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationStore
import org.thoughtcrime.securesms.preferences.widgets.NotificationPrivacyPreference
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientForeverObserver
import org.thoughtcrime.securesms.storage.StorageSyncHelper

class NotificationsSettingsViewModel : ViewModel(), RecipientForeverObserver {

  // Keep confirmation bound to the original state across same-process scanner recreation.
  internal var scanDisclosure: RelayDisclosure.Snapshot? = null

  // Kept only in memory across configuration changes; the result is still revalidated before use.
  internal val pendingMollySocketLaunch = MutableStateFlow<UnifiedPushDefaultDistributorLinkActivity.Setup?>(null)
  internal var pendingMollySocketSetup: UnifiedPushDefaultDistributorLinkActivity.Setup? = null
  internal data class PendingMollySocketResult(val authorization: RelayDisclosure.RefreshAuthorization, val success: Boolean?)
  internal val pendingMollySocketResult = MutableStateFlow<PendingMollySocketResult?>(null)

  companion object {
    private val TAG = Log.tag(NotificationsSettingsViewModel::class)
  }

  private val store = MutableStateFlow(getState())

  val state: StateFlow<NotificationsSettingsState> = store

  private val self = Recipient.self().live()

  init {
    if (NotificationChannels.supported()) {
      SignalStore.settings.messageNotificationSound = NotificationChannels.getInstance().messageRingtone
      SignalStore.settings.isMessageVibrateEnabled = NotificationChannels.getInstance().messageVibrate
    }

    // Calculating slow notification stuff isn't thread-safe, so we do it without to start off so we have most state populated, then fetch it in the background.
    store.update { getState(calculateSlowNotifications = false) }
    viewModelScope.launch(Dispatchers.Default) {
      store.update { getState(currentState = it, calculateSlowNotifications = true) }
    }

    self.observeForever(this)
  }

  override fun onRecipientChanged(recipient: Recipient) {
    refresh()
  }

  override fun onCleared() {
    self.removeForeverObserver(this)
  }

  fun refresh() {
    store.update { getState(currentState = it) }
  }

  fun setMessageNotificationsEnabled(enabled: Boolean) {
    SignalStore.settings.isMessageNotificationsEnabled = enabled
    refresh()
  }

  fun setMessageNotificationsSound(sound: Uri?) {
    val messageSound = sound ?: Uri.EMPTY
    SignalStore.settings.messageNotificationSound = messageSound
    NotificationChannels.getInstance().updateMessageRingtone(messageSound)
    refresh()
  }

  fun setMessageNotificationVibration(enabled: Boolean) {
    SignalStore.settings.isMessageVibrateEnabled = enabled
    NotificationChannels.getInstance().updateMessageVibrate(enabled)
    refresh()
  }

  fun setMessageNotificationLedColor(color: String) {
    SignalStore.settings.messageLedColor = color
    NotificationChannels.getInstance().updateMessagesLedColor(color)
    refresh()
  }

  fun setMessageNotificationLedBlink(blink: String) {
    SignalStore.settings.messageLedBlinkPattern = blink
    refresh()
  }

  fun setMessageNotificationInChatSoundsEnabled(enabled: Boolean) {
    SignalStore.settings.isMessageNotificationsInChatSoundsEnabled = enabled
    refresh()
  }

  fun setMessageRepeatAlerts(repeats: Int) {
    SignalStore.settings.messageNotificationsRepeatAlerts = repeats
    refresh()
  }

  fun setMessageNotificationPrivacy(preference: String) {
    SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference(preference)
    SignalStore.collieSetup.notificationPrivacyChosen = true
    org.thoughtcrime.securesms.main.setup.SetupStatusRepository.refresh()
    refresh()
  }

  fun setRedactNotificationMentions(enabled: Boolean) {
    SignalStore.settings.redactNotificationMentions = enabled
    refresh()
  }

  fun setMessageNotificationPriority(priority: Int) {
    SignalStore.settings.messageNotificationPriority = priority
    refresh()
  }

  fun setCallNotificationsEnabled(enabled: Boolean) {
    SignalStore.settings.isCallNotificationsEnabled = enabled
    refresh()
  }

  fun setCallRingtone(ringtone: Uri?) {
    SignalStore.settings.callRingtone = ringtone ?: Uri.EMPTY
    refresh()
  }

  fun setCallVibrateEnabled(enabled: Boolean) {
    SignalStore.settings.isCallVibrateEnabled = enabled
    refresh()
  }

  fun setNotifyWhenContactJoinsSignal(enabled: Boolean) {
    SignalStore.settings.isNotifyWhenContactJoinsSignal = enabled
    markSelfNeedsSync()
    refresh()
  }

  fun setNotifyWhileLocked(enabled: Boolean) {
    PlainTextKeyValueStore.lockNotificationsEnabled = enabled
    refresh()
  }

  fun setPreferredNotificationMethod(method: NotificationDeliveryMethod) {
    synchronized(UnifiedPushLifecycle.monitor) {
      if (method != NotificationDeliveryMethod.UNIFIEDPUSH) {
        LockedPushState.revokeV4PairingConfirmationForUserChoice(AppDependencies.application)
      }
      SignalStore.settings.preferredNotificationMethod = method
      SignalStore.uiHints.setHasPromptedOptimizeDoze(false)
      ApplicationContext.getInstance(AppDependencies.application).updatePushNotificationServices()
      AppDependencies.resetNetwork(true)
    }
    refresh()
  }

  fun selectFirstDistributor() {
    synchronized(UnifiedPushLifecycle.monitor) {
      UnifiedPushDistributor.selectFirstDistributor()
    }
  }

  fun initializeMollySocket(
    mollySocket: MollySocket,
    disclosure: RelayDisclosure.Snapshot?,
  ) {
    viewModelScope.launch {
      val completed = RelayDisclosure.selectRelayAndSchedule(disclosure, mollySocket, NotificationDeliveryMethod.UNIFIEDPUSH) { authorization ->
          SignalStore.uiHints.setHasPromptedOptimizeDoze(false)
          AppDependencies.jobManager.add(UnifiedPushRefreshJob(authorization, configureDelivery = true))
          pendingMollySocketSetup = null
          pendingMollySocketResult.value = null
          pendingMollySocketLaunch.value = UnifiedPushDefaultDistributorLinkActivity.Setup(authorization)
        }
      currentCoroutineContext().ensureActive()
      if (!completed) {
        showStaleDisclosure()
      }
      refresh()
    }
  }

  internal suspend fun awaitMollySocketPicker(authorization: RelayDisclosure.RefreshAuthorization, onCurrent: () -> Unit): Boolean =
    RelayDisclosure.completeSelection(authorization, onCurrent)

  suspend fun completeMollySocketSetup(authorization: RelayDisclosure.RefreshAuthorization, onCurrent: () -> Unit): Boolean =
    RelayDisclosure.completeSelection(authorization, onCurrent)

  fun isCurrentMollySocketSetup(authorization: RelayDisclosure.RefreshAuthorization): Boolean =
    RelayDisclosure.isCurrentAuthorization(authorization)

  private fun showStaleDisclosure() {
    Toast.makeText(AppDependencies.application, R.string.UnifiedPushSettingsFragment__disclosure_stale, Toast.LENGTH_LONG).show()
  }

  fun setPlayServicesErrorCode(errorCode: Int?) {
    store.update { it.copy(playServicesErrorCode = errorCode) }
  }

  fun setReactionNotificationEnabled(enabled: Boolean) {
    SignalStore.settings.reactionNotifications = enabled
    markSelfNeedsSync()
    refresh()
  }

  fun setUnreadReminderEnabled(enabled: Boolean) {
    SignalStore.settings.unreadReminderEnabled = enabled
    markSelfNeedsSync()
    refresh()
  }

  fun resetSettings() {
    Log.i(TAG, "Resetting all notifications.")
    // Global
    setMessageNotificationsSound(Settings.System.DEFAULT_NOTIFICATION_URI)
    SignalStore.settings.isMessageNotificationsInChatSoundsEnabled = true
    SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference(SettingsValues.DEFAULT_MESSAGE_NOTIFICATION_PRIVACY)
    SignalStore.settings.redactNotificationMentions = false
    SignalStore.settings.allowCallsWhileMuted = false
    SignalStore.settings.allowMentionsWhileMuted = true
    SignalStore.settings.allowRepliesWhileMuted = true
    SignalStore.settings.reactionNotifications = true
    SignalStore.settings.unreadReminderEnabled = true
    SignalStore.settings.isNotifyWhenContactJoinsSignal = false
    SignalStore.settings.messageNotificationsRepeatAlerts = 0

    // Per-chat
    viewModelScope.launch(SignalDispatchers.Default) {
      SignalDatabase.recipients.resetAllChatNotificationSettings()
      ReactionNotificationStore.resetAll()
    }

    markSelfNeedsSync()
    refresh()
  }

  private fun markSelfNeedsSync() {
    viewModelScope.launch(SignalDispatchers.Default) {
      SignalDatabase.recipients.markNeedsSync(Recipient.self().id)
      StorageSyncHelper.scheduleSyncForDataChange()
    }
  }

  /**
   * @param currentState If provided and [calculateSlowNotifications] = false, then we will copy the slow notification state from it
   * @param calculateSlowNotifications If true, calculate the true slow notification state (this is not main-thread safe). Otherwise, it will copy from
   * [currentState] or default to false.
   */
  private fun getState(currentState: NotificationsSettingsState? = null, calculateSlowNotifications: Boolean = false): NotificationsSettingsState = synchronized(UnifiedPushLifecycle.monitor) {
    NotificationsSettingsState(
      messageNotificationsState = MessageNotificationsState(
        notificationsEnabled = SignalStore.settings.isMessageNotificationsEnabled && canEnableNotifications(),
        canEnableNotifications = canEnableNotifications(),
        sound = SignalStore.settings.messageNotificationSound,
        vibrateEnabled = SignalStore.settings.isMessageVibrateEnabled,
        ledColor = SignalStore.settings.messageLedColor,
        ledBlink = SignalStore.settings.messageLedBlinkPattern,
        inChatSoundsEnabled = SignalStore.settings.isMessageNotificationsInChatSoundsEnabled,
        repeatAlerts = SignalStore.settings.messageNotificationsRepeatAlerts,
        messagePrivacy = SignalStore.settings.messageNotificationsPrivacy.toString(),
        redactNotificationMentions = SignalStore.settings.redactNotificationMentions,
        priority = SignalStore.settings.messageNotificationPriority,
        troubleshootReason = if (calculateSlowNotifications) {
          NotificationsSettingsRepository.getTroubleshootReason()
        } else {
          currentState?.messageNotificationsState?.troubleshootReason
        },
        reactionNotificationEnabled = SignalStore.settings.reactionNotifications,
        unreadReminderEnabled = SignalStore.settings.unreadReminderEnabled,
        allowCallsWhileMuted = SignalStore.settings.allowCallsWhileMuted,
        allowMentionsWhileMuted = SignalStore.settings.allowMentionsWhileMuted,
        allowRepliesWhileMuted = SignalStore.settings.allowRepliesWhileMuted,
        reactionNotificationRules = ReactionNotificationStore.getRules()
      ),
      callNotificationsState = CallNotificationsState(
        notificationsEnabled = SignalStore.settings.isCallNotificationsEnabled && canEnableNotifications(),
        canEnableNotifications = canEnableNotifications(),
        ringtone = SignalStore.settings.callRingtone,
        vibrateEnabled = SignalStore.settings.isCallVibrateEnabled
      ),
      notifyWhileLocked = PlainTextKeyValueStore.lockNotificationsEnabled && SignalStore.account.pushAvailable,
      canEnableNotifyWhileLocked = SignalStore.account.pushAvailable,
      isLinkedDevice = SignalStore.account.isLinkedDevice,
      preferredNotificationMethod = SignalStore.settings.preferredNotificationMethod,
      playServicesErrorCode = currentState?.playServicesErrorCode,
      canReceiveFcm = SignalStore.account.canReceiveFcm,
      canReceiveUnifiedPush = SignalStore.unifiedpush.isAvailableOrAirGapped,
      notifyWhenContactJoinsSignal = SignalStore.settings.isNotifyWhenContactJoinsSignal,
      relayDisclosure = RelayDisclosure.capture(),
    )
  }

  private fun canEnableNotifications(): Boolean {
    val areNotificationsDisabledBySystem = Build.VERSION.SDK_INT >= 26 &&
      (
        !NotificationChannels.getInstance().isMessageChannelEnabled ||
          !NotificationChannels.getInstance().isMessagesChannelGroupEnabled ||
          !NotificationChannels.getInstance().areNotificationsEnabled()
        )

    return !areNotificationsDisabledBySystem
  }

  class Factory : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      return requireNotNull(modelClass.cast(NotificationsSettingsViewModel()))
    }
  }
}
