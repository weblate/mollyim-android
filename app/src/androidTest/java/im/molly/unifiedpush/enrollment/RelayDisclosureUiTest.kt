package im.molly.unifiedpush.enrollment

import com.fasterxml.jackson.databind.ObjectMapper
import android.content.BroadcastReceiver
import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.navigation.fragment.NavHostFragment
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.openActionBarOverflowOrOptionsMenu
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import im.molly.unifiedpush.components.settings.app.notifications.MollySocketQrScannerActivity
import im.molly.unifiedpush.components.settings.app.notifications.MollySocketQrScanRepository
import im.molly.unifiedpush.components.settings.app.notifications.QrScanResult
import im.molly.unifiedpush.components.settings.app.notifications.RelayDisclosureDialogs
import im.molly.unifiedpush.components.settings.app.notifications.UnifiedPushSettingsFragment
import im.molly.unifiedpush.control.ControlState
import im.molly.unifiedpush.control.ReceiverControlState
import im.molly.unifiedpush.control.Target
import im.molly.unifiedpush.model.MollySocket
import im.molly.unifiedpush.model.MollySocketDevice
import im.molly.unifiedpush.receiver.EncryptedPush
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues.PairingEndpointBinding
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.testing.actions.scrollToDescendant
import java.io.File

/** Real settings routes with synthetic account data only; `ep_screenshot` optionally saves each changed screen. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class RelayDisclosureUiTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)
  @get:Rule val animations = DisableAnimationsRule()
  @get:Rule val compose = createEmptyComposeRule()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context: Context = instrumentation.targetContext
  private val values get() = SignalStore.unifiedpush
  private val screenshotPrefix = InstrumentationRegistry.getArguments().getString("ep_screenshot")
  private lateinit var export: File
  private lateinit var exportedBytes: ByteArray
  private lateinit var controlBefore: ControlState
  private var previousControlState: ControlState? = null
  private var previousPendingReceiverState: String? = null
  private var replayBefore: String? = null
  private var previousVapid: String? = null
  private var previousEndpoint: String? = null
  private var previousP256dh: String? = null
  private var previousAuth: String? = null
  private var previousInstance: String? = null
  private var previousPairingBinding: org.thoughtcrime.securesms.keyvalue.UnifiedPushValues.PairingEndpointBinding? = null
  private var previousDevice: MollySocketDevice? = null
  private var previousEnabled = false
  private var previousAirGapped = false
  private var previousSocketUrl: String? = null
  private var previousDeliveryMethod = org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod.UNIFIEDPUSH
  private var previousReceiverState: String? = null
  private val device = MollySocketDevice(2, "SYNTHETIC-NOT-A-SIGNAL-CREDENTIAL")

  @Before
  fun seedManualEnrollment() {
    previousReceiverState = values.v4ReceiverState
    previousPendingReceiverState = values.v4PendingReceiverState
    previousControlState = values.controlStateRead.stateOrNull
    replayBefore = values.replayState
    previousVapid = values.vapidPublicKey
    previousEndpoint = values.endpoint
    previousP256dh = values.endpointP256dh
    previousAuth = values.endpointAuth
    previousInstance = values.endpointInstance
    previousPairingBinding = values.pairingEndpointBinding
    previousDevice = values.device
    previousEnabled = values.enabled
    previousAirGapped = values.airGapped
    previousSocketUrl = values.mollySocketUrl
    previousDeliveryMethod = SignalStore.settings.preferredNotificationMethod
    values.v4ReceiverState = null
    values.v4PendingReceiverState = null
    values.enabled = true
    values.airGapped = true
    SignalStore.settings.preferredNotificationMethod =
      org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod.UNIFIEDPUSH
    values.mollySocketUrl = null
    values.vapidPublicKey = "v".repeat(87)
    values.device = device
    values.setEndpointRegistration(
      "https://push.example.invalid/synthetic-endpoint",
      "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
      "BTBZMqHH6r4Tts7J_aSIgg",
      "default",
    )
    values.mutateControl { ControlState() }
    values.replayState = EncryptedPush.ReplayState(System.currentTimeMillis() / 1000, emptyList()).serialize()
    createPairingEnrollment()
    exportedBytes = "legacy enrollment fixture".toByteArray()
    export = File(context.getExternalFilesDir(null), EnrollmentExporter.FILE_NAME).apply { writeBytes(exportedBytes) }
    controlBefore = values.controlState
    assertNotNull("Synthetic registration must be ready for disclosure tests", RelayDisclosure.capture(context))
  }

  @After
  fun removeSyntheticExport() {
    EnrollmentExporter.removeFiles(context)
    values.setEndpointRegistration(previousEndpoint, previousP256dh, previousAuth, previousInstance)
    previousPairingBinding?.let { values.setPairingEndpointRegistration(previousEndpoint, previousP256dh, previousAuth, it) }
    values.vapidPublicKey = previousVapid
    values.device = previousDevice
    values.enabled = previousEnabled
    values.airGapped = previousAirGapped
    values.mollySocketUrl = previousSocketUrl
    values.mutateControl { previousControlState ?: ControlState() }
    values.replayState = replayBefore
    values.v4PendingReceiverState = previousPendingReceiverState
    values.v4ReceiverState = previousReceiverState
    SignalStore.settings.preferredNotificationMethod = previousDeliveryMethod
  }

  @Test
  fun addReceiverConsentShowsFourRowsAndExactDeviceWording() {
    val previousDeviceId = SignalStore.account.deviceId
    SignalStore.account.deviceId = 3
    try {
      withSettings { scenario ->
        val offer = ObjectMapper().readTree(
          fixture("colliesocket-pairing-v1/fixtures/sealed-vectors.json"),
        )[0]["offer"].deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().put("intent", "add_receiver")
          .put("expires_at", System.currentTimeMillis() / 1000 + 600)
        val url = "https://push.example.test/pairing/v1/submit"
        val wrapper = """{"collie_pairing_transport":1,"submit_url":"$url","bridge_device_id":2,"offer":$offer}"""
        scenario.onActivity { activity ->
          val host = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
          (host.childFragmentManager.primaryNavigationFragment as UnifiedPushSettingsFragment).showPairingConsentFixtureForTest(wrapper)
        }
        val expectedTitle = "Add this device to “Collie Lab”?"
        val expectedMessage = "Push server: https://push.example.test\nDistributor: Test distributor\nSend to https://push.example.test\n\nUse this code on a device linked to the same Signal account as CollieSocket. It sets up notifications for this device."
        onView(withText(expectedTitle)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withId(android.R.id.message)).inRoot(isDialog()).check(matches(withText(expectedMessage)))
        onView(withText(android.R.string.cancel)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(R.string.PairingV1__add_receiver_consent_confirm)).inRoot(isDialog()).check(matches(isDisplayed()))
        screenshot("08-add-receiver-consent")
        onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click())
      }
    } finally {
      SignalStore.account.deviceId = previousDeviceId
    }
  }

  @Test
  fun receiverCodePointingToThisDeviceExplainsHowToRecover() {
    val previousDeviceId = SignalStore.account.deviceId
    SignalStore.account.deviceId = 2
    try {
      withSettings {
        val offer = ObjectMapper().readTree(fixture("colliesocket-pairing-v1/fixtures/sealed-vectors.json"))[0]["offer"]
          .deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
          .put("intent", "add_receiver")
          .put("expires_at", System.currentTimeMillis() / 1000 + 600)
        val wrapper = """{"collie_pairing_transport":2,"bridge_device_id":2,"signal_bridge_submit":true,"offer":$offer}"""
        returnQrResult(wrapper) { clickSetting(R.string.PairingV1__notification_relay) }
        onView(withText(R.string.PairingV1__bridge_is_this_device)).inRoot(isDialog()).check(matches(isDisplayed()))
        screenshot("receiver-qr-wrong-device")
        onView(withText(android.R.string.ok)).inRoot(isDialog()).perform(click())
      }
    } finally {
      SignalStore.account.deviceId = previousDeviceId
    }
  }

  @Test
  fun signalAddReceiverConsentSaysTheRequestGoesThroughSignal() {
    val previousDeviceId = SignalStore.account.deviceId
    SignalStore.account.deviceId = 3
    try {
      withSettings { scenario ->
        val offer = ObjectMapper().readTree(
          fixture("colliesocket-pairing-v1/fixtures/sealed-vectors.json"),
        )[0]["offer"].deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().put("intent", "add_receiver")
          .put("expires_at", System.currentTimeMillis() / 1000 + 600)
        val wrapper = """{"collie_pairing_transport":2,"bridge_device_id":2,"signal_bridge_submit":true,"offer":$offer}"""
        scenario.onActivity { activity ->
          val host = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment
          (host.childFragmentManager.primaryNavigationFragment as UnifiedPushSettingsFragment).showPairingConsentFixtureForTest(wrapper)
        }
        val expectedMessage = "Push server: https://push.example.test\nDistributor: Test distributor\nSent encrypted through Signal\n\nUse this code on a device linked to the same Signal account as CollieSocket. It sets up notifications for this device."
        onView(withText("Add this device to “Collie Lab”?")).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withId(android.R.id.message)).inRoot(isDialog()).check(matches(withText(expectedMessage)))
        onView(withText(R.string.PairingV1__add_receiver_consent_confirm)).inRoot(isDialog()).check(matches(isDisplayed()))
        screenshot("10-signal-add-receiver-consent")
        onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click())
      }
    } finally {
      SignalStore.account.deviceId = previousDeviceId
    }
  }

  @Test
  fun signalBridgeScanSaysTheRequestGoesThroughSignal() = withFixtureDistributor {
    withSettings {
      val offer = ObjectMapper().readTree(fixture("colliesocket-pairing-v1/fixtures/sealed-vectors.json"))[0]["offer"]
        .deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
        .put("intent", "pair_bridge")
        .put("expires_at", System.currentTimeMillis() / 1000 + 600)
        .put("provider_origin", "https://push.example.invalid")
      val wrapper = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"q-_9Zz0aB1cD2eF3gH4iJw==","offer":$offer}"""
      returnQrResult(wrapper) { clickSetting(R.string.PairingV1__notification_relay) }
      onView(withText("Replace push setup with “Collie Lab”?")).check(matches(isDisplayed()))
      onView(withId(android.R.id.message))
        .check(matches(withText(containsString("\nSent encrypted through Signal\n"))))
        .check(matches(withText(not(containsString("Send to")))))
        .check(matches(withText(not(containsString("q-_9Zz0aB1cD2eF3gH4iJw")))))
      screenshot("11-signal-bridge-consent")
      cancelDialog()
      assertAuthorizationUnchanged()
    }
  }

  @Test
  fun signalBridgeScanWithSubmitUrlDisclosesTheFallbackOrigin() = withFixtureDistributor {
    withSettings {
      val offer = ObjectMapper().readTree(fixture("colliesocket-pairing-v1/fixtures/sealed-vectors.json"))[0]["offer"]
        .deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
        .put("intent", "pair_bridge")
        .put("expires_at", System.currentTimeMillis() / 1000 + 600)
        .put("provider_origin", "https://push.example.invalid")
      val wrapper = """{"collie_pairing_transport":2,"signal_provisioning_uuid":"q-_9Zz0aB1cD2eF3gH4iJw==",""" +
        """"submit_url":"https://relay.example.invalid:9443/pairing/v1/submit?token=secret","offer":$offer}"""
      returnQrResult(wrapper) { clickSetting(R.string.PairingV1__notification_relay) }
      onView(withText("Replace push setup with “Collie Lab”?")).check(matches(isDisplayed()))
      onView(withId(android.R.id.message))
        .check(matches(withText(containsString("\nSent encrypted through Signal, or to https://relay.example.invalid:9443 if Signal fails\n"))))
        .check(matches(withText(not(containsString("/pairing/v1/submit")))))
        .check(matches(withText(not(containsString("token=secret")))))
        .check(matches(withText(not(containsString("q-_9Zz0aB1cD2eF3gH4iJw")))))
      screenshot("12-signal-bridge-fallback-consent")
      cancelDialog()
      assertAuthorizationUnchanged()
    }
  }

  @Test
  fun confirmedV4ReceiverAppearsInLinkedRelaySettings() {
    val fixture = ObjectMapper().readTree(
      fixture("colliesocket-encrypted-push-v4/fixtures/receiver.json"),
    )
    val sub = fixture["subscription"]
    val previousDeviceId = SignalStore.account.deviceId
    val distributor = instrumentation.context.packageName
    val previousDistributor = im.molly.unifiedpush.UnifiedPushConnectorTestStore.readPrimaryDistributor(context)
    SignalStore.account.deviceId = 3
    val instance = sub["instance"].asText()
    val endpoint = sub["endpoint"].asText()
    try {
      check(distributor in org.unifiedpush.android.connector.UnifiedPush.getDistributors(context))
      im.molly.unifiedpush.UnifiedPushConnectorTestStore.setPrimaryDistributor(
        context,
        im.molly.unifiedpush.UnifiedPushConnectorTestStore.SavedDistributor(distributor, ack = true),
      )
      values.v4ReceiverState = ReceiverControlState(
        receiverId = fixture["receiver_id"].asText(), importId = fixture["request_id"].asText(),
        accountId = SignalStore.account.aci.toString(), bridgeDeviceId = 2, instance = instance,
        hostLabel = "Collie Lab", controlKey = fixture["control_key"].asText(), epoch = 1,
        target = Target(endpoint, sub["p256dh"].asText(), sub["auth"].asText()), confirmed = true,
      ).serialize()
      values.setPairingEndpointRegistration(
        endpoint, sub["p256dh"].asText(), sub["auth"].asText(),
        org.thoughtcrime.securesms.keyvalue.UnifiedPushValues.PairingEndpointBinding(
          instance = instance, distributorId = distributor, vapidPublicKey = values.vapidPublicKey.orEmpty(),
          providerOrigin = "https://push.example.test", endpointOrigin = checkNotNull(PairingV1.canonicalOrigin(endpoint)),
          sessionId = fixture["request_id"].asText(), expiresAt = System.currentTimeMillis() / 1000 + 600,
          accountId = SignalStore.account.aci.toString(), deviceId = SignalStore.account.deviceId,
          hostLabel = "Collie Lab", importId = fixture["request_id"].asText(),
        ),
      )
      withSettings {
        onView(withText(R.string.UnifiedPushSettingsFragment__status)).check(matches(isDisplayed()))
        onView(withText(R.string.PairingV1__status_connected)).check(matches(isDisplayed()))
        onView(withText(R.string.PairingV1__notification_relay)).check(matches(isDisplayed()))
        onView(withText("Collie Lab · https://push.example.test")).check(matches(isDisplayed()))
        onView(withText(R.string.UnifiedPushSettingsFragment__distributor_app)).check(matches(isDisplayed()))
        onView(withText(R.string.UnifiedPushSettingsFragment__test_push)).check(matches(isDisplayed()))
          .check(matches(isEnabled()))
        onView(withText(R.string.PairingV1__waiting_confirmation)).check(doesNotExist())
        screenshot("09-v4-linked-settings")
      }
    } finally {
      values.v4ReceiverState = null
      SignalStore.account.deviceId = previousDeviceId
      im.molly.unifiedpush.UnifiedPushConnectorTestStore.setPrimaryDistributor(context, previousDistributor)
    }
  }

  @Test
  fun knownAndManualRelayDialogsCanBeCancelled() = withSettings { scenario ->
    screenshot("01-settings")
    val relayOrigin = "https://relay.example.invalid:9443/"
    val relayUrl = "${relayOrigin}notifications"
    var confirmed = 0
    scenario.onActivity { activity ->
      RelayDisclosureDialogs.showRelay(activity, MollySocket.WebServer("v".repeat(87), relayUrl)) { confirmed++ }
    }
    onView(withId(android.R.id.message)).inRoot(isDialog()).check(matches(withText(containsString(relayOrigin))))
    onView(withId(android.R.id.message)).inRoot(isDialog()).check(matches(withText(not(containsString(relayUrl)))))
    assertTrustVisible()
    screenshot("02-web-relay-trust")
    cancelDialog()
    assertEquals(0, confirmed)

    scenario.onActivity { activity ->
      RelayDisclosureDialogs.showRelay(activity, MollySocket.AirGapped("v".repeat(87))) { confirmed++ }
    }
    onView(withId(android.R.id.message)).inRoot(isDialog()).check(matches(withText(containsString(context.getString(R.string.RelayDisclosureDialog__manual_destination)))))
    onView(withId(android.R.id.message)).inRoot(isDialog()).check(matches(withText(not(containsString(relayOrigin)))))
    assertTrustVisible()
    screenshot("03-manual-relay-trust")
    cancelDialog()
    assertEquals(0, confirmed)
    assertAuthorizationUnchanged()
  }

  @Test
  fun firstTimeDeliveryUsesTheScannerAndShowsFreshPairingConsent() {
    SignalStore.settings.preferredNotificationMethod = NotificationDeliveryMethod.WEBSOCKET
    values.airGapped = false
    values.mutateControl { ControlState() }
    val fresh = values.controlState
    withFixtureDistributor {
      withSettings(AppSettingsActivity.pushNotifications(context), openRelay = false) {
        val delivery = context.getString(R.string.NotificationsSettingsFragment__delivery_service)
        compose.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText(delivery))
        compose.onNodeWithText(delivery).performClick()
        compose.onNodeWithText(context.getString(R.string.NotificationDeliveryMethod__unifiedpush), useUnmergedTree = true)
          .performClick()
        compose.waitForIdle()
        instrumentation.waitForIdleSync()

        onView(withText(R.string.NotificationsSettingsFragment__qr_setup_title)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withId(android.R.id.message)).check(matches(withText(containsString("unencrypted wake-ups"))))
        screenshot("first-time-entry")
        returnQrResult(wrappedBridgeOffer()) {
          onView(withText(R.string.AddLinkDeviceFragment__scan_qr_code)).perform(click())
        }
        onView(withText("Pair with “Collie Lab”?")).check(matches(isDisplayed()))
        onView(withId(android.R.id.message))
          .check(matches(withText(containsString("Send to https://relay.example.invalid:9443"))))
          .check(matches(withText(not(containsString("/pairing/v1/submit")))))
        onView(withText(R.string.PairingV1__consent_confirm)).check(matches(isDisplayed()))
        onView(withText(R.string.PairingV1__replace_setup_confirm)).check(doesNotExist())
        screenshot("fresh-pairing")
        cancelDialog()
        assertFourRows()
        onView(withText(R.string.UnifiedPushSettingsFragment__test_push)).check(matches(not(isEnabled())))
        screenshot("four-rows")
        assertEquals(fresh, values.controlState)
        assertEquals(NotificationDeliveryMethod.WEBSOCKET, SignalStore.settings.preferredNotificationMethod)
      }
    }
  }

  @Test
  fun priorPendingSetupShowsReplacementConsentWithoutChangingSavedData() = withFixtureDistributor {
    withSettings {
      assertFourRows()
      returnQrResult(wrappedBridgeOffer()) { clickSetting(R.string.PairingV1__notification_relay) }
      onView(withText("Replace push setup with “Collie Lab”?")).check(matches(isDisplayed()))
      onView(withText(R.string.PairingV1__replace_setup_confirm)).check(matches(isDisplayed()))
      onView(withText(R.string.PairingV1__consent_confirm)).check(doesNotExist())
      cancelDialog()
      assertAuthorizationUnchanged()
    }
  }

  @Test
  fun confirmedSetupShowsReplacementConsentAndOperationalActions() = withFixtureDistributor {
    val offer = wrappedBridgeOffer()
    val confirmed = seedConfirmedRelay(offer)
    withSettings {
      assertFourRows()
      onView(withText(R.string.PairingV1__status_connected)).check(matches(isDisplayed()))
      onView(withText(R.string.UnifiedPushSettingsFragment__test_push)).check(matches(isEnabled()))
      screenshot("four-rows-connected")
      returnQrResult(offer) { clickSetting(R.string.PairingV1__notification_relay) }
      onView(withText("Replace push setup with “Collie Lab”?")).check(matches(isDisplayed()))
      onView(withText(R.string.PairingV1__replace_setup_confirm)).check(matches(isDisplayed()))
      screenshot("replace-pairing")
      cancelDialog()
      openActionBarOverflowOrOptionsMenu(context)
      onView(withText(R.string.PairingV1__advanced)).perform(click())
      onView(withText(R.string.PairingV1__copy_account)).check(matches(isDisplayed()))
      onView(withText(R.string.UnifiedPushSettingsFragment__remove_relay_access_title)).check(matches(isDisplayed()))
      onView(withText("Export enrollment file")).check(doesNotExist())
      onView(withText("Pending enrollment exports")).check(doesNotExist())
      screenshot("advanced")
      onView(withText(R.string.UnifiedPushSettingsFragment__remove_relay_access_title)).perform(click())
      onView(withText(R.string.UnifiedPushSettingsFragment__remove_relay_access_primary_message)).check(matches(isDisplayed()))
      onView(withText(R.string.UnifiedPushSettingsFragment__remove_relay_access_primary_confirm)).check(matches(isDisplayed()))
      screenshot("remove-relay-access")
      onView(withText(android.R.string.cancel)).perform(click())
      assertEquals(device, values.device)
      assertEquals(confirmed, values.controlState)
      assertArrayEquals(exportedBytes, export.readBytes())
    }
  }

  private fun seedConfirmedRelay(wrapper: String): ControlState {
    val offer = PairingTransport.parse(wrapper, System.currentTimeMillis() / 1000).offer
    val account = checkNotNull(SignalStore.account.aci).toString()
    val instance = "pairing-v1-confirmed-fixture"
    val importId = "00000000-0000-4000-8000-000000000001"
    val key = EnrollmentFile.newControlKey()
    val target = Target(checkNotNull(values.endpoint), checkNotNull(values.endpointP256dh), checkNotNull(values.endpointAuth))
    val confirmed = ControlState(
      key = key,
      activeKeyId = ControlKeyId.derive(key, account, device.deviceId, instance),
      activeImportId = importId,
      activeImportSeq = 3,
      activeAccountId = account,
      activeDeviceId = device.deviceId,
      activeInstance = instance,
      activeEpoch = 2,
      highestEpoch = 2,
      importSequence = 3,
      serverTarget = target,
    )
    values.airGapped = false
    values.setPairingEndpointRegistration(
      target.endpoint, target.p256dh, target.auth,
      PairingEndpointBinding(
        instance, instrumentation.context.packageName, offer.vapidPublicKey, offer.providerOrigin,
        checkNotNull(PairingV1.canonicalOrigin(target.endpoint)), "00000000-0000-4000-8000-000000000002",
        offer.expiresAt, account, SignalStore.account.deviceId, offer.hostLabel, importId,
      ),
    )
    values.mutateControl { confirmed }
    return confirmed
  }

  @Test
  fun legacyQrStillOpensRelayConsent() = withSettings {
    onView(withText(R.string.PairingV1__configured_manually)).check(matches(isDisplayed()))
    onView(withText(R.string.UnifiedPushSettingsFragment__test_push_legacy_manual)).check(matches(isDisplayed()))
    onView(withText(R.string.UnifiedPushSettingsFragment__test_push_unavailable)).check(doesNotExist())
    val vapid = "v".repeat(87)
    val qr = "mollysocket://link?type=airgapped&vapid=$vapid"
    val result = MollySocketQrScanRepository.lookupQrLink(qr).blockingGet() as QrScanResult.Success
    returnQrResult(result.data) {
      clickSetting(R.string.PairingV1__notification_relay)
    }
    onView(withText(R.string.RelayDisclosureDialog__select_title)).check(matches(isDisplayed()))
    assertTrustVisible()
    cancelDialog()
    assertAuthorizationUnchanged()
  }

  @Test
  fun manualLegacyLinkStillOpensRelayConsent() = withSettings {
    val vapid = "v".repeat(87)
    val link = "mollysocket://link?type=airgapped&vapid=$vapid"
    clickSetting(R.string.PairingV1__notification_relay)
    compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__enter_link)).performClick()
    val field = compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__manual_link_hint))
    field.performTextInput("not a MollySocket link")
    compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__submit_link)).performClick()
    compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__invalid_manual_link)).assertExists()
    field.performTextReplacement("  $link  ")
    compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__submit_link)).performClick()
    onView(withText(R.string.RelayDisclosureDialog__select_title)).inRoot(isDialog()).check(matches(isDisplayed()))
    onView(withId(android.R.id.message)).inRoot(isDialog())
      .check(matches(withText(containsString(context.getString(R.string.RelayDisclosureDialog__trust_message)))))
    onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click())
    assertAuthorizationUnchanged()
  }

  @Test
  fun manualPasteOfferShowsErrorsAndOpensConsent() = withFixtureDistributor {
    val screenSecurity = SignalStore.settings.isScreenSecurityEnabled
    SignalStore.settings.isScreenSecurityEnabled = false
    try {
      withSettings {
        clickSetting(R.string.PairingV1__notification_relay)
        compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__enter_link)).performClick()
        val field = compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__manual_link_hint))
        field.assertExists()
        compose.waitForIdle()
        screenshot("paste-dialog")

        field.performTextReplacement("{\"collie_pairing_transport\":2")
        compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__submit_link)).performClick()
        val invalidText = context.getString(R.string.MollySocketQrScan__invalid_manual_link)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(invalidText, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(invalidText, useUnmergedTree = true).assertExists()
        compose.waitForIdle()
        screenshot("paste-invalid")

        val expired = wrappedBridgeOffer(expiresAt = System.currentTimeMillis() / 1000 - 60)
        field.performTextReplacement(expired)
        compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__submit_link)).performClick()
        val expiredText = context.getString(R.string.MollySocketQrScan__expired_manual_offer)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(expiredText, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(expiredText, useUnmergedTree = true).assertExists()
        compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__submit_link)).assertIsDisplayed()
        compose.waitForIdle()
        screenshot("paste-expired")

        val valid = wrappedBridgeOffer()
        field.performTextReplacement("  $valid  ")
        compose.onNodeWithText(context.getString(R.string.MollySocketQrScan__submit_link)).performClick()
        onView(withText(R.string.PairingV1__replace_setup_confirm)).inRoot(isDialog()).check(matches(isDisplayed()))
        instrumentation.waitForIdleSync()
        screenshot("paste-consent")
        onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click())
        assertAuthorizationUnchanged()
      }
    } finally {
      SignalStore.settings.isScreenSecurityEnabled = screenSecurity
    }
  }

  private fun assertFourRows() {
    for (title in listOf(
      R.string.UnifiedPushSettingsFragment__status,
      R.string.PairingV1__notification_relay,
      R.string.UnifiedPushSettingsFragment__distributor_app,
      R.string.UnifiedPushSettingsFragment__test_push,
    )) {
      onView(withText(title)).check(matches(isDisplayed()))
    }
    onView(withText("Export enrollment file")).check(doesNotExist())
    onView(withText("Server parameters")).check(doesNotExist())
  }

  private fun wrappedBridgeOffer(expiresAt: Long = System.currentTimeMillis() / 1000 + 600): String {
    val offer = ObjectMapper().readTree(fixture("colliesocket-pairing-v1/fixtures/sealed-vectors.json"))[0]["offer"]
      .deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
      .put("intent", "pair_bridge")
      .put("expires_at", expiresAt)
      .put("provider_origin", "https://push.example.invalid")
    return """{"collie_pairing_transport":1,"submit_url":"https://relay.example.invalid:9443/pairing/v1/submit","offer":$offer}"""
  }

  /** Substitute camera output at the activity boundary and let the real launcher parse the result. */
  private fun returnQrResult(data: String, launch: () -> Unit) {
    val result = Intent().putExtra(MollySocketQrScannerActivity.Contract.EXTRA_DATA, data)
    val monitor = instrumentation.addMonitor(
      MollySocketQrScannerActivity::class.java.name,
      Instrumentation.ActivityResult(Activity.RESULT_OK, result),
      true,
    )
    try {
      launch()
      instrumentation.waitForIdleSync()
      assertEquals(1, monitor.hits)
    } finally {
      instrumentation.removeMonitor(monitor)
    }
  }

  private fun withFixtureDistributor(block: () -> Unit) {
    val distributor = instrumentation.context.packageName
    val previousDistributor = im.molly.unifiedpush.UnifiedPushConnectorTestStore.readPrimaryDistributor(context)
    check(distributor in org.unifiedpush.android.connector.UnifiedPush.getDistributors(context))
    im.molly.unifiedpush.UnifiedPushConnectorTestStore.setPrimaryDistributor(
      context,
      im.molly.unifiedpush.UnifiedPushConnectorTestStore.SavedDistributor(distributor, ack = true),
    )
    try {
      block()
    } finally {
      im.molly.unifiedpush.UnifiedPushConnectorTestStore.setPrimaryDistributor(context, previousDistributor)
    }
  }

  private fun withSettings(
    intent: Intent = AppSettingsActivity.notifications(context),
    openRelay: Boolean = true,
    block: (ActivityScenario<AppSettingsActivity>) -> Unit,
  ) {
    val secureBefore = SignalStore.settings.isScreenSecurityEnabled
    SignalStore.settings.isScreenSecurityEnabled = false
    try {
      ActivityScenario.launch<AppSettingsActivity>(intent).use { scenario ->
        var windowWasSecure = false
        scenario.onActivity { activity ->
          windowWasSecure = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
          activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
          if (openRelay) {
            (activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment)
              .navController.navigate(R.id.notificationUnifiedPushFragment)
          }
        }
        try {
          instrumentation.waitForIdleSync()
          block(scenario)
        } finally {
          SignalStore.settings.isScreenSecurityEnabled = secureBefore
          scenario.onActivity { activity ->
            if (secureBefore || windowWasSecure) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
          }
        }
      }
    } finally {
      SignalStore.settings.isScreenSecurityEnabled = secureBefore
    }
  }

  private fun clickSetting(title: Int) {
    scrollToDescendant(R.id.recycler, withText(title))
    onView(withText(title)).perform(click())
  }

  private fun assertTrustVisible() {
    onView(withId(android.R.id.message)).inRoot(isDialog()).check(matches(withText(containsString(context.getString(R.string.RelayDisclosureDialog__trust_message)))))
    onView(withText(android.R.string.cancel)).inRoot(isDialog()).check(matches(isDisplayed()))
  }

  private fun cancelDialog() {
    onView(withText(android.R.string.cancel)).inRoot(isDialog()).perform(click())
  }

  private fun assertAuthorizationUnchanged() {
    assertEquals(device, values.device)
    assertEquals(controlBefore, values.controlState)
    assertArrayEquals(exportedBytes, export.readBytes())
  }

  private fun screenshot(suffix: String) {
    val prefix = screenshotPrefix ?: return
    val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
    val name = "$prefix-$suffix.png"
    val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/collie-relay-disclosure/"
    val resolver = context.contentResolver
    try {
      resolver.delete(
        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
        "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
        arrayOf(name, relativePath),
      )
      val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
      }))
      try {
        checkNotNull(resolver.openOutputStream(uri)).use {
          check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
      } catch (failure: Exception) {
        resolver.delete(uri, null, null)
        throw failure
      }
    } finally {
      bitmap.recycle()
    }
  }

  private fun fixture(path: String): ByteArray = instrumentation.context.assets.open(path).use { it.readBytes() }
}

/** Makes the synthetic distributor discoverable only from the instrumentation APK. */
class RelayDisclosureFixtureDistributor : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) = Unit
}
