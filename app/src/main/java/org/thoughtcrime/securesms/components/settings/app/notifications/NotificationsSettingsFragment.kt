package org.thoughtcrime.securesms.components.settings.app.notifications

import android.content.ActivityNotFoundException
import android.media.Ringtone
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.ActivityResultCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.launch
import androidx.core.os.bundleOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStateAtLeast
import androidx.navigation.fragment.findNavController
import androidx.navigation.fragment.navArgs
import com.google.android.gms.common.ConnectionResult
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import im.molly.unifiedpush.UnifiedPushDefaultDistributorLinkActivity
import im.molly.unifiedpush.components.settings.app.notifications.MollySocketQrScannerActivity
import im.molly.unifiedpush.components.settings.app.notifications.UnifiedPushSettingsFragment
import im.molly.unifiedpush.components.settings.app.notifications.RelayDisclosureDialogs
import im.molly.unifiedpush.enrollment.RelayDisclosure
import im.molly.unifiedpush.model.MollySocket
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import org.signal.core.util.eventbus.EventBus
import org.signal.core.util.eventbus.RestartableSubscription
import org.signal.core.util.eventbus.ThreadMode
import org.signal.core.ui.BottomSheetUtil
import org.signal.core.ui.compose.ComposeFragment
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Previews
import org.signal.core.ui.viewModel
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.signal.appsettings.R as AppSettingsR
import org.thoughtcrime.securesms.components.PromptBatterySaverDialogFragment
import org.thoughtcrime.securesms.components.compose.DataSaverNotificationBottomSheet
import org.signal.appsettings.routes.AppSettingsRoute
import org.thoughtcrime.securesms.components.settings.app.routes.AppSettingsRouter
import org.thoughtcrime.securesms.events.PushServiceEvent
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.TurnOnNotificationsBottomSheet
import org.thoughtcrime.securesms.util.RingtoneUtil
import org.thoughtcrime.securesms.util.navigation.safeNavigate

class NotificationsSettingsFragment : ComposeFragment() {

  private val viewModel: NotificationsSettingsViewModel by viewModel {
    NotificationsSettingsViewModel.Factory().create(NotificationsSettingsViewModel::class.java)
  }

  private val appSettingsRouter: AppSettingsRouter by viewModel {
    AppSettingsRouter()
  }

  private val args: NotificationsSettingsFragmentArgs by navArgs()

  private lateinit var callbacks: DefaultNotificationsSettingsCallbacks

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    callbacks = DefaultNotificationsSettingsCallbacks(
      requireActivity(), viewModel, appSettingsRouter,
      DefaultNotificationsSettingsCallbacks.ActivityResultRegisterer.ForFragment(this), viewLifecycleOwner,
      onFirstPairingScan = { offer ->
        findNavController().safeNavigate(
          R.id.action_notificationsSettingsFragment_to_unifiedPushFragment,
          bundleOf(UnifiedPushSettingsFragment.PAIRING_OFFER_ARGUMENT to offer),
        )
      },
    )

    viewLifecycleOwner.lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.RESUMED) {
        appSettingsRouter.currentRoute.collect {
          when (it) {
            AppSettingsRoute.NotificationsRoute.NotificationProfiles -> {
              findNavController().safeNavigate(R.id.action_notificationsSettingsFragment_to_notificationProfilesFragment)
            }

            AppSettingsRoute.NotificationsRoute.UnifiedPushSettings -> {
              findNavController().safeNavigate(R.id.action_notificationsSettingsFragment_to_unifiedPushFragment)
            }

            AppSettingsRoute.NotificationsRoute.MutedNotifications -> {
              findNavController().safeNavigate(R.id.action_notificationsSettingsFragment_to_mutedNotificationsFragment)
            }

            AppSettingsRoute.NotificationsRoute.ReactionNotifications -> {
              findNavController().safeNavigate(R.id.action_notificationsSettingsFragment_to_reactionNotificationsSettingsFragment)
            }

            else -> error("Unexpected route: ${it.javaClass.name}")
          }
        }
      }
    }

    if (savedInstanceState == null) {
      viewModel.setPlayServicesErrorCode(args.playServicesErrorCode)
    }

    RestartableSubscription { EventBus.default.subscribe<PushServiceEvent>(ThreadMode.MAIN, ::onPushServiceEvent) }
      .bindTo(viewLifecycleOwner, Lifecycle.State.RESUMED)
  }

  override fun onResume() {
    super.onResume()
    viewModel.refresh()
  }

  private fun onPushServiceEvent(event: PushServiceEvent) {
    viewModel.refresh()
  }

  @Composable
  override fun FragmentContent() {
    val state by viewModel.state.collectAsStateWithLifecycle()

    NotificationsSettingsScreen(state = state, callbacks = callbacks, focusPushNotifications = args.focusPushNotifications)
  }
}

