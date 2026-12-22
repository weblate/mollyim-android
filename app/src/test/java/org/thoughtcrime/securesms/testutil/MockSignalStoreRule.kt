/*
 * Copyright 2024 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.testutil

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.rules.ExternalResource
import org.signal.remoteconfig.RemoteConfig
import org.signal.storage.keyvalue.EmojiValues
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.NotificationProfileValues
import org.signal.storage.keyvalue.PhoneNumberPrivacyValues
import org.signal.storage.keyvalue.RegistrationValues
import org.signal.storage.keyvalue.ReleaseChannelValues
import org.signal.storage.keyvalue.RemoteConfigValues
import org.signal.storage.keyvalue.StorageServiceValues
import org.signal.storage.keyvalue.SvrValues
import org.signal.storage.keyvalue.UiHintValues
import org.thoughtcrime.securesms.dependencies.AppRemoteConfigDependencies
import org.thoughtcrime.securesms.groups.v2.admission.GroupAdmissionValues
import org.thoughtcrime.securesms.keyvalue.AccountValues
import org.thoughtcrime.securesms.keyvalue.BackupValues
import org.thoughtcrime.securesms.keyvalue.CallPermissionValues
import org.thoughtcrime.securesms.keyvalue.CollieChatFolderValues
import org.thoughtcrime.securesms.keyvalue.CollieReactionNotificationValues
import org.thoughtcrime.securesms.keyvalue.InAppPaymentValues
import org.thoughtcrime.securesms.keyvalue.InternalValues
import org.thoughtcrime.securesms.keyvalue.MiscellaneousValues
import org.thoughtcrime.securesms.keyvalue.PaymentsValues
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.StoryValues
import java.io.File
import java.nio.file.Files
import kotlin.reflect.KClass

/**
 * Mocks [SignalStore] to return mock versions of the various values. Mocks will default to not be relaxed (each
 * method call on them will need to be mocked) except for unit functions which will do nothing.
 *
 * Expand mocked values as necessary when needed.
 *
 * @param relaxed Set of value classes that should default to relaxed thus defaulting all methods. Useful
 * when value is not part of the input state under test but called within the under test code.
 */
