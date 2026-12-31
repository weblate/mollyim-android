/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.help

import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.tooling.preview.PreviewWrapper
import androidx.compose.ui.unit.dp
import org.signal.appsettings.AppSettingsLazyColumn
import org.signal.appsettings.R
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.SignalPreviewWrapper
import org.signal.core.ui.compose.Texts
import org.signal.core.ui.R as CoreUiR

@VisibleForTesting
object PermissionsHelpTestTags {
  const val SCROLLER = "permissions-help-scroller"

  fun row(id: String): String = "permissions-help-row-$id"
  fun details(id: String): String = "permissions-help-details-$id"
}

data class PermissionHelpSection(
  val id: String,
  @StringRes val titleRes: Int,
  val items: List<PermissionHelpItem>
)

data class PermissionHelpItem(
  val id: String,
  @StringRes val titleRes: Int,
  @StringRes val summaryRes: Int,
  @StringRes val whyRes: Int,
  @StringRes val whenRes: Int
)

/**
 * User-facing permissions reference ordered from least obvious controls (such as OS-injected
 * GrapheneOS Sensors and nearby-device/special-access permissions) to familiar everyday controls.
 */
object PermissionsHelpCatalog {
  const val ID_SENSORS = "sensors"
  const val ID_NEARBY_DEVICES = "nearby-devices"
  const val ID_LOCATION = "location"
  const val ID_PHONE = "phone"
  const val ID_BATTERY = "battery"
  const val ID_ALARMS = "alarms"
  const val ID_FULL_SCREEN = "full-screen"
  const val ID_DND = "do-not-disturb"
  const val ID_CONTACTS = "contacts"
  const val ID_MEDIA = "media"
  const val ID_NOTIFICATIONS = "notifications"
  const val ID_MICROPHONE = "microphone"
  const val ID_CAMERA = "camera"

  val sections: List<PermissionHelpSection> = listOf(
    PermissionHelpSection(
      id = "device",
      titleRes = R.string.PermissionsHelp__section_device,
      items = listOf(
        PermissionHelpItem(
          id = ID_SENSORS,
          titleRes = R.string.PermissionsHelp__sensors_title,
          summaryRes = R.string.PermissionsHelp__sensors_summary,
          whyRes = R.string.PermissionsHelp__sensors_why,
          whenRes = R.string.PermissionsHelp__sensors_when
        ),
        PermissionHelpItem(
          id = ID_NEARBY_DEVICES,
          titleRes = R.string.PermissionsHelp__nearby_title,
          summaryRes = R.string.PermissionsHelp__nearby_summary,
          whyRes = R.string.PermissionsHelp__nearby_why,
          whenRes = R.string.PermissionsHelp__nearby_when
        ),
        PermissionHelpItem(
          id = ID_LOCATION,
          titleRes = R.string.PermissionsHelp__location_title,
          summaryRes = R.string.PermissionsHelp__location_summary,
          whyRes = R.string.PermissionsHelp__location_why,
          whenRes = R.string.PermissionsHelp__location_when
        ),
        PermissionHelpItem(
          id = ID_PHONE,
          titleRes = R.string.PermissionsHelp__phone_title,
          summaryRes = R.string.PermissionsHelp__phone_summary,
          whyRes = R.string.PermissionsHelp__phone_why,
          whenRes = R.string.PermissionsHelp__phone_when
        )
      )
    ),
    PermissionHelpSection(
      id = "system",
      titleRes = R.string.PermissionsHelp__section_system,
      items = listOf(
        PermissionHelpItem(
          id = ID_BATTERY,
          titleRes = R.string.PermissionsHelp__battery_title,
          summaryRes = R.string.PermissionsHelp__battery_summary,
          whyRes = R.string.PermissionsHelp__battery_why,
          whenRes = R.string.PermissionsHelp__battery_when
        ),
        PermissionHelpItem(
          id = ID_ALARMS,
          titleRes = R.string.PermissionsHelp__alarms_title,
          summaryRes = R.string.PermissionsHelp__alarms_summary,
          whyRes = R.string.PermissionsHelp__alarms_why,
          whenRes = R.string.PermissionsHelp__alarms_when
        ),
        PermissionHelpItem(
          id = ID_FULL_SCREEN,
          titleRes = R.string.PermissionsHelp__fullscreen_title,
          summaryRes = R.string.PermissionsHelp__fullscreen_summary,
          whyRes = R.string.PermissionsHelp__fullscreen_why,
          whenRes = R.string.PermissionsHelp__fullscreen_when
        ),
        PermissionHelpItem(
          id = ID_DND,
          titleRes = R.string.PermissionsHelp__dnd_title,
          summaryRes = R.string.PermissionsHelp__dnd_summary,
          whyRes = R.string.PermissionsHelp__dnd_why,
          whenRes = R.string.PermissionsHelp__dnd_when
        )
      )
    ),
    PermissionHelpSection(
      id = "everyday",
      titleRes = R.string.PermissionsHelp__section_everyday,
      items = listOf(
        PermissionHelpItem(
          id = ID_CONTACTS,
          titleRes = R.string.PermissionsHelp__contacts_title,
          summaryRes = R.string.PermissionsHelp__contacts_summary,
          whyRes = R.string.PermissionsHelp__contacts_why,
          whenRes = R.string.PermissionsHelp__contacts_when
        ),
        PermissionHelpItem(
          id = ID_MEDIA,
          titleRes = R.string.PermissionsHelp__media_title,
          summaryRes = R.string.PermissionsHelp__media_summary,
          whyRes = R.string.PermissionsHelp__media_why,
          whenRes = R.string.PermissionsHelp__media_when
        ),
        PermissionHelpItem(
          id = ID_NOTIFICATIONS,
          titleRes = R.string.PermissionsHelp__notifications_title,
          summaryRes = R.string.PermissionsHelp__notifications_summary,
          whyRes = R.string.PermissionsHelp__notifications_why,
          whenRes = R.string.PermissionsHelp__notifications_when
        ),
        PermissionHelpItem(
          id = ID_MICROPHONE,
          titleRes = R.string.PermissionsHelp__microphone_title,
          summaryRes = R.string.PermissionsHelp__microphone_summary,
          whyRes = R.string.PermissionsHelp__microphone_why,
          whenRes = R.string.PermissionsHelp__microphone_when
        ),
        PermissionHelpItem(
          id = ID_CAMERA,
          titleRes = R.string.PermissionsHelp__camera_title,
          summaryRes = R.string.PermissionsHelp__camera_summary,
          whyRes = R.string.PermissionsHelp__camera_why,
          whenRes = R.string.PermissionsHelp__camera_when
        )
      )
    )
  )
}

