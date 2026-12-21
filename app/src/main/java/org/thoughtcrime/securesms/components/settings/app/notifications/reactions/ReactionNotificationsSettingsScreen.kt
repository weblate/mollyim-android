/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications.reactions

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Previews
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.Texts
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.mediakeyboard.SignalEmojiPicker
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.reactions.CustomEmojiGroup
import org.thoughtcrime.securesms.notifications.reactions.ReactionBucketRule
import org.thoughtcrime.securesms.notifications.reactions.ReactionDeliveryTier
import org.thoughtcrime.securesms.notifications.reactions.ReactionEmojiClass
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationPreset
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationRules
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationRulesCodec
import org.thoughtcrime.securesms.notifications.reactions.defaultCanonicalEmoji
import java.util.UUID

object ReactionNotificationsTestTags {
  const val LIST = "reaction-notifications-list"
  const val PRESET_STANDARD = "reaction-preset-standard"
  const val PRESET_QUIET = "reaction-preset-quiet"
  const val PRESET_OFF = "reaction-preset-off"
  const val CHANNEL_NOISY = "reaction-channel-noisy"
  const val CHANNEL_SILENT = "reaction-channel-silent"
  const val UNASSIGNED_SEGMENTED = "reaction-unassigned-segmented"
  const val ADD_GROUP_NOISY = "reaction-add-group-noisy"
  const val ADD_GROUP_SILENT = "reaction-add-group-silent"
  const val ADD_GROUP_OFF = "reaction-add-group-off"
  const val CREATE_CUSTOM_GROUP = "reaction-create-custom-group"
  const val CUSTOM_GROUP_NAME_INPUT = "reaction-custom-group-name-input"
  const val CUSTOM_GROUP_ADD_EMOJI = "reaction-custom-group-add-emoji"
  const val CUSTOM_GROUP_SAVE = "reaction-custom-group-save"
  const val CUSTOM_GROUP_DELETE = "reaction-custom-group-delete"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReactionNotificationsSettingsScreen(
  state: ReactionNotificationsUiState,
  onNavigationClick: () -> Unit,
  onSelectPreset: (ReactionNotificationPreset) -> Unit,
  onOpenChannelSettings: (String) -> Unit,
  onAddEmoji: (String, ReactionDeliveryTier) -> Unit,
  onRemoveEmoji: (String) -> Unit,
  onAddClass: (ReactionEmojiClass, ReactionDeliveryTier, String) -> Unit,
  onRemoveClass: (ReactionEmojiClass) -> Unit,
  onSaveCustomGroup: (CustomEmojiGroup, ReactionDeliveryTier?) -> Unit = { _, _ -> },
  onAssignCustomGroup: (String, ReactionDeliveryTier) -> Unit = { _, _ -> },
  onUnassignCustomGroup: (String) -> Unit = {},
  onDeleteCustomGroup: (String) -> Unit = {},
  onSelectUnassigned: (ReactionDeliveryTier) -> Unit,
  onMovedNoticeShown: () -> Unit
) {
  val context = LocalContext.current
  val snackbarHostState = remember { SnackbarHostState() }
  var emojiPickerTarget by remember { mutableStateOf<ReactionDeliveryTier?>(null) }
  var groupPickerTarget by remember { mutableStateOf<ReactionDeliveryTier?>(null) }
  var inspectedClass by remember { mutableStateOf<Pair<ReactionEmojiClass, ReactionDeliveryTier>?>(null) }
  var editingCustomGroup by remember { mutableStateOf<CustomGroupEditorRequest?>(null) }

  LaunchedEffect(state.lastMovedMessage?.id) {
    val notice = state.lastMovedMessage ?: return@LaunchedEffect
    val destinationLabel = context.getString(notice.destination.bucketTitleRes())
    snackbarHostState.showSnackbar(
      context.getString(R.string.CollieReactionNotifications__moved_snackbar, notice.label, destinationLabel)
    )
    onMovedNoticeShown()
  }

  Scaffolds.Settings(
    title = stringResource(R.string.CollieReactionNotifications__title),
    onNavigationClick = onNavigationClick,
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
  ) { paddingValues ->
    LazyColumn(
      modifier = Modifier
        .padding(paddingValues)
        .testTag(ReactionNotificationsTestTags.LIST)
    ) {
      item(key = "preset-header") {
        Texts.SectionHeader(stringResource(R.string.CollieReactionNotifications__preset_section))
      }

      item(key = "preset-cards") {
        Column(
          verticalArrangement = Arrangement.spacedBy(10.dp),
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
          PresetOptionCard(
            title = stringResource(R.string.CollieReactionNotifications__preset_standard_title),
            summary = stringResource(R.string.CollieReactionNotifications__preset_standard_summary),
            selected = state.activePreset == ReactionNotificationPreset.STANDARD,
            onClick = { onSelectPreset(ReactionNotificationPreset.STANDARD) },
            modifier = Modifier.testTag(ReactionNotificationsTestTags.PRESET_STANDARD)
          )
          PresetOptionCard(
            title = stringResource(R.string.CollieReactionNotifications__preset_quiet_title),
            summary = stringResource(R.string.CollieReactionNotifications__preset_quiet_summary),
            selected = state.activePreset == ReactionNotificationPreset.QUIET_EXCEPT_THUMBS,
            onClick = { onSelectPreset(ReactionNotificationPreset.QUIET_EXCEPT_THUMBS) },
            modifier = Modifier.testTag(ReactionNotificationsTestTags.PRESET_QUIET)
          )
          PresetOptionCard(
            title = stringResource(R.string.CollieReactionNotifications__preset_off_title),
            summary = stringResource(R.string.CollieReactionNotifications__preset_off_summary),
            selected = state.activePreset == ReactionNotificationPreset.OFF,
            onClick = { onSelectPreset(ReactionNotificationPreset.OFF) },
            modifier = Modifier.testTag(ReactionNotificationsTestTags.PRESET_OFF)
          )
        }
      }

      if (state.supportsNotificationChannels) {
        item(key = "channels-divider") {
          Spacer(modifier = Modifier.height(12.dp))
          Dividers.Default()
        }

        item(key = "channels-header") {
          Texts.SectionHeader(stringResource(R.string.CollieReactionNotifications__channels_section))
        }

        item(key = "channels-cards") {
          Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 16.dp, vertical = 4.dp)
          ) {
            ChannelLinkCard(
              title = stringResource(R.string.CollieReactionNotifications__channel_noisy_title),
              status = state.noisyChannelStatus,
              onClick = { onOpenChannelSettings(NotificationChannels.REACTIONS) },
              modifier = Modifier.testTag(ReactionNotificationsTestTags.CHANNEL_NOISY)
            )
            ChannelLinkCard(
              title = stringResource(R.string.CollieReactionNotifications__channel_silent_title),
              status = state.silentChannelStatus,
              onClick = { onOpenChannelSettings(NotificationChannels.REACTIONS_SILENT) },
              modifier = Modifier.testTag(ReactionNotificationsTestTags.CHANNEL_SILENT)
            )
            Text(
              text = stringResource(R.string.CollieReactionNotifications__channels_footer),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
            )
          }
        }
      }

      if (state.masterEnabled) {
        item(key = "routing-divider") {
          Spacer(modifier = Modifier.height(12.dp))
          Dividers.Default()
        }

        item(key = "routing-header") {
          Texts.SectionHeader(stringResource(R.string.CollieReactionNotifications__routing_section))
        }

        item(key = "bucket-noisy") {
          EmojiBucketCard(
            tier = ReactionDeliveryTier.NOISY,
            bucket = state.rules.noisy,
            customGroups = state.rules.customGroups,
            addGroupTestTag = ReactionNotificationsTestTags.ADD_GROUP_NOISY,
            onAddEmojiClick = { emojiPickerTarget = ReactionDeliveryTier.NOISY },
            onAddGroupClick = { groupPickerTarget = ReactionDeliveryTier.NOISY },
            onRemoveEmoji = onRemoveEmoji,
            onInspectClass = { inspectedClass = it to ReactionDeliveryTier.NOISY },
            onEditCustomGroup = { group ->
              editingCustomGroup = CustomGroupEditorRequest(existing = group, assignToTier = ReactionDeliveryTier.NOISY)
            }
          )
        }

        item(key = "bucket-silent") {
          EmojiBucketCard(
            tier = ReactionDeliveryTier.SILENT,
            bucket = state.rules.silent,
            customGroups = state.rules.customGroups,
            addGroupTestTag = ReactionNotificationsTestTags.ADD_GROUP_SILENT,
            onAddEmojiClick = { emojiPickerTarget = ReactionDeliveryTier.SILENT },
            onAddGroupClick = { groupPickerTarget = ReactionDeliveryTier.SILENT },
            onRemoveEmoji = onRemoveEmoji,
            onInspectClass = { inspectedClass = it to ReactionDeliveryTier.SILENT },
            onEditCustomGroup = { group ->
              editingCustomGroup = CustomGroupEditorRequest(existing = group, assignToTier = ReactionDeliveryTier.SILENT)
            }
          )
        }

        item(key = "bucket-off") {
          EmojiBucketCard(
            tier = ReactionDeliveryTier.OFF,
            bucket = state.rules.off,
            customGroups = state.rules.customGroups,
            addGroupTestTag = ReactionNotificationsTestTags.ADD_GROUP_OFF,
            onAddEmojiClick = { emojiPickerTarget = ReactionDeliveryTier.OFF },
            onAddGroupClick = { groupPickerTarget = ReactionDeliveryTier.OFF },
            onRemoveEmoji = onRemoveEmoji,
            onInspectClass = { inspectedClass = it to ReactionDeliveryTier.OFF },
            onEditCustomGroup = { group ->
              editingCustomGroup = CustomGroupEditorRequest(existing = group, assignToTier = ReactionDeliveryTier.OFF)
            }
          )
        }

        item(key = "unassigned-fallback") {
          UnassignedFallbackCard(
            selected = state.rules.unassigned,
            onSelect = onSelectUnassigned
          )
        }

        item(key = "routing-footnote") {
          Text(
            text = stringResource(R.string.CollieReactionNotifications__routing_footnote),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
          )
        }
      }

      item(key = "bottom-spacer") {
        Spacer(modifier = Modifier.height(24.dp))
      }
    }
  }

  emojiPickerTarget?.let { target ->
    ModalBottomSheet(
      onDismissRequest = { emojiPickerTarget = null },
      sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
      SignalEmojiPicker(
        onEmojiSelected = { emoji ->
          onAddEmoji(emoji, target)
          emojiPickerTarget = null
        }
      )
    }
  }

  groupPickerTarget?.let { target ->
    EmojiGroupPickerSheet(
      customGroups = state.rules.customGroups,
      onDismiss = { groupPickerTarget = null },
      onCreateCustomGroup = {
        groupPickerTarget = null
        editingCustomGroup = CustomGroupEditorRequest(existing = null, assignToTier = target)
      },
      onSelectCustomGroup = { group ->
        onAssignCustomGroup(group.id, target)
        groupPickerTarget = null
      },
      onEditCustomGroup = { group ->
        groupPickerTarget = null
        editingCustomGroup = CustomGroupEditorRequest(
          existing = group,
          assignToTier = state.rules.customGroupBucket(group.id)
        )
      },
      onSelectGroup = { emojiClass ->
        val label = context.getString(emojiClass.titleRes())
        onAddClass(emojiClass, target, label)
        groupPickerTarget = null
      }
    )
  }

  editingCustomGroup?.let { request ->
    CustomEmojiGroupEditorSheet(
      existing = request.existing,
      assignedTier = request.existing?.let { state.rules.customGroupBucket(it.id) },
      onDismiss = { editingCustomGroup = null },
      onSave = { name, emojis ->
        val group = CustomEmojiGroup(
          id = request.existing?.id ?: UUID.randomUUID().toString(),
          name = name,
          emojis = emojis
        )
        onSaveCustomGroup(group, if (request.existing == null) request.assignToTier else null)
        editingCustomGroup = null
      },
      onRemoveFromBucket = {
        request.existing?.let { onUnassignCustomGroup(it.id) }
        editingCustomGroup = null
      },
      onDelete = {
        request.existing?.let { onDeleteCustomGroup(it.id) }
        editingCustomGroup = null
      }
    )
  }

  inspectedClass?.let { (emojiClass, _) ->
    val title = stringResource(emojiClass.titleRes())
    Dialogs.SimpleAlertDialog(
      title = "${emojiClass.previewEmoji} $title",
      body = emojiClass.emojis.joinToString("  "),
      confirm = stringResource(R.string.CollieReactionNotifications__group_detail_remove),
      dismiss = stringResource(R.string.CollieReactionNotifications__group_detail_close),
      confirmColor = MaterialTheme.colorScheme.error,
      onConfirm = {
        onRemoveClass(emojiClass)
        inspectedClass = null
      },
      onDismiss = { inspectedClass = null }
    )
  }
}

