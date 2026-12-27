/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.donate

import android.animation.ValueAnimator
import androidx.annotation.DrawableRes
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import org.signal.core.ui.R as CoreUiR
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R

@VisibleForTesting
object DonateScreenTestTags {
  const val PRIMARY = "donate-primary"
  const val ALTERNATE = "donate-alternate"
  fun amount(usd: Int) = "donate-amount-$usd"
}

private enum class DonateStep { CHOOSE, ASK, THANKS }

private val MAX_CONTENT_WIDTH = 480.dp

/**
 * @param onOpenLink opens a page in the browser and returns whether one opened.
 * @param onDonated the person says they donated, so nothing should ask again.
 */
@Composable
internal fun DonateScreen(
  progress: DonateProgress?,
  onOpenLink: (String) -> Boolean,
  onDonated: () -> Unit,
  onClose: () -> Unit
) {
  var step by rememberSaveable { mutableStateOf(DonateStep.CHOOSE) }
  var leftForBrowser by rememberSaveable { mutableStateOf(false) }

  LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
    if (leftForBrowser) {
      leftForBrowser = false
      step = DonateStep.ASK
    }
  }

  Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
    when (step) {
      DonateStep.CHOOSE -> ChooseDonation(
        progress = progress,
        onOpenLink = { leftForBrowser = onOpenLink(it) },
        onClose = onClose
      )
      DonateStep.ASK -> AfterDonation(
        title = stringResource(R.string.CollieDonate__did_you_donate),
        body = stringResource(R.string.CollieDonate__did_you_donate_body),
        showBone = false,
        onClose = onClose
      ) {
        WideButton(text = stringResource(R.string.CollieDonate__i_donated)) {
          onDonated()
          step = DonateStep.THANKS
        }
        TextButton(onClick = onClose, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
          Text(text = stringResource(R.string.CollieDonate__not_this_time))
        }
      }
      DonateStep.THANKS -> AfterDonation(
        title = stringResource(R.string.CollieDonate__thank_you),
        body = stringResource(R.string.CollieDonate__thank_you_body),
        showBone = true,
        onClose = onClose
      ) {
        WideButton(text = stringResource(R.string.CollieDonate__done), onClick = onClose)
      }
    }
  }
}

@Composable
private fun ChooseDonation(
  progress: DonateProgress?,
  onOpenLink: (String) -> Unit,
  onClose: () -> Unit
) {
  var frequency by rememberSaveable { mutableStateOf(DonateFrequency.MONTHLY) }
  var amount by rememberSaveable { mutableStateOf(DonateOptions.DEFAULT_AMOUNT_USD) }

  Box(modifier = Modifier.fillMaxSize()) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      modifier = Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .navigationBarsPadding()
    ) {
      Hero(progress = progress, onClose = onClose)

      Column(
        modifier = Modifier
          .widthIn(max = MAX_CONTENT_WIDTH)
          .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 24.dp)
      ) {
        Text(text = stringResource(R.string.CollieDonate__letter), style = MaterialTheme.typography.bodyLarge)
        Spacer(modifier = Modifier.height(16.dp))
        CoveredDays(amount = amount)
        Spacer(modifier = Modifier.height(16.dp))
        FrequencyPicker(selected = frequency, onSelect = { frequency = it })
        Spacer(modifier = Modifier.height(12.dp))
        AmountPicker(selected = amount, onSelect = { amount = it })
        Spacer(modifier = Modifier.height(16.dp))
        DonateButtons(frequency = frequency, amount = amount, onOpenLink = onOpenLink)
        Text(
          text = stringResource(if (frequency == DonateFrequency.MONTHLY) R.string.CollieDonate__stays_free_cancel_any_time else R.string.CollieDonate__stays_free),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          textAlign = TextAlign.Center,
          modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
        )
      }
    }

    // Keeps the status bar readable once the page scrolls under it.
    Spacer(modifier = Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).background(heroTopColor()))
  }
}

/** Where the hero's gradient starts, also used behind the status bar. Pure black keeps its chrome true black. */
@Composable
private fun heroTopColor(): Color {
  val colors = MaterialTheme.colorScheme
  return if (SignalTheme.isPureBlack) colors.background else lerp(colors.primaryContainer, colors.background, 0.8f)
}

