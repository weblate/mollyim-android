/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.core.ui.compose.theme

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.util.TypedValue
import android.view.ContextThemeWrapper
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.annotation.VisibleForTesting
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions
import org.signal.core.ui.util.ThemeUtil
import com.google.android.material.R as MaterialR

/** A device-local Appearance selection for an opaque, user-picked Material color seed. */
object CustomThemeColor {

  /** Option ID for the inline Custom swatch in the palette picker when no custom seed is active. */
  const val CUSTOM_ID = "custom"

  /** Default seed used to preview the inline Custom swatch when no custom color is active. */
  @ColorInt
  const val DEFAULT_PREVIEW_COLOR: Int = 0xFF7B4D88.toInt()

  private const val PREFIX = "custom:"
  private const val THEME_COLOR_CACHE_SIZE = 32
  private val rgbPattern = Regex("[0-9a-fA-F]{6}")

  private data class ThemeColorCacheKey(
    @ColorInt val seed: Int,
    val dark: Boolean,
    @AttrRes val attr: Int,
    val contrast: Float
  )

  private data class SchemeCacheKey(@ColorInt val seed: Int, val dark: Boolean, val contrast: Float)

  private class ColorCache<K, V> : LinkedHashMap<K, V>(THEME_COLOR_CACHE_SIZE, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
      return size > THEME_COLOR_CACHE_SIZE
    }
  }

  private val themeColorCache = ColorCache<ThemeColorCacheKey, Int>()
  private val schemeCache = ColorCache<SchemeCacheKey, ColorScheme>()

  @VisibleForTesting
  fun clearThemeColorCache() {
    synchronized(themeColorCache) {
      themeColorCache.clear()
    }
    synchronized(schemeCache) {
      schemeCache.clear()
    }
  }

  @JvmStatic
  fun selection(@ColorInt color: Int): String = PREFIX + hex(color)

  @JvmStatic
  @ColorInt
  fun fromSelection(selection: String?): Int? {
    if (selection == null || !selection.startsWith(PREFIX)) return null
    return parseHex(selection.removePrefix(PREFIX))
  }

  @ColorInt
  fun parseHex(value: String): Int? {
    val rgb = value.trim().removePrefix("#")
    if (!rgbPattern.matches(rgb)) return null
    return rgb.toInt(16) or 0xFF000000.toInt()
  }

  fun hex(@ColorInt color: Int): String = (color and 0xFFFFFF).toString(16).padStart(6, '0')

  /**
   * Derives a Material 3 [ColorScheme] for previewing [seed] at [dark] brightness, optionally applying [pureBlack]
   * base surfaces in dark mode. Uses Material [DynamicColors] when available and falls back to a deterministic
   * seed-derived scheme on hosts without dynamic color support (such as JVM tests or previews).
   */
  fun previewScheme(
    context: Context,
    @ColorInt seed: Int,
    dark: Boolean,
    pureBlack: Boolean = false
  ): ColorScheme {
    val base = scheme(context, seed, dark) ?: fallbackPreviewScheme(seed, dark)
    return if (dark && pureBlack) base.withPureBlack() else base
  }

  /**
   * Resolves a Material color attribute from the personalized dynamic theme for [seed],
   * or null when dynamic color wrapping is unavailable or [attr] cannot be resolved.
   */
  @ColorInt
  fun resolveThemeColor(context: Context, @ColorInt seed: Int, dark: Boolean, @AttrRes attr: Int): Int? {
    val key = ThemeColorCacheKey(
      seed = seed,
      dark = dark,
      attr = attr,
      contrast = readSystemContrast(context)
    )
    synchronized(themeColorCache) {
      themeColorCache[key]?.let { return it }
    }

    val nightMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
    val currentConfig = context.resources?.configuration
    val configured = if (currentConfig != null && (currentConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) != nightMode) {
      val updated = Configuration(currentConfig).apply {
        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
      }
      context.createConfigurationContext(updated)
    } else {
      context
    }
    val base = ContextThemeWrapper(configured, if (dark) MaterialR.style.Theme_Material3_Dark else MaterialR.style.Theme_Material3_Light)
    val themed = DynamicColors.wrapContextIfAvailable(
      base,
      DynamicColorsOptions.Builder()
        .setThemeOverlay(MaterialR.style.ThemeOverlay_Material3_PersonalizedColors)
        .setContentBasedSource(seed)
        .build()
    )
    if (themed === base) return null
    val typedValue = TypedValue()
    if (!themed.theme.resolveAttribute(attr, typedValue, true)) return null
    val resolved = try {
      if (typedValue.resourceId != 0) {
        ContextCompat.getColor(themed, typedValue.resourceId)
      } else if (typedValue.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
        typedValue.data
      } else {
        return null
      }
    } catch (_: Resources.NotFoundException) {
      return null
    }
    val opaqueResult = resolved.takeIf { (resolved ushr 24) != 0 }
    if (opaqueResult != null) {
      synchronized(themeColorCache) {
        themeColorCache[key] = opaqueResult
      }
    }
    return opaqueResult
  }

  private fun readSystemContrast(context: Context): Float {
    if (Build.VERSION.SDK_INT < 34) {
      return 0f
    }
    val contrast = try {
      context.getSystemService(UiModeManager::class.java)?.contrast ?: 0f
    } catch (_: RuntimeException) {
      0f
    }
    return if (contrast == 0f) 0f else contrast
  }

  internal fun scheme(context: Context, @ColorInt seed: Int, dark: Boolean): ColorScheme? {
    if (!DynamicColors.isDynamicColorAvailable()) return null

    return cachedScheme(seed, dark, readSystemContrast(context)) { generateScheme(context, seed, dark) }
  }

  internal fun cachedScheme(@ColorInt seed: Int, dark: Boolean, contrast: Float, generate: () -> ColorScheme?): ColorScheme? {
    // Cache only successful Material schemes. Preview fallback and Pure Black are applied by the caller.
    val key = SchemeCacheKey(seed, dark, contrast)
    synchronized(schemeCache) { schemeCache[key] }?.let { return it }

    val generated = generate() ?: return null
    return synchronized(schemeCache) {
      schemeCache.getOrPut(key) { generated }
    }
  }

  private fun generateScheme(context: Context, @ColorInt seed: Int, dark: Boolean): ColorScheme? {
    val base = ContextThemeWrapper(context, if (dark) MaterialR.style.Theme_Material3_Dark else MaterialR.style.Theme_Material3_Light)
    val themed = DynamicColors.wrapContextIfAvailable(
      base,
      DynamicColorsOptions.Builder()
        .setThemeOverlay(MaterialR.style.ThemeOverlay_Material3_PersonalizedColors)
        .setContentBasedSource(seed)
        .build()
    )
    return if (themed === base) null else schemeFromTheme(themed, dark)
  }

  private fun fallbackPreviewScheme(@ColorInt seed: Int, dark: Boolean): ColorScheme {
    val opaqueSeed = seed or 0xFF000000.toInt()
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(opaqueSeed, hsl)
    val hue = hsl[0]
    val sat = hsl[1]
    val light = hsl[2]

    fun tone(h: Float, s: Float, l: Float): Color {
      val wrappedHue = ((h % 360f) + 360f) % 360f
      return Color(ColorUtils.HSLToColor(floatArrayOf(wrappedHue, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))))
    }

    val accentSat = if (sat < 0.08f) sat else sat.coerceIn(0.28f, 0.82f)
    val secondarySat = accentSat * 0.45f
    val tertiaryHue = (hue + 60f) % 360f
    val tertiarySat = accentSat * 0.65f
    val neutralSat = (sat * 0.14f).coerceAtMost(0.14f)
    val neutralVariantSat = (sat * 0.22f).coerceAtMost(0.22f)

    return if (dark) {
      val primary = tone(hue, accentSat, (0.72f + light * 0.12f).coerceIn(0.70f, 0.84f))
      darkColorScheme(
        primary = primary,
        onPrimary = tone(hue, accentSat, 0.16f),
        primaryContainer = tone(hue, accentSat, (0.26f + light * 0.08f).coerceIn(0.24f, 0.36f)),
        onPrimaryContainer = tone(hue, accentSat, 0.90f),
        inversePrimary = tone(hue, accentSat, 0.40f),
        secondary = tone(hue, secondarySat, 0.78f),
        onSecondary = tone(hue, secondarySat, 0.18f),
        secondaryContainer = tone(hue, secondarySat, 0.30f),
        onSecondaryContainer = tone(hue, secondarySat, 0.90f),
        tertiary = tone(tertiaryHue, tertiarySat, 0.78f),
        onTertiary = tone(tertiaryHue, tertiarySat, 0.18f),
        tertiaryContainer = tone(tertiaryHue, tertiarySat, 0.30f),
        onTertiaryContainer = tone(tertiaryHue, tertiarySat, 0.90f),
        background = tone(hue, neutralSat, 0.08f),
        onBackground = tone(hue, neutralSat, 0.90f),
        surface = tone(hue, neutralSat, 0.08f),
        onSurface = tone(hue, neutralSat, 0.90f),
        surfaceVariant = tone(hue, neutralVariantSat, 0.30f),
        onSurfaceVariant = tone(hue, neutralVariantSat, 0.78f),
        surfaceTint = primary,
        inverseSurface = tone(hue, neutralSat, 0.90f),
        inverseOnSurface = tone(hue, neutralSat, 0.20f),
        surfaceDim = tone(hue, neutralSat, 0.08f),
        surfaceBright = tone(hue, neutralSat, 0.24f),
        surfaceContainerLowest = tone(hue, neutralSat, 0.05f),
        surfaceContainerLow = tone(hue, neutralSat, 0.11f),
        surfaceContainer = tone(hue, neutralSat, 0.14f),
        surfaceContainerHigh = tone(hue, neutralSat, 0.18f),
        surfaceContainerHighest = tone(hue, neutralSat, 0.22f),
        outline = tone(hue, neutralVariantSat, 0.56f),
        outlineVariant = tone(hue, neutralVariantSat, 0.30f)
      )
    } else {
      val primary = tone(hue, accentSat, (0.32f + light * 0.14f).coerceIn(0.30f, 0.46f))
      lightColorScheme(
        primary = primary,
        onPrimary = Color.White,
        primaryContainer = tone(hue, accentSat * 0.85f, 0.88f),
        onPrimaryContainer = tone(hue, accentSat, 0.14f),
        inversePrimary = tone(hue, accentSat, 0.78f),
        secondary = tone(hue, secondarySat, 0.40f),
        onSecondary = Color.White,
        secondaryContainer = tone(hue, secondarySat, 0.88f),
        onSecondaryContainer = tone(hue, secondarySat, 0.14f),
        tertiary = tone(tertiaryHue, tertiarySat, 0.40f),
        onTertiary = Color.White,
        tertiaryContainer = tone(tertiaryHue, tertiarySat, 0.88f),
        onTertiaryContainer = tone(tertiaryHue, tertiarySat, 0.14f),
        background = tone(hue, neutralSat, 0.98f),
        onBackground = tone(hue, neutralSat, 0.11f),
        surface = tone(hue, neutralSat, 0.98f),
        onSurface = tone(hue, neutralSat, 0.11f),
        surfaceVariant = tone(hue, neutralVariantSat, 0.90f),
        onSurfaceVariant = tone(hue, neutralVariantSat, 0.30f),
        surfaceTint = primary,
        inverseSurface = tone(hue, neutralSat, 0.20f),
        inverseOnSurface = tone(hue, neutralSat, 0.95f),
        surfaceDim = tone(hue, neutralSat, 0.87f),
        surfaceBright = tone(hue, neutralSat, 0.98f),
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = tone(hue, neutralSat, 0.96f),
        surfaceContainer = tone(hue, neutralSat, 0.94f),
        surfaceContainerHigh = tone(hue, neutralSat, 0.92f),
        surfaceContainerHighest = tone(hue, neutralSat, 0.90f),
        outline = tone(hue, neutralVariantSat, 0.48f),
        outlineVariant = tone(hue, neutralVariantSat, 0.78f)
      )
    }
  }

  internal fun schemeFromTheme(context: Context, dark: Boolean): ColorScheme {
    fun resolve(attr: Int): Color = Color(ThemeUtil.getThemedColor(context, attr))

    return (if (dark) darkColorScheme() else lightColorScheme()).copy(
      primary = resolve(MaterialR.attr.colorPrimary),
      onPrimary = resolve(MaterialR.attr.colorOnPrimary),
      primaryContainer = resolve(MaterialR.attr.colorPrimaryContainer),
      onPrimaryContainer = resolve(MaterialR.attr.colorOnPrimaryContainer),
      inversePrimary = resolve(MaterialR.attr.colorPrimaryInverse),
      secondary = resolve(MaterialR.attr.colorSecondary),
      onSecondary = resolve(MaterialR.attr.colorOnSecondary),
      secondaryContainer = resolve(MaterialR.attr.colorSecondaryContainer),
      onSecondaryContainer = resolve(MaterialR.attr.colorOnSecondaryContainer),
      tertiary = resolve(MaterialR.attr.colorTertiary),
      onTertiary = resolve(MaterialR.attr.colorOnTertiary),
      tertiaryContainer = resolve(MaterialR.attr.colorTertiaryContainer),
      onTertiaryContainer = resolve(MaterialR.attr.colorOnTertiaryContainer),
      error = resolve(MaterialR.attr.colorError),
      onError = resolve(MaterialR.attr.colorOnError),
      errorContainer = resolve(MaterialR.attr.colorErrorContainer),
      onErrorContainer = resolve(MaterialR.attr.colorOnErrorContainer),
      background = resolve(android.R.attr.colorBackground),
      onBackground = resolve(MaterialR.attr.colorOnBackground),
      surface = resolve(MaterialR.attr.colorSurface),
      surfaceTint = resolve(MaterialR.attr.colorPrimary),
      onSurface = resolve(MaterialR.attr.colorOnSurface),
      surfaceVariant = resolve(MaterialR.attr.colorSurfaceVariant),
      onSurfaceVariant = resolve(MaterialR.attr.colorOnSurfaceVariant),
      inverseSurface = resolve(MaterialR.attr.colorSurfaceInverse),
      inverseOnSurface = resolve(MaterialR.attr.colorOnSurfaceInverse),
      surfaceDim = resolve(MaterialR.attr.colorSurfaceDim),
      surfaceBright = resolve(MaterialR.attr.colorSurfaceBright),
      surfaceContainerLowest = resolve(MaterialR.attr.colorSurfaceContainerLowest),
      surfaceContainerLow = resolve(MaterialR.attr.colorSurfaceContainerLow),
      surfaceContainer = resolve(MaterialR.attr.colorSurfaceContainer),
      surfaceContainerHigh = resolve(MaterialR.attr.colorSurfaceContainerHigh),
      surfaceContainerHighest = resolve(MaterialR.attr.colorSurfaceContainerHighest),
      outline = resolve(MaterialR.attr.colorOutline),
      outlineVariant = resolve(MaterialR.attr.colorOutlineVariant)
    )
  }
}
