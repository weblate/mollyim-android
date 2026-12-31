/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.keyvalue

import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.SignalStoreValues
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceExposureMode
import org.thoughtcrime.securesms.notifications.connected.ConnectedDevicePolicySettings
import org.thoughtcrime.securesms.service.KeyCachingService
import java.util.concurrent.atomic.AtomicLong

/**
 * Device-local restrictions and per-account disclosure consent for Android Auto and connected-device
 * notification privacy. All entries are excluded from V1/V2 backups and device exports so restored
 * devices and new accounts always start in the safest mode until explicitly configured on this device.
 */
class AndroidAutoValues(store: KeyValueStore) : SignalStoreValues(store) {

  companion object {
    internal const val CONNECTED_MODE = "collie.android_auto.connected_mode"
    internal const val ALLOW_VOICE_REPLIES = "collie.android_auto.allow_voice_replies"
    internal const val LINKED_REPLY_CONSENT = "collie.android_auto.linked_reply_consent"
    internal const val ALWAYS_WITHHOLD_EXCLUDED = "collie.android_auto.always_withhold_excluded"
    internal const val SUPPRESS_WATCH_BRIDGING_FOR_EXCLUDED = "collie.android_auto.suppress_watch_bridging_for_excluded"
    internal const val EXCLUDE_DISAPPEARING = "collie.android_auto.exclude_disappearing"
    internal const val EXCLUDE_VIEW_ONCE = "collie.android_auto.exclude_view_once"
    internal const val EXCLUDE_ARCHIVED = "collie.android_auto.exclude_archived"
    internal const val EXCLUDE_MESSAGE_REQUESTS = "collie.android_auto.exclude_message_requests"
    internal const val ACCOUNT_DISCLOSURE_CONSENT = "collie.android_auto.account_disclosure_consent"
    internal const val ACCOUNT_DISCLOSURE_CONSENT_ACCOUNT = "collie.android_auto.account_disclosure_consent_account"

    private val policyRevisionCounter = AtomicLong(1L)

    @JvmStatic
    val policyRevision: Long
      get() = policyRevisionCounter.get()

    @JvmStatic
    fun bumpPolicyRevision(): Long = policyRevisionCounter.incrementAndGet()

    @JvmStatic
    fun currentAccountIdentity(): String? {
      if (KeyCachingService.isLocked() || !SignalStore.isInitialized) return null
      val account = SignalStore.account
      if (!account.isRegistered || account.isUnauthorizedReceived) return null
      return account.aci?.toString()
    }
  }

  override fun onFirstEverAppLaunch() = Unit

  override val keysToIncludeInBackup: List<String> = emptyList()

  var connectedMode: ConnectedDeviceExposureMode
    get() = ConnectedDeviceExposureMode.fromStorageKey(getString(CONNECTED_MODE, null))
    set(value) {
      putString(CONNECTED_MODE, value.storageKey)
      bumpPolicyRevision()
    }

  // The phone's ordinary preference must not silently opt a newly linked account into
  // a transcript that marks the entire chat read on another device.
  fun voiceRepliesAllowed(linked: Boolean, accountIdentity: String? = currentAccountIdentity()): Boolean =
    getBoolean(ALLOW_VOICE_REPLIES, true) &&
      (!linked || (hasAccountDisclosureConsentFor(accountIdentity) && getBoolean(LINKED_REPLY_CONSENT, false)))

  fun setVoiceReplies(allowed: Boolean, linkedWarningShown: Boolean) {
    val consent = allowed && linkedWarningShown && accountDisclosureConsent && SignalStore.account.isMultiDevice &&
      connectedMode == ConnectedDeviceExposureMode.NAME_AND_MESSAGE
    store.beginWrite()
      .putBoolean(ALLOW_VOICE_REPLIES, allowed)
      .putBoolean(LINKED_REPLY_CONSENT, consent)
      .apply()
    bumpPolicyRevision()
  }

  var alwaysWithholdExcluded: Boolean
    get() = getBoolean(ALWAYS_WITHHOLD_EXCLUDED, false)
    set(value) {
      putBoolean(ALWAYS_WITHHOLD_EXCLUDED, value)
      bumpPolicyRevision()
    }