@Composable
private fun Hero(progress: DonateProgress?, onClose: () -> Unit) {
  val colors = MaterialTheme.colorScheme
  val pureBlack = SignalTheme.isPureBlack
  val content = if (pureBlack) colors.onBackground else colors.onPrimaryContainer
  val brush = Brush.verticalGradient(listOf(heroTopColor(), if (pureBlack) colors.background else colors.primaryContainer))

  Box(modifier = Modifier.fillMaxWidth().background(heroTopColor()).statusBarsPadding().background(brush), contentAlignment = Alignment.TopCenter) {
    // The page curves up into the hero.
    Canvas(modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(28.dp)) {
      val page = Path().apply {
        moveTo(0f, size.height * 0.6f)
        quadraticTo(size.width / 2f, -size.height * 0.6f, size.width, size.height * 0.6f)
        lineTo(size.width, size.height)
        lineTo(0f, size.height)
        close()
      }
      drawPath(page, colors.background)
    }

    Column(modifier = Modifier.padding(bottom = 36.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 64.dp).padding(start = 4.dp, end = 16.dp)) {
        BackButton(tint = content, onClose = onClose)
        Text(
          text = stringResource(R.string.CollieDonate__title),
          style = MaterialTheme.typography.titleLarge,
          color = content,
          modifier = Modifier.padding(start = 4.dp).semantics { heading() }
        )
      }

      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        modifier = Modifier.align(Alignment.CenterHorizontally).widthIn(max = MAX_CONTENT_WIDTH).fillMaxWidth().padding(horizontal = 24.dp)
      ) {
        if (progress != null) {
          val locale = LocalConfiguration.current.locales[0]
          Column(modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            BasicText(
              text = String.format(locale, "%,d", progress.improvements),
              style = MaterialTheme.typography.displayLarge.copy(color = content, fontWeight = FontWeight.Light, letterSpacing = (-2).sp, lineHeight = 84.sp),
              maxLines = 1,
              autoSize = TextAutoSize.StepBased(minFontSize = 32.sp, maxFontSize = 84.sp)
            )
            Text(
              text = pluralStringResource(R.plurals.CollieDonate__improvements_since, progress.improvements, progress.sinceLabel(locale)),
              style = MaterialTheme.typography.titleMedium,
              color = content
            )
          }
        }
        // Account for the space above the digits so the artwork centers on the visible text.
        Dog(modifier = Modifier.padding(top = 8.dp).size(132.dp).perkUp())
      }
    }
  }
}

/** A single tilt and spring back, leaving the artwork at its original size and angle. */
@Composable
private fun Modifier.perkUp(): Modifier {
  if (!ValueAnimator.areAnimatorsEnabled()) return this

  val tilt = remember { Animatable(1f) }
  val sparkle = remember { Animatable(0f) }
  LaunchedEffect(Unit) {
    tilt.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 90f))
  }
  LaunchedEffect(Unit) {
    sparkle.animateTo(1f, tween(durationMillis = 850, easing = LinearEasing))
  }
  return drawWithContent {
    drawContent()
    val time = sparkle.value
    drawSparkle(time, 0.86f, 0.18f, 10.dp.toPx())
    drawSparkle(time - 0.16f, 0.98f, 0.28f, 5.dp.toPx())
    drawSparkle(time - 0.30f, 0.05f, 0.66f, 7.dp.toPx())
  }.graphicsLayer {
    rotationZ = 16f * tilt.value
    scaleX = 1f - 0.16f * tilt.value
    scaleY = scaleX
  }
}

private fun DrawScope.drawSparkle(time: Float, x: Float, y: Float, radius: Float) {
  if (time <= 0f || time >= 0.7f) return
  val progress = time / 0.7f
  val shine = 4f * progress * (1f - progress)
  val r = radius * shine
  val cx = size.width * x
  val cy = size.height * y - 10.dp.toPx() * progress
  val star = Path().apply {
    moveTo(cx, cy - r)
    quadraticTo(cx + r * 0.12f, cy - r * 0.12f, cx + r, cy)
    quadraticTo(cx + r * 0.12f, cy + r * 0.12f, cx, cy + r)
    quadraticTo(cx - r * 0.12f, cy + r * 0.12f, cx - r, cy)
    quadraticTo(cx - r * 0.12f, cy - r * 0.12f, cx, cy - r)
    close()
  }
  drawPath(star, Color(0xFFDC7814), alpha = shine, style = Stroke(1.5.dp.toPx()))
  drawPath(star, Color.White, alpha = shine)
}

/** Use the Stable store icon even when the launcher is branded for TrailBlazer. */
@Composable
private fun Dog(modifier: Modifier = Modifier) {
  Image(
    painter = painterResource(R.drawable.collie_donate_icon),
    contentDescription = null,
    modifier = modifier.clip(RoundedCornerShape(percent = 25))
  )
}

