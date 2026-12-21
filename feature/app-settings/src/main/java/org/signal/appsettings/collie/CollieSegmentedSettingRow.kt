/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonColors
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.PreviewWrapper
import androidx.compose.ui.unit.dp
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.SignalPreviewWrapper
import org.signal.core.ui.R as CoreUiR

@Immutable
data class CollieSegmentedOption(
  val value: String,
  val label: String,
  val contentDescription: String? = null,
  val testTag: String? = null,
  val enabled: Boolean = true
)

/**
 * Inline 2- or 3-choice Material 3 segmented setting row for Collie preferences.
 *
 * Uses [MaterialTheme.colorScheme.outlineVariant] borders so segments stay distinct on Pure Black
 * (`#000000`) canvases, keeps `48dp` minimum touch targets, wraps labels cleanly across narrow
 * widths and large font scales, and exposes explicit disabled and TalkBack semantics.
 *
 * Callers rendered outside `CollieSettingsScreen` should pass `title.asCollieSettingTitle()` while
 * keeping [subtitle] in normal text style.
 */
@Composable
fun CollieSegmentedSettingRow(
  title: String,
  options: List<CollieSegmentedOption>,
  selectedValue: String,
  onSelected: (String) -> Unit,
  modifier: Modifier = Modifier,
  subtitle: String? = null,
  enabled: Boolean = true,
  hint: (@Composable () -> Unit)? = null
) {
  CollieSegmentedSettingRow(
    title = AnnotatedString(title),
    options = options,
    selectedValue = selectedValue,
    onSelected = onSelected,
    modifier = modifier,
    subtitle = subtitle?.let(::AnnotatedString),
    enabled = enabled,
    hint = hint
  )
}

@Composable
fun CollieSegmentedSettingRow(
  title: AnnotatedString,
  options: List<CollieSegmentedOption>,
  selectedValue: String,
  onSelected: (String) -> Unit,
  modifier: Modifier = Modifier,
  subtitle: AnnotatedString? = null,
  enabled: Boolean = true,
  hint: (@Composable () -> Unit)? = null
) {
  Column(
    modifier = modifier
      .fillMaxWidth()
      .semantics {
        if (!enabled) {
          disabled()
        }
      }
      .padding(
        horizontal = dimensionResource(id = CoreUiR.dimen.gutter),
        vertical = 12.dp
      )
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .alpha(if (enabled) 1f else Rows.DISABLED_ALPHA)
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface
      )

      if (subtitle != null) {
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(top = 2.dp)
        )
      }
    }

    Spacer(modifier = Modifier.height(12.dp))

    val colors = collieSegmentedButtonColors()

    SingleChoiceSegmentedButtonRow(
      modifier = Modifier.fillMaxWidth()
    ) {
      options.forEachIndexed { index, option ->
        val isSelected = option.value == selectedValue
        val isOptionEnabled = enabled && option.enabled
        val optionModifier = Modifier
          .heightIn(min = 48.dp)
          .let { base -> if (option.testTag != null) base.testTag(option.testTag) else base }
          .let { base ->
            if (option.contentDescription != null && option.contentDescription != option.label) {
              base.semantics { contentDescription = option.contentDescription }
            } else {
              base
            }
          }

        SegmentedButton(
          selected = isSelected,
          onClick = {
            if (option.value != selectedValue) {
              onSelected(option.value)
            }
          },
          shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
          enabled = isOptionEnabled,
          colors = colors,
          icon = {},
          modifier = optionModifier
        ) {
          Text(
            text = option.label,
            style = MaterialTheme.typography.labelLarge.copy(
              fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
              fontStyle = FontStyle.Normal
            ),
            maxLines = 2,
            textAlign = TextAlign.Center,
            overflow = TextOverflow.Ellipsis
          )
        }
      }
    }

    if (hint != null) {
      Spacer(modifier = Modifier.height(8.dp))
      hint()
    }
  }
}

@Composable
private fun collieSegmentedButtonColors(): SegmentedButtonColors = SegmentedButtonDefaults.colors(
  activeContainerColor = MaterialTheme.colorScheme.secondaryContainer,
  activeContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
  activeBorderColor = MaterialTheme.colorScheme.outlineVariant,
  inactiveContainerColor = Color.Transparent,
  inactiveContentColor = MaterialTheme.colorScheme.onSurface,
  inactiveBorderColor = MaterialTheme.colorScheme.outlineVariant,
  disabledActiveContainerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = Rows.DISABLED_ALPHA),
  disabledActiveContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = Rows.DISABLED_ALPHA),
  disabledActiveBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = Rows.DISABLED_ALPHA),
  disabledInactiveContainerColor = Color.Transparent,
  disabledInactiveContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = Rows.DISABLED_ALPHA),
  disabledInactiveBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = Rows.DISABLED_ALPHA)
)

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun CollieSegmentedSettingRowPreview() {
  var selectedTwo by remember { mutableStateOf("allow") }
  var selectedThree by remember { mutableStateOf("default") }

  Column {
    CollieSegmentedSettingRow(
      title = "Incoming calls",
      options = listOf(
        CollieSegmentedOption(value = "allow", label = "Allow"),
        CollieSegmentedOption(value = "block", label = "Block")
      ),
      selectedValue = selectedTwo,
      onSelected = { selectedTwo = it }
    )

    CollieSegmentedSettingRow(
      title = AnnotatedString("Incoming calls"),
      subtitle = AnnotatedString("Use device default · Allow incoming calls"),
      options = listOf(
        CollieSegmentedOption(value = "default", label = "Default"),
        CollieSegmentedOption(value = "allow", label = "Allow"),
        CollieSegmentedOption(value = "block", label = "Block")
      ),
      selectedValue = selectedThree,
      onSelected = { selectedThree = it }
    )

    CollieSegmentedSettingRow(
      title = "Disabled control",
      subtitle = "Unavailable while calling is disabled",
      options = listOf(
        CollieSegmentedOption(value = "default", label = "Default"),
        CollieSegmentedOption(value = "allow", label = "Allow"),
        CollieSegmentedOption(value = "block", label = "Block")
      ),
      selectedValue = "allow",
      enabled = false,
      onSelected = {}
    )
  }
}
