/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import im.molly.unifiedpush.health.PushHealth
import org.signal.core.ui.compose.SignalIcons
import org.signal.appsettings.R as AppSettingsR
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.preferences.widgets.NotificationPrivacyPreference
import org.thoughtcrime.securesms.banner.ui.compose.Action
import org.thoughtcrime.securesms.banner.ui.compose.DefaultBanner
import org.thoughtcrime.securesms.banner.ui.compose.Importance

/**
 * Shows the first of [candidates] that fits on one line in the available width, so the text is shortened by choosing
 * other words, never by cutting it off. Order the candidates from longest to shortest.
 */
@Composable
fun FittingText(
  candidates: List<String>,
  style: TextStyle,
  color: Color,
  modifier: Modifier = Modifier
) {
  val textMeasurer = rememberTextMeasurer()
  val resolvedStyle = LocalTextStyle.current.merge(style)

  BoxWithConstraints(modifier = modifier) {
    val maxWidth = constraints.maxWidth
    val bounded = constraints.hasBoundedWidth
    val text = remember(candidates, maxWidth, bounded, resolvedStyle) {
      if (!bounded) {
        candidates.first()
      } else {
        candidates.firstOrNull { textMeasurer.measure(it, resolvedStyle, maxLines = 1, softWrap = false).size.width <= maxWidth } ?: candidates.last()
      }
    }

    Text(
      text = text,
      style = resolvedStyle,
      color = color,
      maxLines = 1,
      softWrap = false,
      overflow = TextOverflow.Clip
    )
  }
}

/** The status line's wording from longest to shortest. */
@Composable
fun statusLineCandidates(statusLine: StatusLine): List<String> = when (statusLine) {
  StatusLine.None -> emptyList()
  is StatusLine.Setup -> listOf(
    stringResource(R.string.CollieStatus__setup_long, statusLine.remaining),
    stringResource(R.string.CollieStatus__setup_short),
    stringResource(R.string.CollieStatus__setup_tiny)
  )
  StatusLine.BackupsFailing -> listOf(stringResource(R.string.CollieStatus__backups_failing_long), stringResource(R.string.CollieStatus__backups_failing_short))
  StatusLine.Updated -> listOf(
    stringResource(R.string.CollieStatus__updated_long),
    stringResource(R.string.CollieStatus__updated_short),
    stringResource(R.string.CollieStatus__updated_tiny)
  )
  is StatusLine.Issue -> when (statusLine.problem) {
    Problem.NOTIFICATIONS_OFF -> listOf(stringResource(R.string.CollieStatus__notifications_off_long), stringResource(R.string.CollieStatus__notifications_off_short))
    Problem.PUSH_APP_MISSING -> listOf(stringResource(R.string.CollieStatus__push_app_missing_long), stringResource(R.string.CollieStatus__push_app_missing_short))
    Problem.MESSAGES_DELAYED -> listOf(stringResource(R.string.CollieStatus__messages_delayed_long), stringResource(R.string.CollieStatus__messages_delayed_short))
    Problem.PUSH_FAILING -> listOf(stringResource(R.string.CollieStatus__push_failing_long), stringResource(R.string.CollieStatus__push_failing_short))
    Problem.RELEASE_ACTION -> listOf(stringResource(R.string.CollieStatus__release_action_long), stringResource(R.string.CollieStatus__release_action_short))
  }
}

/** Anything broken is red; news and setup use the theme's accent. */
@Composable
private fun statusLineColor(statusLine: StatusLine): Color = when {
  statusLine is StatusLine.Issue && statusLine.problem != Problem.RELEASE_ACTION -> MaterialTheme.colorScheme.error
  statusLine == StatusLine.BackupsFailing -> MaterialTheme.colorScheme.error
  else -> MaterialTheme.colorScheme.primary
}

/**
 * The Chats toolbar title with the status line under it. When large text leaves no room for both lines, only the
 * status line shows: it is the one with something to say.
 */
