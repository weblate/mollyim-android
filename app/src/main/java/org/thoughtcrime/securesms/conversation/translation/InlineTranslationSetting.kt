/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.collie.translation.ipc.v1.CapabilitySnapshot
import org.collie.translation.ipc.v1.TranslationContract
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import java.util.Locale

@Composable
internal fun InlineTranslationSetting(recipientId: RecipientId) {
  val context = LocalContext.current
  if (!CollieglotIdentity.configured) return

  val settings = remember(context, recipientId) { InlineTranslationPreferences(context, recipientId) }
  var selected by remember(settings) { mutableStateOf(settings.read()) }
  var showDialog by remember { mutableStateOf(false) }
  val off = stringResource(R.string.InlineTranslation__off)
  val locale = context.resources.configuration.locales[0]

  Rows.TextRow(
    text = stringResource(R.string.InlineTranslation__title).asCollieSettingTitle(),
    label = AnnotatedString(selected?.label(locale) ?: off),
    onClick = { showDialog = true }
  )
  if (!showDialog) return

  InlineTranslationPickerDialog(
    recipientId = recipientId,
    onDismiss = { showDialog = false },
    onSelected = { selected = it }
  )
}

@Composable
internal fun InlineTranslationPickerDialog(
  recipientId: RecipientId,
  onDismiss: () -> Unit,
  onSelected: (TranslationDirection?) -> Unit = {}
) {
  val context = LocalContext.current
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val identity = remember(context) { CollieglotIdentity(context) }
  if (!CollieglotIdentity.configured) return

  val settings = remember(context, recipientId) { InlineTranslationPreferences(context, recipientId) }
  var selected by remember(settings) { mutableStateOf(settings.read()) }
  var refresh by remember { mutableIntStateOf(0) }
  val choices = rememberCollieglotChoices(identity, refresh)
  val scope = rememberCoroutineScope()
  val onboarding = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++ }
  val locale = context.resources.configuration.locales[0]

  fun select(direction: TranslationDirection?) {
    settings.write(direction)
    selected = direction
    onSelected(direction)
    onDismiss()
  }

  fun selectReady(direction: TranslationDirection) {
    if (choices?.supports(direction) == true && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) select(direction)
  }

  fun launchOnboarding() {
    scope.launch {
      val intent = withContext(Dispatchers.IO) { identity.onboardingIntent() }
      if (intent != null) {
        binderCall { onboarding.launch(intent) }
      } else {
        refresh++
      }
    }
  }

  InlineTranslationPickerDialogContent(
    settings = settings,
    selected = selected,
    choices = choices,
    locale = locale,
    onSelect = ::select,
    onSelectReady = ::selectReady,
    onLaunchOnboarding = ::launchOnboarding,
    onRetry = { refresh++ },
    onDismiss = onDismiss
  )
}

