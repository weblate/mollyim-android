/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import im.molly.unifiedpush.control.ReceiverControlState
import im.molly.unifiedpush.control.Target
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.receiver.EncryptedPush.ReplayState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.ServiceId.ACI
import org.signal.storage.keyvalue.KeyValuePersistenceException
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.BackupRepository
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupClient
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupCredentials
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupHttpException
import org.thoughtcrime.securesms.backup.v2.barkup.barkupApi
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.message
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.number
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.offerId
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferViewModel.State
import org.thoughtcrime.securesms.crypto.ProfileKeyUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.service.LocalBackupListener
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.thoughtcrime.securesms.testutil.SignalStoreRule
import org.unifiedpush.android.connector.data.PushMessage
import java.net.ConnectException

/** The same rules with this app's real stores: every write that changes the owner must end the request by itself. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class BackupOffersTest {
  private companion object {
    // The made-up receiver key of CollieSocket's encrypted push contract.
    const val P256DH = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
  }

  @get:Rule val dependencies = MockAppDependenciesRule()
  @get:Rule val stores = SignalStoreRule()

  // Made-up accounts without libsignal's native library, which unit tests cannot load everywhere.
  private val aci = fakeAci("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
  private val otherAci = fakeAci("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
  private val account = "$aci:1"
  private val instance = BackupOfferFixtures.owner().instance
  private val key = "A".repeat(43)
  private val receiver = BackupOfferFixtures.owner().let {
    ReceiverControlState(it.receiverId, it.importId, aci.toString(), 2, it.instance, "computer", key, it.epoch, Target("https://push.example.invalid/phone", P256DH, "EBESExQVFhcYGRobHB0eHw"), confirmed = true)
  }
  private var time = BackupOfferFixtures.now
  private var locked = false
  private val gate = BackupOffers.gate

  @Before
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    mockkObject(CollieFlags, CollieRemoteArchiveJob.Companion, ACI.Companion, Recipient.Companion, BackupRepository, SignalDatabase.Companion)
    mockkStatic(KeyCachingService::class, LocalBackupListener::class, ProfileKeyUtil::class)
    mockkConstructor(BarkupClient::class)
    every { CollieFlags.barkupRemoteBackup } returns true
    every { ACI.parseOrNull(any<String>()) } answers { listOf(aci, otherAci).firstOrNull { it.toString() == firstArg<String?>() } }
    every { Recipient.self() } returns mockk(relaxed = true)
    every { SignalDatabase.recipients } returns mockk(relaxed = true)
    every { ProfileKeyUtil.createNew() } returns mockk(relaxed = true)
    every { BackupRepository.haltBackupWritesForDeregistration() } returns Unit
    every { CollieRemoteArchiveJob.disconnect() } returns true
    every { CollieRemoteArchiveJob.enqueue() } returns Unit
    every { CollieRemoteArchiveJob.discardWork(any()) } returns Unit
    every { LocalBackupListener.schedule(any()) } returns Unit
    every { KeyCachingService.isLocked() } answers { locked }
    BackupOffers.clock = { time }
    BackupOffers.cancelAll()

    mockkObject(SignalStore.account)
    every { SignalStore.account.hasAciIdentityKey() } returns true
    SignalStore.account.setAci(aci)
    SignalStore.account.deviceId = 1
    registered(true)
    SignalStore.settings.preferredNotificationMethod = SettingsValues.NotificationDeliveryMethod.UNIFIEDPUSH
    SignalStore.unifiedpush.setEndpointRegistration("https://push.example.invalid/phone", null, null, instance)
    SignalStore.unifiedpush.v4ReceiverState = receiver.serialize()
    SignalStore.unifiedpush.replayState = ReplayState(0, emptyList()).serialize()
    UnifiedPushLifecycle.resetForTests()
    UnifiedPushLifecycle.initialize(incompleteTransition = false, legacyContextIsCoherent = true)
    assertEquals("the made-up receiver must be valid", receiver, ReceiverControlState.parse(SignalStore.unifiedpush.v4ReceiverState))
  }

  @After
  fun tearDown() {
    BackupOffers.cancelAll()
    BackupOffers.clock = BackupOffers.systemClock
    unmockkConstructor(BarkupClient::class)
    unmockkStatic(KeyCachingService::class, LocalBackupListener::class, ProfileKeyUtil::class)
    unmockkObject(CollieFlags, CollieRemoteArchiveJob.Companion, ACI.Companion, Recipient.Companion, BackupRepository, SignalDatabase.Companion)
    UnifiedPushLifecycle.resetForTests()
    Dispatchers.resetMain()
  }

  private fun fakeAci(id: String) = mockk<ACI> { every { this@mockk.toString() } returns id }

  private fun registered(value: Boolean) {
    SignalStore.account.setRegistered(value)
    if (value) SignalStore.account.setServicePassword("made-up password")
  }

  private fun push(index: Int, decrypted: Boolean = true) = BackupOffers.handleIncomingMessage(PushMessage(message(index), decrypted), instance)

  private fun accept(index: Int): BackupOfferGate.Attempt {
    assertTrue(push(index))
    assertTrue("offer $index was not accepted", gate.open(offerId(index), this) is BackupOfferGate.Opened.Showing)
    return (gate.confirm(offerId(index), number) as BackupOfferGate.Confirmation.Accepted).attempt
  }

  private class Change(val name: String, val away: () -> Unit, val back: () -> Unit)

  /** Each entry changes something that an offer belongs to, and then changes it back. */
  private fun changes(): List<Change> {
    val push = SignalStore.unifiedpush
    val state = receiver.serialize()
    val connector = { name: String -> push.setEndpointRegistration("https://push.example.invalid/phone", null, null, name) }
    val restore = { push.v4ReceiverState = state }
    return listOf(
      Change("account", { SignalStore.account.setAci(otherAci) }, { SignalStore.account.setAci(aci) }),
      Change("device", { SignalStore.account.deviceId = 2 }, { SignalStore.account.deviceId = 1 }),
      Change("registration", { registered(false) }, { registered(true) }),
      Change("receiver", { push.v4ReceiverState = receiver.copy(receiverId = offerId(99)).serialize() }, restore),
      Change("import", { push.commitV4ReceiverState(receiver.copy(importId = offerId(98)).serialize()) }, { push.commitV4ReceiverState(state) }),
      Change("epoch", { push.commitV4ReceiverStates(receiver.copy(epoch = receiver.epoch + 1).serialize(), null) }, restore),
      Change("confirmation", { push.mutateControlWithReceiverAndReplay(push.replayState!!, receiver.copy(confirmed = false).serialize()) }, restore),
      Change("connector", { connector("other") }, { connector(instance) }),
      Change("app lock", { BackupOffers.whileLockingApp { locked = true } }, { locked = false })
    )
  }

  @Test
  fun `every change ends the request and its pairing at once, and changing back does not bring them back`() {
    changes().forEachIndexed { index, change ->
      val name = change.name
      val cancelled = accept(10 + 3 * index)
      change.away()
      change.back()
      assertFalse("$name: a cancelled attempt stored a connection", gate.finish(cancelled) { true })

      assertTrue(push(11 + 3 * index))
      assertTrue(name, gate.open(offerId(11 + 3 * index), this) is BackupOfferGate.Opened.Showing)
      change.away()
      change.back()
      assertFalse("$name: the request survived", gate.isWaiting(offerId(11 + 3 * index)))

      val newer = accept(12 + 3 * index)
      assertFalse("$name: a late answer", gate.finish(cancelled) { true })
      assertTrue("$name: the newer attempt", gate.finish(newer) { true })
      // Room for the next change: the list keeps 32 offers.
      SignalStore.unifiedpush.commitSeenBackupOffers(SignalStore.unifiedpush.replayState!!, ReplayState(0, emptyList()).serialize())
    }
  }

  @Test
  fun `writing the same values again ends nothing`() {
    val attempt = accept(1)
    SignalStore.account.setAci(aci)
    SignalStore.account.deviceId = 1
    registered(true)
    SignalStore.unifiedpush.commitV4ReceiverState(receiver.serialize())
    assertTrue(gate.finish(attempt) { true })
  }

  @Test
  fun `an offer is kept apart from ordinary events and raises the shared clock mark`() {
    assertTrue(push(1))
    val values = SignalStore.unifiedpush
    assertTrue(gate.isWaiting(offerId(1)))
    assertEquals(ReplayState(time, emptyList()), ReplayState.parse(values.replayState))
    assertEquals(listOf(offerId(1)), ReplayState.parse(values.seenBackupOffers)?.seen?.map { it.eventId })
    assertFalse(gate.receive(message(1), instance) == null)
  }

  @Test
  fun `a locked phone, a message the connector did not decrypt and other protocols`() {
    locked = true
    assertTrue(push(1))
    locked = false
    assertTrue(push(2, decrypted = false))
    assertFalse(gate.isWaiting(offerId(1)) || gate.isWaiting(offerId(2)))
    assertNull(SignalStore.unifiedpush.seenBackupOffers)
    assertFalse(BackupOffers.handleIncomingMessage(PushMessage("""{"version":4}""".toByteArray(), true), instance))
    assertTrue(push(3))
    assertTrue("the same phone takes a good offer", gate.isWaiting(offerId(3)))
    every { CollieFlags.barkupRemoteBackup } returns false
    assertFalse("Stable must not know this message", push(4))
  }

  @Test
  fun `turning requests off drops the waiting one and all later ones`() {
    assertTrue(push(1))
    assertTrue(gate.isWaiting(offerId(1)))
    BackupOffers.setAllowed(false)
    assertFalse(gate.isWaiting(offerId(1)))
    push(2)
    assertFalse(gate.isWaiting(offerId(2)))
    SignalStore.collieBarkup.disable()
    assertFalse("disconnecting must not turn requests on again", SignalStore.collieBarkup.offersAllowed)
  }

  private fun connectedBefore(): String {
    val values = SignalStore.collieBarkup
    assertTrue(values.enable(values.beginPairing(account), barkupApi("https://old.example"), BarkupCredentials("A1234567890B", "old-token")) { account })
    return values.enrollment(account)!!.id
  }

  /** Opens offer [index] on screen and types the right number. */
  private fun connectOnScreen(index: Int): BackupOfferViewModel {
    every { SignalStore.backup.newLocalBackupsEnabled } returns true
    assertTrue(push(index))
    val screen = BackupOfferViewModel(ApplicationProvider.getApplicationContext())
    screen.onVisible(offerId(index))
    assertEquals("https://old.example", (screen.state.value as State.Asking).replaces)
    screen.onNumberChanged(number)
    screen.onConnect()
    return screen
  }

  private fun BackupOfferViewModel.settled(): State {
    val deadline = System.currentTimeMillis() + 5_000
    while ((state.value as? State.Asking)?.connecting == true && System.currentTimeMillis() < deadline) Thread.sleep(10)
    return state.value
  }

  @Test
  fun `the old connection survives a pairing that fails`() {
    mockkObject(SignalStore.backup)
    val old = connectedBefore()
    val failures = listOf(
      BarkupHttpException(403) to R.string.BarkupOffer__used,
      BarkupHttpException(500) to R.string.BarkupOffer__failed,
      ConnectException() to R.string.BarkupOffer__unreachable
    )
    failures.forEachIndexed { index, (failure, text) ->
      coEvery { anyConstructed<BarkupClient>().redeemCancellable(any()) } throws failure
      assertEquals(State.Message(text), connectOnScreen(index).settled())
      assertEquals(old, SignalStore.collieBarkup.enrollment(account)?.id)
    }
  }

  @Test
  fun `a change during pairing stops it, keeps the old connection and does not disturb the next one`() {
    mockkObject(SignalStore.backup)
    val old = connectedBefore()
    val answer = CompletableDeferred<BarkupCredentials>()
    coEvery { anyConstructed<BarkupClient>().redeemCancellable(any()) } coAnswers { answer.await() }
    val first = connectOnScreen(1)
    assertTrue((first.state.value as State.Asking).connecting)
    SignalStore.unifiedpush.v4ReceiverState = receiver.copy(epoch = receiver.epoch + 1).serialize()
    SignalStore.unifiedpush.v4ReceiverState = receiver.serialize()
    assertEquals(State.Message(R.string.BarkupOffer__gone), first.settled())
    answer.complete(BarkupCredentials("A1234567890B", "late-token"))
    assertEquals(old, SignalStore.collieBarkup.enrollment(account)?.id)

    coEvery { anyConstructed<BarkupClient>().redeemCancellable(any()) } returns BarkupCredentials("B1234567890A", "new-token")
    assertEquals(State.Connected, connectOnScreen(2).settled())
    assertEquals("new-token", SignalStore.collieBarkup.enrollment(account)?.token)
  }

  @Test
  fun `a blocker gives up the waiting offer so a new request is not dropped as busy`() {
    mockkObject(SignalStore.backup)
    every { SignalStore.backup.newLocalBackupsEnabled } returns false
    SignalStore.settings.isBackupEnabled = true
    assertTrue(push(1))
    val screen = BackupOfferViewModel(ApplicationProvider.getApplicationContext())
    screen.onVisible(offerId(1))
    assertEquals(State.Message(R.string.BarkupOffer__first_new_format), screen.state.value)
    assertFalse(gate.isWaiting(offerId(1)))
    screen.onVisible(offerId(1))
    assertEquals(State.Message(R.string.BarkupOffer__first_new_format), screen.state.value)
    assertTrue(push(2))
    assertTrue(gate.isWaiting(offerId(2)))
  }

  @Test
  fun `a list that cannot be stored shows nothing`() {
    mockkObject(SignalStore.unifiedpush)
    every { SignalStore.unifiedpush.commitSeenBackupOffers(any(), any()) } throws KeyValuePersistenceException(IllegalStateException("made up"))
    assertTrue(push(1))
    verify { SignalStore.unifiedpush.commitSeenBackupOffers(any(), any()) }
    assertFalse(gate.isWaiting(offerId(1)))
  }
}
