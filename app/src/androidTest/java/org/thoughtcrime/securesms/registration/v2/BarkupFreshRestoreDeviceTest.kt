/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.registration.v2

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.os.Process
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import io.reactivex.rxjava3.subjects.PublishSubject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.signal.core.models.AccountEntropyPool
import org.signal.core.ui.compose.Dialogs
import org.signal.core.util.CryptoUtil
import org.signal.core.util.Hex
import org.signal.core.util.logging.Log
import org.signal.qr.QrScannerView
import org.signal.registration.RegistrationDependencies
import org.signal.registration.RegistrationPermissions
import org.signal.registration.test.TestTags
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.SelectiveBackupMedia
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupClient
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupHttpException
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupOffer
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupPairing
import org.thoughtcrime.securesms.backup.v2.seedSelectiveBackupMessage
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobmanager.JobTracker
import org.thoughtcrime.securesms.jobmanager.persistence.JobSpec
import org.thoughtcrime.securesms.jobmanager.startSingleJobTestRunner
import org.thoughtcrime.securesms.jobs.BarkupConditions
import org.thoughtcrime.securesms.jobs.BarkupSchedule
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.jobs.LocalBackupRestoreMediaJob
import org.thoughtcrime.securesms.jobs.RestoreLocalAttachmentJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.net.Networking
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.registration.ui.RegistrationActivity
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.signal.registration.R as RegistrationR

/**
 * Restores a Barkup backup into an empty installation through the real registration screens and a real server.
 *
 * A host driver runs each method as its own instrumentation invocation, in the order below, and clears the app before
 * all of them except [verifyAfterRestart]. Only the camera and the Signal service are replaced. Without
 * `-e barkupFreshRestore true` every method is skipped.
 */
class BarkupFreshRestoreDeviceTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context = instrumentation.targetContext
  private val app get() = AppDependencies.application
  private val exchange get() = File(checkNotNull(context.getExternalFilesDir(null)), "barkup-fresh-restore")

  private val seedingAccount = SignalActivityRule(othersCount = 1, networkEnabled = false)
  private val compose = createEmptyComposeRule()
  private val phase = TestRule { statement: Statement, description: Description ->
    object : Statement() {
      override fun evaluate() {
        assumeTrue(CollieFlags.barkupRemoteBackup)
        assumeTrue(InstrumentationRegistry.getArguments().getString("barkupFreshRestore") == "true")
        // The host searches logcat for the phone number. The instrumentation app logs unredacted, unlike released builds.
        Log.alwaysRedact = true
        val body = if (description.methodName == "seedAndUpload") seedingAccount.apply(statement, description) else statement
        body.evaluate()
      }
    }
  }

  @get:Rule
  val rules: RuleChain = RuleChain.outerRule(phase).around(compose)

  @Test
  fun seedAndUpload() {
    val attachment = ByteArray(ATTACHMENT_SIZE).also(SecureRandom()::nextBytes)
    val sentTimestamp = System.currentTimeMillis() - 1
    val body = "Synthetic fresh restore ${UUID.randomUUID()}"
    seedSelectiveBackupMessage(
      recipient = seedingAccount.others.single(),
      timestamp = sentTimestamp,
      body = body,
      fixtures = listOf(SelectiveBackupMedia(ATTACHMENT_TYPE, "fresh-restore.pdf", attachment))
    )

    val networkWasEnabled = Networking.isEnabled
    Networking.isEnabled = true
    try {
      val account = checkNotNull(CollieRemoteArchiveJob.account())
      val offer = BarkupOffer.parse(readOffer())
      runBlocking { BarkupPairing.connect(context, offer, SignalStore.collieBarkup.beginPairing(account)) }
      val enrollment = checkNotNull(SignalStore.collieBarkup.enrollment(account))
      // An emulator's only network may count as metered, which would hold the upload back.
      SignalStore.collieBarkup.setSchedule(enrollment.id, BarkupSchedule(allowMetered = true))

      runJob(awaitJob("the backup preparation job") { it.queueKey == CollieRemoteArchiveJob.PREPARATION_QUEUE })
      runJob(awaitJob("the backup transfer job") { it.queueKey == CollieRemoteArchiveJob.TRANSFER_QUEUE })

      assertTrue("The app did not record a finished backup", checkNotNull(SignalStore.collieBarkup.summary(account)).lastSuccess > 0)
      val stored = BarkupClient(enrollment.api, enrollment.token, privateRoutes = enrollment.privateRoutes).snapshots()
      assertEquals("Backups stored on the server", 1, stored.size)
    } finally {
      Networking.isEnabled = networkWasEnabled
    }

    val seed = FreshRestoreSeed(
      aci = SignalStore.account.requireAci().toString(),
      pni = SignalStore.account.requirePni().toStringWithoutPrefix(),
      e164 = SignalStore.account.requireE164(),
      aep = SignalStore.account.accountEntropyPool.value,
      body = body,
      sentTimestamp = sentTimestamp,
      attachmentSha256 = sha256(attachment),
      attachmentSize = attachment.size.toLong(),
      attachmentContentType = ATTACHMENT_TYPE,
      seedPid = Process.myPid()
    )
    publish("account.json", seed.toJson())
  }

  @Test
  fun reusedQrIsRejected() = freshRegistration { flow ->
    flow.openComputerPicker()

    waitForText(context.getString(R.string.BarkupSettings__pairing_failed))
    assertAbsent(hasTestTag(TestTags.LOCAL_BACKUP_RESTORE_BACKUP_INFO_CARD))
    assertAbsent(hasTestTag(TestTags.LOCAL_BACKUP_RESTORE_RESTORE_BUTTON))

    // The screen shows the same words when the computer cannot be reached. Make sure that it answered and refused.
    val offer = BarkupOffer.parse(readOffer())
    val refusal = runCatching { BarkupClient(offer.api, privateRoutes = offer.privateRoutes).redeem(offer) }.exceptionOrNull()
    assertTrue("The server did not refuse the used code: ${refusal?.javaClass?.simpleName}", refusal is BarkupHttpException && refusal.status in 400..499)

    assertStillUnregistered(flow)
    assertNothingImported()
  }

  @Test
  fun wrongRecoveryKeyIsRejected() = freshRegistration { flow ->
    flow.openComputerPicker()
    chooseFoundBackup()
    enterRecoveryKey(AccountEntropyPool.generate().value)

    waitForText(context.getString(RegistrationR.string.EnterAepScreen__incorrect_recovery_key))
    waitForNode("the rejected key to block Next", hasTestTag(TestTags.ENTER_AEP_NEXT_BUTTON) and isNotEnabled())
    assertStillUnregistered(flow)
    assertNothingImported()
  }

  @Test
  fun revokedDuringRestoreImportsNothing() = freshRegistration(pauseAtRegistration = true) { flow ->
    flow.openComputerPicker()
    chooseFoundBackup()
    enterRecoveryKey(flow.seed.aep)

    waitForText(context.getString(RegistrationR.string.LocalBackupRestoreScreen__restore_failed), HOST_TIMEOUT_MS)
    waitFor("Barkup authorization refusal") {
      listOf(401, 403).any { exists(hasText(checkNotNull(BarkupHttpException(it).message), substring = true)) }
    }
    assertEquals("Registration requests", 1, flow.network.registerCalls)
    assertNothingImported()
  }

  @Test
  fun disconnectDuringRestoreThenRetry() = freshRegistration(pauseAtRegistration = true) { flow ->
    flow.openComputerPicker()
    chooseFoundBackup()
    enterRecoveryKey(flow.seed.aep)

    waitForText(context.getString(RegistrationR.string.LocalBackupRestoreScreen__restore_failed), HOST_TIMEOUT_MS)
    assertNothingImported()
    publish("awaiting-retry", "")
    awaitHostFile("retry")

    val folderPicker = Instrumentation.ActivityMonitor(
      IntentFilter(Intent.ACTION_OPEN_DOCUMENT_TREE),
      Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
      true
    )
    instrumentation.addMonitor(folderPicker)
    try {
      click(hasText(context.getString(RegistrationR.string.LocalBackupRestoreScreen__try_again)) and hasClickAction())
      waitFor("the computer's backup to be listed again") {
        assertEquals("Try again opened the system folder picker instead of the computer's backups", 0, folderPicker.hits)
        exists(hasTestTag(TestTags.LOCAL_BACKUP_RESTORE_RESTORE_BUTTON))
      }
      click(hasTestTag(TestTags.LOCAL_BACKUP_RESTORE_RESTORE_BUTTON))
      // The app may ask for the key again or reuse the one that already opened this backup.
      waitFor("the restore to start again") {
        exists(hasTestTag(TestTags.ENTER_AEP_INPUT)) || exists(hasTestTag(TestTags.PIN_CREATION_SCREEN))
      }
      if (exists(hasTestTag(TestTags.ENTER_AEP_INPUT))) enterRecoveryKey(flow.seed.aep)

      flow.finishRegistration()
      assertEquals("System folder pickers opened", 0, folderPicker.hits)
    } finally {
      instrumentation.removeMonitor(folderPicker)
    }
    restoreMedia()
    assertRestored(flow.seed)
    flow.assertServiceAcceptsPhone()
  }

  @Test
  fun restoreFromComputer() = freshRegistration { flow ->
    flow.openComputerPicker()
    chooseFoundBackup()
    enterRecoveryKey(flow.seed.aep)
    flow.finishRegistration()

    restoreMedia()
    assertRestored(flow.seed)
    flow.assertServiceAcceptsPhone()
    publish("result.json", JSONObject().put("restorePid", Process.myPid()).toString())
  }

  @Test
  fun verifyAfterRestart() {
    val restorePid = JSONObject(File(exchange, "result.json").readText()).getInt("restorePid")
    assertNotEquals("The app was not restarted", restorePid, Process.myPid())
    assertRestored(readSeed())
  }

  private inner class Flow(val scenario: ActivityScenario<RegistrationActivity>, val network: FreshRestoreNetworkController, val seed: FreshRestoreSeed) {
    /** Goes from the first screen to the scanner, which receives the offer at once in place of a camera frame. */
    fun openComputerPicker() {
      click(hasTestTag(TestTags.WELCOME_RESTORE_OR_TRANSFER_BUTTON))
      click(hasTestTag(TestTags.WELCOME_RESTORE_NO_OLD_PHONE_BUTTON))
      click(hasTestTag(TestTags.ARCHIVE_RESTORE_SELECTION_FROM_BACKUP_FOLDER))
      enterPhoneNumber(seed.e164)
      waitForNode("the restore source choices", hasTestTag(TestTags.LOCAL_BACKUP_RESTORE_SELECT_FOLDER_BUTTON))
      click(hasText(context.getString(R.string.BarkupQr__restore)) and hasClickAction())
      waitForText(context.getString(R.string.BarkupQr__scan_restore))
      val payload = readOffer()
      onView(isAssignableFrom(QrScannerView::class.java)).inRoot(isDialog()).check { view, error ->
        if (error != null) throw error
        val scans = (view as QrScannerView).qrData as PublishSubject<String>
        check(scans.hasObservers())
        scans.onNext(payload)
      }
    }

    /** Declines a PIN, which is the last question after a restore, and waits for the registration screens to close. */
    fun finishRegistration() {
      waitForNode("the PIN screen after the restore", hasTestTag(TestTags.PIN_CREATION_SCREEN), HOST_TIMEOUT_MS)
      click(hasTestTag(TestTags.PIN_CREATION_MENU_BUTTON))
      click(hasTestTag(TestTags.PIN_CREATION_DISABLE_PIN_MENU_ITEM))
      click(hasTestTag(Dialogs.TEST_TAG_ALERT_DIALOG_CONFIRM_BUTTON))
      waitFor("registration to finish") { scenario.state == Lifecycle.State.DESTROYED }
    }

    fun assertServiceAcceptsPhone() {
      assertEquals("Registration requests", 1, network.registerCalls)
      assertTrue(
        "The phone kept a different service password than its latest registration set (${network.registerCalls} registrations)",
        SignalStore.account.servicePassword == network.acceptedPassword
      )
    }
  }

  private var activeNetwork: FreshRestoreNetworkController? = null

  private fun freshRegistration(pauseAtRegistration: Boolean = false, block: (Flow) -> Unit) {
    val seed = readSeed()
    assertFreshInstallation(seed)
    // As in SignalActivityRule, local registration can start the foreground message service.
    NotificationChannels.getInstance()
    (RegistrationPermissions.getRequiredPermissions(context) + Manifest.permission.CAMERA).forEach {
      instrumentation.uiAutomation.grantRuntimePermission(context.packageName, it)
    }

    // SignalInstrumentationApplicationContext replaces application startup and omits registration.
    val controller = AppRegistrationNetworkController(context, AppDependencies.registrationApiV2)
    val network = FreshRestoreNetworkController(controller, seed) {
      if (pauseAtRegistration) {
        publish("at-registration", "")
        withTimeoutOrNull(HOST_TIMEOUT_MS) {
          while (!File(exchange, "continue").exists()) delay(POLL_MS)
          true
        } ?: error("The host did not create \"continue\"")
      }
    }
    try {
      RegistrationDependencies.provide(registrationDependencies(network))
      activeNetwork = network
      ActivityScenario.launch<RegistrationActivity>(RegistrationActivity.createIntent(context)).use { block(Flow(it, network, seed)) }
      assertNull(network.problem)
    } finally {
      activeNetwork = null
    }
  }

  private fun registrationDependencies(network: FreshRestoreNetworkController) = RegistrationDependencies(
    networkController = network,
    storageController = AppRegistrationStorageController(context),
    isLinkAndSyncAvailable = false,
    isPhoneNumberlessRegistrationAvailable = false,
    isGooglePlayBillingAvailable = false,
    webAuthnRelyingPartyId = "example.invalid",
    sensitiveLogger = null,
    debugLogCallback = null,
    networkEnableCallback = network::enableNetworkForRegistration,
    proxyConfigCallback = null,
    contactSupportController = null
  )

  private fun enterPhoneNumber(e164: String) {
    val field = hasTestTag(TestTags.PHONE_NUMBER_PHONE_FIELD)
    waitForNode("the phone number field", field)
    // The screen may still be filling in the emulator's own number, so replace the text until ours has stayed.
    waitFor("the phone number to be entered") {
      val shown = compose.onNode(field).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty().filter(Char::isDigit)
      val entered = shown.length >= 10 && e164.endsWith(shown)
      if (!entered) compose.onNode(field).performTextReplacement(e164)
      entered
    }
    click(hasTestTag(TestTags.PHONE_NUMBER_NEXT_BUTTON))
    click(hasTestTag(Dialogs.TEST_TAG_ALERT_DIALOG_CONFIRM_BUTTON))
  }

  private fun chooseFoundBackup() {
    waitForNode("the computer's backup", hasTestTag(TestTags.LOCAL_BACKUP_RESTORE_BACKUP_INFO_CARD))
    click(hasTestTag(TestTags.LOCAL_BACKUP_RESTORE_RESTORE_BUTTON))
  }

  private fun enterRecoveryKey(key: String) {
    val field = hasTestTag(TestTags.ENTER_AEP_INPUT)
    waitForNode("the recovery key field", field)
    compose.onNode(field).performTextReplacement(key)
    click(hasTestTag(TestTags.ENTER_AEP_NEXT_BUTTON))
  }

  private fun assertFreshInstallation(seed: FreshRestoreSeed) {
    assertFalse("The app is already registered", SignalStore.account.isRegistered)
    assertNull(SignalStore.account.aci)
    assertNull(SignalStore.account.pni)
    assertTrue("The app already has a phone number", SignalStore.account.e164 == null)
    assertTrue("The app already has the recovery key", SignalStore.account.accountEntropyPoolOrNull?.value != seed.aep)
    assertNull("A registration is already in progress", SignalStore.registration.inProgressRegistrationDataBlobUri)
    assertFalse("The app is already paired", CollieRemoteArchiveJob.isEnabled())
    assertNothingImported()
  }

  private fun assertStillUnregistered(flow: Flow) {
    assertEquals("Registration requests", 0, flow.network.registerCalls)
    assertFalse("The app registered", SignalStore.account.isRegistered)
  }

  private fun assertNothingImported() {
    assertEquals("Message rows", 0, countRows(MessageTable.TABLE_NAME))
    assertEquals("Attachment rows", 0, countRows(AttachmentTable.TABLE_NAME))
    assertEquals("Media restore jobs", 0, AppDependencies.jobManager.find { it.factoryKey == LocalBackupRestoreMediaJob.KEY }.size)
  }

  private fun countRows(table: String): Int {
    return SignalDatabase.rawDatabase.rawQuery("SELECT COUNT(*) FROM $table").use {
      it.moveToFirst()
      it.getInt(0)
    }
  }

  /** Runs only the jobs that the import queued. The general job loop would also run the jobs that registration queued. */
  private fun restoreMedia() {
    runJob(awaitJob("the media restore job") { it.factoryKey == LocalBackupRestoreMediaJob.KEY })
    val attachments = AppDependencies.jobManager.find { it.factoryKey == RestoreLocalAttachmentJob.KEY }
    assertEquals("Attachments to restore", 1, attachments.size)
    attachments.forEach { runJob(it.id) }
  }

  private fun assertRestored(seed: FreshRestoreSeed) {
    assertTrue("The account is not registered", SignalStore.account.isRegistered)
    assertTrue("The restored account differs", SignalStore.account.requireAci().toString() == seed.aci)
    assertTrue("The restored phone number identity differs", SignalStore.account.requirePni().toStringWithoutPrefix() == seed.pni)
    assertTrue("The restored phone number differs", SignalStore.account.e164 == seed.e164)
    assertTrue("The restored recovery key differs", SignalStore.account.accountEntropyPoolOrNull?.value == seed.aep)

    val messages = SignalDatabase.messages.getMessagesBySentTimestamp(seed.sentTimestamp)
    assertEquals("Restored messages", 1, messages.size)
    assertTrue("The restored message text differs", messages.single().body == seed.body)

    val attachments = SignalDatabase.attachments.getAttachmentsForMessage(messages.single().id)
    assertEquals("Restored attachments", 1, attachments.size)
    assertEquals(seed.attachmentContentType, attachments.single().contentType)
    val bytes = SignalDatabase.attachments.getAttachmentStream(attachments.single().attachmentId, 0).use { it.readBytes() }
    assertEquals("Restored attachment size", seed.attachmentSize, bytes.size.toLong())
    assertEquals("Restored attachment SHA-256", seed.attachmentSha256, sha256(bytes))
  }

  private fun awaitJob(description: String, matches: (JobSpec) -> Boolean): String {
    val deadline = SystemClock.elapsedRealtime() + STEP_TIMEOUT_MS
    while (SystemClock.elapsedRealtime() < deadline) {
      AppDependencies.jobManager.find { matches(it) }.singleOrNull()?.let { return it.id }
      SystemClock.sleep(POLL_MS)
    }
    throw AssertionError("The app did not queue $description")
  }

  private fun runJob(id: String) {
    val kind = AppDependencies.jobManager.find { it.id == id }.single().factoryKey
    val finished = CountDownLatch(1)
    val result = AtomicReference<JobTracker.JobState>()
    val listener = JobTracker.JobListener { _, state ->
      if (state.isComplete) {
        result.set(state)
        finished.countDown()
      }
    }
    AppDependencies.jobManager.addListener(JobTracker.JobFilter { it.id == id }, listener)
    try {
      AppDependencies.jobManager.startSingleJobTestRunner(app, id)
      assertTrue("$kind did not finish. Waiting for: ${BarkupConditions.waiting.value?.second}", finished.await(HOST_TIMEOUT_MS, TimeUnit.MILLISECONDS))
      assertEquals(kind, JobTracker.JobState.SUCCESS, result.get())
    } finally {
      AppDependencies.jobManager.removeListener(listener)
    }
  }

  private fun exists(matcher: SemanticsMatcher): Boolean {
    return compose.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
  }

  private fun assertAbsent(matcher: SemanticsMatcher) = assertFalse("Unexpectedly on screen: ${matcher.description}", exists(matcher))

  private fun waitForText(text: String, timeoutMs: Long = STEP_TIMEOUT_MS) = waitForNode("\"$text\"", hasText(text), timeoutMs)

  private fun waitForNode(description: String, matcher: SemanticsMatcher, timeoutMs: Long = STEP_TIMEOUT_MS) {
    waitFor(description, timeoutMs) { exists(matcher) }
  }

  private fun waitFor(description: String, timeoutMs: Long = STEP_TIMEOUT_MS, condition: () -> Boolean) {
    try {
      compose.waitUntil(timeoutMs) {
        assertNull(activeNetwork?.problem)
        condition()
      }
    } catch (e: ComposeTimeoutException) {
      val tags = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag), useUnmergedTree = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false)
        .map { it.config[SemanticsProperties.TestTag] }.filter { it.matches(Regex("[a-zA-Z_./-]{1,80}")) }
      throw AssertionError("Timed out waiting for $description. Visible controls: $tags", e)
    }
  }

  private fun click(matcher: SemanticsMatcher) {
    waitForNode("an enabled ${matcher.description}", matcher and isEnabled())
    val node = compose.onNode(matcher)
    // Some controls are in a scrolling column on small screens and in a fixed footer on others.
    try {
      node.performScrollTo()
    } catch (_: AssertionError) {
    }
    node.performClick()
  }

  private fun readOffer(): String = File(exchange, "offer.json").readText()

  private fun readSeed(): FreshRestoreSeed = FreshRestoreSeed.parse(File(exchange, "account.json").readText())

  /** The host polls for these files, so each one appears complete. */
  private fun publish(name: String, text: String) {
    exchange.mkdirs()
    val partial = File(exchange, "$name.partial")
    partial.writeText(text)
    check(partial.renameTo(File(exchange, name))) { "Could not write $name for the host" }
  }

  private fun awaitHostFile(name: String) {
    val deadline = SystemClock.elapsedRealtime() + HOST_TIMEOUT_MS
    while (!File(exchange, name).exists()) {
      if (SystemClock.elapsedRealtime() > deadline) throw AssertionError("The host did not create \"$name\"")
      SystemClock.sleep(POLL_MS)
    }
  }

  private fun sha256(bytes: ByteArray): String = Hex.toStringCondensed(CryptoUtil.sha256(bytes))

  private companion object {
    const val ATTACHMENT_TYPE = "application/pdf"
    const val ATTACHMENT_SIZE = 256 * 1024 + 7
    const val POLL_MS = 100L
    const val STEP_TIMEOUT_MS = 60_000L
    const val HOST_TIMEOUT_MS = 180_000L
  }
}
