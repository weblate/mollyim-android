package org.thoughtcrime.securesms.keyvalue

import android.app.Application
import androidx.annotation.VisibleForTesting
import androidx.preference.PreferenceDataStore
import org.signal.remoteconfig.RemoteConfig
import org.signal.storage.keyvalue.ApkUpdateValues
import org.signal.storage.keyvalue.CertificateValues
import org.signal.storage.keyvalue.EmojiValues
import org.signal.storage.keyvalue.ImageEditorValues
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.LabsValues
import org.signal.storage.keyvalue.NotificationProfileValues
import org.signal.storage.keyvalue.OnboardingValues
import org.signal.storage.keyvalue.PhoneNumberPrivacyValues
import org.signal.storage.keyvalue.PinValues
import org.signal.storage.keyvalue.ProxyValues
import org.signal.storage.keyvalue.RegistrationValues
import org.signal.storage.keyvalue.ReleaseChannelValues
import org.signal.storage.keyvalue.RemoteConfigValues
import org.signal.storage.keyvalue.SignalPreferenceDataStore
import org.signal.storage.keyvalue.StorageServiceValues
import org.signal.storage.keyvalue.SvrValues
import org.signal.storage.keyvalue.TooltipValues
import org.signal.storage.keyvalue.UiHintValues
import org.thoughtcrime.securesms.account.AccountStorage
import org.thoughtcrime.securesms.lock.RegistrationLockReminders
import org.thoughtcrime.securesms.groups.v2.admission.GroupAdmissionValues

/**
 * Simple, encrypted key-value store.
 */
class SignalStore(context: Application, private val store: KeyValueStore) {

  val accountValues = AccountValues(store, context)
  val svrValues = SvrValues(
    store = store,
    deriveMasterKey = { accountValues.accountEntropyPool.deriveMasterKey() }
  )
  val registrationValues = RegistrationValues(store, context)
  val pinValues = PinValues(store, context, RegistrationLockReminders.INITIAL_INTERVAL)
  val remoteConfigValues = RemoteConfigValues(store)
  val storageServiceValues = StorageServiceValues(store, svrValues)
  val uiHintValues = UiHintValues(store, context)
  val tooltipValues = TooltipValues(store, context)
  val miscValues = MiscellaneousValues(store, context)
  val internalValues = InternalValues(store)
  val emojiValues = EmojiValues(store)
  val settingsValues = SettingsValues(store, context)
  val certificateValues = CertificateValues(store, context)
  val phoneNumberPrivacyValues = PhoneNumberPrivacyValues(store) { accountValues.isPhoneNumberless }
  val onboardingValues = OnboardingValues(store)
  val wallpaperValues = WallpaperValues(store)
  val paymentsValues = PaymentsValues(store)
  val inAppPaymentValues = InAppPaymentValues(store)
  val proxyValues = ProxyValues(store)
  val rateLimitValues = RateLimitValues(store)
  val chatColorsValues = ChatColorsValues(store)
  val imageEditorValues = ImageEditorValues(store)
  val notificationProfileValues = NotificationProfileValues(store)
  val releaseChannelValues = ReleaseChannelValues(store)
  val storyValues = StoryValues(store)
  val apkUpdateValues = ApkUpdateValues(store, context)
  val backupValues = BackupValues(store, context)
  val collieBarkupValues = CollieBarkupValues(store)
  val unifiedPushValues = UnifiedPushValues(store)
  val collieSetupValues = CollieSetupValues(store)
  val collieChatFolderValues = CollieChatFolderValues(store)
  val collieReactionNotificationValues = CollieReactionNotificationValues(store)
  val androidAutoValues = AndroidAutoValues(store)
  val voiceNoteRecordingValues = VoiceNoteRecordingValues(store)
  val groupAdmissionValues = GroupAdmissionValues(store)
  val callPermissionValues = CallPermissionValues(store, context.noBackupFilesDir)
  val labsValues = LabsValues(store) { RemoteConfig.internalUser }
  val mollyValues = MollyValues(store, context)

  init {
    SignalStoreChangeListeners.register(this)
  }

