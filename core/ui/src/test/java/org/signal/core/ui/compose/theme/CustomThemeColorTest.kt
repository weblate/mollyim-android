/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.core.ui.compose.theme

import android.app.Application
import android.app.UiModeManager
import android.content.ContextWrapper
import android.content.res.Resources
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThan
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CustomThemeColorTest {

  private val context: Application
    get() = ApplicationProvider.getApplicationContext()

  @Before
  fun clearCache() {
    CustomThemeColor.clearThemeColorCache()
  }

  @Test
  fun `scheme retries after generation returns null and caches the success`() {
    val seed = CustomThemeColor.DEFAULT_PREVIEW_COLOR
    assertThat(CustomThemeColor.cachedScheme(seed, dark = false, contrast = 0f) { null }).isNull()

    val generated = lightColorScheme()
    assertSame(generated, CustomThemeColor.cachedScheme(seed, dark = false, contrast = 0f) { generated })
    assertSame(generated, CustomThemeColor.cachedScheme(seed, dark = false, contrast = 0f) { error("Expected cache hit") })
  }

  @Test
  fun `scheme retries after generation throws and caches the success`() {
    val seed = CustomThemeColor.DEFAULT_PREVIEW_COLOR
    val failure = IllegalStateException()
    val thrown = assertThrows(IllegalStateException::class.java) {
      CustomThemeColor.cachedScheme(seed, dark = false, contrast = 0f) { throw failure }
    }
    assertSame(failure, thrown)

    val generated = lightColorScheme()
    assertSame(generated, CustomThemeColor.cachedScheme(seed, dark = false, contrast = 0f) { generated })
    assertSame(generated, CustomThemeColor.cachedScheme(seed, dark = false, contrast = 0f) { error("Expected cache hit") })
  }

  @Test
  @Config(sdk = [35])
  fun `previewScheme reuses the generated scheme without wrapping the new host theme`() {
    val seed = CustomThemeColor.DEFAULT_PREVIEW_COLOR
    val first = checkNotNull(CustomThemeColor.scheme(ContextWrapper(context), seed, dark = false))
    val recreated = object : ContextWrapper(context) {
      override fun getTheme(): Resources.Theme = error("Cache hit must not build a new theme")
    }

    assertSame(first, CustomThemeColor.previewScheme(recreated, seed, dark = false))
  }

  @Test
  @Config(sdk = [35])
  fun `scheme separates seeds brightness and contrast and restores the original colors`() {
    val seed = CustomThemeColor.DEFAULT_PREVIEW_COLOR
    val manager = shadowOf(context.getSystemService(UiModeManager::class.java)!!)
    manager.setContrast(0f)
    val original = checkNotNull(CustomThemeColor.scheme(context, seed, dark = false))

    assertNotSame(original, CustomThemeColor.scheme(context, 0xFF00897B.toInt(), dark = false))
    assertNotSame(original, CustomThemeColor.scheme(context, seed, dark = true))
    manager.setContrast(1f)
    val highContrast = checkNotNull(CustomThemeColor.scheme(context, seed, dark = false))
    assertThat(highContrast.primary).isNotEqualTo(original.primary)
    manager.setContrast(0f)
    assertSame(original, CustomThemeColor.scheme(context, seed, dark = false))
  }

  @Test
  @Config(sdk = [35])
  fun `scheme evicts the least recently used of 32 entries`() {
    fun scheme(index: Int) = checkNotNull(CustomThemeColor.scheme(context, 0xFF008900.toInt() + index, dark = false))

    val first = scheme(0)
    val second = scheme(1)
    for (index in 2 until 32) scheme(index)
    assertSame(first, scheme(0))
    scheme(32)

    assertSame(first, scheme(0))
    val regenerated = scheme(1)
    assertNotSame(second, regenerated)
    assertThat(regenerated.primary).isEqualTo(second.primary)
    assertThat(regenerated.secondaryContainer).isEqualTo(second.secondaryContainer)
    assertThat(regenerated.tertiary).isEqualTo(second.tertiary)
    assertThat(regenerated.surface).isEqualTo(second.surface)
  }

  @Test
  @Config(sdk = [31])
  fun `scheme does not supply cached dynamic colors on an unsupported device`() {
    val seed = CustomThemeColor.DEFAULT_PREVIEW_COLOR
    ShadowBuild.setManufacturer("Google")
    val dynamic = checkNotNull(CustomThemeColor.scheme(context, seed, dark = false))

    ShadowBuild.setManufacturer("unsupported")
    ShadowBuild.setBrand("unsupported")
    assertThat(CustomThemeColor.scheme(context, seed, dark = false)).isNull()
    assertNotSame(dynamic, CustomThemeColor.previewScheme(context, seed, dark = false))
  }

  @Test
  fun `previewScheme derives distinct light and dark tonal schemes per seed`() {
    val tealLight = CustomThemeColor.previewScheme(context, 0xFF00897B.toInt(), dark = false)
    val tealDark = CustomThemeColor.previewScheme(context, 0xFF00897B.toInt(), dark = true)
    val crimsonLight = CustomThemeColor.previewScheme(context, 0xFFA63A5A.toInt(), dark = false)
    val crimsonDark = CustomThemeColor.previewScheme(context, 0xFFA63A5A.toInt(), dark = true)

    assertThat(tealLight.primary).isNotEqualTo(crimsonLight.primary)
    assertThat(tealDark.primary).isNotEqualTo(crimsonDark.primary)
    assertThat(tealLight.surface.luminance()).isGreaterThan(0.5f)
    assertThat(tealDark.surface.luminance()).isLessThan(0.3f)
    assertThat(crimsonLight.surface.luminance()).isGreaterThan(0.5f)
    assertThat(crimsonDark.surface.luminance()).isLessThan(0.3f)
  }

  @Test
  fun `previewScheme applies pure black only to dark base surfaces`() {
    val seed = CustomThemeColor.DEFAULT_PREVIEW_COLOR
    val darkBase = CustomThemeColor.previewScheme(context, seed, dark = true, pureBlack = false)
    val darkBlack = CustomThemeColor.previewScheme(context, seed, dark = true, pureBlack = true)
    val lightBase = CustomThemeColor.previewScheme(context, seed, dark = false, pureBlack = false)
    val lightBlack = CustomThemeColor.previewScheme(context, seed, dark = false, pureBlack = true)

    assertThat(darkBlack.surface).isEqualTo(Color.Black)
    assertThat(darkBlack.background).isEqualTo(Color.Black)
    assertThat(darkBlack.surfaceDim).isEqualTo(Color.Black)
    assertThat(darkBlack.surfaceContainerLowest).isEqualTo(Color.Black)
    assertThat(darkBlack.surfaceContainer).isEqualTo(darkBase.surfaceContainer)
    assertThat(darkBlack.primary).isEqualTo(darkBase.primary)
    assertThat(lightBlack.surface).isEqualTo(lightBase.surface)
    assertThat(lightBlack.background).isEqualTo(lightBase.background)
    assertThat(lightBlack.surfaceContainer).isEqualTo(lightBase.surfaceContainer)
    assertThat(lightBlack.primary).isEqualTo(lightBase.primary)
  }

  @Test
  fun `selection and hex helpers round trip valid seeds and reject invalid inputs`() {
    val seed = 0xFF7B4D88.toInt()
    assertThat(CustomThemeColor.hex(seed)).isEqualTo("7b4d88")
    assertThat(CustomThemeColor.selection(seed)).isEqualTo("custom:7b4d88")
    assertThat(CustomThemeColor.fromSelection("custom:7b4d88")).isEqualTo(seed)
    assertThat(CustomThemeColor.parseHex("#7B4D88")).isEqualTo(seed)
    assertThat(CustomThemeColor.parseHex(" #7B4D88 ")).isEqualTo(seed)
    assertThat(CustomThemeColor.parseHex("7b4d88")).isEqualTo(seed)
    assertThat(CustomThemeColor.parseHex("#12345")).isNull()
    assertThat(CustomThemeColor.fromSelection(CustomThemeColor.CUSTOM_ID)).isNull()
  }
}
