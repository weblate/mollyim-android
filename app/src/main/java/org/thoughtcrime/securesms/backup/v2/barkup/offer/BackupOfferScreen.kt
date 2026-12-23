/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Previews
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferViewModel.State

@Composable
internal fun BackupOfferScreen(
  state: State,
  onNumberChanged: (String) -> Unit,
  onConnect: () -> Unit,
  onNotNow: () -> Unit,
  onClose: () -> Unit
) {
  Scaffolds.Settings(
    title = stringResource(R.string.BarkupOffer__title),
    onNavigationClick = { if ((state as? State.Asking)?.connecting != true) onClose() },
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    navigationContentDescription = stringResource(R.string.BarkupOffer__close)
  ) { contentPadding ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(contentPadding)
        .imePadding()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      when (state) {
        State.Loading, State.Connected -> Unit
        is State.Asking -> Request(state, onNumberChanged, onConnect, onNotNow)
        is State.Message -> {
          Text(
            text = stringResource(state.text),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
          )
          Button(onClick = onClose, modifier = Modifier.align(Alignment.End)) {
            Text(stringResource(R.string.BarkupOffer__close))
          }
        }
      }
    }
  }
}

@Composable
private fun Request(state: State.Asking, onNumberChanged: (String) -> Unit, onConnect: () -> Unit, onNotNow: () -> Unit) {
  Text(text = stringResource(R.string.BarkupOffer__warning), style = MaterialTheme.typography.bodyLarge)

  OutlinedCard(
    modifier = Modifier.fillMaxWidth(),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        text = stringResource(R.string.BarkupOffer__computer),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
      Text(text = state.address, style = MaterialTheme.typography.titleMedium)
      state.tunnel?.let {
        Text(
          text = stringResource(R.string.BarkupOffer__tunnel, it),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
      }
    }
  }

  state.replaces?.let {
    Text(text = stringResource(R.string.BarkupOffer__replaces, it), style = MaterialTheme.typography.bodyMedium)
  }

  OutlinedTextField(
    value = state.number,
    onValueChange = onNumberChanged,
    label = { Text(stringResource(R.string.BarkupOffer__number)) },
    modifier = Modifier.fillMaxWidth(),
    enabled = !state.connecting,
    isError = state.triesLeft != null,
    supportingText = state.triesLeft?.let { tries ->
      {
        Text(
          text = pluralStringResource(R.plurals.BarkupOffer__wrong_number, tries, tries),
          modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
      }
    },
    singleLine = true,
    textStyle = MaterialTheme.typography.titleLarge,
    // The password type keeps the number out of the keyboard's suggestions and history. The digits stay readable.
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
    keyboardActions = KeyboardActions(onDone = { if (state.canConnect) onConnect() })
  )

  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
    verticalAlignment = Alignment.CenterVertically
  ) {
    TextButton(enabled = !state.connecting, onClick = onNotNow) {
      Text(stringResource(R.string.BarkupOffer__not_now))
    }
    Button(enabled = state.canConnect, onClick = onConnect) {
      Text(stringResource(if (state.connecting) R.string.BarkupOffer__connecting else R.string.BarkupOffer__connect))
    }
  }
}

@DayNightPreviews
@Composable
private fun BackupOfferScreenPreview() {
  Previews.Preview {
    BackupOfferScreen(
      state = State.Asking("https://192.168.1.20:18083", "https://backup.example.org", "https://192.168.1.9:18083", "04", triesLeft = 2),
      onNumberChanged = {},
      onConnect = {},
      onNotNow = {},
      onClose = {}
    )
  }
}
