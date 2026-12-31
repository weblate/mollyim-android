/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.conversation.translation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.ComposeText
import org.thoughtcrime.securesms.conversation.transcription.VoiceTranscriptionUiSessions
import org.thoughtcrime.securesms.service.KeyCachingService
import java.util.Locale
import org.signal.core.ui.R as CoreUiR

/** Draft and undo text live only in this chat view. No send path reads the preview. */
internal class ReplyTranslation(
  private val owner: LifecycleOwner,
  private val input: ComposeText,
  private val panel: ComposeView,
  private val rows: InlineTranslationRows,
  private val settings: InlineTranslationPreferences,
  private val suggestedLanguage: () -> String?,
  private val eligible: () -> Boolean
) : DefaultLifecycleObserver {
  private val context = panel.context.applicationContext
  private var job: Job? = null
  private var target: String? = null
  private var choices: ProviderChoices? = null
  private var undo: DraftReplacement? = null
  var isReplacing = false
    private set
  private var resumed = false
  private var generation = 0
  // A keyboard can dictate into any draft. Undo holds the original text until the vault locks.
  private val clearForLock: () -> Unit = { clear() }

  init {
    rows.onFocusReturned = { if (!panel.isVisible) refresh() }
    rows.onReset = {
      clear()
      val version = generation
      panel.post { if (resumed && generation == version) refresh() }
    }
    owner.lifecycle.addObserver(this)
  }

  override fun onResume(owner: LifecycleOwner) {
    resumed = true
    VoiceTranscriptionUiSessions.register(clearForLock)
    refresh()
  }

  override fun onPause(owner: LifecycleOwner) {
    resumed = false
    VoiceTranscriptionUiSessions.remove(clearForLock)
    clear()
  }

  private fun clear() {
    generation++
    job?.cancel()
    choices = null
    target = null
    undo = null
    panel.isVisible = false
    panel.setContent {}
    panel.disposeComposition()
  }

  // Editable.replace keeps the prior text in Android's native Undo stack, outside our lock cleanup.
  private fun replaceDraft(text: String, start: Int, end: Int = start) {
    isReplacing = true
    try {
      input.setText(text)
      input.setSelection(start, end)
    } finally {
      isReplacing = false
    }
  }

  private fun allowed() = resumed && !KeyCachingService.isLocked() && input.isShown && eligible() && !input.hasMentions() && !input.hasStyling() &&
    "preview" in settings.flags()

  fun refresh() {
    val version = ++generation
    job?.cancel()
    panel.isVisible = false
    if (!resumed || input.length() == 0 || "preview" !in settings.flags()) {
      target = null
      undo = null
      return
    }
    if (!allowed()) {
      undo = null
      return
    }
    val draft = input.editableText.toString()
    val previous = undo
    if (previous != null && previous.after == draft) {
      panel.isVisible = true
      panel.setContent {
        SignalTheme {
          Box(Modifier.fillMaxWidth().padding(end = 8.dp), contentAlignment = Alignment.CenterEnd) {
            TextButton(onClick = {
              if (undo === previous && allowed() && previous.after == input.editableText.toString()) {
                undo = null
                replaceDraft(previous.before, previous.start, previous.end)
              }
            }) {
              Icon(painterResource(R.drawable.symbol_undo_24), null, Modifier.size(18.dp))
              Text(stringResource(R.string.InlineTranslation__undo), Modifier.padding(start = 4.dp))
            }
          }
        }
      }
      return
    }
    undo = null
    val incoming = settings.read() ?: return
    val language = target ?: suggestedLanguage() ?: incoming.source
    target = language
    job = owner.lifecycleScope.launch {
      delay(500)
      if (draft != input.editableText.toString()) return@launch
      val start = input.selectionStart
      val end = input.selectionEnd
      if (start < 0 || end < 0) return@launch
      val selection = DraftSelection(draft, start, end)
      val body = selection.body
      fun current() = generation == version && input.hasWindowFocus() && allowed() &&
        input.editableText.toString() == draft && input.selectionStart == start && input.selectionEnd == end
      if (!current() || !TranslationHints.hasWords(body)) return@launch
      val available = choices ?: CollieglotIdentity(context).loadChoices(context).also { choices = it }
      val direct = TranslationDirection(incoming.target, language)
      val direction = if (available.supports(direct)) direct else direct.copy(mode = TranslationMode.VIA_ENGLISH)
      val routes = available.ready.filter { it.source == incoming.target }.map { it.target } +
        available.pivot?.pivotTargets(incoming.target).orEmpty()
      if (rows.detect(body, direct) == language) return@launch
      val supported = available.supports(direction)
      val result = if (supported) rows.preview(direction, body, ::current) else null
      if (!current() || result != null && TranslationHints.unchanged(body, result)) return@launch
      panel.isVisible = true
      panel.setContent {
        SignalTheme {
          Surface {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
              val name = Locale.forLanguageTag(language).displayName
              Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                  var expanded by remember { mutableStateOf(false) }
                  TextButton(onClick = { expanded = true }) {
                    Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Icon(painterResource(R.drawable.symbol_chevron_down_24), null, Modifier.size(18.dp))
                  }
                  DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    for (tag in routes.distinct()) {
                      DropdownMenuItem(text = { Text(Locale.forLanguageTag(tag).displayName) }, onClick = {
                        expanded = false
                        target = tag
                        refresh()
                      })
                    }
                  }
                }
                if (result != null) {
                  IconButton(onClick = { if (current()) context.copyTranslation(result) }) {
                    Icon(painterResource(CoreUiR.drawable.symbol_copy_android_24), stringResource(android.R.string.copy))
                  }
                  IconButton(onClick = {
                    if (current()) {
                      val replacement = selection.replace(result)
                      replaceDraft(replacement.after, selection.from + result.length)
                      undo = replacement
                      refresh()
                    }
                  }) {
                    Icon(painterResource(R.drawable.symbol_arrow_down_24), stringResource(R.string.InlineTranslation__replace))
                  }
                } else if (supported) {
                  TextButton(onClick = { choices = null; refresh() }) { Text(stringResource(R.string.InlineTranslation__retry)) }
                }
              }
              Text(
                result ?: if (supported) stringResource(R.string.InlineTranslation__error_unavailable)
                else stringResource(R.string.InlineTranslation__missing, name),
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp).heightIn(max = 84.dp).verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodyLarge
              )
            }
          }
        }
      }
    }
  }
}

internal fun Context.copyTranslation(result: String) {
  val clip = ClipData.newPlainText(null, result)
  if (android.os.Build.VERSION.SDK_INT >= 24) {
    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
  }
  getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

internal class DraftSelection(private val text: String, private val start: Int, private val end: Int) {
  val from = if (start == end) 0 else minOf(start, end)
  val to = if (start == end) text.length else maxOf(start, end)
  val body = text.substring(from, to)

  fun replace(result: String) = DraftReplacement(text, text.replaceRange(from, to, result), start, end)
}

internal data class DraftReplacement(val before: String, val after: String, val start: Int, val end: Int)
