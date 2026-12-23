/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.privacy

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withLink
import androidx.compose.ui.tooling.preview.PreviewWrapper
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import org.signal.appsettings.AppSettingsLazyColumn
import org.signal.appsettings.R
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.WindowInteractionObserver
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.SignalPreviewWrapper
import org.signal.core.ui.compose.Snackbars
import org.signal.core.ui.compose.Texts
import org.signal.core.ui.util.ExpirationUtil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.math.roundToInt
import org.signal.core.ui.R as CoreUiR

@VisibleForTesting
object PrivacySettingsTestTags {
  const val SCROLLER = "scroller"
  const val ROW_NETWORK_CHECK_CONNECTION = "row-network-check-connection"
  const val ROW_NETWORK_PROXY = "row-network-proxy"
  const val ROW_PHONE_NUMBER = "row-phone-number"
  const val ROW_BLOCKED = "row-blocked"
  const val ROW_BLOCK_UNKNOWN = "row-block-unknown"
  const val ROW_HIDDEN = "row-hidden"
  const val ROW_READ_RECEIPTS = "row-read-receipts"
  const val ROW_TYPING_INDICATORS = "row-typing-indicators"
  const val ROW_DEFAULT_TIMER = "row-default-timer"
  const val ROW_PASSPHRASE_LOCK = "row-passphrase-lock"
  const val ROW_CHANGE_PASSPHRASE = "row-change-passphrase"
  const val ROW_SCREEN_OFF_LOCK = "row-screen-off-lock"
  const val ROW_SCREEN_OFF_TIMEOUT = "row-screen-off-timeout"
  const val ROW_INACTIVITY_LOCK = "row-inactivity-lock"
  const val ROW_INACTIVITY_TIMEOUT = "row-inactivity-timeout"
  const val ROW_BIOMETRIC_SCREEN_LOCK = "row-biometric-screen-lock"
  const val ROW_SCREEN_SECURITY = "row-screen-security"
  const val ROW_INCOGNITO_KEYBOARD = "row-incognito-keyboard"
  const val TEXT_INCOGNITO_KEYBOARD_DISCLAIMER = "text-incognito-keyboard-disclaimer"
  const val ROW_ADVANCED = "row-advanced"
}

/**
 * The top level privacy settings: who can see the user's number, blocked contacts, messaging privacy, disappearing
 * message defaults and app security.
 */