/**
 * Default callbacks that package up launcher handling and other logic that was in the original fragment.
 * This must be called during the creation cycle of the component it is attached to.
 */
open class DefaultNotificationsSettingsCallbacks(
  val activity: FragmentActivity,
  val viewModel: NotificationsSettingsViewModel,
  val appSettingsRouter: AppSettingsRouter,
  activityResultRegisterer: ActivityResultRegisterer = ActivityResultRegisterer.ForActivity(activity),
  private val owner: LifecycleOwner = activity,
  private val onFirstPairingScan: ((String) -> Unit)? = null,
) : NotificationsSettingsCallbacks {

  companion object {
    private val TAG = Log.tag(DefaultNotificationsSettingsCallbacks::class)
  }


  interface ActivityResultRegisterer {
    fun <I, O> registerForActivityResult(
      contract: ActivityResultContract<I, O>,
      callback: ActivityResultCallback<O>
    ): ActivityResultLauncher<I>

    class ForActivity(val activity: FragmentActivity) : ActivityResultRegisterer {
      override fun <I, O> registerForActivityResult(
        contract: ActivityResultContract<I, O>,
        callback: ActivityResultCallback<O>
      ): ActivityResultLauncher<I> {
        return activity.registerForActivityResult(contract, callback)
      }
    }

    class ForFragment(val fragment: Fragment) : ActivityResultRegisterer {
      override fun <I, O> registerForActivityResult(
        contract: ActivityResultContract<I, O>,
        callback: ActivityResultCallback<O>
      ): ActivityResultLauncher<I> {
        return fragment.registerForActivityResult(contract, callback)
      }
    }
  }

  private val messageSoundSelectionLauncher: ActivityResultLauncher<Unit> = activityResultRegisterer.registerForActivityResult(
    NotificationSoundSelectionContract(NotificationSoundSelectionContract.Target.MESSAGE),
    viewModel::setMessageNotificationsSound
  )

  private val callsSoundSelectionLauncher: ActivityResultLauncher<Unit> = activityResultRegisterer.registerForActivityResult(
    NotificationSoundSelectionContract(NotificationSoundSelectionContract.Target.CALL),
    viewModel::setCallRingtone
  )

  private val notificationPrioritySelectionLauncher: ActivityResultLauncher<Unit> = activityResultRegisterer.registerForActivityResult(
    contract = NotificationPrioritySelectionContract(),
    callback = {}
  )

  private val linkDefaultDistributorLauncher: ActivityResultLauncher<UnifiedPushDefaultDistributorLinkActivity.Setup> = activityResultRegisterer.registerForActivityResult(
    contract = UnifiedPushDefaultDistributorLinkActivity.Contract(),
    callback = { result ->
      val setup = viewModel.pendingMollySocketSetup
      if (setup != null && result != null && result.setupId == setup.id) {
        viewModel.pendingMollySocketSetup = null
        viewModel.pendingMollySocketResult.value = NotificationsSettingsViewModel.PendingMollySocketResult(setup.authorization, result.found)
      }
    }
  )

  private val qrScanLauncher: ActivityResultLauncher<Unit> = activityResultRegisterer.registerForActivityResult(
    contract = MollySocketQrScannerActivity.Contract(),
    callback = { data ->
      val disclosure = viewModel.scanDisclosure
      viewModel.scanDisclosure = null
      if (data?.trimStart()?.startsWith("{") == true) {
        onFirstPairingScan?.invoke(data) ?: appSettingsRouter.navigateTo(AppSettingsRoute.NotificationsRoute.UnifiedPushSettings)
      } else if (data != null) {
        if (disclosure == null) {
          RelayDisclosureDialogs.showStaleAction(activity)
        } else {
          val mollySocket = MollySocket.parseLink(Uri.parse(data))
          if (mollySocket == null) {
            Toast.makeText(activity, R.string.PairingV1__invalid_offer, Toast.LENGTH_LONG).show()
          } else {
            RelayDisclosureDialogs.showRelay(activity, mollySocket) {
              viewModel.initializeMollySocket(mollySocket, disclosure)
            }
          }
        }
      }
    }
  )

  init {
    owner.lifecycleScope.launch {
      owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        viewModel.pendingMollySocketLaunch.collectLatest { setup ->
          if (setup != null) launchPendingMollySocketPicker(setup)
        }
      }
    }
    owner.lifecycleScope.launch {
      owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        viewModel.pendingMollySocketResult.collectLatest { pending ->
          if (pending != null) resumePendingMollySocketResult(pending)
        }
      }
    }
  }

  private suspend fun launchPendingMollySocketPicker(setup: UnifiedPushDefaultDistributorLinkActivity.Setup) {
    while (viewModel.pendingMollySocketLaunch.value === setup) {
      val completed = viewModel.awaitMollySocketPicker(setup.authorization) {
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && viewModel.pendingMollySocketLaunch.value === setup) {
          viewModel.pendingMollySocketLaunch.value = null
          viewModel.pendingMollySocketSetup = setup
          linkDefaultDistributorLauncher.launch(setup)
        }
      }
      if (completed && viewModel.pendingMollySocketLaunch.value !== setup) return
      if (!completed && !viewModel.isCurrentMollySocketSetup(setup.authorization)) {
        viewModel.pendingMollySocketLaunch.value = null
        RelayDisclosureDialogs.showStaleAction(activity)
        return
      }
    }
  }

  private suspend fun resumePendingMollySocketResult(pending: NotificationsSettingsViewModel.PendingMollySocketResult) {
    while (viewModel.pendingMollySocketResult.value === pending) {
      owner.lifecycle.withStateAtLeast(Lifecycle.State.RESUMED) { }
      val completed = viewModel.completeMollySocketSetup(pending.authorization) {
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && viewModel.pendingMollySocketResult.value === pending) {
          viewModel.pendingMollySocketResult.value = null
          if (pending.success != true) viewModel.selectFirstDistributor()
          onNavigationUnifiedPushSettings()
        }
      }
      if (completed && viewModel.pendingMollySocketResult.value !== pending) return
      if (!completed && !viewModel.isCurrentMollySocketSetup(pending.authorization)) {
        owner.lifecycle.withStateAtLeast(Lifecycle.State.RESUMED) {
          if (viewModel.pendingMollySocketResult.value === pending) {
            viewModel.pendingMollySocketResult.value = null
            RelayDisclosureDialogs.showStaleAction(activity)
          }
        }
        return
      }
    }
  }
  override fun onTurnOnNotificationsActionClick() {
    TurnOnNotificationsBottomSheet.turnOnSystemNotificationsFragment(activity).show(activity.supportFragmentManager, BottomSheetUtil.STANDARD_BOTTOM_SHEET_FRAGMENT_TAG)
  }

  override fun onNavigationClick() {
    activity.onBackPressedDispatcher.onBackPressed()
  }

  override fun setMessageNotificationsEnabled(enabled: Boolean) {
    viewModel.setMessageNotificationsEnabled(enabled)
  }

  override fun onCustomizeClick() {
    activity.let {
      NotificationChannels.getInstance().openChannelSettings(it, NotificationChannels.getInstance().messagesChannel, null)
    }
  }

  override fun getRingtoneSummary(uri: Uri): String {
    return if (uri.toString().isBlank()) {
      activity.getString(R.string.preferences__silent)
    } else {
      val tone: Ringtone? = RingtoneUtil.getRingtone(activity, uri)
      if (tone != null) {
        try {
          tone.getTitle(activity) ?: activity.getString(AppSettingsR.string.NotificationsSettingsFragment__unknown_ringtone)
        } catch (e: SecurityException) {
          Log.w(TAG, "Unable to get title for ringtone", e)
          return activity.getString(AppSettingsR.string.NotificationsSettingsFragment__unknown_ringtone)
        }
      } else {
        activity.getString(AppSettingsR.string.preferences__default)
      }
    }
  }

  override fun launchMessageSoundSelectionIntent() {
    try {
      messageSoundSelectionLauncher.launch(Unit)
    } catch (e: ActivityNotFoundException) {
      Toast.makeText(activity, AppSettingsR.string.NotificationSettingsFragment__failed_to_open_picker, Toast.LENGTH_LONG).show()
    }
  }

  override fun launchCallsSoundSelectionIntent() {
    try {
      callsSoundSelectionLauncher.launch(Unit)
    } catch (e: ActivityNotFoundException) {
      Toast.makeText(activity, AppSettingsR.string.NotificationSettingsFragment__failed_to_open_picker, Toast.LENGTH_LONG).show()
    }
  }

  override fun setMessageNotificationVibration(enabled: Boolean) {
    viewModel.setMessageNotificationVibration(enabled)
  }

  override fun setMessasgeNotificationLedColor(selection: String) {
    viewModel.setMessageNotificationLedColor(selection)
  }

  override fun setMessasgeNotificationLedBlink(selection: String) {
    viewModel.setMessageNotificationLedBlink(selection)
  }

  override fun setMessageNotificationInChatSoundsEnabled(enabled: Boolean) {
    viewModel.setMessageNotificationInChatSoundsEnabled(enabled)
  }

  override fun setMessageRepeatAlerts(selection: String) {
    viewModel.setMessageRepeatAlerts(selection.toInt())
  }

  override fun setMessageNotificationPrivacy(selection: String) {
    viewModel.setMessageNotificationPrivacy(selection)
  }

  override fun setRedactNotificationMentions(enabled: Boolean) {
    viewModel.setRedactNotificationMentions(enabled)
  }

  override fun onTroubleshootNotificationsClick() {
    if (viewModel.state.value.messageNotificationsState.troubleshootReason == NotificationsSettingsRepository.TroubleshootReason.DATA_SAVER) {
      DataSaverNotificationBottomSheet.show(activity.supportFragmentManager)
    } else {
      PromptBatterySaverDialogFragment.show(activity.supportFragmentManager)
    }
  }

  override fun launchNotificationPriorityIntent() {
    notificationPrioritySelectionLauncher.launch(Unit)
  }

  override fun setMessageNotificationPriority(selection: String) {
    viewModel.setMessageNotificationPriority(selection.toInt())
  }

  override fun setCallNotificationsEnabled(enabled: Boolean) {
    viewModel.setCallNotificationsEnabled(enabled)
  }

  override fun setCallVibrateEnabled(enabled: Boolean) {
    viewModel.setCallVibrateEnabled(enabled)
  }

  override fun onNavigationProfilesClick() {
    appSettingsRouter.navigateTo(AppSettingsRoute.NotificationsRoute.NotificationProfiles)
  }

  override fun setNotifyWhenContactJoinsSignal(enabled: Boolean) {
    viewModel.setNotifyWhenContactJoinsSignal(enabled)
  }

  override fun setNotifyNewActivityWhileLocked(enabled: Boolean, isSupported: Boolean) {
    if (enabled && !isSupported) {
      MaterialAlertDialogBuilder(activity)
        .setMessage(R.string.NotificationsSettingsFragment__sorry_this_feature_requires_push_notifications_delivered_via_fcm_or_unifiedpush)
        .setPositiveButton(android.R.string.ok, null)
        .show()
    } else {
      viewModel.setNotifyWhileLocked(enabled)
    }
  }

  override fun onNotificationMethodChanged(
    fromToMethods: Pair<NotificationDeliveryMethod, NotificationDeliveryMethod>,
    disclosure: RelayDisclosure.Snapshot?,
  ) {
    val (previousMethod, method) = fromToMethods
    when (method) {
      NotificationDeliveryMethod.FCM -> viewModel.setPreferredNotificationMethod(method)
      NotificationDeliveryMethod.WEBSOCKET -> viewModel.setPreferredNotificationMethod(method)
      NotificationDeliveryMethod.UNIFIEDPUSH -> {
        if (method != previousMethod) {
          if (disclosure == null) {
            RelayDisclosureDialogs.showStaleAction(activity)
            return
          }
          MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.NotificationsSettingsFragment__qr_setup_title)
            .setMessage(R.string.NotificationsSettingsFragment__qr_setup_description)
            .setPositiveButton(R.string.AddLinkDeviceFragment__scan_qr_code) { _, _ ->
              viewModel.scanDisclosure = disclosure
              qrScanLauncher.launch()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        } else {
          onNavigationUnifiedPushSettings()
        }
      }
    }
  }

  override fun onNavigationUnifiedPushSettings() {
    appSettingsRouter.navigateTo(AppSettingsRoute.NotificationsRoute.UnifiedPushSettings)
  }

  override fun onPlayServicesError(errorCode: Int) {
    val causeId = when (errorCode) {
      ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED ->
        R.string.NotificationsSettingsFragment__the_installed_version_of_google_play_services_on_this_device_is_outdated

      ConnectionResult.SERVICE_UPDATING ->
        R.string.RegistrationActivity_google_play_services_is_updating_or_unavailable

      else -> R.string.NotificationsSettingsFragment__please_check_if_google_play_services_is_installed_and_enabled
    }

    MaterialAlertDialogBuilder(activity)
      .setNegativeButton(android.R.string.ok, null)
      .setMessage(
        activity.getString(
          R.string.NotificationsSettingsFragment__an_error_occurred_while_registering_for_push_notifications_s,
          activity.getString(causeId)
        )
      )
      .show()

    viewModel.setPlayServicesErrorCode(null)
  }

  override fun onMutedClicked() {
    appSettingsRouter.navigateTo(AppSettingsRoute.NotificationsRoute.MutedNotifications)
  }

  override fun onReactionNotificationsClicked() {
    appSettingsRouter.navigateTo(AppSettingsRoute.NotificationsRoute.ReactionNotifications)
  }

  override fun setReactionNotificationEnabled(enabled: Boolean) {
    viewModel.setReactionNotificationEnabled(enabled)
  }

  override fun setUnreadReminderEnabled(enabled: Boolean) {
    viewModel.setUnreadReminderEnabled(enabled)
  }

  override fun onReset() {
    viewModel.resetSettings()
  }
}

