package org.thoughtcrime.securesms.branding

import android.app.Application
import android.graphics.BitmapFactory
import android.util.TypedValue
import androidx.appcompat.content.res.AppCompatResources
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.R
import org.signal.core.ui.R as CoreUiR

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28, 35])
class CollieBrandingAssetsTest {

  private val context: Application = ApplicationProvider.getApplicationContext()

  @Test
  fun startingThemesUseCollieLauncherIcons() {
    val lightIcon = resolveSplashIcon(R.style.Theme_Molly_Starting_Light)
    val darkIcon = resolveSplashIcon(R.style.Theme_Molly_Starting_Dark)

    assertEquals(R.drawable.ic_launcher_foreground, lightIcon)
    assertEquals(R.drawable.ic_launcher_monochrome, darkIcon)
  }

  @Test
  fun unusedMollyAnimatedSplashDrawablesAreRemoved() {
    assertEquals(0, context.resources.getIdentifier("ic_splash_animated", "drawable", context.packageName))
    assertEquals(0, context.resources.getIdentifier("ic_splash_animated_dark", "drawable", context.packageName))
  }

  @Test
  fun logoRoundFilledInflatesCleanly() {
    val drawable = AppCompatResources.getDrawable(context, R.drawable.logo_round_filled)
    assertNotNull("Expected Collie logo_round_filled vector drawable to inflate", drawable)
    assertTrue("Expected positive intrinsic width", drawable!!.intrinsicWidth > 0)
    assertTrue("Expected positive intrinsic height", drawable.intrinsicHeight > 0)
  }

  @Test
  fun qrCodeLogoDecodesAsBitmap() {
    val bitmap = BitmapFactory.decodeResource(context.resources, CoreUiR.drawable.qrcode_logo)
    assertNotNull("Expected Collie qrcode_logo bitmap to decode", bitmap)
    assertTrue("Expected positive bitmap width", bitmap.width > 0)
    assertTrue("Expected positive bitmap height", bitmap.height > 0)
  }

  private fun resolveSplashIcon(themeResId: Int): Int {
    val theme = context.resources.newTheme()
    theme.applyStyle(themeResId, true)
    val outValue = TypedValue()
    assertTrue(
      "Expected windowSplashScreenAnimatedIcon to be defined on theme",
      theme.resolveAttribute(androidx.core.splashscreen.R.attr.windowSplashScreenAnimatedIcon, outValue, true)
    )
    return outValue.resourceId
  }
}
