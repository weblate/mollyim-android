package im.molly.unifiedpush

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import im.molly.unifiedpush.enrollment.RelayDisclosure
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues
import org.unifiedpush.android.connector.LinkActivityHelper
import org.unifiedpush.android.connector.UnifiedPush
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [35])
class UnifiedPushDefaultDistributorLinkActivityTest {
  @Test
  fun `temporarily unready handoff waits and launches the picker once`() {
    UnifiedPushLifecycle.resetForTests(initiallyReady = false)
    mockkObject(RelayDisclosure)
    mockkConstructor(LinkActivityHelper::class)
    try {
      every { RelayDisclosure.matchesRefreshLocked(any()) } returns true
      every { anyConstructed<LinkActivityHelper>().startLinkActivityForResult() } returns true
      val setup = UnifiedPushDefaultDistributorLinkActivity.Setup(mockk())
      val context = ApplicationProvider.getApplicationContext<Application>()
      val intent = UnifiedPushDefaultDistributorLinkActivity.Contract().createIntent(context, setup)
      val controller = Robolectric.buildActivity(UnifiedPushDefaultDistributorLinkActivity::class.java, intent)
      controller.get().setTheme(R.style.Theme_Molly_Material3_Light)
      controller.setup()
      try {
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(controller.get().isFinishing)
        verify(exactly = 0) { anyConstructed<LinkActivityHelper>().startLinkActivityForResult() }

        UnifiedPushLifecycle.resetForTests()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        verify(exactly = 1) { anyConstructed<LinkActivityHelper>().startLinkActivityForResult() }
      } finally {
        controller.pause().stop().destroy()
      }
    } finally {
      unmockkConstructor(LinkActivityHelper::class)
      unmockkObject(RelayDisclosure)
    }
  }

  @Test
  fun `activity recreation retains the connector request until the picker returns`() {
    UnifiedPushLifecycle.resetForTests()
    mockkObject(RelayDisclosure)
    mockkConstructor(LinkActivityHelper::class)
    try {
      every { RelayDisclosure.matchesRefreshLocked(any()) } returns true
      every { anyConstructed<LinkActivityHelper>().startLinkActivityForResult() } returns true
      val setup = UnifiedPushDefaultDistributorLinkActivity.Setup(mockk())
      val context = ApplicationProvider.getApplicationContext<Application>()
      val intent = UnifiedPushDefaultDistributorLinkActivity.Contract().createIntent(context, setup)
      val controller = Robolectric.buildActivity(UnifiedPushDefaultDistributorLinkActivity::class.java, intent)
      controller.get().setTheme(R.style.Theme_Molly_Material3_Light)
      controller.setup()
      try {
        val original = ViewModelProvider(controller.get())[UnifiedPushDefaultDistributorLinkActivity.LinkSession::class.java]
        val helper = checkNotNull(original.helper)
        controller.recreate()

        val restored = ViewModelProvider(controller.get())[UnifiedPushDefaultDistributorLinkActivity.LinkSession::class.java]
        assertSame(helper, restored.helper)
        verify(exactly = 1) { anyConstructed<LinkActivityHelper>().startLinkActivityForResult() }
      } finally {
        controller.pause().stop().destroy()
      }
    } finally {
      unmockkConstructor(LinkActivityHelper::class)
      unmockkObject(RelayDisclosure)
    }
  }