interface NotificationsSettingsCallbacks {
  fun onTurnOnNotificationsActionClick() = Unit
  fun onNavigationClick() = Unit
  fun setMessageNotificationsEnabled(enabled: Boolean) = Unit
  fun onCustomizeClick() = Unit
  fun getRingtoneSummary(uri: Uri): String = "Test Sound"
  fun launchMessageSoundSelectionIntent(): Unit = Unit
  fun launchCallsSoundSelectionIntent(): Unit = Unit
  fun setMessageNotificationVibration(enabled: Boolean) = Unit
  fun setMessasgeNotificationLedColor(selection: String) = Unit
  fun setMessasgeNotificationLedBlink(selection: String) = Unit
  fun setMessageNotificationInChatSoundsEnabled(enabled: Boolean) = Unit
  fun setMessageRepeatAlerts(selection: String) = Unit
  fun setMessageNotificationPrivacy(selection: String) = Unit
  fun setRedactNotificationMentions(enabled: Boolean) = Unit
  fun onTroubleshootNotificationsClick() = Unit
  fun launchNotificationPriorityIntent() = Unit
  fun setMessageNotificationPriority(selection: String) = Unit
  fun setCallNotificationsEnabled(enabled: Boolean) = Unit
  fun setCallVibrateEnabled(enabled: Boolean) = Unit
  fun onNavigationProfilesClick() = Unit
  fun setNotifyWhenContactJoinsSignal(enabled: Boolean) = Unit
  fun setNotifyNewActivityWhileLocked(enabled: Boolean, isSupported: Boolean) = Unit
  fun onNotificationMethodChanged(
    fromToMethods: Pair<NotificationDeliveryMethod, NotificationDeliveryMethod>,
    disclosure: RelayDisclosure.Snapshot? = null,
  ) = Unit
  fun onNavigationUnifiedPushSettings() = Unit
  fun onPlayServicesError(errorCode: Int) = Unit
  fun onMutedClicked() = Unit
  fun onReactionNotificationsClicked() = Unit
  fun setReactionNotificationEnabled(enabled: Boolean) = Unit
  fun setUnreadReminderEnabled(enabled: Boolean) = Unit
  fun onReset() = Unit

