/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Parcelable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import org.collie.translation.ipc.v1.CapabilitySnapshot
import org.collie.translation.ipc.v1.TranslationContract
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R

@Composable
internal fun InlineTranslationSetting(recipientId: RecipientId) {
  val context = LocalContext.current
  if (!CollieglotIdentity.configured) return

  val settings = remember(context, recipientId) { InlineTranslationPreferences(context, recipientId) }
  var selected by remember(settings) { mutableStateOf(settings.read()) }
  var showDialog by remember { mutableStateOf(false) }
  val locale = context.resources.configuration.locales[0]

  Rows.TextRow(
    text = stringResource(R.string.InlineTranslation__title).asCollieSettingTitle(),
    label = AnnotatedString(
      selected?.let {
        if (AUTO in settings.flags()) stringResource(R.string.InlineTranslation__auto, languageName(it.target, locale)) else it.label(locale)
      } ?: stringResource(R.string.InlineTranslation__off)
    ),
    onClick = { showDialog = true }
  )
  if (!showDialog) return

  InlineTranslationPickerDialog(
    recipientId = recipientId,
    onDismiss = {
      selected = settings.read()
      showDialog = false
    }
  )
}

@Composable
internal fun InlineTranslationPickerDialog(
  recipientId: RecipientId,
  onDismiss: () -> Unit,
  startEnabled: Boolean = false
) {
  val context = LocalContext.current
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val identity = remember(context) { CollieglotIdentity(context) }
  if (!CollieglotIdentity.configured) return

  val settings = remember(context, recipientId) { InlineTranslationPreferences(context, recipientId) }
  var refresh by remember { mutableIntStateOf(0) }
  val choices = rememberCollieglotChoices(identity, refresh)
  val scope = rememberCoroutineScope()
  val onboarding = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++ }

  InlineTranslationPickerDialogContent(
    saved = remember(settings) { settings.read() },
    savedFlags = remember(settings) { settings.flags() },
    startEnabled = startEnabled,
    choices = choices,
    locale = context.resources.configuration.locales[0],
    onSave = { direction, flags ->
      if (direction == null || choices?.supports(direction) == true && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
        settings.save(direction, flags)
        onDismiss()
      }
    },
    onLaunchOnboarding = {
      scope.launch {
        val intent = withContext(Dispatchers.IO) { identity.onboardingIntent() }
        if (intent != null) {
          binderCall { onboarding.launch(intent) }
        } else {
          refresh++
        }
      }
    },
    onRetry = { refresh++ },
    onDismiss = onDismiss
  )
}

private const val AUTO = "auto"
private const val PREVIEW = "preview"

/** What the open dialog shows. Nothing reaches the chat until OK. */
@Parcelize
internal data class TranslationDraft(
  val enabled: Boolean,
  val source: String,
  val target: String,
  val auto: Boolean = false,
  val sources: Set<String> = setOf(source),
  val preview: Boolean = false
) : Parcelable {

  fun direction(choices: ProviderChoices, saved: TranslationDirection? = null): TranslationDirection? =
    saved?.takeIf { it.source == source && it.target == target && choices.supports(it) } ?: choices.route(source, target)

  fun flags(choices: ProviderChoices): Set<String> = buildSet {
    if (preview) add(PREVIEW)
    if (auto) {
      add(AUTO)
      for (tag in sources - source) {
        val route = choices.route(tag, target) ?: continue
        add("source-$tag")
        if (route.mode == TranslationMode.VIA_ENGLISH) add("via-$tag")
      }
    }
  }

  fun withTarget(tag: String, choices: ProviderChoices): TranslationDraft {
    val available = choices.sources(tag)
    val kept = sources.filterTo(mutableSetOf()) { it in available }
    val main = source.takeIf { it in available } ?: kept.firstOrNull() ?: available.firstOrNull() ?: source
    return copy(source = main, target = tag, sources = kept + main)
  }

  fun withSource(tag: String, choices: ProviderChoices, locale: Locale): TranslationDraft {
    val targets = choices.targets(tag)
    return copy(auto = false, source = tag, target = if (target in targets) target else preferredTarget(targets, locale) ?: target, sources = setOf(tag))
  }

  companion object {
    fun from(saved: TranslationDirection?, flags: Set<String>, startEnabled: Boolean, choices: ProviderChoices, locale: Locale): TranslationDraft? {
      if (saved != null) {
        val extra = flags.filter { it.startsWith("source-") }.map { it.removePrefix("source-") }
        return TranslationDraft(true, saved.source, saved.target, AUTO in flags, extra.toSet() + saved.source, PREVIEW in flags)
      }
      val target = preferredTarget(choices.allTargets, locale) ?: return null
      val source = choices.sources(target).firstOrNull() ?: return null
      return TranslationDraft(startEnabled, source, target)
    }

    private fun preferredTarget(targets: List<String>, locale: Locale): String? =
      targets.firstOrNull { it == locale.toLanguageTag() } ?: targets.firstOrNull { Locale.forLanguageTag(it).language == locale.language } ?: targets.firstOrNull()
  }
}