@Composable
fun MainToolbarTitle(
  title: String,
  statusLine: StatusLine,
  onStatusLineClick: () -> Unit
) {
  if (statusLine == StatusLine.None) {
    Text(text = title, maxLines = 1)
    return
  }

  val candidates = statusLineCandidates(statusLine)
  Layout(
    content = {
      Text(text = title, maxLines = 1)
      FittingText(
        candidates = candidates,
        style = MaterialTheme.typography.labelLarge,
        color = statusLineColor(statusLine)
      )
    },
    modifier = Modifier.clickable(
      onClickLabel = candidates.first(),
      role = Role.Button,
      onClick = onStatusLineClick
    )
  ) { measurables, constraints ->
    val loose = constraints.copy(minWidth = 0, minHeight = 0)
    val titlePlaceable = measurables[0].measure(loose)
    val statusPlaceable = measurables[1].measure(loose)
    val bothFit = !constraints.hasBoundedHeight || titlePlaceable.height + statusPlaceable.height <= constraints.maxHeight

    val contentWidth = if (bothFit) maxOf(titlePlaceable.width, statusPlaceable.width) else statusPlaceable.width
    val contentHeight = if (bothFit) titlePlaceable.height + statusPlaceable.height else statusPlaceable.height
    val width = contentWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
    val height = contentHeight.coerceIn(constraints.minHeight, constraints.maxHeight)

    layout(width, height) {
      val top = (height - contentHeight) / 2
      if (bothFit) {
        titlePlaceable.place(0, top)
        statusPlaceable.place(0, top + titlePlaceable.height)
      } else {
        statusPlaceable.place(0, top)
      }
    }
  }
}

/** The banner for [problem], used above the chats and at the top of the setup sheet. */
@Composable
fun ProblemBanner(
  problem: Problem,
  onFix: () -> Unit,
  onDismiss: (() -> Unit)?,
  contentPadding: PaddingValues,
  onDecline: (() -> Unit)? = null,
  releaseAction: CollieReleaseNotes.Action? = SetupStatusRepository.snapshot.value.releaseNotes?.action
) {
  val action = releaseAction
  val (title, body, button) = when (problem) {
    Problem.NOTIFICATIONS_OFF -> Triple(R.string.CollieProblem__notifications_off_title, R.string.CollieProblem__notifications_off_body, R.string.CollieProblem__notifications_off_action)
    Problem.PUSH_APP_MISSING -> Triple(R.string.CollieProblem__push_app_missing_title, R.string.CollieProblem__push_app_missing_body, R.string.CollieProblem__push_app_missing_action)
    Problem.MESSAGES_DELAYED -> Triple(R.string.CollieProblem__messages_delayed_title, R.string.CollieProblem__messages_delayed_body, R.string.CollieProblem__messages_delayed_action)
    Problem.PUSH_FAILING -> Triple(R.string.CollieProblem__push_failing_title, R.string.CollieProblem__push_failing_body, R.string.CollieProblem__push_failing_action)
    Problem.RELEASE_ACTION -> if (action != null) Triple(action.title, action.body, action.button) else return
  }

  DefaultBanner(
    title = stringResource(title),
    body = stringResource(body),
    importance = if (problem == Problem.RELEASE_ACTION) Importance.NORMAL else Importance.ERROR,
    onDismissListener = onDismiss,
    dismissLabel = if (problem == Problem.RELEASE_ACTION) R.string.DefaultBanner__cancel else R.string.CollieProblem__not_now,
    actions = listOfNotNull(
      onDecline?.let { Action(R.string.CollieProblem__dont_remind_me, onClick = it) },
      Action(button, onClick = onFix)
    ),
    paddingValues = contentPadding
  )
}

/** A thin bar split into one segment per item, filled for each item that needs nothing more. */
@Composable
fun SetupProgress(settled: Int, total: Int, modifier: Modifier = Modifier) {
  Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = modifier.fillMaxWidth()) {
    repeat(total) { index ->
      Box(
        modifier = Modifier
          .weight(1f)
          .height(4.dp)
          .background(
            color = if (index < settled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(2.dp)
          )
      )
    }
  }
}

/** Broken rows, then rows left to do, come first, so the list reads as a to-do list rather than a report. */
fun SetupState.orderedRows(): List<SetupRow> = rows.sortedBy {
  when (it.status) {
    ItemStatus.FAILING -> 0
    ItemStatus.TODO -> 1
    ItemStatus.SKIPPED -> 2
    ItemStatus.DONE -> 3
  }
}

@Composable
fun SetupChecklist(
  rows: List<SetupRow>,
  details: SetupStatusRepository.Details,
  onItemClick: (SetupItem) -> Unit,
  modifier: Modifier = Modifier,
  horizontalPadding: androidx.compose.ui.unit.Dp = 24.dp,
  onSkip: ((SetupItem) -> Unit)? = null
) {
  Column(modifier = modifier.fillMaxWidth()) {
    rows.forEachIndexed { index, row ->
      if (onSkip != null && (row.status == ItemStatus.SKIPPED || row.status == ItemStatus.DONE) && row.status != rows.getOrNull(index - 1)?.status) {
        SectionHeader(row.status, horizontalPadding)
      }
      SetupItemRow(
        row = row,
        details = details,
        onClick = { onItemClick(row.item) },
        horizontalPadding = horizontalPadding,
        onSkip = onSkip?.takeIf { row.status == ItemStatus.TODO && row.item.canDecline }?.let { skip -> { skip(row.item) } }
      )
    }
  }
}

