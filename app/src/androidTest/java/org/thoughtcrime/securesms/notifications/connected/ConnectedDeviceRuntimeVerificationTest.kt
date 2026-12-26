/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.app.Notification
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.database.model.InMemoryMessageRecord
import org.thoughtcrime.securesms.keyvalue.AndroidAutoValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import org.thoughtcrime.securesms.notifications.v2.MessageNotification
import org.thoughtcrime.securesms.notifications.v2.NotificationConversation
import org.thoughtcrime.securesms.recipients.Recipient

/**
 * On-device API 35 runtime verification for Android Auto and connected-device notification privacy:
 * - Missing/stub Gearhead host fails closed to UNAVAILABLE without GMS or crashes.
 * - Clean-room reduced notifications strip MessagingStyle, RemoteInput, shortcuts, and previews,
 *   and set FLAG_LOCAL_ONLY when watch bridging suppression applies.
 * - Account-bound disclosure consent and NotificationActionGuard reject stale/cross-account/revoked grants.
 */
@RunWith(AndroidJUnit4::class)
class ConnectedDeviceRuntimeVerificationTest {

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = InstrumentationRegistry.getInstrumentation().targetContext
    CarProjectionDetector.setStateOverrideForTesting(null)
    NotificationActionGuard.resetForTesting()
  }

  @After
  fun tearDown() {
    CarProjectionDetector.setStateOverrideForTesting(null)
    NotificationActionGuard.resetForTesting()
  }

  @Test
  fun missingOrStubGearheadHostReturnsUnavailableWithoutCrashing() {
    val state = CarProjectionDetector.queryState(context)
    // On emulators with only gearhead-stub or pure FOSS devices without Android Auto,
    // no androidx.car.app.connection provider is registered so queryState returns UNAVAILABLE.
    assertTrue(
      "Expected UNAVAILABLE or DISCONNECTED on local API 35 emulator, got $state",
      state == ProjectionState.UNAVAILABLE || state == ProjectionState.DISCONNECTED
    )
  }

  @Test
  fun reducedNotificationStripsSensitiveMetadataAndSetsLocalOnlyForWatches() {
    val recipient = Recipient.UNKNOWN
    val conv = NotificationConversation(
      recipient = recipient,
      thread = ConversationId.forConversation(101L),
      notificationItems = listOf(
        MessageNotification(
          threadRecipient = recipient,
          record = InMemoryMessageRecord.ForceConversationBubble(recipient, 101L)
        )
      )
    )
    val decision = ConversationExposureDecision(
      threadId = 101L,
      visibility = VisibleFields.NONE,
      localOnly = true,
      allowMarkAsRead = false,
      allowReply = false,
      eligibleItemIds = emptyList(),
      excludedItemIds = setOf(1L),
      requireCompleteReplyOffer = false,
      suppressCompletely = false,
      policyApplied = true
    )

    val notification = ConnectedDeviceNotificationBridge.buildReducedConversationNotification(
      context = context,
      conversation = conv,
      decision = decision,
      shouldAlert = false
    )

    assertTrue("Expected FLAG_LOCAL_ONLY for Wear OS / watch bridge suppression", (notification.flags and Notification.FLAG_LOCAL_ONLY) != 0)
    assertNull("Reduced notification must not attach actions/RemoteInput", notification.actions)
    assertNull("Reduced notification must not attach shortcutId", notification.shortcutId)
    assertNull("Reduced notification must not attach MessagingStyle extras", notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES))
    assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
  }

  @Test
  fun accountBoundConsentAndActionGuardEnforceIdentityAndRevocation() {
    assertTrue(SignalStore.isInitialized)
    val store = SignalStore.androidAuto
    val originalMode = store.connectedMode
    try {
      store.setAccountDisclosureConsent(true, "aci-account-a")
      assertTrue(store.hasAccountDisclosureConsentFor("aci-account-a"))
      assertFalse(store.hasAccountDisclosureConsentFor("aci-account-b"))
      assertFalse(store.hasAccountDisclosureConsentFor(null))

      val convId = ConversationId.forConversation(55L)
      val rev = AndroidAutoValues.policyRevision
      val token = NotificationActionGuard.issueSingleConversationGrant(
        kind = NotificationActionKind.MARK_READ,
        conversationId = convId,
        eligibleMessageIds = listOf(10L, 11L),
        policyRevision = rev,
        accountIdentity = "aci-account-a"
      )
      assertNotNull(token)

      val allowDecision = ConversationExposureDecision(
        threadId = 55L,
        visibility = VisibleFields.NAME_AND_MESSAGE,
        localOnly = false,
        allowMarkAsRead = true,
        allowReply = true,
        eligibleItemIds = listOf(10L, 11L, 12L),
        excludedItemIds = emptySet(),
        requireCompleteReplyOffer = false,
        suppressCompletely = false,
        policyApplied = true
      )

      // Cross-account execution must be rejected.
      assertEquals(
        ActionExecutionDecision.Reject(ActionRejectionReason.ACCOUNT_REVOKED),
        NotificationActionGuard.validateWithoutConsuming(
          token = token,
          kind = NotificationActionKind.MARK_READ,
          conversationId = convId,
          passphraseLocked = false,
          screenLocked = false,
          currentDecision = allowDecision,
          currentPolicyRevision = rev,
          currentAccountIdentity = "aci-account-b"
        )
      )

      // Revocation immediately invalidates the grant.
      NotificationActionGuard.markAccountRevoked()
      assertEquals(
        ActionExecutionDecision.Reject(ActionRejectionReason.ACCOUNT_REVOKED),
        NotificationActionGuard.validateAndConsume(
          token = token,
          kind = NotificationActionKind.MARK_READ,
          conversationId = convId,
          passphraseLocked = false,
          screenLocked = false,
          currentDecision = allowDecision,
          currentPolicyRevision = AndroidAutoValues.policyRevision,
          currentAccountIdentity = "aci-account-a"
        )
      )
    } finally {
      store.clearAccountDisclosureConsent()
      store.connectedMode = originalMode
    }
  }
}