@Composable
fun PrivacySettingsScreen(
  state: PrivacySettingsState,
  onEvent: (PrivacySettingsEvent) -> Unit,
  modifier: Modifier = Modifier,
  onUserInteraction: () -> Unit = {}
) {
  LifecycleResumeEffect(Unit) {
    onEvent(PrivacySettingsEvent.ScreenResumed)
    onPauseOrDispose {}
  }

  val listState = rememberLazyListState()

  Scaffolds.Settings(
    title = stringResource(R.string.PrivacySettingsScreen__privacy),
    onNavigationClick = { onEvent(PrivacySettingsEvent.NavigateBackClicked) },
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    navigationContentDescription = stringResource(CoreUiR.string.CloseButton__content_description),
    snackbarHost = {
      Snackbars.Host(
        message = state.snackbar.message(),
        onDismissed = { onEvent(PrivacySettingsEvent.SnackbarDismissed) }
      )
    },
    modifier = modifier,
    expandableTitle = true
  ) { paddingValues ->
    AppSettingsLazyColumn(
      scaffoldPadding = paddingValues,
      state = listState,
      modifier = Modifier.testTag(PrivacySettingsTestTags.SCROLLER)
    ) {
      if (state.hasPhoneNumber) {
        item {
          Rows.TextRow(
            text = stringResource(R.string.preferences_app_protection__phone_number),
            label = stringResource(R.string.preferences_app_protection__choose_who_can_see),
            onClick = { onEvent(PrivacySettingsEvent.PhoneNumberClicked) },
            modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_PHONE_NUMBER)
          )
        }

        item {
          Dividers.Default()
        }
      }

      if (state.showHiddenContacts) {
        item {
          Texts.SectionHeader(text = stringResource(R.string.PrivacySettingsScreen__hidden_and_blocked))
        }

        item {
          Rows.TextRow(
            text = stringResource(R.string.PrivacySettingsScreen__hidden),
            label = if (state.hiddenCount == 0) {
              stringResource(R.string.PrivacySettingsScreen__none)
            } else {
              pluralStringResource(R.plurals.PrivacySettingsScreen__d_hidden_contacts, state.hiddenCount, state.hiddenCount)
            },
            icon = SignalIcons.VisibleSlash.painter,
            onClick = { onEvent(PrivacySettingsEvent.HiddenContactsClicked) },
            modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_HIDDEN)
          )
        }
      }

      item {
        Rows.TextRow(
          text = stringResource(R.string.PrivacySettingsFragment__blocked),
          label = if (state.showHiddenContacts && state.blockedCount == 0) {
            stringResource(R.string.PrivacySettingsScreen__none)
          } else {
            pluralStringResource(R.plurals.PrivacySettingsFragment__d_contacts, state.blockedCount, state.blockedCount)
          },
          icon = if (state.showHiddenContacts) SignalIcons.Block.painter else null,
          onClick = { onEvent(PrivacySettingsEvent.BlockedClicked) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_BLOCKED)
        )
      }

      item {
        Rows.ToggleRow(
          checked = state.blockUnknown,
          text = stringResource(R.string.preferences__block_unknown).asCollieSettingTitle(),
          label = AnnotatedString(stringResource(R.string.preferences__block_users_youve_never_been_in_contact_with_and_who_are_not_saved_in_your_contacts)),
          onCheckChanged = { onEvent(PrivacySettingsEvent.BlockUnknownToggled(it)) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_BLOCK_UNKNOWN)
        )
      }

      item {
        Dividers.Default()
      }

      item {
        Texts.SectionHeader(text = stringResource(R.string.PrivacySettingsFragment__messaging))
      }

      item {
        Rows.ToggleRow(
          checked = state.readReceipts,
          text = stringResource(R.string.preferences__read_receipts),
          label = stringResource(R.string.preferences__if_read_receipts_are_disabled_you_wont_be_able_to_see_read_receipts),
          onCheckChanged = { onEvent(PrivacySettingsEvent.ReadReceiptsToggled(it)) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_READ_RECEIPTS)
        )
      }

      item {
        Rows.ToggleRow(
          checked = state.typingIndicators,
          text = stringResource(R.string.preferences__typing_indicators),
          label = stringResource(R.string.preferences__if_typing_indicators_are_disabled_you_wont_be_able_to_see_typing_indicators),
          onCheckChanged = { onEvent(PrivacySettingsEvent.TypingIndicatorsToggled(it)) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_TYPING_INDICATORS)
        )
      }

      item {
        Dividers.Default()
      }

      item {
        Texts.SectionHeader(text = stringResource(R.string.PrivacySettingsFragment_data_at_rest))
      }

      item {
        Rows.ToggleRow(
          checked = state.passphraseLock,
          text = stringResource(R.string.preferences__passphrase_lock),
          label = stringResource(R.string.preferences__protect_molly_database_with_a_passphrase),
          onCheckChanged = { onEvent(PrivacySettingsEvent.PassphraseLockToggled(it)) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_PASSPHRASE_LOCK)
        )
      }

      item {
        Rows.TextRow(
          text = stringResource(R.string.preferences__change_passphrase),
          enabled = state.passphraseLock,
          onClick = { onEvent(PrivacySettingsEvent.ChangePassphraseClicked) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_CHANGE_PASSPHRASE)
        )
      }

      item {
        PassphraseLockSwitch(PassphraseLockTrigger.ScreenOff, state.screenOffLock, state.passphraseLock, onEvent)
      }

      if (state.passphraseLock && state.screenOffLock.enabled) {
        item {
          PassphraseTimeoutControls(PassphraseLockTrigger.ScreenOff, state.screenOffLock.timeoutSeconds, onEvent, onUserInteraction)
        }
      }

      item {
        PassphraseLockSwitch(PassphraseLockTrigger.AppInactivity, state.appInactivityLock, state.passphraseLock, onEvent)
      }

      if (state.passphraseLock && state.appInactivityLock.enabled) {
        item {
          PassphraseTimeoutControls(PassphraseLockTrigger.AppInactivity, state.appInactivityLock.timeoutSeconds, onEvent, onUserInteraction)
        }
      }

      item {
        Dividers.Default()
      }

      item {
        Texts.SectionHeader(text = stringResource(R.string.PrivacySettingsScreen__disappearing_messages))
      }

      item {
        DefaultTimerRow(
          timer = state.universalExpireTimer,
          onClick = { onEvent(PrivacySettingsEvent.DefaultTimerClicked) }
        )
      }

      item {
        Dividers.Default()
      }

      item {
        Texts.SectionHeader(text = stringResource(R.string.PrivacySettingsFragment__app_security))
      }

      item {
        Rows.ToggleRow(
          checked = state.biometricScreenLock,
          text = stringResource(R.string.preferences_app_protection__screen_lock),
          label = stringResource(R.string.PrivacySettingsFragment__lock_molly_access_with_fingerprint_or_face_recognition),
          onCheckChanged = { onEvent(PrivacySettingsEvent.BiometricScreenLockToggled(it)) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_BIOMETRIC_SCREEN_LOCK)
        )
      }

      item {
        Rows.ToggleRow(
          checked = state.isScreenSecurityEnabled,
          enabled = !state.isScreenSecurityForced,
          text = stringResource(R.string.preferences__screen_security),
          label = stringResource(R.string.PrivacySettingsFragment__block_screenshots_in_the_recents_list_and_inside_the_app),
          onCheckChanged = { onEvent(PrivacySettingsEvent.ScreenSecurityToggled(it)) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_SCREEN_SECURITY)
        )
      }

      item {
        Rows.ToggleRow(
          checked = state.incognitoKeyboard,
          text = stringResource(R.string.preferences__incognito_keyboard),
          label = stringResource(R.string.preferences__request_keyboard_to_disable),
          onCheckChanged = { onEvent(PrivacySettingsEvent.IncognitoKeyboardToggled(it)) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_INCOGNITO_KEYBOARD)
        )
      }

      item {
        IncognitoKeyboardDisclaimer(onEvent = onEvent)
      }

      item {
        Dividers.Default()
      }

      networkSection(state, onEvent)

      item {
        Rows.TextRow(
          text = stringResource(R.string.PrivacySettingsScreen__advanced),
          label = stringResource(R.string.PrivacySettingsFragment__signal_message_and_calls),
          onClick = { onEvent(PrivacySettingsEvent.AdvancedClicked) },
          modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_ADVANCED)
        )
      }
    }
  }
}