/**
 * Read-only help page under Settings -> Help explaining why Collie uses each user-visible
 * permission and when it is requested. Every item starts collapsed and expands on tap.
 */
@Composable
fun PermissionsHelpScreen(
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
  initialExpandedIds: Set<String> = emptySet(),
  sections: List<PermissionHelpSection> = PermissionsHelpCatalog.sections
) {
  var expandedIds by rememberSaveable { mutableStateOf(initialExpandedIds) }

  Scaffolds.Settings(
    title = stringResource(R.string.PermissionsHelp__title),
    onNavigationClick = onNavigateBack,
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    navigationContentDescription = stringResource(CoreUiR.string.CloseButton__content_description),
    modifier = modifier
  ) { contentPadding ->
    AppSettingsLazyColumn(
      scaffoldPadding = contentPadding,
      contentPadding = PaddingValues(bottom = 24.dp),
      modifier = Modifier.testTag(PermissionsHelpTestTags.SCROLLER)
    ) {
      item(key = "intro") {
        Text(
          text = stringResource(R.string.PermissionsHelp__intro),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
        )
      }

      sections.forEachIndexed { index, section ->
        if (index > 0) {
          item(key = "divider-${section.id}") {
            Dividers.Default()
          }
        }

        item(key = "header-${section.id}") {
          Texts.SectionHeader(text = stringResource(section.titleRes))
        }

        section.items.forEach { item ->
          val expanded = item.id in expandedIds
          item(key = "item-${item.id}") {
            PermissionHelpExpandableRow(
              item = item,
              expanded = expanded,
              onToggle = {
                expandedIds = if (expanded) {
                  expandedIds - item.id
                } else {
                  expandedIds + item.id
                }
              }
            )
          }
        }
      }

      item(key = "footer") {
        Text(
          text = stringResource(R.string.PermissionsHelp__footer),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
        )
      }
    }
  }
}

@Composable
private fun PermissionHelpExpandableRow(
  item: PermissionHelpItem,
  expanded: Boolean,
  onToggle: () -> Unit
) {
  val rotation by animateFloatAsState(
    targetValue = if (expanded) 270f else 90f,
    label = "permission-chevron"
  )
  val toggleLabel = stringResource(
    if (expanded) R.string.PermissionsHelp__collapse else R.string.PermissionsHelp__expand
  )
  val stateText = stringResource(
    if (expanded) R.string.PermissionsHelp__state_expanded else R.string.PermissionsHelp__state_collapsed
  )

  Column(modifier = Modifier.fillMaxWidth()) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier
        .fillMaxWidth()
        .defaultMinSize(minHeight = 48.dp)
        .testTag(PermissionsHelpTestTags.row(item.id))
        .clickable(
          role = Role.Button,
          onClickLabel = toggleLabel,
          onClick = onToggle
        )
        .semantics(mergeDescendants = true) {
          stateDescription = stateText
        }
        .padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(2.dp)
      ) {
        Text(
          text = stringResource(item.titleRes),
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.onSurface
        )
        Text(
          text = stringResource(item.summaryRes),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
      }
      Spacer(modifier = Modifier.width(12.dp))
      Icon(
        imageVector = SignalIcons.ChevronRight.imageVector,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.rotate(rotation)
      )
    }

    AnimatedVisibility(visible = expanded) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .testTag(PermissionsHelpTestTags.details(item.id))
          .padding(start = 24.dp, end = 24.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        DetailBlock(
          label = stringResource(R.string.PermissionsHelp__why_label),
          body = stringResource(item.whyRes)
        )
        DetailBlock(
          label = stringResource(R.string.PermissionsHelp__when_label),
          body = stringResource(item.whenRes)
        )
      }
    }
  }
}

@Composable
private fun DetailBlock(
  label: String,
  body: String
) {
  Column(modifier = Modifier.fillMaxWidth()) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.primary
    )
    Spacer(modifier = Modifier.height(2.dp))
    Text(
      text = body,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant
    )
  }
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun PermissionsHelpScreenCollapsedPreview() {
  PermissionsHelpScreen(onNavigateBack = {})
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun PermissionsHelpScreenExpandedPreview() {
  PermissionsHelpScreen(
    onNavigateBack = {},
    initialExpandedIds = setOf(PermissionsHelpCatalog.ID_SENSORS)
  )
}
