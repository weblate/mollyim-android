/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import im.molly.unifiedpush.UnifiedPushConnectorTestStore
import im.molly.unifiedpush.control.ReceiverControlState
import im.molly.unifiedpush.control.Target
import im.molly.unifiedpush.receiver.EncryptedPush
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferActivity
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferMessage
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOffers
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.components.settings.app.AppSettingsNavigationActivity
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationIds
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** A made-up computer offers a backup to the running app through its real push receiver. */
class BackupOfferDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)
  @get:Rule val compose = createEmptyComposeRule()

  private val context: Context get() = harness.context
  private lateinit var phone: OfferTestPhone

  @Before
  fun setUp() {
    assumeTrue(BuildConfig.TRAILBLAZER_BETA)
    phone = OfferTestPhone(context)
  }

  @After
  fun tearDown() {
    BackupOffers.clock = BackupOffers.systemClock
    BackupOffers.cancelAll()
    SignalStore.collieBarkup.offersAllowed = true
    shell("cmd uimode night no")
  }

  @Test
  fun requestIsShownAndNeedsTheNumber() {
    val offer = phone.offer(tunnel = "https://push.example.org")
    val id = phone.receive(offer)
    val notification = checkNotNull(phone.notification()) { "No notification for the offer" }
    assertEquals(context.getString(R.string.BarkupOffer__title), notification.extras.getString(Notification.EXTRA_TITLE))
    assertEquals(context.getString(R.string.BarkupOffer__notification_text), notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    assertNull("The notification must not have a button", notification.actions)
    shell("cmd statusbar expand-notifications")
    capture("notification")
    shell("cmd statusbar collapse")

    val number = BackupOfferMessage.confirmationCode(offer)
    val wrong = ((number.toInt() + 1) % 1_000_000).toString().padStart(6, '0')
    onRequest(id) {
      compose.onNodeWithText("https://192.168.1.20:18083").assertIsDisplayed()
      compose.onNodeWithText(context.getString(R.string.BarkupOffer__tunnel, "https://push.example.org")).assertIsDisplayed()
      compose.onNodeWithText(number).assertDoesNotExist()
      capture("request-light")
      button(R.string.BarkupOffer__connect).assertIsNotEnabled()
      compose.onNodeWithText(context.getString(R.string.BarkupOffer__number)).performTextInput(wrong)
      button(R.string.BarkupOffer__connect).assertIsEnabled().performClick()
      await(context.resources.getQuantityString(R.plurals.BarkupOffer__wrong_number, 2, 2))
      capture("wrong-number")
      button(R.string.BarkupOffer__not_now).performClick()
    }
    assertNull("Not now must remove the notification", phone.notification())
    assertFalse(BackupOffers.gate.isWaiting(id))
  }

  @Test
  fun requestInTheDarkAndExpired() {
    shell("cmd uimode night yes")
    val id = phone.receive(phone.offer())
    shell("cmd statusbar expand-notifications")
    capture("notification-dark")
    shell("cmd statusbar collapse")
    onRequest(id) {
      await(context.getString(R.string.BarkupOffer__number))
      capture("request-dark")
      BackupOffers.clock = { BackupOffers.systemClock() + 601 }
      compose.onNodeWithText(context.getString(R.string.BarkupOffer__number)).performTextInput("123456")
      button(R.string.BarkupOffer__connect).performClick()
      await(context.getString(R.string.BarkupOffer__expired))
      capture("expired")
    }
    assertNull(phone.notification())
  }

  @Test
  fun switchInTheBarkupSheetTurnsRequestsOff() {
    val waiting = phone.receive(phone.offer())
    BackupOffers.showBarkupNext()
    ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.backups(context)).use { scenario ->
      scenario.onActivity { it.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
      val label = context.getString(R.string.BarkupOffer__allow)
      await(label)
      val switch = compose.onNode(isToggleable() and hasText(label)).performScrollTo().assertIsOn()
      switch.performClick().assertIsOff()
      capture("switch-off")
      assertFalse("Turning requests off must drop the waiting one", BackupOffers.gate.isWaiting(waiting))
      assertNull(phone.notification())

      val dropped = phone.send(phone.offer())
      Thread.sleep(2_000)
      assertFalse(BackupOffers.gate.isWaiting(dropped))
      assertNull(phone.notification())

      switch.performClick().assertIsOn()
      phone.receive(phone.offer())
      assertFalse("A dropped request must leave no trace", checkNotNull(SignalStore.unifiedpush.seenBackupOffers).contains(dropped))
    }
  }

  private fun button(text: Int) = compose.onNodeWithText(context.getString(text)).performScrollTo()

  private fun onRequest(id: String, block: () -> Unit) {
    ActivityScenario.launch<BackupOfferActivity>(BackupOfferActivity.createIntent(context, id)).use { scenario ->
      scenario.onActivity { it.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
      await(context.getString(R.string.BarkupOffer__warning))
      block()
    }
  }

  private fun await(text: String) {
    compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
  }

  private fun capture(name: String) {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    automation.waitForIdle(500, 5_000)
    val image = checkNotNull(automation.takeScreenshot())
    try {
      val folder = File(checkNotNull(context.getExternalFilesDir(null)), "backup-offer").apply { mkdirs() }
      File(folder, "$name.png").outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally {
      image.recycle()
    }
  }

  private fun shell(command: String) {
    InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { pipe ->
      android.os.ParcelFileDescriptor.AutoCloseInputStream(pipe).use { it.readBytes() }
    }
  }
}

/** Gives the running app a confirmed, made-up v4 receiver, and sends encrypted messages to its real push receiver. */
internal class OfferTestPhone(private val context: Context) {
  private val mapper = ObjectMapper()
  private val token = "made-up-connector-token"
  val instance = "backup-offer-test"
  private val keys = UnifiedPushConnectorTestStore.registerSyntheticInstance(context, instance, token)
  val receiver = ReceiverControlState(
    receiverId = UUID.randomUUID().toString(),
    importId = UUID.randomUUID().toString(),
    accountId = SignalStore.account.requireAci().toString(),
    bridgeDeviceId = 2,
    instance = instance,
    hostLabel = "Test computer",
    controlKey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() }),
    epoch = 1,
    target = Target("https://push.example.invalid/phone", keys.pubKey, keys.auth),
    confirmed = true
  )

  init {
    InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
    val values = SignalStore.unifiedpush
    SignalStore.settings.preferredNotificationMethod = SettingsValues.NotificationDeliveryMethod.UNIFIEDPUSH
    values.setEndpointRegistration(receiver.target.endpoint, keys.pubKey, keys.auth, instance)
    values.replayState = EncryptedPush.ReplayState(0, emptyList()).serialize()
    values.v4ReceiverState = receiver.serialize()
  }

  /** Barkup's line with a fresh expiry. The certificate and token are the contract's made-up ones. */
  fun offer(tunnel: String? = null): String {
    val line = InstrumentationRegistry.getInstrumentation().context.assets.open("colliesocket-backup-offer-v1/fixtures/offer.json").use(mapper::readTree) as ObjectNode
    line.put("url", "https://192.168.1.20:18083").putArray("routes").add("https://192.168.1.20:18083")
    line.put("expires_at", Instant.ofEpochSecond(System.currentTimeMillis() / 1000 + 600).toString())
    tunnel?.let { line.put("tunnel", it) }
    return mapper.writeValueAsString(line)
  }

  /** Sends [offer] as CollieSocket does, and waits until the app has taken it. Returns its offer ID. */
  fun receive(offer: String): String {
    val id = send(offer)
    val deadline = System.currentTimeMillis() + 15_000
    while (!(BackupOffers.gate.isWaiting(id) && notification() != null)) {
      check(System.currentTimeMillis() < deadline) { "The app did not take the offer" }
      Thread.sleep(100)
    }
    return id
  }

  fun send(offer: String): String {
    val id = UUID.randomUUID().toString()
    val message = mapper.createObjectNode().put("protocol", "backup-offer/v1").put("offer_id", id).put("receiver_id", receiver.receiverId)
      .put("instance", instance).put("subscription_epoch", receiver.epoch).put("import_id", receiver.importId)
      .put("issued_at", System.currentTimeMillis() / 1000)
      .put("expires_at", Instant.parse(mapper.readTree(offer)["expires_at"].asText()).epochSecond)
      .put("offer", offer)
    deliver(encrypt(mapper.writeValueAsString(message)))
    return id
  }

  /** Hands an encrypted push body to the app the way a push distributor does. */
  fun deliver(body: ByteArray) {
    context.sendBroadcast(
      Intent("org.unifiedpush.android.connector.MESSAGE").setPackage(context.packageName)
        .putExtra("token", token).putExtra("id", UUID.randomUUID().toString()).putExtra("bytesMessage", body)
    )
  }

  fun notification(): Notification? {
    return context.getSystemService(NotificationManager::class.java).activeNotifications.firstOrNull { it.id == NotificationIds.BACKUP_OFFER }?.notification
  }

  private fun encrypt(json: String): ByteArray {
    val decoder = Base64.getUrlDecoder()
    val builder = Class.forName("com.google.crypto.tink.apps.fixed_webpush.WebPushHybridEncrypt\$Builder").getConstructor().newInstance()
    builder.javaClass.getMethod("withAuthSecret", ByteArray::class.java).invoke(builder, decoder.decode(keys.auth))
    builder.javaClass.getMethod("withRecipientPublicKey", ByteArray::class.java).invoke(builder, decoder.decode(keys.pubKey))
    val encrypter = builder.javaClass.getMethod("build").invoke(builder)
    return encrypter.javaClass.getMethod("encrypt", ByteArray::class.java, ByteArray::class.java)
      .invoke(encrypter, json.padEnd(EncryptedPush.MAX_INPUT_BYTES, ' ').toByteArray(), null) as ByteArray
  }
}
