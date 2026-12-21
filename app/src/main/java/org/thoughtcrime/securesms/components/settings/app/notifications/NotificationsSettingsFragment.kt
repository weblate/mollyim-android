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
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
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
import kotlinx.coroutines.flow.first
import org.signal.core.util.eventbus.EventBus
import org.signal.core.util.eventbus.RestartableSubscription
import org.signal.core.util.eventbus.ThreadMode
import org.signal.core.ui.BottomSheetUtil
import org.signal.core.ui.compose.ComposeFragment
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Previews
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.Texts
import org.signal.core.ui.viewModel
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.signal.appsettings.R as AppSettingsR
import org.thoughtcrime.securesms.components.PromptBatterySaverDialogFragment
import org.thoughtcrime.securesms.components.compose.DataSaverNotificationBottomSheet
import org.signal.appsettings.asCollieSettingTitle
import org.signal.appsettings.routes.AppSettingsRoute
import org.thoughtcrime.securesms.components.settings.app.notifications.reactions.summaryRes
import org.thoughtcrime.securesms.components.settings.app.routes.AppSettingsRouter
import org.thoughtcrime.securesms.components.settings.models.Banner
import org.thoughtcrime.securesms.events.PushServiceEvent
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.gcm.FcmUtil
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.TurnOnNotificationsBottomSheet
import org.thoughtcrime.securesms.util.RingtoneUtil
import org.thoughtcrime.securesms.util.navigation.safeNavigate
import org.signal.core.ui.R as CoreUiR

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
  var showDialog by remember { mutableStateOf(false) }
  var hasFocusedPushNotifications by rememberSaveable { mutableStateOf(false) }

  if (showDialog) {
    Dialogs.SimpleAlertDialog(
      title = "",
      body = stringResource(AppSettingsR.string.NotificationsSettingsFragment__reset_body),
      dismiss = stringResource(android.R.string.cancel),
      onDismiss = { showDialog = false },
      confirm = stringResource(AppSettingsR.string.NotificationsSettingsFragment__reset_confirm),
      onConfirm = callbacks::onReset,
      confirmColor = MaterialTheme.colorScheme.error
    )
  }

  Scaffolds.Settings(
    title = stringResource(R.string.preferences__notifications),
    onNavigationClick = callbacks::onNavigationClick,
    navigationIcon = SignalIcons.ArrowStart.imageVector
  ) {
    val errorCode = state.playServicesErrorCode
    val hasPlayServicesError = errorCode != null && errorCode != ConnectionResult.SUCCESS
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = if (hasPlayServicesError) 99 else 0)

    LaunchedEffect(errorCode) {
      if (hasPlayServicesError) {
        callbacks.onPlayServicesError(errorCode)
      }
    }

    LaunchedEffect(focusPushNotifications, state.isLinkedDevice) {
      if (focusPushNotifications && !hasFocusedPushNotifications) {
        val itemCount = snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
        hasFocusedPushNotifications = true
        val itemsAfterHeader = if (state.isLinkedDevice) 3 else 4
        listState.scrollToItem((itemCount - itemsAfterHeader).coerceAtLeast(0))
      }
    }

    LazyColumn(
      state = listState,
      modifier = Modifier.padding(it)
    ) {
      if (!state.messageNotificationsState.canEnableNotifications) {
        item {
          Banner(
            text = stringResource(AppSettingsR.string.NotificationSettingsFragment__to_enable_notifications),
            action = stringResource(AppSettingsR.string.NotificationSettingsFragment__turn_on),
            onActionClick = callbacks::onTurnOnNotificationsActionClick
          )
        }
      }

      item {
        Rows.ToggleRow(
          text = stringResource(AppSettingsR.string.preferences__enable_notifications),
          enabled = state.messageNotificationsState.canEnableNotifications,
          checked = state.messageNotificationsState.notificationsEnabled,
          onCheckChanged = callbacks::setMessageNotificationsEnabled
        )
      }

      item {
        Rows.RadioListRow(
          text = stringResource(AppSettingsR.string.preferences_notifications__show),
          labels = stringArrayResource(AppSettingsR.array.pref_notification_privacy_entries),
          values = stringArrayResource(AppSettingsR.array.pref_notification_privacy_values),
          selectedValue = state.messageNotificationsState.messagePrivacy,
          enabled = state.messageNotificationsState.notificationsEnabled,
          onSelected = callbacks::setMessageNotificationPrivacy
        )
      }

      item {
        Rows.TextRow(
          text = stringResource(AppSettingsR.string.preferences_notifications__while_muted),
          label = getWhileMutedString(state),
          enabled = state.messageNotificationsState.notificationsEnabled,
          onClick = callbacks::onMutedClicked
        )
      }

      item {
        if (CollieFlags.reactionNotificationRules) {
          Rows.TextRow(
            text = stringResource(R.string.CollieReactionNotifications__title).asCollieSettingTitle(),
            label = AnnotatedString(
              stringResource(
                state.messageNotificationsState.reactionNotificationRules.summaryRes(
                  state.messageNotificationsState.reactionNotificationEnabled
                )
              )
            ),
            enabled = state.messageNotificationsState.canEnableNotifications,
            onClick = callbacks::onReactionNotificationsClicked
          )
        } else {
          Rows.ToggleRow(
            text = stringResource(AppSettingsR.string.preferences_notifications__reaction),
            label = stringResource(AppSettingsR.string.preferences_notifications__notify_reaction),
            enabled = state.messageNotificationsState.canEnableNotifications,
            checked = state.messageNotificationsState.reactionNotificationEnabled,
            onCheckChanged = callbacks::setReactionNotificationEnabled
          )
        }
      }

      item {
        Rows.ToggleRow(
          text = stringResource(R.string.preferences_notifications__unread),
          label = stringResource(AppSettingsR.string.preferences_notifications__notify_unread),
          enabled = state.messageNotificationsState.canEnableNotifications,
          checked = state.messageNotificationsState.unreadReminderEnabled,
          onCheckChanged = callbacks::setUnreadReminderEnabled
        )
      }

      item {
        Rows.ToggleRow(
          text = stringResource(AppSettingsR.string.NotificationsSettingsFragment__contact_joins_signal),
          label = stringResource(AppSettingsR.string.NotificationsSettingsFragment__notify_contact),
          enabled = state.messageNotificationsState.canEnableNotifications,
          checked = state.notifyWhenContactJoinsSignal,
          onCheckChanged = callbacks::setNotifyWhenContactJoinsSignal
        )
      }

      item {
        Rows.RadioListRow(
          text = stringResource(AppSettingsR.string.preferences__repeat_alerts),
          labels = stringArrayResource(AppSettingsR.array.pref_repeat_alerts_entries),
          values = stringArrayResource(AppSettingsR.array.pref_repeat_alerts_values),
          selectedValue = state.messageNotificationsState.repeatAlerts.toString(),
          enabled = state.messageNotificationsState.notificationsEnabled,
          onSelected = callbacks::setMessageRepeatAlerts
        )
      }

      item {
        Dividers.Default()
      }

      item {
        Texts.SectionHeader(stringResource(AppSettingsR.string.NotificationsSettingsFragment__sounds))
      }

      if (deviceState.apiLevel >= 30) {
        item {
          Rows.TextRow(
            text = stringResource(AppSettingsR.string.preferences__customize),
            label = stringResource(AppSettingsR.string.preferences__change_sound_and_vibration),
            enabled = state.messageNotificationsState.notificationsEnabled,
            onClick = callbacks::onCustomizeClick
          )
        }
      } else {
        item {
          Rows.TextRow(
            text = stringResource(AppSettingsR.string.preferences__sound),
            label = remember(state.messageNotificationsState.sound) {
              callbacks.getRingtoneSummary(state.messageNotificationsState.sound)
            },
            enabled = state.messageNotificationsState.notificationsEnabled,
            onClick = callbacks::launchMessageSoundSelectionIntent
          )
        }

        item {
          Rows.ToggleRow(
            text = stringResource(AppSettingsR.string.preferences__vibrate),
            checked = state.messageNotificationsState.vibrateEnabled,
            enabled = state.messageNotificationsState.notificationsEnabled,
            onCheckChanged = callbacks::setMessageNotificationVibration
          )
        }

        item {
          Rows.RadioListRow(
            text = {
              Box(
                modifier = Modifier
                  .clip(CircleShape)
                  .size(24.dp)
                  .background(color = getLedColor(state.messageNotificationsState.ledColor))
              )

              Spacer(modifier = Modifier.size(10.dp))

              Text(text = stringResource(AppSettingsR.string.preferences__led_color))
            },
            dialogTitle = stringResource(AppSettingsR.string.preferences__led_color),
            labels = stringArrayResource(AppSettingsR.array.pref_led_color_entries),
            values = stringArrayResource(AppSettingsR.array.pref_led_color_values),
            selectedValue = state.messageNotificationsState.ledColor,
            enabled = state.messageNotificationsState.notificationsEnabled,
            onSelected = callbacks::setMessasgeNotificationLedColor
          )
        }

        if (!deviceState.supportsNotificationChannels) {
          item {
            Rows.RadioListRow(
              text = stringResource(AppSettingsR.string.preferences__pref_led_blink_title),
              labels = stringArrayResource(AppSettingsR.array.pref_led_blink_pattern_entries),
              values = stringArrayResource(AppSettingsR.array.pref_led_blink_pattern_values),
              selectedValue = state.messageNotificationsState.ledBlink,
              enabled = state.messageNotificationsState.notificationsEnabled,
              onSelected = callbacks::setMessasgeNotificationLedBlink
            )
          }
        }
      }

      item {
        Rows.ToggleRow(
          text = stringResource(AppSettingsR.string.preferences_notifications__in_chat_sounds),
          checked = state.messageNotificationsState.inChatSoundsEnabled,
          enabled = state.messageNotificationsState.notificationsEnabled,
          onCheckChanged = callbacks::setMessageNotificationInChatSoundsEnabled
        )
      }

      if (deviceState.apiLevel >= 23 && state.messageNotificationsState.troubleshootReason != null) {
        item {
          Rows.TextRow(
            text = stringResource(AppSettingsR.string.preferences_notifications__troubleshoot),
            onClick = callbacks::onTroubleshootNotificationsClick
          )
        }
      }

      if (deviceState.apiLevel < 30) {
        if (deviceState.supportsNotificationChannels) {
          item {
            Rows.TextRow(
              text = stringResource(AppSettingsR.string.preferences_notifications__priority),
              enabled = state.messageNotificationsState.notificationsEnabled,
              onClick = callbacks::launchNotificationPriorityIntent
            )
          }
        } else {
          item {
            Rows.RadioListRow(
              text = stringResource(AppSettingsR.string.preferences_notifications__priority),
              labels = stringArrayResource(AppSettingsR.array.pref_notification_priority_entries),
              values = stringArrayResource(AppSettingsR.array.pref_notification_priority_values),
              selectedValue = state.messageNotificationsState.priority.toString(),
              enabled = state.messageNotificationsState.notificationsEnabled,
              onSelected = callbacks::setMessageNotificationPriority
            )
          }
        }
      }

      item {
        Dividers.Default()
      }

      item {
        Texts.SectionHeader(stringResource(AppSettingsR.string.NotificationsSettingsFragment__calls))
      }

      item {
        Rows.ToggleRow(
          text = stringResource(AppSettingsR.string.preferences__call_notifications),
          enabled = state.callNotificationsState.canEnableNotifications,
          checked = state.callNotificationsState.notificationsEnabled,
          onCheckChanged = callbacks::setCallNotificationsEnabled
        )
      }

      item {
        val ringtoneSummary = remember(state.callNotificationsState.ringtone) {
          callbacks.getRingtoneSummary(state.callNotificationsState.ringtone)
        }

        Rows.TextRow(
          text = stringResource(AppSettingsR.string.preferences_notifications__ringtone),
          label = ringtoneSummary,
          enabled = state.callNotificationsState.notificationsEnabled,
          onClick = callbacks::launchCallsSoundSelectionIntent
        )
      }

      item {
        Rows.ToggleRow(
          text = stringResource(AppSettingsR.string.preferences__vibrate),
          checked = state.callNotificationsState.vibrateEnabled,
          enabled = state.callNotificationsState.notificationsEnabled,
          onCheckChanged = callbacks::setCallVibrateEnabled
        )
      }

      item {
        Dividers.Default()
      }

      item {
        Rows.TextRow(
          text = stringResource(R.string.NotificationsSettingsFragment__notification_profiles),
          label = stringResource(AppSettingsR.string.NotificationsSettingsFragment__create_a_profile_to_receive_notifications_only_from_people_and_groups_you_choose),
          onClick = callbacks::onNavigationProfilesClick
        )
      }

      item {
        Dividers.Default()
      }

      item {
        Texts.SectionHeader(stringResource(R.string.NotificationsSettingsFragment__notify_when))
      }

      item {
        Rows.ToggleRow(
          text = stringResource(R.string.NotificationsSettingsFragment__new_activity_while_locked),
          label = stringResource(R.string.NotificationsSettingsFragment__receive_notifications_for_messages_or_missed_calls_when_the_app_is_locked),
          checked = state.notifyWhileLocked,
          onCheckChanged = { enabled ->
            callbacks.setNotifyNewActivityWhileLocked(enabled, state.canEnableNotifyWhileLocked)
          }
        )
      }

      item {
        Rows.TextRow(
          text = stringResource(AppSettingsR.string.NotificationsSettingsFragment__reset),
          label = stringResource(AppSettingsR.string.NotificationsSettingsFragment__reset_notifications),
          onClick = { showDialog = true }
        )
      }

      item {
        Dividers.Default()
      }

      item(key = "push-notifications") {
        if (focusPushNotifications) {
          Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
          ) {
            Column {
              Text(
                text = stringResource(R.string.CollieSetup__delivery_title),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 4.dp)
                  .semantics { liveRegion = LiveRegionMode.Polite }
              )
              Text(
                text = stringResource(R.string.NotificationsSettingsFragment__push_notifications),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() }
              )
              Text(
                text = stringResource(R.string.CollieSetup__delivery_settings_hint),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp)
              )
            }
          }
        } else {
          Texts.SectionHeader(
            text = stringResource(R.string.NotificationsSettingsFragment__push_notifications),
            modifier = Modifier.semantics { heading() }
          )
        }
      }

      item {
        Rows.TextRow(
          text = {
            Text(
              text = stringResource(R.string.NotificationsSettingsFragment__select_your_preferred_service_for_push_notifications),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        )
      }

      val notificationMethods = availableNotificationMethods(state.isLinkedDevice, FcmUtil.isSupported())

      val showAlertIcon = when (state.preferredNotificationMethod) {
        NotificationDeliveryMethod.FCM -> !state.canReceiveFcm
        NotificationDeliveryMethod.WEBSOCKET -> false
        NotificationDeliveryMethod.UNIFIEDPUSH -> !state.canReceiveUnifiedPush
      }

      item {
        Rows.RadioListRow(
          text = stringResource(R.string.NotificationsSettingsFragment__delivery_service),
          labels = notificationMethods.map { method -> stringResource(method.stringId) }.toTypedArray(),
          values = notificationMethods.map { method -> method.serialize() }.toTypedArray(),
          selectedValue = state.preferredNotificationMethod.name,
          trailingIcon = if (showAlertIcon) {
            {
              Icon(
                painter = painterResource(android.R.drawable.ic_dialog_alert),
                contentDescription = stringResource(R.string.notification_delivery_service_unavailable),
                tint = colorResource(R.color.signal_alert_primary)
              )
            }
          } else {
            null
          },
          onSelected = { selected ->
            callbacks.onNotificationMethodChanged(
              state.preferredNotificationMethod to NotificationDeliveryMethod.deserialize(selected),
              state.relayDisclosure,
            )
          },
        )
      }

      item {
        Rows.TextRow(
          text = stringResource(R.string.NotificationsSettingsFragment__configure_unifiedpush),
          enabled = state.preferredNotificationMethod == NotificationDeliveryMethod.UNIFIEDPUSH,
          onClick = callbacks::onNavigationUnifiedPushSettings
        )
      }
    }
  }
}

