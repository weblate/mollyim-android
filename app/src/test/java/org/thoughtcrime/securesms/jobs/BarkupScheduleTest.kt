package org.thoughtcrime.securesms.jobs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupCredentials
import org.thoughtcrime.securesms.backup.v2.barkup.barkupApi
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.testutil.DirectExecutor

class BarkupScheduleTest {
  private val wifi = BackupNetwork(true, false, false)
  private val meteredVpn = BackupNetwork(false, true, true)
  private val night = BarkupSchedule(start = 1380, end = 360, charging = true, afterLocal = true, vpnWifi = true)

  @Test
  fun changingDestinationDoesNotCarryDataConsent() {
    val values = CollieBarkupValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor()))
    fun pair(): String {
      val api = barkupApi("https://backup.example")
      val credentials = BarkupCredentials("testdevice12", "test-token")
      check(values.enable(values.beginPairing("account:1"), api, credentials) { "account:1" })
      return checkNotNull(values.enrollment("account:1")).id
    }
    val first = pair()
    values.setSchedule(first, night.copy(allowMetered = true))
    assertEquals(true, values.schedule(first).allowMetered)
    values.disable()
    val second = pair()
    values.setSchedule(first, night)
    assertEquals(BarkupSchedule(), values.schedule(second))
  }

  @Test
  fun localWorkRequestsPreemptionBeforeStarting() {
    val order = mutableListOf<String>()
    BarkupConditions.onPreempt { order.add("cancel") }
    try {
      BarkupConditions.local { order.add("local") }
      assertEquals(listOf("cancel", "local"), order)
    } finally {
      BarkupConditions.onPreempt(null)
    }
  }

  @Test
  fun overnightIncludesStartAndExcludesEnd() {
    assertEquals(night, BarkupSchedule.decode(night.encode()))
    assertEquals(30_000L, night.retryDelay(BarkupWait.WINDOW, java.time.LocalTime.of(22, 59, 30)))
    assertEquals(300_000L, night.retryDelay(BarkupWait.WINDOW, java.time.LocalTime.NOON))
    for (reason in listOf(BarkupWait.METERED, BarkupWait.NETWORK, BarkupWait.POWER, BarkupWait.LOCAL)) {
      assertEquals(15_000L, night.retryDelay(reason, java.time.LocalTime.of(5, 59, 30)))
      assertEquals(30_000L, night.retryDelay(reason, java.time.LocalTime.of(22, 59, 30)))
      assertEquals(1_000L, night.retryDelay(reason, java.time.LocalTime.of(5, 59, 59)))
    }
    assertEquals(false, night.inWindow(1379))
    assertEquals(true, night.inWindow(1380))
    assertEquals(true, night.inWindow(0))
    assertEquals(false, night.inWindow(360))
    assertEquals(false, BarkupSchedule(600, 720).inWindow(720))
    assertEquals(true, BarkupSchedule().inWindow(720))
  }

  @Test
  fun vpnRequiresOptInAndUnambiguousWifi() {
    val policy = BarkupSchedule()
    assertEquals(BarkupWait.METERED, policy.waitReason(false, 0, true, false, false, meteredVpn))
    assertNull(night.waitReason(false, 0, true, false, false, meteredVpn))
    assertEquals(BarkupWait.METERED, night.waitReason(false, 0, true, false, false, meteredVpn.copy(vpnWifiOnly = false)))
    assertEquals(BarkupWait.METERED, night.waitReason(false, 0, true, false, false, meteredVpn.copy(uniqueUnmeteredWifi = false)))
    assertEquals(BarkupWait.NETWORK, night.waitReason(false, 0, true, false, false, null))
  }

  @Test
  fun manualBackupsStillRespectLocalWorkAndDataCost() {
    assertEquals(BarkupWait.LOCAL, night.waitReason(true, 720, false, true, false, wifi))
    assertEquals(BarkupWait.METERED, night.waitReason(true, 720, false, false, false, BackupNetwork(false, false, false)))
    assertNull(night.waitReason(true, 720, false, false, true, wifi))
    assertEquals(BarkupWait.LOCAL, night.waitReason(false, 0, true, false, true, wifi))
    assertEquals(BarkupWait.POWER, night.waitReason(false, 0, false, false, false, wifi))
    assertEquals(BarkupWait.WINDOW, night.waitReason(false, 720, true, false, false, wifi))
  }
}