  var suppressWatchBridgingForExcluded: Boolean
    get() = getBoolean(SUPPRESS_WATCH_BRIDGING_FOR_EXCLUDED, true)
    set(value) {
      putBoolean(SUPPRESS_WATCH_BRIDGING_FOR_EXCLUDED, value)
      bumpPolicyRevision()
    }

  var excludeDisappearing: Boolean
    get() = getBoolean(EXCLUDE_DISAPPEARING, true)
    set(value) {
      putBoolean(EXCLUDE_DISAPPEARING, value)
      bumpPolicyRevision()
    }

  var excludeViewOnce: Boolean
    get() = getBoolean(EXCLUDE_VIEW_ONCE, true)
    set(value) {
      putBoolean(EXCLUDE_VIEW_ONCE, value)
      bumpPolicyRevision()
    }

  var excludeArchived: Boolean
    get() = getBoolean(EXCLUDE_ARCHIVED, true)
    set(value) {
      putBoolean(EXCLUDE_ARCHIVED, value)
      bumpPolicyRevision()
    }

  var excludeMessageRequests: Boolean
    get() = getBoolean(EXCLUDE_MESSAGE_REQUESTS, true)
    set(value) {
      putBoolean(EXCLUDE_MESSAGE_REQUESTS, value)
      bumpPolicyRevision()
    }

  /**
   * Account-bound disclosure consent: only valid when the stored consent was granted for the
   * currently active account identity so an in-place account change automatically requires fresh
   * consent before exposing names or message text.
   */
  var accountDisclosureConsent: Boolean
    get() = hasAccountDisclosureConsentFor(currentAccountIdentity())
    set(value) {
      setAccountDisclosureConsent(value, currentAccountIdentity())
    }

  fun hasAccountDisclosureConsentFor(accountIdentity: String?): Boolean {
    if (accountIdentity.isNullOrBlank()) return false
    return getBoolean(ACCOUNT_DISCLOSURE_CONSENT, false) &&
      getString(ACCOUNT_DISCLOSURE_CONSENT_ACCOUNT, null) == accountIdentity
  }

  fun setAccountDisclosureConsent(consented: Boolean, accountIdentity: String?) {
    setDisclosure(connectedMode, consented, accountIdentity)
  }

  fun setDisclosure(mode: ConnectedDeviceExposureMode, consented: Boolean, accountIdentity: String? = currentAccountIdentity()) {
    val allowed = consented && !accountIdentity.isNullOrBlank()
    val retainLinkedConsent = allowed && mode == ConnectedDeviceExposureMode.NAME_AND_MESSAGE &&
      hasAccountDisclosureConsentFor(accountIdentity) && getBoolean(LINKED_REPLY_CONSENT, false)
    store.beginWrite()
      .putBoolean(LINKED_REPLY_CONSENT, retainLinkedConsent)
      .putString(CONNECTED_MODE, mode.storageKey)
      .putBoolean(ACCOUNT_DISCLOSURE_CONSENT, allowed)
      .putString(ACCOUNT_DISCLOSURE_CONSENT_ACCOUNT, if (allowed) accountIdentity else "")
      .apply()
    bumpPolicyRevision()
  }

  fun clearAccountDisclosureConsent() {
    setAccountDisclosureConsent(false, null)
  }

  fun snapshot(accountIdentity: String? = currentAccountIdentity()): ConnectedDevicePolicySettings {
    val linked = SignalStore.account.isMultiDevice
    return ConnectedDevicePolicySettings(
      connectedMode = connectedMode,
      allowVoiceReplies = voiceRepliesAllowed(linked, accountIdentity),
      hasLinkedDevices = linked,
      alwaysWithholdExcluded = alwaysWithholdExcluded,
      suppressWatchBridgingForExcluded = suppressWatchBridgingForExcluded,
      excludeDisappearing = excludeDisappearing,
      excludeViewOnce = excludeViewOnce,
      excludeArchived = excludeArchived,
      excludeMessageRequests = excludeMessageRequests,
      accountDisclosureConsent = hasAccountDisclosureConsentFor(accountIdentity)
    )
  }
}
