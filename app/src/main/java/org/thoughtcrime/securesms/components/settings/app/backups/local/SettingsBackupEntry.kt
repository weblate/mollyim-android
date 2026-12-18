/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.settings.SettingsBackup
import org.thoughtcrime.securesms.backup.settings.SettingsResult

internal enum class SettingsBackupRoute : NavKey { EXPORT, IMPORT, AUTOMATIC, COMPANION, GROUPS }

/**
 * Scoped to one navigation entry. Neither passphrases nor decrypted settings enter saved instance state.
 * Only the chosen export categories and a picked destination do, so an export survives process death
 * while the file picker is open. The passphrase is then asked for again.
 */
internal class SettingsBackupViewModel(
  private val context: Context,
  route: SettingsBackupRoute,
  private val saved: SavedStateHandle
) : ViewModel() {
  val automatic = route == SettingsBackupRoute.AUTOMATIC
  private val deviceCategories = SettingsBackup.categories.filterValues { !it }.keys
  val initial = if (automatic) SettingsBackup.automatic(context).intersect(deviceCategories) else deviceCategories
  var categories by mutableStateOf(
    saved.get<ArrayList<String>>(EXPORT_CATEGORIES)?.filterTo(mutableSetOf()) { it in SettingsBackup.categories }?.takeIf { it.isNotEmpty() } ?: initial
  )
  var pendingExport by mutableStateOf(saved.get<Uri>(PENDING_EXPORT))
    private set
  var protecting by mutableStateOf(pendingExport != null)
  var passphrase by mutableStateOf("")
  var repeat by mutableStateOf("")
  var useKey by mutableStateOf(false)
  var file by mutableStateOf<Uri?>(null)
  var busy by mutableStateOf(false)
    private set
  var error by mutableStateOf<Int?>(if (pendingExport != null) R.string.SettingsBackup__reenter_passphrase else null)
  var exported by mutableStateOf(false)
    private set
  var preview by mutableStateOf<SettingsSelection?>(null)
    private set
  var result by mutableStateOf<SettingsResult?>(null)
    private set
  var selectedKeys by mutableStateOf(emptySet<String>())
    private set

  fun clearPassphrase() {
    passphrase = ""
    repeat = ""
  }

  fun saveAutomatic() {
    try {
      SettingsBackup.setAutomatic(context, categories)
      exported = true
    } catch (_: Exception) {
      error = R.string.SettingsBackup__auto_error
    }
  }

  fun startProtecting() {
    saved[EXPORT_CATEGORIES] = ArrayList(categories)
    protecting = true
  }

  fun stopProtecting() {
    saved.remove<ArrayList<String>>(EXPORT_CATEGORIES)
    saved.remove<Uri>(PENDING_EXPORT)
    pendingExport = null
    protecting = false
    error = null
    clearPassphrase()
  }

  fun export(uri: Uri) {
    if (!protecting || passphrase.length < 12 || passphrase.isBlank() || passphrase != repeat) {
      // A destination delivered after process death arrives without the passphrase. Keep it and ask again.
      saved[PENDING_EXPORT] = uri
      pendingExport = uri
      protecting = true
      error = R.string.SettingsBackup__reenter_passphrase
      return
    }
    val secret = passphrase.toCharArray()
    val selection = categories
    clearPassphrase()
    // Keep the saved categories: a failed export can be retried through the picker again.
    saved.remove<Uri>(PENDING_EXPORT)
    pendingExport = null
    runOperation(R.string.SettingsBackup__export_error, secret) {
      withContext(Dispatchers.IO) { SettingsBackup.export(context, uri, selection, secret) }
      exported = true
    }
  }

  fun unlock(uri: Uri?) {
    val secret = if (useKey || uri == null) charArrayOf() else passphrase.toCharArray()
    clearPassphrase()
    runOperation(R.string.SettingsBackup__open_error, secret) {
      preview = withContext(Dispatchers.IO) {
        SettingsSelection(SettingsBackup.preview(context, uri ?: requireNotNull(SettingsBackup.companionUri(context)), secret))
      }
    }
  }

  fun apply(selected: Set<String>) {
    val snapshot = preview?.preview ?: return
    runOperation(R.string.SettingsBackup__apply_error) {
      val summary = withContext(Dispatchers.IO) { SettingsBackup.apply(context, snapshot, selected) }
      selectedKeys = selected
      result = summary
      preview = null
    }
  }

  private fun runOperation(message: Int, secret: CharArray? = null, block: suspend () -> Unit) {
    if (busy) {
      secret?.fill('\u0000')
      return
    }
    busy = true
    error = null
    viewModelScope.launch {
      try {
        block()
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        error = message
      } finally {
        secret?.fill('\u0000')
        busy = false
      }
    }
  }

  private companion object {
    const val EXPORT_CATEGORIES = "export_categories"
    const val PENDING_EXPORT = "pending_export"
  }
}

@Composable
internal fun SettingsBackupEntry(route: SettingsBackupRoute, onBack: () -> Unit) {
  val context = LocalContext.current
  val model = viewModel { SettingsBackupViewModel(context.applicationContext, route, createSavedStateHandle()) }
  val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
    if (uri != null) model.export(uri)
  }
  val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri != null) {
      model.file = uri
      model.error = null
    }
  }
  fun launchPicker(block: () -> Unit) {
    try {
      block()
    } catch (_: ActivityNotFoundException) {
      model.error = R.string.SettingsBackup__picker_error
    }
  }

  LaunchedEffect(route) {
    if (route == SettingsBackupRoute.COMPANION && !model.busy && model.preview == null && model.result == null && model.file == null && model.error == null) {
      model.unlock(null)
    }
  }

  val result = model.result
  val preview = model.preview
  when {
    model.busy -> {
      BackHandler {}
      WorkingScreen()
    }
    result != null -> SettingsResultScreen(result, model.selectedKeys, onBack)
    model.exported -> SavedScreen(model.automatic, model.categories.isEmpty(), onBack)
    model.error == R.string.SettingsBackup__apply_error -> ImportFailureScreen(onBack)
    preview != null -> SettingsPreviewScreen(preview, onBack, model::apply)
    route == SettingsBackupRoute.GROUPS -> HeldGroupsScreen(onBack)
    route == SettingsBackupRoute.COMPANION && model.file == null && model.error == null -> WorkingScreen()
    route == SettingsBackupRoute.IMPORT || route == SettingsBackupRoute.COMPANION -> {
      if (model.file == null) {
        ChooseFileScreen(model.error, onBack) { launchPicker { open.launch(arrayOf("*/*")) } }
      } else {
        PassphraseScreen(model, onBack) { model.unlock(requireNotNull(model.file)) }
      }
    }
    model.protecting -> {
      val previous = model::stopProtecting
      BackHandler(onBack = previous)
      PassphraseScreen(model, previous) {
        val pending = model.pendingExport
        if (pending != null) model.export(pending) else launchPicker { create.launch("Collie.collie-settings") }
      }
    }
    else -> CategoryScreen(
      automatic = model.automatic,
      categories = SettingsBackup.categories,
      initial = model.initial,
      selection = model.categories,
      onSelection = { model.categories = it },
      error = model.error,
      onBack = onBack,
      onContinue = { if (model.automatic) model.saveAutomatic() else model.startProtecting() }
    )
  }
}