  object Empty : NotificationsSettingsCallbacks
}

@Composable
fun NotificationsSettingsScreen(
  state: NotificationsSettingsState,
  callbacks: NotificationsSettingsCallbacks,
  deviceState: DeviceState = remember { DeviceState() },
  focusPushNotifications: Boolean = false
) {
  DelegatedNotificationsSettingsScreen(
    state = state,
    callbacks = callbacks,
    deviceState = deviceState,
    focusPushNotifications = focusPushNotifications
  )
}

@DayNightPreviews
@Composable
private fun NotificationsSettingsScreenPreview() {
  Previews.Preview {
    NotificationsSettingsScreen(
      deviceState = rememberTestDeviceState(),
      state = rememberTestState(),
      callbacks = NotificationsSettingsCallbacks.Empty
    )
  }
}

@DayNightPreviews
@Composable
private fun NotificationsSettingsScreenAPI21Preview() {
  Previews.Preview {
    NotificationsSettingsScreen(
      deviceState = rememberTestDeviceState(apiLevel = 21, supportsNotificationChannels = false),
      state = rememberTestState(),
      callbacks = NotificationsSettingsCallbacks.Empty
    )
  }
}

@Composable
private fun rememberTestDeviceState(
  apiLevel: Int = 35,
  supportsNotificationChannels: Boolean = true
): DeviceState = remember {
  DeviceState(
    apiLevel = apiLevel,
    supportsNotificationChannels = supportsNotificationChannels
  )
}

