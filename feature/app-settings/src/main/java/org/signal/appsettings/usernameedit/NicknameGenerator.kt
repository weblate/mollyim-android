/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.usernameedit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.signal.appsettings.R
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.horizontalGutters

@Composable
internal fun NicknameGenerator(state: UsernameEditState, onEvent: (UsernameEditEvent) -> Unit) {
  val title = stringResource(R.string.UsernameEditScreen__generate_nickname)
  Text(
    text = title.asCollieSettingTitle(),
    style = MaterialTheme.typography.labelLarge,
    textAlign = TextAlign.Center,
    modifier = Modifier
      .horizontalGutters()
      .padding(top = 16.dp)
      .semantics { hideFromAccessibility() }
  )
  FlowRow(
    horizontalArrangement = Arrangement.Center,
    itemVerticalAlignment = Alignment.CenterVertically,
    modifier = Modifier
      .fillMaxWidth()
      .horizontalGutters()
  ) {
    TextButton(
      onClick = { onEvent(UsernameEditEvent.GenerateNicknameClicked.RANDOM_CHARACTERS) },
      enabled = state.inputEnabled,
      modifier = Modifier.testTag(UsernameEditTestTags.GENERATE_NICKNAME_BUTTON)
    ) {
      NicknameFormatLabel(title, stringResource(R.string.UsernameEditScreen__random_characters))
    }
    TextButton(
      onClick = { onEvent(UsernameEditEvent.GenerateNicknameClicked.WORDS_AND_DIGITS) },
      enabled = state.inputEnabled,
      modifier = Modifier.testTag(UsernameEditTestTags.GENERATE_MEMORABLE_NICKNAME_BUTTON)
    ) {
      NicknameFormatLabel(title, stringResource(R.string.UsernameEditScreen__words_and_digits))
    }
  }

  val announcement = state.generatedNickname?.let {
    stringResource(R.string.UsernameEditScreen__generated_announcement, it)
  }
  Box(
    modifier = Modifier
      .size(1.dp)
      .testTag(UsernameEditTestTags.GENERATED_NICKNAME_ANNOUNCEMENT)
      .semantics {
        liveRegion = LiveRegionMode.Polite
        if (announcement != null) {
          contentDescription = announcement
        }
      }
  )
}

/** Include the action when navigating by button, without also reading the visible label a second time. */
@Composable
private fun NicknameFormatLabel(title: String, format: String) {
  Text(
    text = format,
    modifier = Modifier.clearAndSetSemantics { contentDescription = "$title, $format" }
  )
}
