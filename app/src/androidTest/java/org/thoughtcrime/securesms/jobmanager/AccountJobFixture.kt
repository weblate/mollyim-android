package org.thoughtcrime.securesms.jobmanager

import android.app.Application
import org.junit.Assert.assertEquals
import org.signal.core.util.Debouncer
import org.thoughtcrime.securesms.account.AccountStorageBroker.Runtime
import org.thoughtcrime.securesms.jobmanager.impl.MasterSecretConstraint
import org.thoughtcrime.securesms.jobs.IndividualSendJobV2
import org.thoughtcrime.securesms.jobs.protos.IndividualSendJobV2Data

/** Drive the real controller synchronously. Only the test factory is registered, with no network or OS scheduling. */
internal class AccountJobFixture(
  application: Application,
  private val runtime: Runtime,
  private val execute: (Runtime, Long) -> String = ::lookup
) {
  private val controller = JobController(
    application,
    runtime.jobs,
    JobInstantiator(mapOf(KEY to Job.Factory { parameters, data ->
      Lookup(parameters, runtime, IndividualSendJobV2.getMessageId(data), execute)
    })),
    ConstraintInstantiator(
      mapOf(
        MasterSecretConstraint.KEY to Constraint.Factory {
          object : MasterSecretConstraint() {
            override fun isMet() = true
          }
        }
      )
    ),
    JobTracker(),
    { _, _ -> },
    Debouncer(0),
    {},
    0, 0, 0, emptyList()
  ).apply { init() }

  fun enqueue() {
    val parameters = Job.Parameters.Builder(ID).setQueue("same-queue").setMaxAttempts(3).build()
    controller.submitJobs(listOf(Lookup(parameters, runtime, 42L, execute)))
  }

  fun dispatch(expected: String, attempt: Int): Job {
    val job = checkNotNull(controller.pullNextEligibleJobForExecution({ true }, "fixture", 1000)) as Lookup
    assertEquals(attempt, job.runAttempt)
    job.run()
    assertEquals(expected, job.resultText)
    return job
  }

  fun retry(job: Job) {
    controller.onRetry(job, 0)
    controller.onJobFinished(job)
  }

  fun finish(job: Job) {
    controller.onSuccess(job, null)
    controller.onJobFinished(job)
  }

  fun assertEmpty() {
    check(runtime.jobs.getJobSpec(ID) == null)
  }

  private class Lookup(parameters: Parameters, private val runtime: Runtime, private val messageId: Long, private val execute: (Runtime, Long) -> String) : Job(parameters) {
    var resultText: String? = null

    override fun getFactoryKey() = KEY
    override fun serialize() = IndividualSendJobV2Data(messageId = messageId).encode()

    override fun run(): Result {
      resultText = execute(runtime, messageId)
      return Result.success()
    }

    override fun onFailure() = error("Unexpected lookup failure")
  }

  private companion object {
    const val ID = "same-job"
    const val KEY = "account-lookup"

    fun lookup(runtime: Runtime, messageId: Long): String {
      val thread = runtime.threadForMessage(messageId)
      val text = runtime.drafts(thread).single().value
      assertEquals(text, runtime.getDataSet().getString("shared", null))
      assertEquals(listOf(messageId), runtime.search(thread, text))
      return text
    }
  }
}
