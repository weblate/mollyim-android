/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.keyvalue

import okhttp3.HttpUrl
import org.signal.network.util.JsonUtil
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.SignalStoreValues
import org.signal.storage.keyvalue.booleanValue
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupCredentials
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupPrivateRoutes
import org.thoughtcrime.securesms.backup.v2.barkup.barkupApi
import org.thoughtcrime.securesms.backup.v2.barkup.barkupJson
import org.thoughtcrime.securesms.jobs.BarkupSchedule
import java.io.IOException
import java.util.UUID

/** Local opt-in and device credentials live in Signal's encrypted store and never leave it in a backup. */
class CollieBarkupValues(store: KeyValueStore, private val nowMs: () -> Long = System::currentTimeMillis) : SignalStoreValues(store) {
  private companion object {
    const val ENROLLMENT = "collie.barkup.enrollment"
    const val STATUS = "collie.barkup.status"
    const val LAST_SUCCESS = "collie.barkup.last_success"
    const val WORKING_SINCE = "collie.barkup.working_since"
    const val OFFERS_ALLOWED = "collie.barkup.offers_allowed"
  }

  override fun onFirstEverAppLaunch() = Unit
  override val keysToIncludeInBackup: List<String> = emptyList()

  internal fun lastCompleted(): Long = getLong(LAST_SUCCESS, 0)

  internal fun schedule(id: String): BarkupSchedule {
    val saved = getString("collie.barkup.schedule", null)
    return BarkupSchedule.decode(saved?.takeIf { it.startsWith("$id:") }?.substringAfter(':'))
  }

  @Synchronized
  internal fun setSchedule(id: String, schedule: BarkupSchedule) {
    val record = getString(ENROLLMENT, null) ?: return
    if (barkupJson(record).path("id").textValue() != id) return
    store.beginWrite().putString("collie.barkup.schedule", "$id:${schedule.encode()}").apply()
  }

  /** Whether a computer may ask this phone to connect. It is the owner's choice, so disconnecting does not reset it. */
  internal var offersAllowed: Boolean by booleanValue(OFFERS_ALLOWED, true)

  private var pairingGeneration = 0L

  internal enum class Status { READY, WORKING, FAILED, MISSING_MEDIA }

  internal class Enrollment(val id: String, val account: String, val api: HttpUrl, val token: String, val privateRoutes: BarkupPrivateRoutes? = null)

  internal class PairingAttempt(val account: String, val generation: Long)

  internal data class Summary(val enrollmentId: String, val host: String, val status: Status, val lastSuccess: Long, val workingSince: Long)

  @Synchronized
  internal fun enrollment(account: String): Enrollment? {
    val record = getString(ENROLLMENT, null) ?: return null
    return try {
      val json = barkupJson(record)
      if (json.path("account").textValue() != account) return null
      val id = json.path("id").textValue() ?: return null
      val api = barkupApi(json.path("api").textValue() ?: return null)
      val token = json.path("token").textValue() ?: return null
      Enrollment(id, account, api, token, BarkupPrivateRoutes.parse(json, api))
    } catch (_: IOException) {
      null
    }
  }

  @Synchronized
  internal fun beginPairing(account: String): PairingAttempt = PairingAttempt(account, ++pairingGeneration)

  @Synchronized
  internal fun enable(attempt: PairingAttempt, api: HttpUrl, credentials: BarkupCredentials, currentAccount: () -> String?): Boolean {
    if (attempt.generation != pairingGeneration || currentAccount() != attempt.account) return false
    pairingGeneration++
    val id = UUID.randomUUID().toString()
    val replaced = enrollment(attempt.account)
    val fields = mutableMapOf<String, Any>("account" to attempt.account, "id" to id, "api" to api.toString(), "token" to credentials.token, "device_id" to credentials.deviceId)
    credentials.privateRoutes?.let { routes ->
      fields["routes"] = routes.origins.map { "https://${it.host}:${it.port}" }
      fields["certificate"] = routes.certificate
      routes.tunnel?.let { fields["tunnel"] = it.toString().removeSuffix("/") }
    }
    val record = JsonUtil.toJson(fields)
    check(record.isNotEmpty())
    val write = store.beginWrite()
      .putString(ENROLLMENT, record)
      .remove(STATUS)
      .remove(LAST_SUCCESS)
      .remove(WORKING_SINCE)
    // A new server for the same account keeps the times and conditions its owner chose.
    if (replaced != null) write.putString("collie.barkup.schedule", "$id:${schedule(replaced.id).encode()}")
    write.commitAndWaitForPersistence()
    return true
  }

  @Synchronized
  internal fun summary(account: String): Summary? {
    val enrollment = enrollment(account) ?: return null
    val status = Status.entries.getOrElse(getInteger(STATUS, 0)) { Status.READY }
    var workingSince = getLong(WORKING_SINCE, 0)
    if (status == Status.WORKING && workingSince == 0L) {
      workingSince = nowMs()
      store.beginWrite().putLong(WORKING_SINCE, workingSince).apply()
    }
    return Summary(enrollment.id, enrollment.api.host, status, getLong(LAST_SUCCESS, 0), workingSince)
  }

  @Synchronized
  internal fun setStatus(enrollment: Enrollment, status: Status, completedAt: Long? = null) {
    if (enrollment(enrollment.account)?.id != enrollment.id) return
    val write = store.beginWrite().putInteger(STATUS, status.ordinal)
    // Retries report WORKING again and again; keep the time the first of them began.
    if (status != Status.WORKING) {
      write.remove(WORKING_SINCE)
    } else if (getLong(WORKING_SINCE, 0) == 0L) {
      write.putLong(WORKING_SINCE, nowMs())
    }
    if (completedAt != null) write.putLong(LAST_SUCCESS, maxOf(completedAt, getLong(LAST_SUCCESS, 0)))
    if (completedAt != null) write.commitAndWaitForPersistence() else write.apply()
  }

  @Synchronized
  internal fun disable(onRevoked: (String) -> Unit = {}) {
    pairingGeneration++
    val record = getString(ENROLLMENT, null) ?: return
    val enrollmentId = try {
      barkupJson(record).path("id").textValue()
    } catch (_: IOException) {
      null
    }
    store.beginWrite().remove(ENROLLMENT).remove("collie.barkup.schedule").remove(STATUS).remove(LAST_SUCCESS).remove(WORKING_SINCE).commitAndWaitForPersistence()
    enrollmentId?.let(onRevoked)
  }
}
