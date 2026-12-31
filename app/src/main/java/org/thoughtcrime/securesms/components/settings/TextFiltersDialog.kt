/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings

import androidx.annotation.VisibleForTesting
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.v2.data.ConversationTextFilters
import java.util.Locale
import org.signal.core.ui.R as CoreUiR

@VisibleForTesting
internal object TextFiltersSheetTestTags {
  const val SHEET = "text-filters-sheet"
  const val INPUT = "text-filters-input"
  const val ADD_BUTTON = "text-filters-add-button"
  const val CLEAR_ALL_BUTTON = "text-filters-clear-all"
  const val DUPLICATE_NOTICE = "text-filters-duplicate-notice"
  const val EMPTY_STATE = "text-filters-empty-state"
  const val PLAIN_TEXT_TOGGLE = "text-filters-plain-text-toggle"
  const val PLAIN_TEXT_INPUT = "text-filters-plain-text-input"
  const val INHERITED_SECTION = "text-filters-inherited-section"
  const val CANCEL_BUTTON = "text-filters-cancel-button"
  const val SAVE_BUTTON = "text-filters-save-button"

  fun chip(rule: String): String = "text-filters-chip-$rule"
  fun inheritedChip(rule: String): String = "text-filters-inherited-chip-$rule"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TextFiltersDialog(
  initialRules: String,
  onSave: (String) -> Unit,
  onDismiss: () -> Unit,
  inheritedRules: String = ""
) {
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    contentColor = MaterialTheme.colorScheme.onSurface,
    dragHandle = { BottomSheetDefaults.DragHandle(color = MaterialTheme.colorScheme.outlineVariant) },
    modifier = Modifier.testTag(TextFiltersSheetTestTags.SHEET)
  ) {
    TextFiltersSheetContent(
      initialRules = initialRules,
      inheritedRules = inheritedRules,
      onSave = onSave,
      onDismiss = onDismiss
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@VisibleForTesting
@Composable
internal fun TextFiltersSheetContent(
  initialRules: String,
  onSave: (String) -> Unit,
  onDismiss: () -> Unit,
  inheritedRules: String = "",
  modifier: Modifier = Modifier
) {
  var rulesText by rememberSaveable(initialRules) { mutableStateOf(initialRules) }
  var draftRule by rememberSaveable(initialRules) { mutableStateOf("") }
  var duplicateNotice by rememberSaveable(initialRules) { mutableStateOf(false) }
  var plainTextExpanded by rememberSaveable(initialRules) { mutableStateOf(false) }

  val activeRules = remember(rulesText) { ConversationTextFilters.parseRules(rulesText) }
  val inheritedRuleList = remember(inheritedRules) { ConversationTextFilters.parseRules(inheritedRules) }
  val canAdd = draftRule.isNotBlank()

  fun commitDraft() {
    val parsedDraft = ConversationTextFilters.parseRules(draftRule)
    if (parsedDraft.isEmpty()) {
      duplicateNotice = false
      return
    }
    val activeKeys = activeRules.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    val additions = parsedDraft.filterNot { it.lowercase(Locale.ROOT) in activeKeys }
    if (additions.isEmpty()) {
      duplicateNotice = true
      return
    }
    rulesText = (activeRules + additions).joinToString("\n")
    draftRule = ""
    duplicateNotice = false
  }

  fun removeRule(rule: String) {
    rulesText = activeRules.filterNot { it == rule }.joinToString("\n")
    duplicateNotice = false
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .imePadding()
      .navigationBarsPadding()
  ) {
    Text(
      text = stringResource(R.string.TextFiltersDialog__title),
      style = MaterialTheme.typography.titleLarge,
      color = MaterialTheme.colorScheme.onSurface,
      modifier = Modifier
        .fillMaxWidth()
        .padding(start = 24.dp, end = 24.dp, bottom = 12.dp)
    )

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

    Column(
      verticalArrangement = Arrangement.spacedBy(16.dp),
      modifier = Modifier
        .weight(1f, fill = false)
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 16.dp)
    ) {
      Text(
        text = stringResource(R.string.TextFiltersDialog__description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )

      val addDisabledState = stringResource(R.string.TextFiltersDialog__add_button_disabled_state)
      Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
      ) {
        Row(
          verticalAlignment = Alignment.Top,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.fillMaxWidth()
        ) {
          OutlinedTextField(
            value = draftRule,
            onValueChange = {
              draftRule = it
              duplicateNotice = false
            },
            label = { Text(stringResource(R.string.TextFiltersDialog__add_label)) },
            placeholder = { Text(stringResource(R.string.TextFiltersDialog__add_placeholder)) },
            singleLine = true,
            isError = duplicateNotice,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { commitDraft() }),
            colors = OutlinedTextFieldDefaults.colors(
              focusedBorderColor = MaterialTheme.colorScheme.primary,
              unfocusedBorderColor = MaterialTheme.colorScheme.outline,
              cursorColor = MaterialTheme.colorScheme.primary
            ),
            modifier = Modifier
              .weight(1f)
              .testTag(TextFiltersSheetTestTags.INPUT)
          )

          FilledTonalButton(
            onClick = { commitDraft() },
            enabled = canAdd,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            modifier = Modifier
              .padding(top = 8.dp)
              .heightIn(min = 48.dp)
              .testTag(TextFiltersSheetTestTags.ADD_BUTTON)
              .semantics {
                if (!canAdd) {
                  stateDescription = addDisabledState
                }
              }
          ) {
            Text(
              text = stringResource(R.string.TextFiltersDialog__add_button),
              maxLines = 1,
              softWrap = false
            )
          }
        }

        if (duplicateNotice) {
          Text(
            text = stringResource(R.string.TextFiltersDialog__duplicate_notice),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier
              .padding(start = 16.dp)
              .testTag(TextFiltersSheetTestTags.DUPLICATE_NOTICE)
              .semantics { liveRegion = LiveRegionMode.Polite }
          )
        }
      }

      Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
      ) {
        if (activeRules.isNotEmpty()) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
          ) {
            Text(
              text = pluralStringResource(R.plurals.TextFiltersDialog__active_header, activeRules.size, activeRules.size),
              style = MaterialTheme.typography.labelLarge,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.weight(1f)
            )
            TextButton(
              onClick = {
                rulesText = ""
                duplicateNotice = false
              },
              colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
              modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag(TextFiltersSheetTestTags.CLEAR_ALL_BUTTON)
            ) {
              Text(
                text = stringResource(R.string.TextFiltersDialog__clear_all),
                maxLines = 1,
                softWrap = false
              )
            }
          }

          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth()
          ) {
            activeRules.forEach { rule ->
              val removeContentDescription = stringResource(R.string.TextFiltersDialog__remove_rule_cd, rule)
              val removeActionLabel = stringResource(R.string.TextFiltersDialog__remove_rule_action)
              InputChip(
                selected = false,
                onClick = { removeRule(rule) },
                label = {
                  Text(
                    text = rule,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                  )
                },
                trailingIcon = {
                  Icon(
                    painter = painterResource(CoreUiR.drawable.symbol_x_24),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                  )
                },
                colors = InputChipDefaults.inputChipColors(
                  containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                  labelColor = MaterialTheme.colorScheme.onSurface,
                  trailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant
                ),
                border = InputChipDefaults.inputChipBorder(
                  enabled = true,
                  selected = false,
                  borderColor = MaterialTheme.colorScheme.outlineVariant
                ),
                modifier = Modifier
                  .heightIn(min = 48.dp)
                  .testTag(TextFiltersSheetTestTags.chip(rule))
                  .semantics {
                    contentDescription = removeContentDescription
                    role = Role.Button
                    onClick(label = removeActionLabel) {
                      removeRule(rule)
                      true
                    }
                  }
              )
            }
          }
        } else {
          Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
              .fillMaxWidth()
              .testTag(TextFiltersSheetTestTags.EMPTY_STATE)
          ) {
            Text(
              text = stringResource(R.string.TextFiltersDialog__empty_state),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
            )
          }
        }
      }

      if (inheritedRuleList.isNotEmpty()) {
        InheritedGlobalRulesStrip(inheritedRules = inheritedRuleList)
      }

      Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
      ) {
        val expandedState = stringResource(
          if (plainTextExpanded) {
            R.string.TextFiltersDialog__plain_text_expanded_state
          } else {
            R.string.TextFiltersDialog__plain_text_collapsed_state
          }
        )
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button) { plainTextExpanded = !plainTextExpanded }
            .padding(horizontal = 4.dp, vertical = 8.dp)
            .testTag(TextFiltersSheetTestTags.PLAIN_TEXT_TOGGLE)
            .semantics { stateDescription = expandedState }
        ) {
          Icon(
            painter = painterResource(CoreUiR.drawable.symbol_edit_24),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
          )
          Text(
            text = stringResource(R.string.TextFiltersDialog__edit_as_plain_text),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f)
          )
          Icon(
            painter = painterResource(
              if (plainTextExpanded) R.drawable.symbol_chevron_up_24 else R.drawable.symbol_chevron_down_24
            ),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
          )
        }

        AnimatedVisibility(visible = plainTextExpanded) {
          OutlinedTextField(
            value = rulesText,
            onValueChange = {
              rulesText = it
              duplicateNotice = false
            },
            label = { Text(stringResource(R.string.TextFiltersDialog__rules)) },
            supportingText = { Text(stringResource(R.string.TextFiltersDialog__plain_text_hint)) },
            minLines = 4,
            maxLines = 8,
            colors = OutlinedTextFieldDefaults.colors(
              focusedBorderColor = MaterialTheme.colorScheme.primary,
              unfocusedBorderColor = MaterialTheme.colorScheme.outline,
              cursorColor = MaterialTheme.colorScheme.primary
            ),
            modifier = Modifier
              .fillMaxWidth()
              .testTag(TextFiltersSheetTestTags.PLAIN_TEXT_INPUT)
          )
        }
      }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

    Row(
      horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier
          .heightIn(min = 48.dp)
          .testTag(TextFiltersSheetTestTags.CANCEL_BUTTON)
      ) {
        Text(
          text = stringResource(android.R.string.cancel),
          maxLines = 1,
          softWrap = false
        )
      }
      Button(
        onClick = { onSave(rulesText) },
        modifier = Modifier
          .heightIn(min = 48.dp)
          .testTag(TextFiltersSheetTestTags.SAVE_BUTTON)
      ) {
        Text(
          text = stringResource(R.string.TextFiltersDialog__save),
          maxLines = 1,
          softWrap = false
        )
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InheritedGlobalRulesStrip(
  inheritedRules: List<String>,
  modifier: Modifier = Modifier
) {
  Surface(
    color = MaterialTheme.colorScheme.surfaceContainer,
    shape = RoundedCornerShape(12.dp),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = modifier
      .fillMaxWidth()
      .testTag(TextFiltersSheetTestTags.INHERITED_SECTION)
  ) {
    Column(
      verticalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Icon(
          painter = painterResource(R.drawable.symbol_filter_24),
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(16.dp)
        )
        Text(
          text = stringResource(R.string.TextFiltersDialog__inherited_global_title),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
      }

      Text(
        text = stringResource(R.string.TextFiltersDialog__inherited_global_description),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth()
      ) {
        inheritedRules.forEach { rule ->
          val ruleDescription = stringResource(R.string.TextFiltersDialog__inherited_rule_cd, rule)
          Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
              .testTag(TextFiltersSheetTestTags.inheritedChip(rule))
              .semantics(mergeDescendants = true) {
                contentDescription = ruleDescription
              }
          ) {
            Text(
              text = rule,
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
          }
        }
      }
    }
  }
}