  @Test
  fun `connector 3 3 6 helper finishes false when zero link distributors exist`() {
    UnifiedPushLifecycle.resetForTests()
    mockkObject(RelayDisclosure)
    mockkStatic(UnifiedPush::class)
    try {
      every { RelayDisclosure.matchesRefreshLocked(any()) } returns true
      val setup = UnifiedPushDefaultDistributorLinkActivity.Setup(mockk())
      val context = ApplicationProvider.getApplicationContext<Application>()
      val intent = UnifiedPushDefaultDistributorLinkActivity.Contract().createIntent(context, setup)
      val controller = Robolectric.buildActivity(UnifiedPushDefaultDistributorLinkActivity::class.java, intent)
      controller.get().setTheme(R.style.Theme_Molly_Material3_Light)
      controller.setup()
      try {
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.get().isFinishing)
        val parsed = UnifiedPushDefaultDistributorLinkActivity.Contract()
          .parseResult(shadowOf(controller.get()).resultCode, shadowOf(controller.get()).resultIntent)
        assertEquals(UnifiedPushDefaultDistributorLinkActivity.LinkResult(setup.id, false), parsed)
        verify(exactly = 0) { UnifiedPush.saveDistributor(any(), any()) }
      } finally {
        controller.pause().stop().destroy()
      }
    } finally {
      unmockkStatic(UnifiedPush::class)
      unmockkObject(RelayDisclosure)
    }
  }

  @Test
  fun `connector 3 3 6 helper preserves random request code across recreation and saves distributor`() {
    UnifiedPushLifecycle.resetForTests()
    mockkObject(RelayDisclosure, SignalStore)
    mockkStatic(UnifiedPush::class)
    val values = mockk<UnifiedPushValues>(relaxed = true)
    try {
      every { RelayDisclosure.matchesRefreshLocked(any()) } returns true
      every { SignalStore.unifiedpush } returns values
      every { UnifiedPush.saveDistributor(any(), any()) } just runs
      val context = ApplicationProvider.getApplicationContext<Application>()
      addLinkResolver(context, "android")
      val setup = UnifiedPushDefaultDistributorLinkActivity.Setup(mockk())
      val intent = UnifiedPushDefaultDistributorLinkActivity.Contract().createIntent(context, setup)
      val controller = Robolectric.buildActivity(UnifiedPushDefaultDistributorLinkActivity::class.java, intent)
      controller.get().setTheme(R.style.Theme_Molly_Material3_Light)
      controller.setup()
      try {
        shadowOf(Looper.getMainLooper()).idle()
        val started = checkNotNull(shadowOf(controller.get()).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_VIEW, started.intent.action)
        assertEquals(Uri.parse("unifiedpush://link"), started.intent.data)

        controller.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        val resultIntent = Intent().putExtra(
          "pi",
          PendingIntent.getBroadcast(context, 0, Intent("fixture"), PendingIntent.FLAG_IMMUTABLE),
        )
        shadowOf(controller.get()).receiveResult(started.intent, Activity.RESULT_OK, resultIntent)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(controller.get().isFinishing)
        val parsed = UnifiedPushDefaultDistributorLinkActivity.Contract()
          .parseResult(shadowOf(controller.get()).resultCode, shadowOf(controller.get()).resultIntent)
        assertEquals(UnifiedPushDefaultDistributorLinkActivity.LinkResult(setup.id, true), parsed)
        verify(exactly = 1) { UnifiedPush.saveDistributor(any(), context.packageName) }
        verify(exactly = 1) { values.registrationRetryScheduled = false }
      } finally {
        controller.pause().stop().destroy()
      }
    } finally {
      unmockkStatic(UnifiedPush::class)
      unmockkObject(RelayDisclosure, SignalStore)
    }
  }

  @Test
  fun `connector 3 3 6 helper finishes false without saving when user cancels picker`() {
    UnifiedPushLifecycle.resetForTests()
    mockkObject(RelayDisclosure)
    mockkStatic(UnifiedPush::class)
    try {
      every { RelayDisclosure.matchesRefreshLocked(any()) } returns true
      val context = ApplicationProvider.getApplicationContext<Application>()
      addLinkResolver(context, context.packageName)
      val setup = UnifiedPushDefaultDistributorLinkActivity.Setup(mockk())
      val intent = UnifiedPushDefaultDistributorLinkActivity.Contract().createIntent(context, setup)
      val controller = Robolectric.buildActivity(UnifiedPushDefaultDistributorLinkActivity::class.java, intent)
      controller.get().setTheme(R.style.Theme_Molly_Material3_Light)
      controller.setup()
      try {
        shadowOf(Looper.getMainLooper()).idle()
        val started = checkNotNull(shadowOf(controller.get()).nextStartedActivityForResult)
        shadowOf(controller.get()).receiveResult(started.intent, Activity.RESULT_CANCELED, null)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(controller.get().isFinishing)
        val parsed = UnifiedPushDefaultDistributorLinkActivity.Contract()
          .parseResult(shadowOf(controller.get()).resultCode, shadowOf(controller.get()).resultIntent)
        assertEquals(UnifiedPushDefaultDistributorLinkActivity.LinkResult(setup.id, false), parsed)
        verify(exactly = 0) { UnifiedPush.saveDistributor(any(), any()) }
      } finally {
        controller.pause().stop().destroy()
      }
    } finally {
      unmockkStatic(UnifiedPush::class)
      unmockkObject(RelayDisclosure)
    }
  }

  private fun addLinkResolver(context: Application, packageName: String) {
    val info = ResolveInfo().apply {
      activityInfo = ActivityInfo().apply {
        this.packageName = packageName
        name = "LinkActivity"
        exported = true
      }
    }
    shadowOf(context.packageManager).addResolveInfoForIntent(
      Intent(Intent.ACTION_VIEW, Uri.parse("unifiedpush://link")),
      info,
    )
  }
}