@Composable
private fun CoveredDays(amount: Int) {
  val locale = LocalConfiguration.current.locales[0]
  val money = DonateOptions.formatUsd(amount, locale)
  val wholeDays = amount / DonateOptions.TOOLS_USD_PER_DAY
  val text = if (wholeDays == 0) {
    stringResource(R.string.CollieDonate__covers_part_of_a_day, money)
  } else {
    pluralStringResource(R.plurals.CollieDonate__covers_days, wholeDays, money, wholeDays)
  }

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainer,
    shape = RoundedCornerShape(20.dp),
    border = if (SignalTheme.isPureBlack) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
    modifier = Modifier.fillMaxWidth()
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(16.dp)) {
      Text(text = text, style = MaterialTheme.typography.titleSmall)
      MonthOfDays(coveredDays = amount.toFloat() / DonateOptions.TOOLS_USD_PER_DAY)
      Text(
        text = stringResource(R.string.CollieDonate__monthly_cost, DonateOptions.formatUsd(DonateOptions.TOOLS_USD_PER_DAY * DonateOptions.DAYS_PER_MONTH, locale)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
    }
  }
}

/** A month as two rows of dots. The sentence above says the same thing, so screen readers skip it. */
@Composable
private fun MonthOfDays(coveredDays: Float) {
  val fill = MaterialTheme.colorScheme.primary
  val empty = MaterialTheme.colorScheme.background
  val line = MaterialTheme.colorScheme.outlineVariant
  val columns = DonateOptions.DAYS_PER_MONTH / 2
  val days = remember { Animatable(0f) }
  LaunchedEffect(coveredDays) {
    days.animateTo(coveredDays, tween(durationMillis = 450))
  }

  Canvas(modifier = Modifier.fillMaxWidth().aspectRatio(columns / 2f)) {
    val cell = size.width / columns
    val radius = cell * 0.36f
    repeat(DonateOptions.DAYS_PER_MONTH) { day ->
      val center = Offset(x = (day % columns + 0.5f) * cell, y = (day / columns + 0.5f) * cell)
      val covered = (days.value - day).coerceIn(0f, 1f)
      drawCircle(empty, radius, center)
      if (covered > 0f) {
        clipPath(Path().apply { addOval(Rect(center, radius)) }) {
          drawRect(fill, topLeft = Offset(center.x - radius, center.y - radius), size = Size(radius * 2 * covered, radius * 2))
        }
      }
      drawCircle(if (covered > 0f) fill else line, radius, center, style = Stroke(1.dp.toPx()))
    }
  }
}

@Composable
private fun FrequencyPicker(selected: DonateFrequency, onSelect: (DonateFrequency) -> Unit) {
  SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
    DonateFrequency.entries.forEachIndexed { index, frequency ->
      SegmentedButton(
        selected = selected == frequency,
        onClick = { onSelect(frequency) },
        shape = SegmentedButtonDefaults.itemShape(index = index, count = DonateFrequency.entries.size),
        modifier = Modifier.heightIn(min = 48.dp)
      ) {
        Text(text = stringResource(if (frequency == DonateFrequency.MONTHLY) R.string.CollieDonate__monthly else R.string.CollieDonate__once))
      }
    }
  }
}

@Composable
private fun AmountPicker(selected: Int, onSelect: (Int) -> Unit) {
  val locale = LocalConfiguration.current.locales[0]
  val colors = MaterialTheme.colorScheme
  Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().selectableGroup()) {
    DonateOptions.AMOUNTS_USD.forEach { amount ->
      val isSelected = amount == selected
      Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
          .weight(1f)
          .heightIn(min = 56.dp)
          .clip(RoundedCornerShape(16.dp))
          .background(if (isSelected) colors.onBackground else Color.Transparent)
          .then(if (isSelected) Modifier else Modifier.border(1.dp, colors.outlineVariant, RoundedCornerShape(16.dp)))
          .selectable(selected = isSelected, role = Role.RadioButton, onClick = { onSelect(amount) })
          .testTag(DonateScreenTestTags.amount(amount))
      ) {
        Text(
          text = DonateOptions.formatUsd(amount, locale),
          style = MaterialTheme.typography.titleMedium,
          color = if (isSelected) colors.background else colors.onBackground,
          maxLines = 1
        )
      }
    }
  }
}

