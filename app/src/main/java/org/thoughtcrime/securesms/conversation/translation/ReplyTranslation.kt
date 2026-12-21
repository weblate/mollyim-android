/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.conversation.translation

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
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
import java.util.Locale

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
  private var resumed = false
  private var generation = 0

  init {
    rows.onFocusReturned = { if (!panel.isVisible) refresh() }
    rows.onReset = {
      clear()
      panel.post { if (resumed) refresh() }
    }
    owner.lifecycle.addObserver(this)
  }

  override fun onResume(owner: LifecycleOwner) {
    resumed = true
    refresh()
  }

  override fun onPause(owner: LifecycleOwner) {
    resumed = false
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

  private fun allowed() = resumed && input.isShown && eligible() && !input.hasMentions() && !input.hasStyling() &&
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
          Surface {
            TextButton(onClick = {
              if (allowed() && previous.after == input.editableText.toString()) {
                undo = null
                input.editableText.replace(0, input.length(), previous.before)
                input.setSelection(previous.start, previous.end)
              }
            }) { Text(stringResource(R.string.InlineTranslation__undo)) }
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
              Text(
                result ?: if (supported) stringResource(R.string.InlineTranslation__error_unavailable)
                else stringResource(R.string.InlineTranslation__missing, name),
                modifier = Modifier.padding(top = 8.dp).heightIn(max = 84.dp).verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodyMedium
              )
              Row {
                var expanded by remember { mutableStateOf(false) }
                TextButton(onClick = { expanded = true }, modifier = Modifier.weight(1f)) {
                  Text("$name ▾", maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                if (result != null) {
                  TextButton(onClick = {
                    if (current()) {
                      val clip = ClipData.newPlainText(null, result)
                      if (android.os.Build.VERSION.SDK_INT >= 24) {
                        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                      }
                      context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
                    }
                  }) { Text(stringResource(android.R.string.copy)) }
                  TextButton(onClick = {
                    if (current()) {
                      undo = selection.replace(result)
                      input.editableText.replace(selection.from, selection.to, result)
                      refresh()
                    }
                  }) { Text(stringResource(R.string.InlineTranslation__replace)) }
                } else if (supported) {
                  TextButton(onClick = { choices = null; refresh() }) { Text(stringResource(R.string.InlineTranslation__retry)) }
                }
              }
            }
          }
        }
      }
    }
  }
}

internal class DraftSelection(private val text: String, private val start: Int, private val end: Int) {
  val from = if (start == end) 0 else minOf(start, end)
  val to = if (start == end) text.length else maxOf(start, end)
  val body = text.substring(from, to)

  fun replace(result: String) = DraftReplacement(text, text.replaceRange(from, to, result), start, end)
}

internal data class DraftReplacement(val before: String, val after: String, val start: Int, val end: Int)
