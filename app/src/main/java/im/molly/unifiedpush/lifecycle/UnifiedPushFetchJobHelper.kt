package im.molly.unifiedpush.lifecycle

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import androidx.annotation.RequiresApi
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition.FetchAuthorization
import org.signal.core.util.ServiceUtil
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.signal.network.exceptions.PushNetworkException
import org.thoughtcrime.securesms.gcm.FcmFetchManager
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.messages.UnifiedPushFetchResult
import org.thoughtcrime.securesms.messages.WebSocketDrainer
import java.util.concurrent.TimeUnit
import java.util.function.BiConsumer
import java.util.function.Function

/**
 * Shared UnifiedPush fallback serialization, authorization fencing, and JobScheduler / JobManager
 * execution logic kept outside upstream `FcmJobService` and `MessageFetchJob`.
 */
object UnifiedPushFetchJobHelper {

  private val TAG = Log.tag(UnifiedPushFetchJobHelper::class)

  const val UNIFIED_PUSH_JOB_ID = 1338

  private const val EXTRA_UP_AUTHORIZED = "up_fetch_authorized"
  private const val EXTRA_UP_PROCESS = "up_fetch_process"
  private const val EXTRA_UP_GENERATION = "up_fetch_generation"
  private const val EXTRA_UP_ACCOUNT = "up_fetch_account"
  private const val EXTRA_UP_LOCAL_DEVICE = "up_fetch_local_device"
  private const val EXTRA_UP_PUSH_DEVICE = "up_fetch_push_device"
  private const val EXTRA_UP_INSTANCE = "up_fetch_instance"

  private val UNIFIED_PUSH_FETCH_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(1)

  data class JobState(
    val authorization: FetchAuthorization?,
    val isInvalid: Boolean,
  ) {
    companion object {
      @JvmField
      val INVALID = JobState(authorization = null, isInvalid = true)

      @JvmStatic
      fun valid(authorization: FetchAuthorization): JobState = JobState(authorization = authorization, isInvalid = false)
    }
  }

  @JvmStatic
  @RequiresApi(26)
  fun scheduleJob(context: Context, serviceClass: Class<*>, authorization: FetchAuthorization) {
    val extras = PersistableBundle().apply {
      putBoolean(EXTRA_UP_AUTHORIZED, true)
      putString(EXTRA_UP_PROCESS, authorization.processInstanceId)
      putLong(EXTRA_UP_GENERATION, authorization.generation)
      putString(EXTRA_UP_ACCOUNT, authorization.accountId)
      putInt(EXTRA_UP_LOCAL_DEVICE, authorization.localDeviceId)
      putInt(EXTRA_UP_PUSH_DEVICE, authorization.pushDeviceId)
      putString(EXTRA_UP_INSTANCE, authorization.instance)
    }

    val jobInfo = JobInfo.Builder(UNIFIED_PUSH_JOB_ID, ComponentName(context, serviceClass))
      .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
      .setBackoffCriteria(0, JobInfo.BACKOFF_POLICY_LINEAR)
      .setMinimumLatency(0)
      .setPersisted(true)
      .setExtras(extras)
      .build()

    ServiceUtil.getJobScheduler(context).schedule(jobInfo)
  }

  /**
   * Handles a UnifiedPush-authorized `FcmJobService` start. Returns `null` when `params` is an
   * ordinary upstream job so the caller can continue into the unmodified upstream drain path.
   */
  @JvmStatic
  @RequiresApi(26)
  fun tryStartJob(
    context: Context,
    params: JobParameters,
    onFinished: BiConsumer<JobParameters, Boolean>,
  ): Boolean? {
    val extras = params.extras
    if (extras == null || !extras.getBoolean(EXTRA_UP_AUTHORIZED, false)) {
      return null
    }

    val authorization = parsePersistableBundle(extras)
    if (authorization == null) {
      Log.w(TAG, "Dropping malformed UnifiedPush fetch authorization.")
      return false
    }

    // Reject stale persisted work before handing it to the executor. The worker still reacquires
    // the authorization at its actual fetch boundary because a transition may begin afterward.
    if (!hasLiveFetchLease(authorization)) {
      Log.i(TAG, "Dropping stale UnifiedPush fallback before worker scheduling.")
      return false
    }

    SignalExecutors.UNBOUNDED.execute {
      val result = awaitUnifiedPushFetch(authorization)
      if (result == UnifiedPushFetchResult.DRAINED) {
        Log.i(TAG, "Successfully retrieved messages through observer admission.")
        FcmFetchManager.cancelMayHaveMessagesNotification(context)
        onFinished.accept(params, false)
      } else if (result == UnifiedPushFetchResult.RETRYABLE_FAILURE) {
        if (!hasLiveFetchLease(authorization)) {
          Log.i(TAG, "Dropping UnifiedPush retry after its account context changed.")
          onFinished.accept(params, false)
        } else {
          Log.w(TAG, "Failed to retrieve messages. Scheduling a retry.")
          onFinished.accept(params, true)
        }
      } else {
        Log.i(TAG, "UnifiedPush fallback was revoked; no retry will be scheduled.")
        onFinished.accept(params, false)
      }
    }

    return true
  }