  companion object {

    @Volatile
    private var instance: SignalStore? = null

    /** MOLLY: Whether the store is available for reads. Remains true when the app is re-locked. */
    @JvmStatic
    @get:JvmName("isInitialized")
    val isInitialized: Boolean
      get() = instance != null

    @JvmStatic
    fun init(context: Application) {
      if (instance == null) {
        synchronized(SignalStore::class.java) {
          if (instance == null) {
            instance = AccountStorage.getLegacyOwner(context).signalStore(context)
          }
        }
      }
    }

    @JvmStatic
    fun onFirstEverAppLaunch() {
      account.onFirstEverAppLaunch()
      svr.onFirstEverAppLaunch()
      registration.onFirstEverAppLaunch()
      pin.onFirstEverAppLaunch()
      remoteConfig.onFirstEverAppLaunch()
      storageService.onFirstEverAppLaunch()
      uiHints.onFirstEverAppLaunch()
      tooltips.onFirstEverAppLaunch()
      misc.onFirstEverAppLaunch()
      internal.onFirstEverAppLaunch()
      emoji.onFirstEverAppLaunch()
      settings.onFirstEverAppLaunch()
      certificate.onFirstEverAppLaunch()
      phoneNumberPrivacy.onFirstEverAppLaunch()
      onboarding.onFirstEverAppLaunch()
      wallpaper.onFirstEverAppLaunch()
      payments.onFirstEverAppLaunch()
      inAppPayments.onFirstEverAppLaunch()
      proxy.onFirstEverAppLaunch()
      rateLimit.onFirstEverAppLaunch()
      chatColors.onFirstEverAppLaunch()
      imageEditor.onFirstEverAppLaunch()
      notificationProfile.onFirstEverAppLaunch()
      releaseChannel.onFirstEverAppLaunch()
      story.onFirstEverAppLaunch()
      apkUpdate.onFirstEverAppLaunch()
      backup.onFirstEverAppLaunch()
      collieBarkup.onFirstEverAppLaunch()
      unifiedpush.onFirstEverAppLaunch()
      collieSetup.onFirstEverAppLaunch()
      voiceNoteRecording.onFirstEverAppLaunch()
      groupAdmission.onFirstEverAppLaunch()
      labs.onFirstEverAppLaunch()
      molly.onFirstEverAppLaunch()
    }

    @JvmStatic
    val keysToIncludeInBackup: List<String>
      get() {
        return account.keysToIncludeInBackup +
          svr.keysToIncludeInBackup +
          registration.keysToIncludeInBackup +
          pin.keysToIncludeInBackup +
          remoteConfig.keysToIncludeInBackup +
          storageService.keysToIncludeInBackup +
          uiHints.keysToIncludeInBackup +
          tooltips.keysToIncludeInBackup +
          misc.keysToIncludeInBackup +
          internal.keysToIncludeInBackup +
          emoji.keysToIncludeInBackup +
          settings.keysToIncludeInBackup +
          certificate.keysToIncludeInBackup +
          phoneNumberPrivacy.keysToIncludeInBackup +
          onboarding.keysToIncludeInBackup +
          wallpaper.keysToIncludeInBackup +
          payments.keysToIncludeInBackup +
          inAppPayments.keysToIncludeInBackup +
          proxy.keysToIncludeInBackup +
          rateLimit.keysToIncludeInBackup +
          chatColors.keysToIncludeInBackup +
          imageEditor.keysToIncludeInBackup +
          notificationProfile.keysToIncludeInBackup +
          releaseChannel.keysToIncludeInBackup +
          story.keysToIncludeInBackup +
          apkUpdate.keysToIncludeInBackup +
          backup.keysToIncludeInBackup +
          collieBarkup.keysToIncludeInBackup +
          unifiedpush.keysToIncludeInBackup +
          collieSetup.keysToIncludeInBackup +
          voiceNoteRecording.keysToIncludeInBackup +
          groupAdmission.keysToIncludeInBackup +
          labs.keysToIncludeInBackup +
          molly.keysToIncludeInBackup
      }

    /**
     * Forces the store to re-fetch all of it's data from the database.
     * Should only be used for testing!
     */
    @VisibleForTesting
    fun resetCache() {
      instance!!.store.resetCache()
    }

    /**
     * Swaps out the singleton for a test instance. Pass null to clear it. Should only be used for testing!
     */
    @VisibleForTesting
    fun testInject(instance: SignalStore?) {
      Companion.instance = instance
    }

    /**
     * Restoring a backup changes the underlying disk values, so the cache needs to be reset.
     */
    @JvmStatic
    fun onPostBackupRestore() {
      instance!!.store.resetCache()
      instance!!.settingsValues.onPostBackupRestore()
      instance!!.groupAdmissionValues.onPostBackupRestore()
      org.thoughtcrime.securesms.calls.permissions.CallPermissions.onRestore()
    }

    @JvmStatic
    @get:JvmName("callPermissions")
    val callPermissions: CallPermissionValues
      get() = instance!!.callPermissionValues

    @JvmStatic
    @get:JvmName("account")
    val account: AccountValues
      get() = instance!!.accountValues

    @JvmStatic
    @get:JvmName("svr")
    val svr: SvrValues
      get() = instance!!.svrValues

    @JvmStatic
    @get:JvmName("registration")
    val registration: RegistrationValues
      get() = instance!!.registrationValues

    @JvmStatic
    @get:JvmName("pin")
    val pin: PinValues
      get() = instance!!.pinValues

    @JvmStatic
    @get:JvmName("remoteConfig")
    val remoteConfig: RemoteConfigValues
      get() = instance!!.remoteConfigValues

    @JvmStatic
    @get:JvmName("storageService")
    val storageService: StorageServiceValues
      get() = instance!!.storageServiceValues

    @JvmStatic
    @get:JvmName("uiHints")
    val uiHints: UiHintValues
      get() = instance!!.uiHintValues

    @JvmStatic
    @get:JvmName("tooltips")
    val tooltips: TooltipValues
      get() = instance!!.tooltipValues

    @JvmStatic
    @get:JvmName("misc")
    val misc: MiscellaneousValues
      get() = instance!!.miscValues

    @JvmStatic
    @get:JvmName("internal")
    val internal: InternalValues
      get() = instance!!.internalValues

    @JvmStatic
    @get:JvmName("emoji")
    val emoji: EmojiValues
      get() = instance!!.emojiValues

    @JvmStatic
    @get:JvmName("settings")
    val settings: SettingsValues
      get() = instance!!.settingsValues

    @JvmStatic
    @get:JvmName("certificate")
    val certificate: CertificateValues
      get() = instance!!.certificateValues

    @JvmStatic
    @get:JvmName("phoneNumberPrivacy")
    val phoneNumberPrivacy: PhoneNumberPrivacyValues
      get() = instance!!.phoneNumberPrivacyValues

    @JvmStatic
    @get:JvmName("onboarding")
    val onboarding: OnboardingValues
      get() = instance!!.onboardingValues

    @JvmStatic
    @get:JvmName("wallpaper")
    val wallpaper: WallpaperValues
      get() = instance!!.wallpaperValues

    @JvmStatic
    @get:JvmName("payments")
    val payments: PaymentsValues
      get() = instance!!.paymentsValues

    @JvmStatic
    @get:JvmName("inAppPayments")
    val inAppPayments: InAppPaymentValues
      get() = instance!!.inAppPaymentValues

    @JvmStatic
    @get:JvmName("proxy")
    val proxy: ProxyValues
      get() = instance!!.proxyValues

    @JvmStatic
    @get:JvmName("rateLimit")
    val rateLimit: RateLimitValues
      get() = instance!!.rateLimitValues

    @JvmStatic
    @get:JvmName("chatColors")
    val chatColors: ChatColorsValues
      get() = instance!!.chatColorsValues

    val imageEditor: ImageEditorValues
      get() = instance!!.imageEditorValues

    @JvmStatic
    @get:JvmName("notificationProfile")
    val notificationProfile: NotificationProfileValues
      get() = instance!!.notificationProfileValues

    @JvmStatic
    @get:JvmName("releaseChannel")
    val releaseChannel: ReleaseChannelValues
      get() = instance!!.releaseChannelValues

    @JvmStatic
    @get:JvmName("story")
    val story: StoryValues
      get() = instance!!.storyValues

    @JvmStatic
    @get:JvmName("apkUpdate")
    val apkUpdate: ApkUpdateValues
      get() = instance!!.apkUpdateValues

    @JvmStatic
    @get:JvmName("backup")
    val backup: BackupValues
      get() = instance!!.backupValues

    val collieBarkup: CollieBarkupValues
      get() = instance!!.collieBarkupValues

    @JvmStatic
    @get:JvmName("unifiedpush")
    val unifiedpush: UnifiedPushValues
      get() = instance!!.unifiedPushValues

    @JvmStatic
    @get:JvmName("collieSetup")
    val collieSetup: CollieSetupValues
      get() = instance!!.collieSetupValues

    /** Device-local smart chat tab rules, kept out of backups and Storage Service. */
    @JvmStatic
    @get:JvmName("collieChatFolders")
    val collieChatFolders: CollieChatFolderValues
      get() = instance!!.collieChatFolderValues

    /** Reaction notification routing rules and per-chat/profile overrides. */
    @JvmStatic
    @get:JvmName("collieReactionNotifications")
    val collieReactionNotifications: CollieReactionNotificationValues
      get() = instance!!.collieReactionNotificationValues

    /** Android Auto and connected-device notification privacy controls and consent. */
    @JvmStatic
    @get:JvmName("androidAuto")
    val androidAuto: AndroidAutoValues
      get() = instance!!.androidAutoValues

    @JvmStatic
    @get:JvmName("voiceNoteRecording")
    val voiceNoteRecording: VoiceNoteRecordingValues
      get() = instance!!.voiceNoteRecordingValues

    @JvmStatic
    @get:JvmName("groupAdmission")
    val groupAdmission: GroupAdmissionValues
      get() = instance!!.groupAdmissionValues

    @JvmStatic
    @get:JvmName("labs")
    val labs: LabsValues
      get() = instance!!.labsValues

    @JvmStatic
    @get:JvmName("molly")
    val molly: MollyValues
      get() = instance!!.mollyValues

    val groupsV2AciAuthorizationCache: GroupsV2AuthorizationSignalStoreCache
      get() = GroupsV2AuthorizationSignalStoreCache.createAciCache(instance!!.store)

    @JvmStatic
    fun getPreferenceDataStore(): PreferenceDataStore {
      return SignalPreferenceDataStore(instance!!.store)
    }

    /**
     * Ensures any pending writes are finished. Only intended to be called by
     * [SignalUncaughtExceptionHandler].
     */
    @JvmStatic
    fun blockUntilAllWritesFinished() {
      instance!!.store.blockUntilAllWritesFinished()
    }
  }
}