@Composable
private fun PresetOptionCard(
  title: String,
  summary: String,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  val containerColor = if (selected) {
    MaterialTheme.colorScheme.secondaryContainer
  } else {
    MaterialTheme.colorScheme.surfaceContainerLow
  }
  val borderColor = if (selected) {
    MaterialTheme.colorScheme.primary
  } else {
    MaterialTheme.colorScheme.outlineVariant
  }

  Surface(
    shape = RoundedCornerShape(16.dp),
    color = containerColor,
    border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor),
    modifier = modifier
      .fillMaxWidth()
      .defaultMinSize(minHeight = 56.dp)
      .semantics { this.selected = selected }
      .clickable(role = Role.RadioButton, onClick = onClick)
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleSmall,
          fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
          color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
          text = summary,
          style = MaterialTheme.typography.bodySmall,
          color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
        )
      }
      if (selected) {
        Spacer(modifier = Modifier.width(12.dp))
        Icon(
          imageVector = SignalIcons.CheckCircle.imageVector,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(22.dp)
        )
      }
    }
  }
}

@Composable
private fun ChannelLinkCard(
  title: String,
  status: ChannelStatusSummary,
  onClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  val isBlocked = status == ChannelStatusSummary.BLOCKED
  Surface(
    shape = RoundedCornerShape(14.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, if (isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant),
    modifier = modifier
      .fillMaxWidth()
      .defaultMinSize(minHeight = 56.dp)
      .clickable(role = Role.Button, onClick = onClick)
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = title,
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
          text = stringResource(status.labelRes()),
          style = MaterialTheme.typography.bodySmall,
          color = if (isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
        )
      }
      Icon(
        imageVector = SignalIcons.ChevronRight.imageVector,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(20.dp)
      )
    }
  }
}