@Composable
internal fun InlineTranslationPickerDialogContent(
  selected: TranslationDirection?,
  choices: ProviderChoices?,
  locale: Locale,
  onSelect: (TranslationDirection?) -> Unit,
  onSelectReady: (TranslationDirection) -> Unit,
  onLaunchOnboarding: () -> Unit,
  onRetry: () -> Unit,
  onDismiss: () -> Unit,
  settings: InlineTranslationPreferences? = null
) {
  var choosingPivot by remember { mutableStateOf(false) }
  var pivotSource by remember { mutableStateOf<String?>(null) }
  val off = stringResource(R.string.InlineTranslation__off)

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.InlineTranslation__title)) },
    text = {
      val scroll = remember(choosingPivot, pivotSource, choices?.status) { ScrollState(0) }
      Column(
        modifier = Modifier
          .heightIn(max = 380.dp)
          .verticalScroll(scroll)
      ) {
        if (choices == null) {
          Text(
            text = stringResource(R.string.InlineTranslation__explanation),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
          Spacer(Modifier.height(12.dp))
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(vertical = 8.dp)
          ) {
            CircularProgressIndicator(
              modifier = Modifier.size(18.dp),
              strokeWidth = 2.dp
            )
            Text(
              text = stringResource(R.string.InlineTranslation__checking),
              style = MaterialTheme.typography.bodyMedium
            )
          }
        } else {
          when (choices.status) {
            CollieglotStatus.READY -> {
              Text(
                text = stringResource(R.string.InlineTranslation__explanation),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
              )
              Spacer(Modifier.height(8.dp))
              if (selected != null && !choices.supports(selected)) {
                Text(
                  text = stringResource(R.string.InlineTranslation__selected_unavailable),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.error,
                  modifier = Modifier.padding(bottom = 8.dp)
                )
              }
              if (choosingPivot) {
                val source = pivotSource
                Rows.TextRow(
                  text = stringResource(R.string.InlineTranslation__back),
                  onClick = {
                    if (source == null) choosingPivot = false else pivotSource = null
                  }
                )
                if (source == null) {
                  Text(
                    text = stringResource(R.string.InlineTranslation__choose_source),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                  )
                  for (tag in choices.pivotSources) {
                    Rows.TextRow(
                      text = languageName(tag, locale),
                      onClick = {
                        if (tag in choices.pivotSources) pivotSource = tag
                      }
                    )
                  }
                } else {
                  Text(
                    text = stringResource(R.string.InlineTranslation__choose_target, languageName(source, locale)),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
                  )
                  for (target in choices.pivot?.pivotTargets(source).orEmpty()) {
                    val direction = TranslationDirection(source, target, TranslationMode.VIA_ENGLISH)
                    Rows.RadioRow(
                      selected = selected == direction,
                      text = languageName(target, locale),
                      modifier = Modifier.selectable(
                        selected = selected == direction,
                        role = Role.RadioButton,
                        onClick = { onSelectReady(direction) }
                      )
                    )
                  }
                }
              } else {
                Rows.RadioRow(
                  selected = selected == null,
                  text = off,
                  modifier = Modifier.selectable(
                    selected = selected == null,
                    role = Role.RadioButton,
                    onClick = { onSelect(null) }
                  )
                )
                if (settings != null && selected != null && choices.supports(selected)) {
                  var flags by remember(settings, selected) { mutableStateOf(settings.flags()) }
                  @Composable
                  fun option(key: String, title: String) {
                    Row(
                      modifier = Modifier.fillMaxWidth().toggleable(key in flags, role = Role.Checkbox) {
                        settings.toggle(key)
                        flags = settings.flags()
                      }.heightIn(min = 48.dp),
                      verticalAlignment = Alignment.CenterVertically
                    ) {
                      androidx.compose.material3.Checkbox(key in flags, onCheckedChange = null)
                      Text(title.asCollieSettingTitle(), modifier = Modifier.padding(start = 12.dp))
                    }
                  }
                  option("preview", stringResource(R.string.InlineTranslation__preview))
                  Text(stringResource(R.string.InlineTranslation__disclosure), style = MaterialTheme.typography.bodySmall)
                  option("auto", stringResource(R.string.InlineTranslation__detect))
                  if ("auto" in flags) {
                    val others = choices.ready.filter { it.target == selected.target && it.source != selected.source }
                    if (others.isNotEmpty()) {
                      Text(stringResource(R.string.InlineTranslation__detect_hint, languageName(selected.source, locale)))
                      for (route in others) option("source-${route.source}", languageName(route.source, locale))
                    }
                  }
                  Dividers.Default()
                }
                if (choices.pivotSources.isNotEmpty()) {
                  val activePivotLabel = selected?.takeIf { it.mode == TranslationMode.VIA_ENGLISH }?.label(locale)
                  Rows.TextRow(
                    text = stringResource(R.string.InlineTranslation__via_english),
                    label = activePivotLabel,
                    onClick = { choosingPivot = true }
                  )
                }
                for (direction in choices.ready) {
                  Rows.RadioRow(
                    selected = selected == direction,
                    text = direction.label(locale),
                    modifier = Modifier.selectable(
                      selected = selected == direction,
                      role = Role.RadioButton,
                      onClick = { onSelectReady(direction) }
                    )
                  )
                }
                if (choices.setupAvailable) {
                  Spacer(Modifier.height(4.dp))
                  Dividers.Default()
                  Rows.TextRow(
                    text = stringResource(R.string.InlineTranslation__manage_collieglot),
                    label = stringResource(R.string.InlineTranslation__manage_collieglot_subtitle),
                    onClick = onLaunchOnboarding
                  )
                }
              }
            }

            CollieglotStatus.AUTHORIZATION_REQUIRED -> {
              CollieglotStatusCard(
                title = stringResource(R.string.InlineTranslation__auth_needed_title),
                body = stringResource(R.string.InlineTranslation__auth_needed_body)
              )
              if (selected != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                  text = stringResource(R.string.InlineTranslation__selected_needs_authorization),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Rows.TextRow(text = off, onClick = { onSelect(null) })
              }
              Spacer(Modifier.height(12.dp))
              Text(
                text = stringResource(R.string.InlineTranslation__privacy_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
              )
            }

            CollieglotStatus.NO_LANGUAGE_PACKS -> {
              CollieglotStatusCard(
                title = stringResource(R.string.InlineTranslation__no_packs_title),
                body = stringResource(R.string.InlineTranslation__no_directions)
              )
              if (selected != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                  text = stringResource(R.string.InlineTranslation__selected_unavailable),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Rows.TextRow(text = off, onClick = { onSelect(null) })
              }
            }

            CollieglotStatus.NOT_INSTALLED -> {
              CollieglotStatusCard(
                title = stringResource(R.string.InlineTranslation__not_installed_title),
                body = stringResource(R.string.InlineTranslation__not_installed_body)
              )
              if (selected != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                  text = stringResource(R.string.InlineTranslation__selected_unavailable),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Rows.TextRow(text = off, onClick = { onSelect(null) })
              }
            }

            CollieglotStatus.INCOMPATIBLE_VERSION -> {
              CollieglotStatusCard(
                title = stringResource(R.string.InlineTranslation__incompatible_title),
                body = stringResource(R.string.InlineTranslation__incompatible_body)
              )
              if (selected != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                  text = stringResource(R.string.InlineTranslation__selected_unavailable),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Rows.TextRow(text = off, onClick = { onSelect(null) })
              }
            }

            CollieglotStatus.UNAVAILABLE -> {
              CollieglotStatusCard(
                title = stringResource(R.string.InlineTranslation__unavailable_title),
                body = stringResource(R.string.InlineTranslation__unavailable)
              )
              if (selected != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                  text = stringResource(R.string.InlineTranslation__selected_unavailable),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Rows.TextRow(text = off, onClick = { onSelect(null) })
              }
            }
          }
        }
      }
    },
    confirmButton = {
      when {
        choices?.status == CollieglotStatus.AUTHORIZATION_REQUIRED && choices.setupAvailable -> {
          TextButton(onClick = onLaunchOnboarding) {
            Text(stringResource(R.string.InlineTranslation__authorize_action))
          }
        }
        choices?.status == CollieglotStatus.NO_LANGUAGE_PACKS && choices.setupAvailable -> {
          TextButton(onClick = onLaunchOnboarding) {
            Text(stringResource(R.string.InlineTranslation__open_collieglot))
          }
        }
        choices?.status == CollieglotStatus.UNAVAILABLE -> {
          TextButton(onClick = onRetry) {
            Text(stringResource(R.string.InlineTranslation__retry))
          }
        }
        else -> {
          TextButton(onClick = onDismiss) {
            Text(stringResource(android.R.string.cancel))
          }
        }
      }
    },
    dismissButton = if (
      (choices?.status == CollieglotStatus.AUTHORIZATION_REQUIRED && choices.setupAvailable) ||
      (choices?.status == CollieglotStatus.NO_LANGUAGE_PACKS && choices.setupAvailable) ||
      choices?.status == CollieglotStatus.UNAVAILABLE
    ) {
      {
        TextButton(onClick = onDismiss) {
          Text(stringResource(android.R.string.cancel))
        }
      }
    } else {
      null
    }
  )
}