  @JvmStatic
  fun unifiedPushJobParameters(): Job.Parameters {
    return Job.Parameters.Builder()
      .addConstraint(NetworkConstraint.KEY)
      .setQueue("__notification_received")
      .setMaxAttempts(3)
      .setMaxInstancesForFactory(1)
      .setInitialDelay(0)
      .build()
  }

  @JvmStatic
  fun isUnifiedPushSerializedData(serializedData: ByteArray?): Boolean {
    return JsonJobData.deserialize(serializedData).getBooleanOrDefault(EXTRA_UP_AUTHORIZED, false)
  }

  @JvmStatic
  fun serializeJobData(state: JobState?): ByteArray? {
    if (state == null) return null
    val data = JsonJobData.Builder().putBoolean(EXTRA_UP_AUTHORIZED, true)
    state.authorization?.let { auth ->
      data.putString(EXTRA_UP_PROCESS, auth.processInstanceId)
        .putLong(EXTRA_UP_GENERATION, auth.generation)
        .putString(EXTRA_UP_ACCOUNT, auth.accountId)
        .putInt(EXTRA_UP_LOCAL_DEVICE, auth.localDeviceId)
        .putInt(EXTRA_UP_PUSH_DEVICE, auth.pushDeviceId)
        .putString(EXTRA_UP_INSTANCE, auth.instance)
    }
    return data.serialize()
  }

  @JvmStatic
  fun deserializeJobData(serializedData: ByteArray?, requireUnifiedPush: Boolean): JobState? {
    val data = JsonJobData.deserialize(serializedData)
    if (!data.getBooleanOrDefault(EXTRA_UP_AUTHORIZED, false)) {
      return if (requireUnifiedPush) JobState.INVALID else null
    }

    if (!data.hasString(EXTRA_UP_PROCESS) || !data.hasLong(EXTRA_UP_GENERATION) ||
      !data.hasString(EXTRA_UP_ACCOUNT) || !data.hasInt(EXTRA_UP_LOCAL_DEVICE) ||
      !data.hasInt(EXTRA_UP_PUSH_DEVICE) || !data.hasString(EXTRA_UP_INSTANCE)
    ) {
      return JobState.INVALID
    }

    val processInstanceId = data.getString(EXTRA_UP_PROCESS) ?: return JobState.INVALID
    val accountId = data.getString(EXTRA_UP_ACCOUNT) ?: return JobState.INVALID
    val instance = data.getString(EXTRA_UP_INSTANCE) ?: return JobState.INVALID
    return JobState.valid(
      FetchAuthorization(
        processInstanceId = processInstanceId,
        generation = data.getLong(EXTRA_UP_GENERATION),
        accountId = accountId,
        localDeviceId = data.getInt(EXTRA_UP_LOCAL_DEVICE),
        pushDeviceId = data.getInt(EXTRA_UP_PUSH_DEVICE),
        instance = instance,
      ),
    )
  }

  @JvmStatic
  fun awaitUnifiedPushFetch(authorization: FetchAuthorization): UnifiedPushFetchResult {
    return WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(
      authorization,
      UNIFIED_PUSH_FETCH_TIMEOUT_MS,
    )
  }

  @JvmStatic
  @Throws(PushNetworkException::class)
  fun runJob(state: JobState, execute: Function<FetchAuthorization, UnifiedPushFetchResult>) {
    val authorization = state.authorization
    if (state.isInvalid || authorization == null) {
      Log.w(TAG, "Dropping malformed UnifiedPush fetch authorization.")
      return
    }

    val result = execute.apply(authorization)
    if (result == UnifiedPushFetchResult.RETRYABLE_FAILURE) {
      throw PushNetworkException("Failed to pull messages through observer admission.")
    }
  }

  @JvmStatic
  fun shouldRetry(state: JobState?): Boolean {
    if (state == null) return true
    val authorization = state.authorization ?: return false
    return hasLiveFetchLease(authorization)
  }

  private fun parsePersistableBundle(extras: PersistableBundle): FetchAuthorization? {
    if (!extras.containsKey(EXTRA_UP_PROCESS) || !extras.containsKey(EXTRA_UP_GENERATION) ||
      !extras.containsKey(EXTRA_UP_ACCOUNT) || !extras.containsKey(EXTRA_UP_LOCAL_DEVICE) ||
      !extras.containsKey(EXTRA_UP_PUSH_DEVICE) || !extras.containsKey(EXTRA_UP_INSTANCE)
    ) {
      return null
    }
    val processInstanceId = extras.getString(EXTRA_UP_PROCESS) ?: return null
    val accountId = extras.getString(EXTRA_UP_ACCOUNT) ?: return null
    val instance = extras.getString(EXTRA_UP_INSTANCE) ?: return null
    return FetchAuthorization(
      processInstanceId = processInstanceId,
      generation = extras.getLong(EXTRA_UP_GENERATION),
      accountId = accountId,
      localDeviceId = extras.getInt(EXTRA_UP_LOCAL_DEVICE),
      pushDeviceId = extras.getInt(EXTRA_UP_PUSH_DEVICE),
      instance = instance,
    )
  }

  private fun hasLiveFetchLease(authorization: FetchAuthorization): Boolean {
    val lease = UnifiedPushAccountTransition.acquireFetchLease(authorization) ?: return false
    lease.close()
    return true
  }
}
