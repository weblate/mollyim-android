/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R

/** Compact persistent banner shown below the conversation toolbar while on-device translation is active. */
@Composable
internal fun InlineTranslationBanner(
  route: String,
  hasWallpaper: Boolean,
  onOptions: () -> Unit,
  modifier: Modifier = Modifier
) {
  val topDividerColor = MaterialTheme.colorScheme.outlineVariant
  val backgroundColor = if (hasWallpaper) {
    colorResource(R.color.conversation_toolbar_color_wallpaper_scrolled)
  } else {
    SignalTheme.colors.colorSurface2
  }
  val pillShape = RoundedCornerShape(16.dp)

  Column(modifier = modifier.fillMaxWidth()) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(1.dp)
        .background(topDividerColor)
    )

    Row(
      modifier = Modifier
        .fillMaxWidth()
        .background(backgroundColor)
        .padding(horizontal = 12.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Icon(
        imageVector = ImageVector.vectorResource(R.drawable.collie_symbol_globe_24),
        contentDescription = null,
        modifier = Modifier.size(16.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant
      )

      Text(
        text = route,
        modifier = Modifier.weight(1f),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )

      Surface(
        shape = pillShape,
        color = SignalTheme.colors.colorSurface5,
        modifier = Modifier
          .clip(pillShape)
          .defaultMinSize(minHeight = 48.dp)
          .clickable(role = Role.Button, onClick = onOptions)
      ) {
        Box(
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
          contentAlignment = Alignment.Center
        ) {
          Text(
            text = stringResource(R.string.InlineTranslation__options),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface
          )
        }
      }
    }

    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(1.dp)
        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    )
  }
}