private enum class PickerPage {
  MAIN, SOURCE, TARGET, DETECT, ASSUME;

  val parent get() = if (this == ASSUME) DETECT else MAIN
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InlineTranslationPickerDialogContent(
  saved: TranslationDirection?,
  choices: ProviderChoices?,
  locale: Locale,
  onSave: (TranslationDirection?, Set<String>) -> Unit,
  onLaunchOnboarding: () -> Unit,
  onRetry: () -> Unit,
  onDismiss: () -> Unit,
  savedFlags: Set<String> = emptySet(),
  startEnabled: Boolean = false
) {
  var edited by rememberSaveable { mutableStateOf<TranslationDraft?>(null) }
  var page by rememberSaveable { mutableStateOf(PickerPage.MAIN) }
  val ready = choices?.takeIf { it.status == CollieglotStatus.READY }
  val draft = ready?.let { edited ?: TranslationDraft.from(saved, savedFlags, startEnabled, it, locale) }
  val shown = if (draft == null) PickerPage.MAIN else page

  BasicAlertDialog(onDismissRequest = { if (shown == PickerPage.MAIN) onDismiss() else page = shown.parent }) {
    Surface(shape = AlertDialogDefaults.shape, color = AlertDialogDefaults.containerColor, tonalElevation = AlertDialogDefaults.TonalElevation) {
      Column(Modifier.padding(top = 24.dp, bottom = 16.dp)) {
        Text(
          text = stringResource(
            when (shown) {
              PickerPage.MAIN -> R.string.InlineTranslation__menu_translate
              PickerPage.SOURCE -> R.string.InlineTranslation__source
              PickerPage.TARGET -> R.string.InlineTranslation__target
              PickerPage.DETECT -> R.string.InlineTranslation__detect_languages
              PickerPage.ASSUME -> R.string.InlineTranslation__assume
            }
          ),
          style = MaterialTheme.typography.headlineSmall,
          color = AlertDialogDefaults.titleContentColor,
          modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() }
        )
        Spacer(Modifier.height(12.dp))
        val scroll = remember(shown, choices?.status) { ScrollState(0) }
        Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)) {
          when {
            choices == null -> CheckingCollieglot(Modifier.padding(horizontal = 24.dp))
            draft == null -> ProviderProblem(choices, saved != null, onTurnOff = { onSave(null, emptySet()) })
            shown == PickerPage.MAIN -> {
              MainPage(
                draft = draft,
                direction = draft.direction(choices, saved),
                choices = choices,
                locale = locale,
                onChange = { edited = it },
                onOpen = { page = it },
                onManage = onLaunchOnboarding
              )
            }
            else -> {
              LanguagePage(shown, draft, choices, locale, onChange = { edited = it }, onAssume = { page = PickerPage.ASSUME }, onDone = { page = shown.parent })
            }
          }
        }
        Row(
          modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 16.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
        ) {
          if (shown != PickerPage.MAIN) {
            TextButton(onClick = { page = shown.parent }) { Text(stringResource(R.string.InlineTranslation__back)) }
          } else {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
            when {
              choices != null && draft != null -> {
                val direction = draft.direction(choices, saved)
                TextButton(
                  enabled = !draft.enabled || direction != null,
                  onClick = { if (draft.enabled) onSave(direction, draft.flags(choices)) else onSave(null, emptySet()) }
                ) { Text(stringResource(android.R.string.ok)) }
              }
              choices?.status == CollieglotStatus.AUTHORIZATION_REQUIRED && choices.setupAvailable -> {
                TextButton(onClick = onLaunchOnboarding) { Text(stringResource(R.string.InlineTranslation__authorize_action)) }
              }
              choices?.status == CollieglotStatus.NO_LANGUAGE_PACKS && choices.setupAvailable -> {
                TextButton(onClick = onLaunchOnboarding) { Text(stringResource(R.string.InlineTranslation__open_collieglot)) }
              }
              choices?.status == CollieglotStatus.UNAVAILABLE -> {
                TextButton(onClick = onRetry) { Text(stringResource(R.string.InlineTranslation__retry)) }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun MainPage(
  draft: TranslationDraft,
  direction: TranslationDirection?,
  choices: ProviderChoices,
  locale: Locale,
  onChange: (TranslationDraft) -> Unit,
  onOpen: (PickerPage) -> Unit,
  onManage: () -> Unit
) {
  Rows.ToggleRow(
    checked = draft.enabled,
    text = stringResource(R.string.InlineTranslation__enabled),
    onCheckChanged = { onChange(draft.copy(enabled = it)) }
  )
  if (draft.enabled) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp).height(IntrinsicSize.Min),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      LanguageButton(
        label = stringResource(R.string.InlineTranslation__pair_from),
        value = if (draft.auto) stringResource(R.string.InlineTranslation__pair_auto) else languageName(draft.source, locale),
        onClick = { onOpen(PickerPage.SOURCE) },
        modifier = Modifier.weight(1f)
      )
      Icon(ImageVector.vectorResource(R.drawable.symbol_arrow_end_24), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
      LanguageButton(
        label = stringResource(R.string.InlineTranslation__pair_to),
        value = languageName(draft.target, locale),
        onClick = { onOpen(PickerPage.TARGET) },
        modifier = Modifier.weight(1f)
      )
    }
    if (draft.auto) {
      Rows.TextRow(
        text = stringResource(R.string.InlineTranslation__detect_languages),
        label = draft.sources.map { languageName(it, locale) }.sorted().joinToString(),
        onClick = { onOpen(PickerPage.DETECT) }
      )
    }
    if (direction == null) {
      Note(stringResource(R.string.InlineTranslation__selected_unavailable), MaterialTheme.colorScheme.error)
    } else if (direction.mode == TranslationMode.VIA_ENGLISH) {
      Note(stringResource(R.string.InlineTranslation__through_english))
    }
    Rows.ToggleRow(
      checked = draft.preview,
      text = stringResource(R.string.InlineTranslation__preview),
      label = stringResource(R.string.InlineTranslation__disclosure),
      onCheckChanged = { onChange(draft.copy(preview = it)) }
    )
  }
  Note(stringResource(R.string.InlineTranslation__coverage))
  if (choices.setupAvailable) {
    Rows.TextRow(
      text = stringResource(R.string.InlineTranslation__manage_packs),
      onClick = onManage
    )
  }
}

@Composable
private fun LanguageButton(label: String, value: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
  Surface(onClick = onClick, shape = RoundedCornerShape(12.dp), color = SignalTheme.colors.colorSurface5, modifier = modifier.fillMaxHeight()) {
    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
      Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      Text(value, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
    }
  }
}

@Composable
private fun LanguagePage(
  page: PickerPage,
  draft: TranslationDraft,
  choices: ProviderChoices,
  locale: Locale,
  onChange: (TranslationDraft) -> Unit,
  onAssume: () -> Unit,
  onDone: () -> Unit
) {
  @Composable
  fun Choice(text: String, selected: Boolean, change: () -> TranslationDraft) {
    val pick = {
      onChange(change())
      onDone()
    }
    Rows.RadioRow(
      selected = selected,
      text = text,
      modifier = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = pick)
    )
  }

  fun named(tags: Collection<String>) = tags.map { it to languageName(it, locale) }.sortedBy { it.second }

  when (page) {
    PickerPage.MAIN -> Unit
    PickerPage.SOURCE -> {
      Choice(stringResource(R.string.InlineTranslation__detect), draft.auto) {
        if (draft.auto) draft else draft.copy(auto = true, sources = choices.sources(draft.target).toSet() + draft.source)
      }
      Dividers.Default()
      for ((tag, name) in named(choices.allSources)) {
        Choice(name, !draft.auto && tag == draft.source) { draft.withSource(tag, choices, locale) }
      }
    }
    PickerPage.TARGET -> {
      for ((tag, name) in named(if (draft.auto) choices.allTargets else choices.targets(draft.source))) {
        Choice(name, tag == draft.target) { draft.withTarget(tag, choices) }
      }
    }
    PickerPage.ASSUME -> {
      Note(stringResource(R.string.InlineTranslation__assume_hint))
      for ((tag, name) in named(draft.sources)) {
        Choice(name, tag == draft.source) { draft.copy(source = tag) }
      }
    }
    PickerPage.DETECT -> {
      for ((tag, name) in named(choices.sources(draft.target))) {
        val checked = tag in draft.sources
        // At least one language has to stay on.
        val enabled = !checked || draft.sources.size > 1
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .toggleable(checked, enabled = enabled, role = Role.Checkbox) {
              val sources = if (checked) draft.sources - tag else draft.sources + tag
              onChange(draft.copy(sources = sources, source = draft.source.takeIf { it in sources } ?: sources.first()))
            }
            .heightIn(min = 48.dp)
            .padding(horizontal = 24.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
          Checkbox(checked, onCheckedChange = null, enabled = enabled)
          Text(name, style = MaterialTheme.typography.bodyLarge)
        }
      }
      if (draft.sources.size > 1) {
        Dividers.Default()
        Rows.TextRow(
          text = stringResource(R.string.InlineTranslation__assume),
          label = languageName(draft.source, locale),
          onClick = onAssume
        )
      }
    }
  }
}

@Composable
private fun Note(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
  Text(
    text = text,
    style = MaterialTheme.typography.bodyMedium,
    color = color,
    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
  )
}

@Composable
private fun CheckingCollieglot(modifier: Modifier = Modifier) {
  Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    modifier = modifier.padding(vertical = 8.dp)
  ) {
    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
    Text(stringResource(R.string.InlineTranslation__checking), style = MaterialTheme.typography.bodyMedium)
  }
}

@Composable
private fun ProviderProblem(choices: ProviderChoices, isOn: Boolean, onTurnOff: () -> Unit) {
  ProviderStatusCard(choices.status, Modifier.padding(horizontal = 24.dp))
  val needsAccess = choices.status == CollieglotStatus.AUTHORIZATION_REQUIRED
  if (needsAccess) Note(stringResource(R.string.InlineTranslation__privacy_note))
  if (isOn) {
    Note(stringResource(if (needsAccess) R.string.InlineTranslation__selected_needs_authorization else R.string.InlineTranslation__selected_unavailable))
    Rows.TextRow(text = stringResource(R.string.InlineTranslation__menu_turn_off), onClick = onTurnOff)
  }
}

@Composable
private fun ProviderStatusCard(status: CollieglotStatus, modifier: Modifier = Modifier) {
  val (title, body) = when (status) {
    CollieglotStatus.AUTHORIZATION_REQUIRED -> R.string.InlineTranslation__auth_needed_title to R.string.InlineTranslation__auth_needed_body
    CollieglotStatus.NO_LANGUAGE_PACKS -> R.string.InlineTranslation__no_packs_title to R.string.InlineTranslation__no_directions
    CollieglotStatus.READY -> R.string.InlineTranslation__setup_ready_title to R.string.InlineTranslation__setup_ready_body
    CollieglotStatus.NOT_INSTALLED -> R.string.InlineTranslation__not_installed_title to R.string.InlineTranslation__not_installed_body
    CollieglotStatus.INCOMPATIBLE_VERSION -> R.string.InlineTranslation__incompatible_title to R.string.InlineTranslation__incompatible_body
    CollieglotStatus.UNAVAILABLE -> R.string.InlineTranslation__unavailable_title to R.string.InlineTranslation__unavailable
  }
  CollieglotStatusCard(stringResource(title), stringResource(body), modifier)
}

internal const val COLLIEGLOT_RELEASES_URL = "https://github.com/0cwa/Collieglot/releases"

@VisibleForTesting
internal object CollieglotSetupDialogTestTags {
  const val STATUS_CARD = "collieglot-setup-status-card"
  const val SIGNER_FINGERPRINT = "collieglot-setup-signer-fingerprint"
  const val COPY_FINGERPRINT_BUTTON = "collieglot-setup-copy-fingerprint"
  const val RELEASES_LINK = "collieglot-setup-releases-link"
  const val CLOSE_BUTTON = "collieglot-setup-close-button"
}

internal fun canonicalCollieglotSignerFingerprint(sha256: String?): String =
  sha256.orEmpty().filterNot { it == ':' || it.isWhitespace() }.lowercase(Locale.US)

/**
 * Formats a SHA-256 hex digest into space-separated 4-character uppercase groups so it wraps
 * cleanly on narrow 360dp screens without splitting byte pairs or clipping horizontally.
 */
internal fun formatCollieglotSignerFingerprint(sha256: String?): String {
  val normalized = canonicalCollieglotSignerFingerprint(sha256).uppercase(Locale.US)
  if (normalized.isEmpty()) return ""
  return normalized.chunked(4).joinToString(" ")
}

internal fun copyCollieglotFingerprint(context: Context, sha256: String?): Boolean {
  val canonical = canonicalCollieglotSignerFingerprint(sha256)
  if (canonical.isEmpty()) return false
  val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
  val label = context.getString(R.string.InlineTranslation__expected_signer_label)
  return runCatching {
    clipboard.setPrimaryClip(ClipData.newPlainText(label, canonical))
  }.isSuccess
}

internal fun openCollieglotReleases(
  context: Context,
  url: String = COLLIEGLOT_RELEASES_URL
): Boolean {
  val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
  if (context !is Activity) {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  }
  return try {
    context.startActivity(intent)
    true
  } catch (_: ActivityNotFoundException) {
    false
  } catch (_: SecurityException) {
    false
  }
}

@Composable
internal fun CollieglotSetupDialog(
  choices: ProviderChoices?,
  onLaunchOnboarding: () -> Unit,
  onRetry: () -> Unit,
  onDismiss: () -> Unit,
  expectedSignerSha256: String? = CollieglotPolicy.configured().signer,
  onOpenReleases: (() -> Unit)? = null,
  onCopyFingerprint: ((String) -> Boolean)? = null
) {
  val context = LocalContext.current
  val canonicalSigner = remember(expectedSignerSha256) { canonicalCollieglotSignerFingerprint(expectedSignerSha256) }
  val formattedSigner = remember(expectedSignerSha256) { formatCollieglotSignerFingerprint(expectedSignerSha256) }
  var copied by remember(canonicalSigner) { mutableStateOf(false) }
  val needsInstallOrUpdate = choices?.status == CollieglotStatus.NOT_INSTALLED ||
    choices?.status == CollieglotStatus.INCOMPATIBLE_VERSION
  val openReleases: () -> Unit = onOpenReleases ?: { openCollieglotReleases(context) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.InlineTranslation__setup_title)) },
    text = {
      val scroll = remember(choices?.status) { ScrollState(0) }
      Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.verticalScroll(scroll)
      ) {
        Text(
          text = stringResource(R.string.InlineTranslation__setup_intro),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (choices == null) {
          CheckingCollieglot()
        } else {
          ProviderStatusCard(
            status = choices.status,
            modifier = Modifier.testTag(CollieglotSetupDialogTestTags.STATUS_CARD)
          )
        }
        if (needsInstallOrUpdate) {
          if (formattedSigner.isNotEmpty()) {
            CollieglotExpectedSignerCard(
              formattedSigner = formattedSigner,
              copied = copied,
              onCopyClick = {
                val didCopy = onCopyFingerprint?.invoke(canonicalSigner)
                  ?: copyCollieglotFingerprint(context, canonicalSigner)
                if (didCopy) {
                  copied = true
                }
              }
            )
          }
          CollieglotExternalReleasesLink(onClick = openReleases)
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
          TextButton(
            onClick = onDismiss,
            modifier = Modifier.testTag(CollieglotSetupDialogTestTags.CLOSE_BUTTON)
          ) {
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
        TextButton(
          onClick = onDismiss,
          modifier = Modifier.testTag(CollieglotSetupDialogTestTags.CLOSE_BUTTON)
        ) {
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
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = modifier.fillMaxWidth()
  ) {
    Column(
      verticalArrangement = Arrangement.spacedBy(4.dp),
      modifier = Modifier.padding(12.dp)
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
private fun CollieglotExpectedSignerCard(
  formattedSigner: String,
  copied: Boolean,
  onCopyClick: () -> Unit
) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = SignalTheme.colors.colorSurface2,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier.fillMaxWidth()
  ) {
    Column(
      verticalArrangement = Arrangement.spacedBy(4.dp),
      modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 2.dp)
    ) {
      Text(
        text = stringResource(R.string.InlineTranslation__expected_signer_label),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
      Text(
        text = formattedSigner,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
          .fillMaxWidth()
          .testTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT)
      )
      TextButton(
        onClick = onCopyClick,
        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag(CollieglotSetupDialogTestTags.COPY_FINGERPRINT_BUTTON)
      ) {
        Text(
          text = stringResource(
            if (copied) {
              R.string.InlineTranslation__copied
            } else {
              R.string.InlineTranslation__copy_fingerprint
            }
          )
        )
      }
    }
  }
}

@Composable
private fun CollieglotExternalReleasesLink(onClick: () -> Unit) {
  Column(
    verticalArrangement = Arrangement.spacedBy(2.dp),
    modifier = Modifier
      .fillMaxWidth()
      .defaultMinSize(minHeight = 48.dp)
      .clip(RoundedCornerShape(8.dp))
      .clickable(role = Role.Button, onClick = onClick)
      .padding(horizontal = 4.dp, vertical = 6.dp)
      .testTag(CollieglotSetupDialogTestTags.RELEASES_LINK)
  ) {
    Text(
      text = stringResource(R.string.InlineTranslation__get_collieglot_releases),
      style = MaterialTheme.typography.bodyMedium.copy(textDecoration = TextDecoration.Underline),
      color = MaterialTheme.colorScheme.primary
    )
    Text(
      text = COLLIEGLOT_RELEASES_URL,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant
    )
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
  private val pivotSources: List<String> = pivot?.pivotSources().orEmpty()
  val allSources: List<String> = (ready.map { it.source } + pivotSources).distinct()
  val allTargets: List<String> = allSources.flatMap(::targets).distinct()

  fun targets(source: String): List<String> =
    (ready.filter { it.source == source }.map { it.target } + pivot?.pivotTargets(source).orEmpty()).distinct()

  fun sources(target: String): List<String> = allSources.filter { target in targets(it) }

  /** Prefer a model for the exact pair. Go through English only when there is none. */
  fun route(source: String, target: String): TranslationDirection? =
    TranslationMode.entries.map { TranslationDirection(source, target, it) }.sortedBy { it.mode != TranslationMode.DIRECT }.firstOrNull(::supports)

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
