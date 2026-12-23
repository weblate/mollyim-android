package org.thoughtcrime.securesms.jobs

import org.signal.core.models.ServiceId.PNI
import org.signal.core.util.Base64
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.keyvalue.SignalStore
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle.StaleLifecycleGenerationException
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.util.ProfileUtil
import org.whispersystems.signalservice.api.profiles.SignalServiceProfile
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.days

/**
 * The worker job for [org.thoughtcrime.securesms.migrations.AccountConsistencyMigrationJob].
 */
class AccountConsistencyWorkerJob private constructor(parameters: Parameters) : BaseJob(parameters) {

  companion object {
    private val TAG = Log.tag(AccountConsistencyWorkerJob::class.java)

    const val KEY = "AccountConsistencyWorkerJob"

    @JvmStatic
    fun enqueueIfNecessary() {
      if (SignalStore.account.isRegistered && SignalStore.unifiedpush.hasIncompleteAccountTransition) {
        AppDependencies.jobManager.add(AccountConsistencyWorkerJob())
      } else if (SignalStore.account.isPrimaryDevice && System.currentTimeMillis() - SignalStore.misc.lastConsistencyCheckTime > 3.days.inWholeMilliseconds) {
        AppDependencies.jobManager.add(AccountConsistencyWorkerJob())
      }
    }
  }

  constructor() : this(
    Parameters.Builder()
      .setMaxInstancesForFactory(1)
      .addConstraint(NetworkConstraint.KEY)
      .setMaxAttempts(Parameters.UNLIMITED)
      .setLifespan(30.days.inWholeMilliseconds)
      .build()
  )

  override fun serialize(): ByteArray? = null

  override fun getFactoryKey(): String = KEY

  override fun onFailure() = Unit

  override fun onRun() {
    if (!SignalStore.account.hasAciIdentityKey()) {
      Log.i(TAG, "No identity set yet, skipping.")
      return
    }
    val lease = UnifiedPushAccountTransition.acquireLease()
    if (lease == null) {
      val registered = synchronized(UnifiedPushLifecycle.monitor) { UnifiedPushAccountTransition.isRegisteredLocked() }
      if (!registered) {
        Log.i(TAG, "Not yet registered, skipping.")
        return
      }
      if (!recoverInterruptedTransition()) throw IOException("UnifiedPush account context is transitioning")
      return
    }

    var mismatched = false
    var complete = false
    try {
      if (SignalStore.account.isLinkedDevice) {
        Log.i(TAG, "Linked device, skipping.")
        return
      }

      if (identityKeysMatchServer()) {
        complete = true
      } else {
        Log.w(TAG, "Marking ourselves unregistered.")
        mismatched = true
      }

      if (complete) SignalStore.misc.lastConsistencyCheckTime = System.currentTimeMillis()
    } finally {
      lease.close()
    }

    if (mismatched) {
      try {
        runBlocking {
          UnifiedPushAccountTransition.withTransition(expectedGeneration = lease.generation) {
            markUnregistered()
            AppDependencies.resetNetwork(true)
          }
        }
        SignalStore.misc.lastConsistencyCheckTime = System.currentTimeMillis()
      } catch (_: StaleLifecycleGenerationException) {
        Log.i(TAG, "Account changed during the consistency check; ignoring its stale result.")
      }
    }
  }

  /** Compares our public identity keys with the ones on our server profile. */
  private fun identityKeysMatchServer(): Boolean {
    val aciProfile: SignalServiceProfile = ProfileUtil.retrieveProfileSync(context, Recipient.self(), SignalServiceProfile.RequestType.PROFILE, false).profile
    val encodedAciPublicKey = Base64.encodeWithPadding(SignalStore.account.aciIdentityKey.publicKey.serialize())
    if (aciProfile.identityKey != encodedAciPublicKey) {
      Log.w(TAG, "ACI identity key on profile differed from the one we have locally!")
      return false
    }

    val pni = SignalStore.account.pni
    if (pni == null) {
      Log.i(TAG, "Phonenumberless account, skipping the rest.")
      return true
    }

    val pniProfile: SignalServiceProfile = ProfileUtil.retrieveProfileSync(pni, SignalServiceProfile.RequestType.PROFILE).profile
    val encodedPniPublicKey = Base64.encodeWithPadding(SignalStore.account.pniIdentityKey.publicKey.serialize())
    if (pniProfile.identityKey != encodedPniPublicKey) {
      Log.w(TAG, "PNI identity key on profile differed from the one we have locally!")
      return false
    }

    Log.i(TAG, "Everything matched.")
    return true
  }

  /**
   * An app killed during any UnifiedPush change leaves push disabled until the account is known to be coherent. Ask the
   * server: the authenticated request proves our credentials, and the profiles prove our identity keys.
   */
  private fun recoverInterruptedTransition(): Boolean {
    val interrupted = UnifiedPushAccountTransition.captureInterruptedTransition() ?: return false
    val whoAmI = AppDependencies.accountApi.whoAmI().successOrThrow()
    val pni = SignalStore.account.pni
    val sameAccount = whoAmI.aci == interrupted.account.accountId && (whoAmI.pni == null) == (pni == null) && PNI.parseOrNull(whoAmI.pni) == pni
    if (!sameAccount || !identityKeysMatchServer()) {
      Log.w(TAG, "The server does not confirm our account. Keeping UnifiedPush disabled.")
      return false
    }

    try {
      UnifiedPushAccountTransition.completeInterruptedTransition(interrupted)
    } catch (_: StaleLifecycleGenerationException) {
      Log.i(TAG, "Account changed while recovering UnifiedPush. Will check again.")
      return false
    }

    Log.i(TAG, "Recovered UnifiedPush from an interrupted change.")
    SignalStore.misc.lastConsistencyCheckTime = System.currentTimeMillis()
    if (SignalStore.unifiedpush.enabled || SignalStore.unifiedpush.pendingRelayCleanup != null) AppDependencies.jobManager.add(UnifiedPushRefreshJob())
    return true
  }

  /** Marks the account unregistered so the user is prompted to re-register. */
  private fun markUnregistered() {
    SignalStore.account.setRegistered(false)
    SignalStore.registration.clearRegistrationComplete()
    SignalStore.registration.hasUploadedProfile = false
  }

  override fun onShouldRetry(e: Exception): Boolean {
    return e is IOException
  }

  class Factory : Job.Factory<AccountConsistencyWorkerJob> {
    override fun create(parameters: Parameters, serializedData: ByteArray?): AccountConsistencyWorkerJob {
      return AccountConsistencyWorkerJob(parameters)
    }
  }
}