@Composable
private fun PassphraseLockSwitch(
  trigger: PassphraseLockTrigger,
  policy: PassphraseLockPolicy,
  enabled: Boolean,
  onEvent: (PrivacySettingsEvent) -> Unit
) {
  val screenOff = trigger == PassphraseLockTrigger.ScreenOff
  val title = if (screenOff) R.string.PrivacySettingsScreen__screen_off_lock else R.string.PrivacySettingsScreen__app_inactivity_lock
  val tag = if (screenOff) PrivacySettingsTestTags.ROW_SCREEN_OFF_LOCK else PrivacySettingsTestTags.ROW_INACTIVITY_LOCK
  Rows.ToggleRow(
    checked = policy.enabled,
    text = stringResource(title).asCollieSettingTitle(),
    enabled = enabled,
    onCheckChanged = { onEvent(PrivacySettingsEvent.PassphraseLockTriggerToggled(trigger, it)) },
    modifier = Modifier.testTag(tag)
  )
}

private val timeoutPresets = listOf(1L, 15L, 30L, 60L, 120L, 300L, 600L, 900L, 1800L, 3600L, 14400L, 86400L)

@Composable
private fun PassphraseTimeoutControls(
  trigger: PassphraseLockTrigger,
  timeoutSeconds: Long,
  onEvent: (PrivacySettingsEvent) -> Unit,
  onUserInteraction: () -> Unit
) {
  val screenOff = trigger == PassphraseLockTrigger.ScreenOff
  val minimum = if (screenOff) 0L else 1L
  val current = timeoutSeconds.coerceAtLeast(minimum)
  val choices = remember(screenOff, current) {
    (timeoutPresets + minimum + current).distinct().sorted()
  }
  var selected by remember(current) { mutableLongStateOf(current) }
  var showingExactEntry by rememberSaveable { mutableStateOf(false) }
  val title = stringResource(if (screenOff) R.string.PrivacySettingsScreen__screen_off_timeout else R.string.PrivacySettingsScreen__app_inactivity_timeout)
  val tag = if (screenOff) PrivacySettingsTestTags.ROW_SCREEN_OFF_TIMEOUT else PrivacySettingsTestTags.ROW_INACTIVITY_TIMEOUT
  val displayValue = when {
    selected == 0L -> stringResource(R.string.PrivacySettingsScreen__lock_immediately)
    selected <= Int.MAX_VALUE -> ExpirationUtil.getExpirationDisplayValue(LocalContext.current, selected.toInt())
    else -> {
      // Plural rules need an Int. They only look at the last digits, so keep those.
      val quantity = 1_000_000 + (selected % 1_000_000).toInt()
      pluralStringResource(CoreUiR.plurals.expiration_seconds, quantity, selected)
    }
  }
  fun save(seconds: Long) {
    onEvent(PrivacySettingsEvent.PassphraseLockTimeoutSelected(trigger, seconds))
  }

  Rows.TextRow(
    text = title.asCollieSettingTitle(),
    label = AnnotatedString(displayValue),
    onClick = { showingExactEntry = true },
    modifier = Modifier.testTag(tag)
  )
  Slider(
    value = choices.indexOf(selected).toFloat(),
    onValueChange = { selected = choices[it.roundToInt()] },
    onValueChangeFinished = { if (selected != current) save(selected) },
    valueRange = 0f..choices.lastIndex.toFloat(),
    steps = choices.size - 2,
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = dimensionResource(CoreUiR.dimen.gutter))
      .semantics {
        contentDescription = title
        stateDescription = displayValue
      }
  )

  if (showingExactEntry) {
    var input by rememberSaveable(current) { mutableStateOf(current.toString()) }
    val seconds = input.toLongOrNull()?.takeIf { it >= minimum }
    Dialogs.BaseAlertDialog(
      modifier = Modifier,
      onDismissRequest = { showingExactEntry = false },
      title = { Text(title) },
      text = {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val reportInteraction by rememberUpdatedState(onUserInteraction)
        SideEffect {
          window?.let { WindowInteractionObserver.observeDialog(it, Runnable { reportInteraction() }) }
        }
        OutlinedTextField(
          value = input,
          onValueChange = {
            onUserInteraction()
            input = it
          },
          label = { Text(stringResource(R.string.PrivacySettingsScreen__seconds)) },
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          singleLine = true,
          isError = input.isNotEmpty() && seconds == null
        )
      },
      confirmButton = {
        TextButton(
          enabled = seconds != null,
          onClick = {
            seconds?.let(::save)
            showingExactEntry = false
          }
        ) {
          Text(stringResource(android.R.string.ok))
        }
      },
      dismissButton = {
        TextButton(onClick = { showingExactEntry = false }) {
          Text(stringResource(android.R.string.cancel))
        }
      }
    )
  }
}