@Suppress("MemberVisibilityCanBePrivate")
class MockSignalStoreRule(
  private val relaxed: Set<KClass<*>> = emptySet(),
  private val mockCompanion: Boolean = true
) : ExternalResource() {

  lateinit var account: AccountValues
    private set

  lateinit var phoneNumberPrivacy: PhoneNumberPrivacyValues
    private set

  lateinit var registration: RegistrationValues
    private set

  lateinit var svr: SvrValues
    private set

  lateinit var emoji: EmojiValues
    private set

  lateinit var inAppPayments: InAppPaymentValues
    private set

  lateinit var backup: BackupValues
    private set

  lateinit var settings: SettingsValues
    private set

  lateinit var releaseChannel: ReleaseChannelValues
    private set

  lateinit var storageService: StorageServiceValues
    private set

  lateinit var internal: InternalValues
    private set

  lateinit var misc: MiscellaneousValues
    private set

  lateinit var story: StoryValues
    private set

  lateinit var uiHints: UiHintValues
    private set

  lateinit var payments: PaymentsValues
    private set

  lateinit var notificationProfile: NotificationProfileValues
    private set

  /** Store readiness also enables lazy remote-config reads, so provide isolated backing data. */
  lateinit var remoteConfig: RemoteConfigValues
    private set

  /** Real local policy state so recipient merge and restore hooks remain exercised by DB tests. */
  lateinit var callPermissions: CallPermissionValues
    private set

  private lateinit var callPermissionDirectory: File

  /** Real local smart chat tab rules, starting from stock behavior. */
  lateinit var collieChatFolders: CollieChatFolderValues
    private set

  /** Real local reaction notification rules, starting from stock behavior. */
  lateinit var collieReactionNotifications: CollieReactionNotificationValues
    private set

  private var backingStore: SignalStore? = null

  fun stubUnifiedPush(values: org.thoughtcrime.securesms.keyvalue.UnifiedPushValues) {
    if (mockCompanion) {
      every { SignalStore.unifiedpush } returns values
    } else {
      every { checkNotNull(backingStore).unifiedPushValues } returns values
    }
  }

  fun stubUnifiedPush(provider: () -> org.thoughtcrime.securesms.keyvalue.UnifiedPushValues) {
    if (mockCompanion) {
      every { SignalStore.unifiedpush } answers { provider() }
    } else {
      every { checkNotNull(backingStore).unifiedPushValues } answers { provider() }
    }
  }

  fun verifyUnifiedPushNotAccessed() {
    if (mockCompanion) {
      verify(exactly = 0) { SignalStore.unifiedpush }
    } else {
      verify(exactly = 0) { checkNotNull(backingStore).unifiedPushValues }
    }
  }

  override fun before() {
    account = mockk(relaxed = relaxed.contains(AccountValues::class), relaxUnitFun = true)
    phoneNumberPrivacy = mockk(relaxed = relaxed.contains(PhoneNumberPrivacyValues::class), relaxUnitFun = true)
    registration = mockk(relaxed = relaxed.contains(RegistrationValues::class), relaxUnitFun = true)
    svr = mockk(relaxed = relaxed.contains(SvrValues::class), relaxUnitFun = true)
    emoji = mockk(relaxed = relaxed.contains(EmojiValues::class), relaxUnitFun = true)
    inAppPayments = mockk(relaxed = relaxed.contains(InAppPaymentValues::class), relaxUnitFun = true)
    backup = mockk(relaxed = relaxed.contains(BackupValues::class), relaxUnitFun = true)
    settings = mockk(relaxed = relaxed.contains(SettingsValues::class), relaxUnitFun = true)
    releaseChannel = mockk(relaxed = relaxed.contains(ReleaseChannelValues::class), relaxUnitFun = true)
    storageService = mockk(relaxed = relaxed.contains(StorageServiceValues::class), relaxUnitFun = true)
    internal = mockk(relaxed = relaxed.contains(InternalValues::class), relaxUnitFun = true)
    misc = mockk(relaxed = relaxed.contains(MiscellaneousValues::class), relaxUnitFun = true)
    story = mockk(relaxed = relaxed.contains(StoryValues::class), relaxUnitFun = true)
    uiHints = mockk(relaxed = relaxed.contains(UiHintValues::class), relaxUnitFun = true)
    payments = mockk(relaxed = relaxed.contains(PaymentsValues::class), relaxUnitFun = true)
    notificationProfile = mockk(relaxed = relaxed.contains(NotificationProfileValues::class), relaxUnitFun = true)
    callPermissionDirectory = Files.createTempDirectory("call-permission-test-store").toFile()
    val localStore = KeyValueStore(SnapshotKeyValuePersistentStorage(), DirectExecutor())
    callPermissions = CallPermissionValues(localStore, callPermissionDirectory)
    remoteConfig = RemoteConfigValues(localStore)
    val groupAdmission = GroupAdmissionValues(localStore)
    collieChatFolders = CollieChatFolderValues(localStore)
    collieReactionNotifications = CollieReactionNotificationValues(localStore)

    RemoteConfig.initDependencies(AppRemoteConfigDependencies)
    if (mockCompanion) {
      mockkObject(SignalStore)
      every { SignalStore.account } returns account
      every { SignalStore.phoneNumberPrivacy } returns phoneNumberPrivacy
      every { SignalStore.registration } returns registration
      every { SignalStore.svr } returns svr
      every { SignalStore.emoji } returns emoji
      every { SignalStore.inAppPayments } returns inAppPayments
      every { SignalStore.backup } returns backup
      every { SignalStore.settings } returns settings
      every { SignalStore.releaseChannel } returns releaseChannel
      every { SignalStore.storageService } returns storageService
      every { SignalStore.internal } returns internal
      every { SignalStore.misc } returns misc
      every { SignalStore.story } returns story
      every { SignalStore.uiHints } returns uiHints
      every { SignalStore.payments } returns payments
      every { SignalStore.notificationProfile } returns notificationProfile
      every { SignalStore.remoteConfig } returns remoteConfig
      every { SignalStore.isInitialized } returns true
      every { SignalStore.callPermissions } returns callPermissions
      every { SignalStore.groupAdmission } returns groupAdmission
      every { SignalStore.collieChatFolders } returns collieChatFolders
      every { SignalStore.collieReactionNotifications } returns collieReactionNotifications
    } else {
      val backing = mockk<SignalStore>(relaxed = false)
      every { backing.accountValues } returns account
      every { backing.phoneNumberPrivacyValues } returns phoneNumberPrivacy
      every { backing.registrationValues } returns registration
      every { backing.svrValues } returns svr
      every { backing.emojiValues } returns emoji
      every { backing.inAppPaymentValues } returns inAppPayments
      every { backing.backupValues } returns backup
      every { backing.settingsValues } returns settings
      every { backing.releaseChannelValues } returns releaseChannel
      every { backing.storageServiceValues } returns storageService
      every { backing.internalValues } returns internal
      every { backing.miscValues } returns misc
      every { backing.storyValues } returns story
      every { backing.uiHintValues } returns uiHints
      every { backing.paymentsValues } returns payments
      every { backing.notificationProfileValues } returns notificationProfile
      every { backing.remoteConfigValues } returns remoteConfig
      every { backing.callPermissionValues } returns callPermissions
      every { backing.groupAdmissionValues } returns groupAdmission
      every { backing.collieChatFolderValues } returns collieChatFolders
      every { backing.collieReactionNotificationValues } returns collieReactionNotifications
      backingStore = backing
      SignalStore.testInject(backing)
    }
  }

  override fun after() {
    if (mockCompanion) {
      unmockkObject(SignalStore)
    } else {
      SignalStore.testInject(null)
      backingStore = null
    }
    callPermissionDirectory.deleteRecursively()
  }
}