@Composable
private fun DonateButtons(frequency: DonateFrequency, amount: Int, onOpenLink: (String) -> Unit) {
  val money = DonateOptions.formatUsd(amount, LocalConfiguration.current.locales[0])
  val githubUrl = DonateOptions.githubUrl(stringResource(R.string.CollieDonate__github_url), amount, frequency)
  val liberapayUrl = DonateOptions.liberapayUrl(stringResource(R.string.CollieDonate__liberapay_url), amount)
  val moneroUrl = stringResource(R.string.CollieDonate__monero_url)
  val monthly = frequency == DonateFrequency.MONTHLY

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    DonateButton(
      icon = R.drawable.collie_donate_github_24,
      title = stringResource(if (monthly) R.string.CollieDonate__give_monthly else R.string.CollieDonate__give_once, money),
      details = stringResource(R.string.CollieDonate__github_details),
      container = MaterialTheme.colorScheme.primary,
      content = MaterialTheme.colorScheme.onPrimary,
      onClick = { onOpenLink(githubUrl) },
      modifier = Modifier.testTag(DonateScreenTestTags.PRIMARY)
    )
    DonateButton(
      icon = if (monthly) R.drawable.collie_donate_liberapay_24 else R.drawable.collie_donate_monero_24,
      title = if (monthly) stringResource(R.string.CollieDonate__give_monthly, money) else stringResource(R.string.CollieDonate__send_monero),
      details = stringResource(if (monthly) R.string.CollieDonate__liberapay_details else R.string.CollieDonate__monero_details),
      container = MaterialTheme.colorScheme.secondary,
      content = MaterialTheme.colorScheme.onSecondary,
      onClick = { onOpenLink(if (monthly) liberapayUrl else moneroUrl) },
      modifier = Modifier.testTag(DonateScreenTestTags.ALTERNATE)
    )
  }
}

@Composable
private fun DonateButton(
  @DrawableRes icon: Int,
  title: String,
  details: String,
  container: Color,
  content: Color,
  onClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  Surface(onClick = onClick, color = container, contentColor = content, shape = RoundedCornerShape(22.dp), modifier = modifier.fillMaxWidth().semantics { role = Role.Button }) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(16.dp),
      modifier = Modifier.heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 10.dp)
    ) {
      Icon(painter = painterResource(icon), contentDescription = null, modifier = Modifier.size(28.dp))
      Column {
        Text(text = title, style = MaterialTheme.typography.titleMedium)
        Text(text = details, style = MaterialTheme.typography.bodyMedium)
      }
    }
  }
}

@Composable
private fun AfterDonation(
  title: String,
  body: String,
  showBone: Boolean,
  onClose: () -> Unit,
  buttons: @Composable ColumnScope.() -> Unit
) {
  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier
      .fillMaxSize()
      .safeDrawingPadding()
      .verticalScroll(rememberScrollState())
  ) {
    BackButton(tint = MaterialTheme.colorScheme.onBackground, onClose = onClose, modifier = Modifier.align(Alignment.Start).padding(start = 4.dp, top = 8.dp))
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      modifier = Modifier.widthIn(max = MAX_CONTENT_WIDTH).padding(24.dp)
    ) {
      Box {
        Dog(modifier = Modifier.padding(horizontal = 24.dp).size(200.dp))
        if (showBone) {
          val bounce = remember { Animatable(0f) }
          LaunchedEffect(Unit) {
            bounce.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = 150f))
          }
          Image(
            painter = painterResource(R.drawable.collie_donate_bone),
            contentDescription = null,
            modifier = Modifier.align(Alignment.BottomEnd).graphicsLayer {
              rotationZ = 18f - 32f * bounce.value
              scaleX = bounce.value
              scaleY = scaleX
              translationY = size.height * (1f - bounce.value)
            }
          )
        }
      }
      Text(
        text = title,
        style = MaterialTheme.typography.headlineMedium,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = 28.dp).semantics { heading() }
      )
      Text(
        text = body,
        style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = 12.dp, bottom = 32.dp)
      )
      buttons()
    }
  }
}

@Composable
private fun WideButton(text: String, onClick: () -> Unit) {
  Button(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
    Text(text = text, style = MaterialTheme.typography.titleMedium)
  }
}

@Composable
private fun BackButton(tint: Color, onClose: () -> Unit, modifier: Modifier = Modifier) {
  IconButton(onClick = onClose, modifier = modifier) {
    Icon(
      imageVector = SignalIcons.ArrowStart.imageVector,
      contentDescription = stringResource(CoreUiR.string.DefaultTopAppBar__navigate_up_content_description),
      tint = tint
    )
  }
}