@Composable
private fun DefaultTimerRow(
  timer: Duration,
  onClick: () -> Unit
) {
  val context = LocalContext.current
  val seconds = timer.inWholeSeconds.toInt()
  val value = ExpirationUtil.getExpirationAbbreviatedDisplayValue(context, seconds)
  val valueDescription = ExpirationUtil.getExpirationDisplayValue(context, seconds)

  Rows.TextRow(
    text = {
      with(Rows) {
        TextAndLabel(
          text = stringResource(R.string.PrivacySettingsFragment__default_timer_for_new_changes),
          label = stringResource(R.string.PrivacySettingsFragment__set_a_default_disappearing_message_timer_for_all_new_chats_started_by_you)
        )
      }

      Spacer(Modifier.width(16.dp))

      Text(
        text = value,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics { contentDescription = valueDescription }
      )
    },
    onClick = onClick,
    modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_DEFAULT_TIMER)
  )
}

@Composable
private fun IncognitoKeyboardDisclaimer(onEvent: (PrivacySettingsEvent) -> Unit) {
  Text(
    text = buildAnnotatedString {
      append(stringResource(R.string.preferences__this_setting_is_not_a_guarantee))
      append(" ")

      withLink(
        LinkAnnotation.Clickable(
          tag = "learn-more",
          styles = TextLinkStyles(style = SpanStyle(color = MaterialTheme.colorScheme.onSurface)),
          linkInteractionListener = { onEvent(PrivacySettingsEvent.IncognitoKeyboardLearnMoreClicked) }
        )
      ) {
        append(stringResource(R.string.PrivacySettingsScreen__learn_more))
      }
    },
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier
      .padding(horizontal = dimensionResource(CoreUiR.dimen.gutter), vertical = 16.dp)
      .testTag(PrivacySettingsTestTags.TEXT_INCOGNITO_KEYBOARD_DISCLAIMER)
  )
}