@Composable
private fun rememberTestState(): NotificationsSettingsState = remember {
  NotificationsSettingsState(
    messageNotificationsState = MessageNotificationsState(
      notificationsEnabled = true,
      canEnableNotifications = true,
      sound = Uri.EMPTY,
      vibrateEnabled = true,
      ledColor = "blue",
      ledBlink = "",
      inChatSoundsEnabled = true,
      repeatAlerts = 1,
      messagePrivacy = "",
      priority = 1,
      troubleshootReason = NotificationsSettingsRepository.TroubleshootReason.BATTERY_OPTIMIZATION,
      reactionNotificationEnabled = true,
      unreadReminderEnabled = true,
      allowCallsWhileMuted = false,
      allowMentionsWhileMuted = true,
      allowRepliesWhileMuted = true
    ),
    callNotificationsState = CallNotificationsState(
      notificationsEnabled = true,
      canEnableNotifications = true,
      ringtone = Uri.EMPTY,
      vibrateEnabled = true
    ),
    notifyWhileLocked = true,
    canEnableNotifyWhileLocked = true,
    isLinkedDevice = false,
    preferredNotificationMethod = NotificationDeliveryMethod.UNIFIEDPUSH,
    playServicesErrorCode = null,
    canReceiveFcm = true,
    canReceiveUnifiedPush = true,
    notifyWhenContactJoinsSignal = true
  )
}

data class DeviceState(
  val apiLevel: Int = Build.VERSION.SDK_INT,
  val supportsNotificationChannels: Boolean = NotificationChannels.supported()
)