@Composable
internal fun CollieglotSetupDialog(
  choices: ProviderChoices?,
  onLaunchOnboarding: () -> Unit,
  onRetry: () -> Unit,
  onDismiss: () -> Unit
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.InlineTranslation__setup_title)) },
    text = {
      val scroll = remember(choices?.status) { ScrollState(0) }
      Column(
        modifier = Modifier
          .heightIn(max = 380.dp)
          .verticalScroll(scroll)
      ) {
        Text(
          text = stringResource(R.string.InlineTranslation__setup_intro),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))
        when (choices?.status) {
          null -> {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
              modifier = Modifier.padding(vertical = 8.dp)
            ) {
              CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp
              )
              Text(
                text = stringResource(R.string.InlineTranslation__checking),
                style = MaterialTheme.typography.bodyMedium
              )
            }
          }
          CollieglotStatus.AUTHORIZATION_REQUIRED -> {
            CollieglotStatusCard(
              title = stringResource(R.string.InlineTranslation__auth_needed_title),
              body = stringResource(R.string.InlineTranslation__auth_needed_body)
            )
          }
          CollieglotStatus.NO_LANGUAGE_PACKS -> {
            CollieglotStatusCard(
              title = stringResource(R.string.InlineTranslation__no_packs_title),
              body = stringResource(R.string.InlineTranslation__no_directions)
            )
          }
          CollieglotStatus.READY -> {
            CollieglotStatusCard(
              title = stringResource(R.string.InlineTranslation__setup_ready_title),
              body = stringResource(R.string.InlineTranslation__setup_ready_body)
            )
          }
          CollieglotStatus.NOT_INSTALLED -> {
            CollieglotStatusCard(
              title = stringResource(R.string.InlineTranslation__not_installed_title),
              body = stringResource(R.string.InlineTranslation__not_installed_body)
            )
          }
          CollieglotStatus.INCOMPATIBLE_VERSION -> {
            CollieglotStatusCard(
              title = stringResource(R.string.InlineTranslation__incompatible_title),
              body = stringResource(R.string.InlineTranslation__incompatible_body)
            )
          }
          CollieglotStatus.UNAVAILABLE -> {
            CollieglotStatusCard(
              title = stringResource(R.string.InlineTranslation__unavailable_title),
              body = stringResource(R.string.InlineTranslation__unavailable)
            )
          }
        }
      }
    },
    confirmButton = {
      when {
        choices?.status == CollieglotStatus.AUTHORIZATION_REQUIRED && choices.setupAvailable -> {
          TextButton(onClick = onLaunchOnboarding) {
            Text(stringResource(R.string.InlineTranslation__authorize_action))
          }
        }
        choices?.status == CollieglotStatus.NO_LANGUAGE_PACKS && choices.setupAvailable -> {
          TextButton(onClick = onLaunchOnboarding) {
            Text(stringResource(R.string.InlineTranslation__open_collieglot))
          }
        }
        choices?.status == CollieglotStatus.READY && choices.setupAvailable -> {
          TextButton(onClick = onLaunchOnboarding) {
            Text(stringResource(R.string.InlineTranslation__manage_collieglot))
          }
        }
        choices?.status == CollieglotStatus.UNAVAILABLE -> {
          TextButton(onClick = onRetry) {
            Text(stringResource(R.string.InlineTranslation__retry))
          }
        }
        else -> {
          TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.InlineTranslation__close))
          }
        }
      }
    },
    dismissButton = if (
      (choices?.status in setOf(CollieglotStatus.AUTHORIZATION_REQUIRED, CollieglotStatus.NO_LANGUAGE_PACKS, CollieglotStatus.READY) && choices?.setupAvailable == true) ||
      choices?.status == CollieglotStatus.UNAVAILABLE
    ) {
      {
        TextButton(onClick = onDismiss) {
          Text(stringResource(R.string.InlineTranslation__close))
        }
      }
    } else {
      null
    }
  )
}