/** COLLIE: Inline network checks, so a connection problem can be diagnosed without leaving Privacy. */
private fun LazyListScope.networkSection(
  state: PrivacySettingsState,
  onEvent: (PrivacySettingsEvent) -> Unit
) {
  item {
    Texts.SectionHeader(text = stringResource(R.string.preferences__network))
  }

  item {
    Rows.TextRow(
      text = stringResource(R.string.preferences_network__check_connection).asCollieSettingTitle(),
      label = AnnotatedString(state.networkConnectionStatus.message()),
      enabled = state.networkConnectionStatus !is PrivacySettingsState.NetworkConnectionStatus.Checking,
      onClick = { onEvent(PrivacySettingsEvent.NetworkCheckConnectionClicked) },
      modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_NETWORK_CHECK_CONNECTION)
    )
  }

  item {
    Rows.TextRow(
      text = stringResource(R.string.preferences_use_proxy),
      label = state.proxySummary.message(),
      onClick = { onEvent(PrivacySettingsEvent.NetworkProxyClicked) },
      modifier = Modifier.testTag(PrivacySettingsTestTags.ROW_NETWORK_PROXY)
    )
  }

  item {
    Dividers.Default()
  }
}

@Composable
private fun PrivacySettingsState.NetworkConnectionStatus.message(): String {
  return when (this) {
    PrivacySettingsState.NetworkConnectionStatus.NotChecked -> stringResource(R.string.network_privacy_inline__not_checked)
    is PrivacySettingsState.NetworkConnectionStatus.Checking -> if (throughProxy) {
      stringResource(R.string.network_privacy_inline__checking_through_proxy)
    } else {
      stringResource(R.string.network_privacy_inline__checking)
    }
    PrivacySettingsState.NetworkConnectionStatus.Succeeded -> stringResource(R.string.network_privacy_inline__test_succeeded)
    PrivacySettingsState.NetworkConnectionStatus.Failed -> stringResource(R.string.network_privacy_inline__test_failed)
  }
}

@Composable
private fun PrivacySettingsState.ProxySummary.message(): String {
  return when (this) {
    PrivacySettingsState.ProxySummary.None -> stringResource(R.string.network_privacy_inline__proxy_not_configured)
    PrivacySettingsState.ProxySummary.Orbot -> stringResource(R.string.network_privacy_inline__proxy_orbot_configured)
    is PrivacySettingsState.ProxySummary.Socks5 -> stringResource(R.string.network_privacy_inline__proxy_socks5_configured, host, port)
  }
}

@Composable
private fun PrivacySettingsState.Snackbar.message(): String? {
  return when (this) {
    PrivacySettingsState.Snackbar.None -> null
    PrivacySettingsState.Snackbar.BiometricsUnavailable -> stringResource(R.string.PrivacySettingsFragment__no_biometric_features_available_on_this_device)
    PrivacySettingsState.Snackbar.BiometricEnrollmentRequired -> stringResource(R.string.PrivacySettingsFragment__please_first_setup_your_biometrics_in_android_settings)
    PrivacySettingsState.Snackbar.DeviceSecuritySettingsUnavailable -> stringResource(R.string.PrivacySettingsFragment__failed_to_navigate_to_system_settings)
  }
}

private val previewState = PrivacySettingsState(
  blockedCount = 3,
  readReceipts = true,
  typingIndicators = true,
  universalExpireTimer = 1.days,
  passphraseLock = true,
  screenOffLock = PassphraseLockPolicy(true, 300),
  appInactivityLock = PassphraseLockPolicy(true, 900),
  biometricScreenLock = true,
  screenSecurity = true
)

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun PrivacySettingsScreenPreview() {
  PrivacySettingsScreen(state = previewState, onEvent = {})
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun PrivacySettingsScreenDefaultsPreview() {
  PrivacySettingsScreen(state = PrivacySettingsState(), onEvent = {})
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun PrivacySettingsScreenInsecureDevicePreview() {
  PrivacySettingsScreen(state = previewState.copy(hasPhoneNumber = false), onEvent = {})
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun PrivacySettingsScreenPassphrasePreview() {
  PrivacySettingsScreen(
    state = previewState.copy(screenOffLock = PassphraseLockPolicy(true, 7200)),
    onEvent = {}
  )
}