private data class CustomGroupEditorRequest(
  val existing: CustomEmojiGroup?,
  val assignToTier: ReactionDeliveryTier?
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmojiBucketCard(
  tier: ReactionDeliveryTier,
  bucket: ReactionBucketRule,
  customGroups: List<CustomEmojiGroup>,
  addGroupTestTag: String,
  onAddEmojiClick: () -> Unit,
  onAddGroupClick: () -> Unit,
  onRemoveEmoji: (String) -> Unit,
  onInspectClass: (ReactionEmojiClass) -> Unit,
  onEditCustomGroup: (CustomEmojiGroup) -> Unit
) {
  val bucketTitle = stringResource(tier.bucketTitleRes())
  val assignedCustomGroups = remember(bucket.customGroupIds, customGroups) {
    bucket.customGroupIds.mapNotNull { id -> customGroups.firstOrNull { it.id == id } }
  }

  Surface(
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 6.dp)
  ) {
    Column(modifier = Modifier.padding(16.dp)) {
      Text(
        text = bucketTitle,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface
      )
      Text(
        text = stringResource(tier.bucketHintRes()),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )

      Spacer(modifier = Modifier.height(10.dp))

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
      ) {
        assignedCustomGroups.forEach { group ->
          val cd = stringResource(R.string.CollieReactionNotifications__custom_group_edit_cd, group.name)
          InputChip(
            selected = true,
            onClick = { onEditCustomGroup(group) },
            label = {
              Text(
                text = "${group.previewEmoji} ${group.name} (${group.emojis.size})",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            },
            modifier = Modifier
              .defaultMinSize(minHeight = 48.dp)
              .semantics { contentDescription = cd }
          )
        }

        bucket.classes.forEach { emojiClass ->
          val className = stringResource(emojiClass.titleRes())
          val cd = stringResource(R.string.CollieReactionNotifications__remove_group_cd, className, bucketTitle)
          InputChip(
            selected = true,
            onClick = { onInspectClass(emojiClass) },
            label = {
              Text(
                text = "${emojiClass.previewEmoji} $className (${emojiClass.emojis.size})",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            },
            modifier = Modifier
              .defaultMinSize(minHeight = 48.dp)
              .semantics { contentDescription = cd }
          )
        }

        bucket.emojis.forEach { emoji ->
          val cd = stringResource(R.string.CollieReactionNotifications__remove_emoji_cd, emoji, bucketTitle)
          InputChip(
            selected = false,
            onClick = { onRemoveEmoji(emoji) },
            label = { Text(text = emoji, style = MaterialTheme.typography.titleMedium) },
            trailingIcon = {
              Icon(
                imageVector = SignalIcons.X.imageVector,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
              )
            },
            modifier = Modifier
              .defaultMinSize(minHeight = 48.dp)
              .semantics { contentDescription = cd }
          )
        }

        AssistChip(
          onClick = onAddEmojiClick,
          label = { Text(stringResource(R.string.CollieReactionNotifications__add_emoji)) },
          leadingIcon = {
            Icon(
              imageVector = SignalIcons.Plus.imageVector,
              contentDescription = null,
              modifier = Modifier.size(16.dp)
            )
          },
          modifier = Modifier.defaultMinSize(minHeight = 48.dp)
        )

        AssistChip(
          onClick = onAddGroupClick,
          label = { Text(stringResource(R.string.CollieReactionNotifications__add_group)) },
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag(addGroupTestTag)
        )
      }
    }
  }
}

@Composable
private fun UnassignedFallbackCard(
  selected: ReactionDeliveryTier,
  onSelect: (ReactionDeliveryTier) -> Unit
) {
  val tiers = remember { listOf(ReactionDeliveryTier.NOISY, ReactionDeliveryTier.SILENT, ReactionDeliveryTier.OFF) }

  Surface(
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 6.dp)
  ) {
    Column(modifier = Modifier.padding(16.dp)) {
      Text(
        text = stringResource(R.string.CollieReactionNotifications__unassigned_title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface
      )
      Text(
        text = stringResource(R.string.CollieReactionNotifications__unassigned_summary),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )

      Spacer(modifier = Modifier.height(12.dp))

      SingleChoiceSegmentedButtonRow(
        modifier = Modifier
          .fillMaxWidth()
          .testTag(ReactionNotificationsTestTags.UNASSIGNED_SEGMENTED)
      ) {
        tiers.forEachIndexed { index, tier ->
          SegmentedButton(
            selected = selected == tier,
            onClick = { onSelect(tier) },
            shape = SegmentedButtonDefaults.itemShape(index = index, count = tiers.size),
            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
          ) {
            Text(
              text = stringResource(tier.shortLabelRes()),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EmojiGroupPickerSheet(
  customGroups: List<CustomEmojiGroup>,
  onDismiss: () -> Unit,
  onCreateCustomGroup: () -> Unit,
  onSelectCustomGroup: (CustomEmojiGroup) -> Unit,
  onEditCustomGroup: (CustomEmojiGroup) -> Unit,
  onSelectGroup: (ReactionEmojiClass) -> Unit
) {
  ModalBottomSheet(onDismissRequest = onDismiss) {
    LazyColumn(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
      item(key = "sheet-title") {
        Text(
          text = stringResource(R.string.CollieReactionNotifications__choose_group_title),
          style = MaterialTheme.typography.titleMedium,
          modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
        )
      }

      item(key = "create-custom") {
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.secondaryContainer,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
          modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .defaultMinSize(minHeight = 56.dp)
            .testTag(ReactionNotificationsTestTags.CREATE_CUSTOM_GROUP)
            .clickable(role = Role.Button, onClick = onCreateCustomGroup)
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
          ) {
            Icon(
              imageVector = SignalIcons.Plus.imageVector,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSecondaryContainer,
              modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
              text = stringResource(R.string.CollieReactionNotifications__create_custom_group),
              style = MaterialTheme.typography.titleSmall,
              color = MaterialTheme.colorScheme.onSecondaryContainer
            )
          }
        }
      }

      if (customGroups.isNotEmpty()) {
        item(key = "custom-header") {
          Text(
            text = stringResource(R.string.CollieReactionNotifications__custom_groups_section),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
          )
        }

        items(customGroups.size, key = { "custom-${customGroups[it].id}" }) { index ->
          val group = customGroups[index]
          Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
              .fillMaxWidth()
              .padding(vertical = 4.dp)
              .defaultMinSize(minHeight = 56.dp)
              .clickable(role = Role.Button) { onSelectCustomGroup(group) }
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = group.name,
                  style = MaterialTheme.typography.bodyLarge,
                  color = MaterialTheme.colorScheme.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                  text = group.emojis.joinToString(" "),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
              IconButton(
                onClick = { onEditCustomGroup(group) },
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
              ) {
                Icon(
                  imageVector = SignalIcons.Edit.imageVector,
                  contentDescription = stringResource(R.string.CollieReactionNotifications__custom_group_edit_cd, group.name),
                  tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
              }
            }
          }
        }
      }

      item(key = "builtin-header") {
        Text(
          text = stringResource(R.string.CollieReactionNotifications__builtin_groups_section),
          style = MaterialTheme.typography.labelLarge,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
        )
      }

      items(ReactionEmojiClass.entries.size, key = { "builtin-${ReactionEmojiClass.entries[it].id}" }) { index ->
        val emojiClass = ReactionEmojiClass.entries[index]
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.surfaceContainerLow,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
          modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .defaultMinSize(minHeight = 56.dp)
            .clickable(role = Role.Button) { onSelectGroup(emojiClass) }
        ) {
          Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(
              text = stringResource(emojiClass.titleRes()),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
              text = emojiClass.emojis.joinToString(" "),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
          }
        }
      }

      item(key = "sheet-cancel") {
        Row(
          horizontalArrangement = Arrangement.End,
          modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 16.dp)
        ) {
          TextButton(onClick = onDismiss) {
            Text(stringResource(android.R.string.cancel))
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CustomEmojiGroupEditorSheet(
  existing: CustomEmojiGroup?,
  assignedTier: ReactionDeliveryTier?,
  onDismiss: () -> Unit,
  onSave: (name: String, emojis: List<String>) -> Unit,
  onRemoveFromBucket: () -> Unit,
  onDelete: () -> Unit
) {
  var name by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
  var emojis by remember(existing?.id) { mutableStateOf(existing?.emojis.orEmpty()) }
  var showEmojiPicker by remember { mutableStateOf(false) }
  val canSave = name.trim().isNotEmpty() && emojis.isNotEmpty()

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
      Text(
        text = stringResource(
          if (existing == null) R.string.CollieReactionNotifications__create_custom_group
          else R.string.CollieReactionNotifications__edit_custom_group
        ),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(bottom = 12.dp)
      )

      OutlinedTextField(
        value = name,
        onValueChange = { name = it.take(ReactionNotificationRulesCodec.MAX_GROUP_NAME_LENGTH) },
        singleLine = true,
        label = { Text(stringResource(R.string.CollieReactionNotifications__custom_group_name_label)) },
        placeholder = { Text(stringResource(R.string.CollieReactionNotifications__custom_group_name_placeholder)) },
        modifier = Modifier
          .fillMaxWidth()
          .testTag(ReactionNotificationsTestTags.CUSTOM_GROUP_NAME_INPUT)
      )

      Spacer(modifier = Modifier.height(14.dp))

      Text(
        text = stringResource(R.string.CollieReactionNotifications__custom_group_emojis_label),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )

      Spacer(modifier = Modifier.height(8.dp))

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth()
      ) {
        emojis.forEach { emoji ->
          val cd = stringResource(R.string.CollieReactionNotifications__remove_emoji_cd, emoji, name.ifBlank { "group" })
          InputChip(
            selected = false,
            onClick = { emojis = emojis.filterNot { it == emoji } },
            label = { Text(text = emoji, style = MaterialTheme.typography.titleMedium) },
            trailingIcon = {
              Icon(
                imageVector = SignalIcons.X.imageVector,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
              )
            },
            modifier = Modifier
              .defaultMinSize(minHeight = 48.dp)
              .semantics { contentDescription = cd }
          )
        }

        AssistChip(
          onClick = { showEmojiPicker = true },
          label = { Text(stringResource(R.string.CollieReactionNotifications__add_emoji)) },
          leadingIcon = {
            Icon(
              imageVector = SignalIcons.Plus.imageVector,
              contentDescription = null,
              modifier = Modifier.size(16.dp)
            )
          },
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag(ReactionNotificationsTestTags.CUSTOM_GROUP_ADD_EMOJI)
        )
      }

      Spacer(modifier = Modifier.height(16.dp))

      if (existing != null && assignedTier != null) {
        TextButton(
          onClick = onRemoveFromBucket,
          modifier = Modifier.defaultMinSize(minHeight = 48.dp)
        ) {
          Text(stringResource(R.string.CollieReactionNotifications__custom_group_remove_from_bucket))
        }
      }

      Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = 4.dp, bottom = 16.dp)
      ) {
        if (existing != null) {
          TextButton(
            onClick = onDelete,
            modifier = Modifier
              .defaultMinSize(minHeight = 48.dp)
              .testTag(ReactionNotificationsTestTags.CUSTOM_GROUP_DELETE)
          ) {
            Text(
              text = stringResource(R.string.CollieReactionNotifications__custom_group_delete),
              color = MaterialTheme.colorScheme.error
            )
          }
        } else {
          TextButton(
            onClick = onDismiss,
            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
          ) {
            Text(stringResource(android.R.string.cancel))
          }
        }

        Button(
          enabled = canSave,
          onClick = { onSave(name.trim(), emojis) },
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag(ReactionNotificationsTestTags.CUSTOM_GROUP_SAVE)
        ) {
          Text(
            stringResource(
              if (existing == null) R.string.CollieReactionNotifications__custom_group_create
              else R.string.CollieReactionNotifications__custom_group_save
            )
          )
        }
      }
    }
  }

  if (showEmojiPicker) {
    ModalBottomSheet(
      onDismissRequest = { showEmojiPicker = false },
      sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
      SignalEmojiPicker(
        onEmojiSelected = { picked ->
          val canonical = defaultCanonicalEmoji(picked).trim()
          if (canonical.isNotEmpty() && canonical !in emojis) {
            emojis = emojis + canonical
          }
          showEmojiPicker = false
        }
      )
    }
  }
}

@StringRes
fun ReactionNotificationRules.summaryRes(masterEnabled: Boolean): Int = when (preset(masterEnabled)) {
  ReactionNotificationPreset.OFF -> R.string.CollieReactionNotifications__summary_off
  ReactionNotificationPreset.STANDARD -> R.string.CollieReactionNotifications__summary_standard
  ReactionNotificationPreset.QUIET_EXCEPT_THUMBS -> R.string.CollieReactionNotifications__summary_quiet_thumbs
  ReactionNotificationPreset.CUSTOM -> R.string.CollieReactionNotifications__summary_custom
}

@StringRes
private fun ReactionDeliveryTier.bucketTitleRes(): Int = when (this) {
  ReactionDeliveryTier.NOISY -> R.string.CollieReactionNotifications__bucket_noisy
  ReactionDeliveryTier.SILENT -> R.string.CollieReactionNotifications__bucket_silent
  ReactionDeliveryTier.OFF -> R.string.CollieReactionNotifications__bucket_off
}

@StringRes
private fun ReactionDeliveryTier.bucketHintRes(): Int = when (this) {
  ReactionDeliveryTier.NOISY -> R.string.CollieReactionNotifications__bucket_noisy_hint
  ReactionDeliveryTier.SILENT -> R.string.CollieReactionNotifications__bucket_silent_hint
  ReactionDeliveryTier.OFF -> R.string.CollieReactionNotifications__bucket_off_hint
}

@StringRes
private fun ReactionDeliveryTier.shortLabelRes(): Int = when (this) {
  ReactionDeliveryTier.NOISY -> R.string.CollieReactionNotifications__tier_noisy
  ReactionDeliveryTier.SILENT -> R.string.CollieReactionNotifications__tier_silent
  ReactionDeliveryTier.OFF -> R.string.CollieReactionNotifications__tier_off
}

@StringRes
private fun ReactionEmojiClass.titleRes(): Int = when (this) {
  ReactionEmojiClass.YES_NO -> R.string.CollieReactionNotifications__class_yes_no
  ReactionEmojiClass.URGENT -> R.string.CollieReactionNotifications__class_urgent
  ReactionEmojiClass.PROVOCATIVE -> R.string.CollieReactionNotifications__class_provocative
  ReactionEmojiClass.HEARTS -> R.string.CollieReactionNotifications__class_hearts
  ReactionEmojiClass.LAUGHTER -> R.string.CollieReactionNotifications__class_laughter
}

@StringRes
private fun ChannelStatusSummary.labelRes(): Int = when (this) {
  ChannelStatusSummary.BLOCKED -> R.string.CollieReactionNotifications__channel_status_blocked
  ChannelStatusSummary.SILENT -> R.string.CollieReactionNotifications__channel_status_silent
  ChannelStatusSummary.SOUND_AND_VIBRATE -> R.string.CollieReactionNotifications__channel_status_sound_vibrate
  ChannelStatusSummary.SOUND_ONLY -> R.string.CollieReactionNotifications__channel_status_sound_only
  ChannelStatusSummary.VIBRATE_ONLY -> R.string.CollieReactionNotifications__channel_status_vibrate_only
  ChannelStatusSummary.UNKNOWN -> R.string.CollieReactionNotifications__channel_status_open_settings
}

@DayNightPreviews
@Composable
private fun ReactionNotificationsQuietPreview() {
  Previews.Preview {
    ReactionNotificationsSettingsScreen(
      state = ReactionNotificationsUiState(
        masterEnabled = true,
        rules = ReactionNotificationRules.QUIET_EXCEPT_THUMBS.copy(
          off = ReactionBucketRule(classes = listOf(ReactionEmojiClass.PROVOCATIVE))
        ),
        supportsNotificationChannels = true,
        noisyChannelStatus = ChannelStatusSummary.SOUND_AND_VIBRATE,
        silentChannelStatus = ChannelStatusSummary.SILENT
      ),
      onNavigationClick = {},
      onSelectPreset = {},
      onOpenChannelSettings = {},
      onAddEmoji = { _, _ -> },
      onRemoveEmoji = {},
      onAddClass = { _, _, _ -> },
      onRemoveClass = {},
      onSelectUnassigned = {},
      onMovedNoticeShown = {}
    )
  }
}