@Composable
private fun CollieglotStatusCard(
  title: String,
  body: String,
  modifier: Modifier = Modifier
) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = SignalTheme.colors.colorSurface2,
    modifier = modifier.fillMaxWidth()
  ) {
    Column(
      verticalArrangement = Arrangement.spacedBy(4.dp),
      modifier = Modifier.padding(14.dp)
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface
      )
      Text(
        text = body,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
    }
  }
}

@Composable
internal fun rememberCollieglotChoices(
  identity: CollieglotIdentity,
  refresh: Int
): ProviderChoices? {
  val context = LocalContext.current
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  var choices by remember { mutableStateOf<ProviderChoices?>(null) }

  LaunchedEffect(identity, lifecycle, refresh) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      choices = null
      choices = identity.loadChoices(context)
    }
  }

  return choices
}

@Composable
internal fun collieglotStatusLabel(choices: ProviderChoices?): String {
  return when (choices?.status) {
    null -> stringResource(R.string.InlineTranslation__status_checking)
    CollieglotStatus.NOT_INSTALLED -> stringResource(R.string.InlineTranslation__status_not_installed)
    CollieglotStatus.INCOMPATIBLE_VERSION -> stringResource(R.string.InlineTranslation__status_incompatible)
    CollieglotStatus.AUTHORIZATION_REQUIRED -> stringResource(R.string.InlineTranslation__status_needs_access)
    CollieglotStatus.NO_LANGUAGE_PACKS -> stringResource(R.string.InlineTranslation__status_no_packs)
    CollieglotStatus.READY -> stringResource(R.string.InlineTranslation__status_ready)
    CollieglotStatus.UNAVAILABLE -> stringResource(R.string.InlineTranslation__status_unavailable)
  }
}