@Composable
private fun SectionHeader(status: ItemStatus, horizontalPadding: androidx.compose.ui.unit.Dp) {
  Text(
    text = stringResource(if (status == ItemStatus.SKIPPED) R.string.CollieSetup__skipped_section else R.string.CollieSetup__done_section),
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier
      .padding(start = horizontalPadding, end = horizontalPadding, top = 16.dp, bottom = 4.dp)
      .semantics { heading() }
  )
}

@Composable
private fun SetupItemRow(
  row: SetupRow,
  details: SetupStatusRepository.Details,
  onClick: () -> Unit,
  horizontalPadding: androidx.compose.ui.unit.Dp,
  onSkip: (() -> Unit)?
) {
  val stateText = stringResource(
    when (row.status) {
      ItemStatus.DONE -> R.string.CollieSetup__done_description
      ItemStatus.FAILING -> R.string.CollieSetup__failing_description
      ItemStatus.TODO -> R.string.CollieSetup__todo_description
      ItemStatus.SKIPPED -> R.string.CollieSetup__skipped_description
    }
  )

  val titleStyle = MaterialTheme.typography.bodyLarge
  // The mark and chevron sit on the title's first line, so they stay put when large text wraps the row onto more lines.
  val firstLine = max(with(LocalDensity.current) { titleStyle.lineHeight.toDp() }, 24.dp)
  val description = descriptionOf(row, details)

  Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
    Row(
      verticalAlignment = Alignment.Top,
      modifier = Modifier
        .weight(1f)
        .clickable(role = Role.Button, onClick = onClick)
        .semantics(mergeDescendants = true) { stateDescription = stateText }
        .padding(start = horizontalPadding, end = if (onSkip == null) horizontalPadding else 8.dp, top = 12.dp, bottom = 12.dp)
    ) {
      Box(contentAlignment = Alignment.Center, modifier = Modifier.height(firstLine)) {
        StatusMark(row.status)
      }
      Spacer(modifier = Modifier.width(16.dp))
      Column(modifier = Modifier.weight(1f)) {
        Text(text = stringResource(titleOf(row.item)), style = titleStyle)
        if (description != null) {
          Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = if (row.status == ItemStatus.FAILING) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
      if (onSkip == null) {
        Spacer(modifier = Modifier.width(8.dp))
        Box(contentAlignment = Alignment.Center, modifier = Modifier.height(firstLine)) {
          Icon(
            imageVector = SignalIcons.ChevronRight.imageVector,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
    }
    if (onSkip != null) {
      // A button of its own, so it is not swallowed by the row for screen readers.
      val skipDescription = stringResource(R.string.CollieSetup__skip_description, stringResource(titleOf(row.item)))
      TextButton(
        onClick = onSkip,
        modifier = Modifier
          .padding(end = 12.dp)
          .semantics { contentDescription = skipDescription }
      ) {
        Text(text = stringResource(R.string.CollieSetup__skip))
      }
    }
  }
}

@Composable
private fun StatusMark(status: ItemStatus) {
  when (status) {
    ItemStatus.DONE -> Box(
      contentAlignment = Alignment.Center,
      modifier = Modifier
        .size(24.dp)
        .background(color = MaterialTheme.colorScheme.primary, shape = CircleShape)
    ) {
      Icon(
        imageVector = SignalIcons.Check.imageVector,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onPrimary,
        modifier = Modifier.size(16.dp)
      )
    }
    ItemStatus.FAILING -> Icon(
      imageVector = ImageVector.vectorResource(R.drawable.symbol_error_triangle_fill_24),
      contentDescription = null,
      tint = MaterialTheme.colorScheme.error,
      modifier = Modifier.size(24.dp)
    )
    ItemStatus.SKIPPED -> Icon(
      imageVector = SignalIcons.MinusCircle.imageVector,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.size(24.dp)
    )
    ItemStatus.TODO -> Box(
      modifier = Modifier
        .size(24.dp)
        .padding(2.dp)
        .border(width = 2.dp, color = MaterialTheme.colorScheme.primary, shape = CircleShape)
    )
  }
}

private fun titleOf(item: SetupItem): Int = when (item) {
  SetupItem.NOTIFICATIONS -> R.string.CollieSetup__notifications_title
  SetupItem.NOTIFICATION_PRIVACY -> R.string.CollieSetup__notification_privacy_title
  SetupItem.DELIVERY -> R.string.CollieSetup__delivery_title
  SetupItem.BATTERY -> R.string.CollieSetup__battery_title
  SetupItem.UPDATE_CHECKS -> R.string.CollieSetup__updates_title
  SetupItem.BACKUPS -> R.string.CollieSetup__backups_title
}

/** Done rows only get a description when it says more than the check mark does, such as which push method is in use. */
@Composable
private fun descriptionOf(row: SetupRow, details: SetupStatusRepository.Details): String? {
  val done = row.status == ItemStatus.DONE
  return when (row.item) {
    SetupItem.NOTIFICATIONS -> when (row.status) {
      ItemStatus.DONE, ItemStatus.FAILING -> null
      ItemStatus.TODO -> stringResource(R.string.CollieSetup__notifications_todo)
      ItemStatus.SKIPPED -> stringResource(R.string.CollieSetup__notifications_skipped)
    }
    SetupItem.NOTIFICATION_PRIVACY -> when (row.status) {
      ItemStatus.TODO -> stringResource(R.string.CollieSetup__notification_privacy_todo)
      ItemStatus.SKIPPED -> stringResource(R.string.CollieSetup__notification_privacy_skipped, notificationPrivacyLabel(details.notificationPrivacy))
      ItemStatus.DONE, ItemStatus.FAILING -> notificationPrivacyLabel(details.notificationPrivacy)
    }
    SetupItem.DELIVERY -> when (details.delivery) {
      Delivery.GOOGLE -> stringResource(R.string.CollieSetup__delivery_google)
      Delivery.UNIFIEDPUSH -> when {
        !done -> stringResource(R.string.CollieSetup__delivery_unifiedpush_todo)
        details.pushTestResult == PushHealth.Hop.NONE && details.pushTestAtSeconds > 0 -> {
          stringResource(R.string.CollieSetup__delivery_unifiedpush_tested, relativeTime(details.pushTestAtSeconds * 1000))
        }
        else -> stringResource(R.string.CollieSetup__delivery_unifiedpush)
      }
      Delivery.WEBSOCKET -> stringResource(if (done) R.string.CollieSetup__delivery_websocket else R.string.CollieSetup__delivery_websocket_todo)
    }
    SetupItem.BATTERY -> when (row.status) {
      ItemStatus.DONE, ItemStatus.FAILING -> null
      ItemStatus.TODO -> stringResource(R.string.CollieSetup__battery_todo)
      ItemStatus.SKIPPED -> stringResource(R.string.CollieSetup__battery_skipped)
    }
    SetupItem.UPDATE_CHECKS -> when {
      details.availableUpdateName != null -> stringResource(R.string.CollieSetup__updates_available, details.availableUpdateName)
      row.status == ItemStatus.SKIPPED -> stringResource(R.string.CollieSetup__updates_skipped)
      !done -> stringResource(R.string.CollieSetup__updates_todo)
      details.lastUpdateCheckMs > 0 -> stringResource(R.string.CollieSetup__updates_done_checked, relativeTime(details.lastUpdateCheckMs))
      else -> null
    }
    SetupItem.BACKUPS -> when (row.status) {
      ItemStatus.DONE -> null
      ItemStatus.FAILING -> stringResource(R.string.CollieSetup__backups_failing)
      ItemStatus.TODO -> stringResource(R.string.CollieSetup__backups_todo)
      ItemStatus.SKIPPED -> stringResource(R.string.CollieSetup__backups_skipped)
    }
  }
}

@Composable
private fun notificationPrivacyLabel(privacy: NotificationPrivacyPreference): String = when {
  privacy.isDisplayContact && privacy.isDisplayMessage -> stringResource(AppSettingsR.string.arrays__name_and_message)
  privacy.isDisplayContact -> stringResource(AppSettingsR.string.arrays__name_only)
  privacy.isDisplayMessage -> stringResource(R.string.CollieNotificationPrivacy__message_only)
  else -> stringResource(AppSettingsR.string.arrays__no_name_or_message)
}

private fun relativeTime(timeMs: Long): String {
  return DateUtils.getRelativeTimeSpanString(timeMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
}