internal fun availableNotificationMethods(isLinkedDevice: Boolean, isFcmSupported: Boolean): List<NotificationDeliveryMethod> =
  NotificationDeliveryMethod.entries.filter { method ->
    when (method) {
      NotificationDeliveryMethod.FCM -> isFcmSupported
      NotificationDeliveryMethod.WEBSOCKET -> true
      NotificationDeliveryMethod.UNIFIEDPUSH -> true
    }
  }

@Composable
private fun getWhileMutedString(state: NotificationsSettingsState): String {
  val body = mutableListOf<String>()
  if (state.messageNotificationsState.allowCallsWhileMuted) {
    body.add(stringResource(R.string.MutedNotificationsFragment__calls))
  }
  if (state.messageNotificationsState.allowMentionsWhileMuted) {
    body.add(stringResource(R.string.MutedNotificationsFragment__mentions))
  }
  if (state.messageNotificationsState.allowRepliesWhileMuted) {
    body.add(stringResource(R.string.MutedNotificationsFragment__replies))
  }
  return if (body.isNotEmpty()) {
    body.joinToString(", ")
  } else {
    stringResource(CoreUiR.string.preferences__none)
  }
}

@Composable
private fun getLedColor(ledColorString: String): Color {
  return when (ledColorString) {
    "green" -> colorResource(CoreUiR.color.green_500)
    "red" -> colorResource(R.color.red_500)
    "blue" -> colorResource(CoreUiR.color.blue_500)
    "yellow" -> colorResource(CoreUiR.color.yellow_500)
    "cyan" -> colorResource(CoreUiR.color.cyan_500)
    "magenta" -> colorResource(CoreUiR.color.pink_500)
    "white" -> colorResource(R.color.white)
    else -> colorResource(R.color.transparent)
  }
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