internal enum class CollieglotStatus {
  NOT_INSTALLED,
  INCOMPATIBLE_VERSION,
  AUTHORIZATION_REQUIRED,
  NO_LANGUAGE_PACKS,
  READY,
  UNAVAILABLE
}

internal data class ProviderChoices(
  val status: CollieglotStatus,
  val ready: List<TranslationDirection> = emptyList(),
  val setupAvailable: Boolean = false,
  val pivot: InlineTranslationCapabilities? = null
) {
  val pivotSources: List<String> = pivot?.pivotSources().orEmpty()

  fun supports(direction: TranslationDirection): Boolean = when (direction.mode) {
    TranslationMode.DIRECT -> direction in ready
    TranslationMode.VIA_ENGLISH -> pivot?.supports(direction) == true
  }
}

internal fun resolveProviderChoices(
  installState: CollieglotInstallState,
  hasService: Boolean,
  onboardingAvailable: Boolean,
  capabilities: CapabilitySnapshot?,
  pivot: InlineTranslationCapabilities? = null
): ProviderChoices {
  return when (installState) {
    CollieglotInstallState.NOT_INSTALLED -> ProviderChoices(status = CollieglotStatus.NOT_INSTALLED)
    CollieglotInstallState.UNAPPROVED_VERSION -> ProviderChoices(status = CollieglotStatus.INCOMPATIBLE_VERSION)
    CollieglotInstallState.VERIFIED -> {
      if (!hasService || capabilities == null) {
        ProviderChoices(status = CollieglotStatus.UNAVAILABLE)
      } else {
        when (capabilities.statusCode) {
          TranslationContract.STATUS_GRANT_REQUIRED -> {
            ProviderChoices(
              status = CollieglotStatus.AUTHORIZATION_REQUIRED,
              setupAvailable = onboardingAvailable
            )
          }
          TranslationContract.STATUS_OK -> {
            val parsed = InlineTranslationCapabilities.parse(capabilities)
            if (parsed == null) {
              ProviderChoices(status = CollieglotStatus.UNAVAILABLE)
            } else {
              val sortedRoutes = parsed.readyDirections.sortedWith(
                compareBy(TranslationDirection::source, TranslationDirection::target)
              )
              val status = if (sortedRoutes.isEmpty() && pivot?.pivotSources().orEmpty().isEmpty()) {
                CollieglotStatus.NO_LANGUAGE_PACKS
              } else {
                CollieglotStatus.READY
              }
              ProviderChoices(
                status = status,
                ready = sortedRoutes,
                setupAvailable = onboardingAvailable,
                pivot = pivot
              )
            }
          }
          else -> ProviderChoices(status = CollieglotStatus.UNAVAILABLE)
        }
      }
    }
  }
}

internal suspend fun CollieglotIdentity.loadChoices(context: Context): ProviderChoices {
  val (installState, endpoint, onboarding) = withContext(Dispatchers.IO) {
    val state = installState()
    if (state != CollieglotInstallState.VERIFIED) {
      Triple(state, null, false)
    } else {
      Triple(state, service(), onboardingIntent() != null)
    }
  }
  if (installState != CollieglotInstallState.VERIFIED || endpoint == null) {
    return resolveProviderChoices(
      installState = installState,
      hasService = endpoint != null,
      onboardingAvailable = onboarding,
      capabilities = null
    )
  }
  val caps = CollieglotBinding(context, endpoint).use { binding ->
    val provider = binding.open() ?: return@use null
    TranslationRpc.call { active ->
      if (service() != endpoint || !active()) null else provider.getCapabilities(InlineTranslationCapabilities.VERSION)
    }
  }
  val pivot = if (caps?.statusCode == TranslationContract.STATUS_OK) {
    CollieglotBinding(context, endpoint).use { binding ->
      val provider = binding.open(TranslationMode.VIA_ENGLISH) ?: return@use null
      TranslationRpc.call { active ->
        if (service() != endpoint || !active()) null else provider.capabilities()
      }
    }
  } else {
    null
  }
  return resolveProviderChoices(
    installState = installState,
    hasService = true,
    onboardingAvailable = onboarding,
    capabilities = caps,
    pivot = pivot
  )
}

@Composable
private fun TranslationDirection.label(locale: Locale): String {
  val pair = "${languageName(source, locale)} → ${languageName(target, locale)}"
  return if (mode == TranslationMode.VIA_ENGLISH) stringResource(R.string.InlineTranslation__via_english_pair, pair) else pair
}

private fun languageName(tag: String, locale: Locale): String = Locale.forLanguageTag(tag).getDisplayName(locale)
