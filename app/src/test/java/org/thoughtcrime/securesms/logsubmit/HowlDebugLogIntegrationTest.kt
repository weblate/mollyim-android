/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.remoteconfig.RemoteConfig
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.dependencies.AppRemoteConfigDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.logsubmit.howl.AgeBech32
import org.thoughtcrime.securesms.logsubmit.howl.HowlDebugLogClient
import org.thoughtcrime.securesms.logsubmit.howl.HowlDebugLogContract
import org.thoughtcrime.securesms.logsubmit.howl.HowlDebugLogSealer
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadError
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadReceipt
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadResult
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadUi
import org.thoughtcrime.securesms.net.Networking
import org.thoughtcrime.securesms.net.SocksProxy
import org.thoughtcrime.securesms.testutil.LogRecorder
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.ZoneOffset
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class HowlDebugLogIntegrationTest {

  private var wasUnderTest = false
  private var previousNetworkEnabled = false
  private var previousSocksProxy: SocksProxy? = null
  private lateinit var context: Application

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    wasUnderTest = RemoteConfig.underTest
    previousNetworkEnabled = Networking.isEnabled
    previousSocksProxy = Networking.socksProxy
    Networking.isEnabled = true
    Networking.socksProxy = null
    SignalStore.testInject(null)
    RemoteConfig.initDependencies(AppRemoteConfigDependencies)
    RemoteConfig.initialized = false
    RemoteConfig.underTest = true
    Log.initialize(LogRecorder())
  }

  @After
  fun tearDown() {
    Networking.isEnabled = previousNetworkEnabled
    Networking.socksProxy = previousSocksProxy
    SignalStore.testInject(null)
    RemoteConfig.initialized = false
    RemoteConfig.underTest = wasUnderTest
  }

  private fun generateRecipientAndIdentity(): Pair<String, String> {
    val pair = try {
      ECKeyPair.generate()
    } catch (error: UnsatisfiedLinkError) {
      if (error.message?.contains("no signal_jni in java.library.path") != true) throw error
      assumeNoException("Host libsignal JNI is unavailable", error)
      throw error
    }
    return AgeBech32.encodeRecipient(pair.publicKey.serialize().copyOfRange(1, 33)) to
      AgeBech32.encodeIdentity(pair.privateKey.serialize())
  }

  @Test
  fun `howlEncryptedDebugLogs flag matches TRAILBLAZER_BETA edition`() {
    assertEquals(BuildConfig.TRAILBLAZER_BETA, CollieFlags.howlEncryptedDebugLogs)
  }

  @Test
  fun `repository fails closed when Beta flag is disabled or app is locked, and seals end-to-end when enabled and unlocked`() {
    val (recipient, identity) = generateRecipientAndIdentity()
    val config = HowlDebugLogContract.validateConfig("https://howl.example", recipient, "beta-key")

    var uploadedBytes: ByteArray? = null
    val logReads = AtomicInteger(0)
    val mockHttp = OkHttpClient.Builder()
      .followRedirects(false)
      .followSslRedirects(false)
      .addInterceptor { chain ->
        val buf = Buffer()
        chain.request().body!!.writeTo(buf)
        uploadedBytes = buf.readByteArray()
        Response.Builder()
          .request(chain.request())
          .protocol(Protocol.HTTP_1_1)
          .code(201)
          .message("Created")
          .body("""{"id":"collie-log-1234567890abcdefghij","expires_at":1799000000}""".toResponseBody("application/json".toMediaType()))
          .build()
      }
      .build()

    fun makeRepo(enabled: Boolean, locked: Boolean = false, allowLoopbackHttp: Boolean = false) = SubmitDebugLogRepository(
      context,
      DirectExecutorService(),
      DirectExecutorService(),
      {
        logReads.incrementAndGet()
        listOf(SimpleLogLine("===== SYSINFO =====", LogLine.Style.NONE, LogLine.Placeholder.NONE))
      },
      { out, _ ->
        val line = "2026-12-16 I Collie: scrubbed diagnostic line\n".toByteArray(StandardCharsets.UTF_8)
        out.write(line)
        line.size.toLong()
      },
      { _, file -> Uri.fromFile(file) },
      { HowlDebugLogClient(mockHttp, allowLoopbackHttp = allowLoopbackHttp) },
      { enabled },
      { locked },
      allowLoopbackHttp
    )

    // Stable / disabled gate: must never read logs or touch network.
    val disabledResult = makeRepo(enabled = false, locked = false).uploadEncryptedLogToHowlSync(config, System.currentTimeMillis())
    assertFalse(disabledResult.isSuccess)
    assertEquals(HowlUploadError.FEATURE_DISABLED, disabledResult.error)
    assertEquals(0, logReads.get())
    assertNull("Disabled gate must never invoke HTTP transport", uploadedBytes)

    // Locked gate: must never read logs or touch network even when Beta flag is enabled.
    val lockedResult = makeRepo(enabled = true, locked = true).uploadEncryptedLogToHowlSync(config, System.currentTimeMillis())
    assertFalse(lockedResult.isSuccess)
    assertEquals(HowlUploadError.FEATURE_DISABLED, lockedResult.error)
    assertEquals(0, logReads.get())
    assertNull("Locked gate must never invoke HTTP transport", uploadedBytes)

    // Loopback HTTP config must be rejected before sealing when allowLoopbackHttp is false.
    val loopbackConfig = HowlDebugLogContract.validateConfig("http://127.0.0.1:8080", recipient, "beta-key", allowLoopbackHttp = true)
    val loopbackResult = makeRepo(enabled = true, locked = false, allowLoopbackHttp = false)
      .uploadEncryptedLogToHowlSync(loopbackConfig, System.currentTimeMillis())
    assertFalse(loopbackResult.isSuccess)
    assertEquals(HowlUploadError.INVALID_CONFIG, loopbackResult.error)
    assertEquals(0, logReads.get())
    assertNull(uploadedBytes)

    // Beta / enabled + unlocked gate: scrubs, gzips, seals age v1 X25519, uploads, and returns receipt.
    val enabledResult = makeRepo(enabled = true, locked = false).uploadEncryptedLogToHowlSync(config, System.currentTimeMillis())
    assertTrue(enabledResult.isSuccess)
    assertNotNull(enabledResult.receipt)
    assertEquals("collie-log-1234567890abcdefghij", enabledResult.receipt!!.id)
    assertEquals(1799000000L, enabledResult.receipt!!.expiresAtSeconds)
    assertEquals(1, logReads.get())
    val ciphertext = checkNotNull(uploadedBytes)
    assertFalse(String(ciphertext, StandardCharsets.ISO_8859_1).contains("scrubbed diagnostic line"))
    val plaintext = String(HowlDebugLogSealer.decryptAndDecompress(identity, ciphertext), StandardCharsets.UTF_8)
    assertEquals("===== SYSINFO =====\n2026-12-16 I Collie: scrubbed diagnostic line\n", plaintext)
  }

  @Test
  fun `repository checks networking before sealing and classifies local log-read IOException as SEALING_ERROR`() {
    val recipient = AgeBech32.encodeRecipient(ByteArray(32) { (it + 11).toByte() })
    val config = HowlDebugLogContract.validateConfig("https://howl.example", recipient, "key-1")
    val logReads = AtomicInteger(0)
    val clientCreations = AtomicInteger(0)

    val failingLogRepo = SubmitDebugLogRepository(
      context,
      DirectExecutorService(),
      DirectExecutorService(),
      {
        logReads.incrementAndGet()
        listOf(SimpleLogLine("===== SYSINFO =====", LogLine.Style.NONE, LogLine.Placeholder.NONE))
      },
      { _, _ -> throw IOException("local log database read error") },
      { _, file -> Uri.fromFile(file) },
      {
        clientCreations.incrementAndGet()
        HowlDebugLogClient(OkHttpClient())
      },
      { true },
      { false },
      false
    )

    // Disabled network fails BEFORE reading/sealing logs.
    Networking.isEnabled = false
    val disabledNet = failingLogRepo.uploadEncryptedLogToHowlSync(config, System.currentTimeMillis())
    assertEquals(HowlUploadError.NETWORK_ERROR, disabledNet.error)
    assertEquals(0, logReads.get())
    assertEquals(0, clientCreations.get())

    // DUMMY_PROXY fails BEFORE reading/sealing logs.
    Networking.isEnabled = true
    Networking.socksProxy = SocksProxy("127.0.0.1", SocksProxy.INVALID_PORT)
    val dummyProxy = failingLogRepo.uploadEncryptedLogToHowlSync(config, System.currentTimeMillis())
    assertEquals(HowlUploadError.NETWORK_ERROR, dummyProxy.error)
    assertEquals(0, logReads.get())
    assertEquals(0, clientCreations.get())

    // Local IOException during log reading maps to SEALING_ERROR (not NETWORK_ERROR).
    Networking.socksProxy = null
    val sealingErr = failingLogRepo.uploadEncryptedLogToHowlSync(config, System.currentTimeMillis())
    assertEquals(HowlUploadError.SEALING_ERROR, sealingErr.error)
    assertEquals(1, logReads.get())
    assertEquals(0, clientCreations.get())

    // uploadEncryptedLogToHowl always invokes callback even when an unexpected exception escapes.
    val throwingRepo = SubmitDebugLogRepository(
      context,
      DirectExecutorService(),
      DirectExecutorService(),
      { emptyList() },
      { _, _ -> 0L },
      { _, file -> Uri.fromFile(file) },
      { HowlDebugLogClient(OkHttpClient()) },
      { throw IllegalStateException("unexpected supplier crash") },
      { false },
      false
    )
    val callbackResult = AtomicReference<HowlUploadResult>()
    throwingRepo.uploadEncryptedLogToHowl(config, System.currentTimeMillis()) { result ->
      callbackResult.set(result)
    }
    assertEquals(HowlUploadError.SEALING_ERROR, callbackResult.get()?.error)
  }

  @Test
  fun `uploadEncryptedLogToHowl cancel handle aborts pre-upload sealing before touching HTTP client`() {
    val (recipient, _) = generateRecipientAndIdentity()
    val config = HowlDebugLogContract.validateConfig("https://howl.example", recipient, "key-1")
    val enteredSealing = CountDownLatch(1)
    val releaseSealing = CountDownLatch(1)
    val callbackResult = AtomicReference<HowlUploadResult>()
    val callbackDone = CountDownLatch(1)
    val uploadCalls = AtomicInteger(0)

    val executor = Executors.newSingleThreadExecutor()
    try {
      val mockHttp = OkHttpClient.Builder()
        .addInterceptor {
          uploadCalls.incrementAndGet()
          throw AssertionError("HTTP upload must not execute after pre-upload cancellation")
        }
        .build()

      val repo = SubmitDebugLogRepository(
        context,
        DirectExecutorService(),
        executor,
        { listOf(SimpleLogLine("===== SYSINFO =====", LogLine.Style.NONE, LogLine.Placeholder.NONE)) },
        { out, _ ->
          enteredSealing.countDown()
          try {
            releaseSealing.await(10, TimeUnit.SECONDS)
          } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
          }
          val bytes = "log line\n".toByteArray(StandardCharsets.UTF_8)
          out.write(bytes)
          bytes.size.toLong()
        },
        { _, file -> Uri.fromFile(file) },
        { HowlDebugLogClient(mockHttp) },
        { true },
        { false },
        false
      )

      val cancelHandle = repo.uploadEncryptedLogToHowl(config, System.currentTimeMillis()) { result ->
        callbackResult.set(result)
        callbackDone.countDown()
      }

      assertTrue(enteredSealing.await(10, TimeUnit.SECONDS))
      cancelHandle.run()
      releaseSealing.countDown()

      assertTrue(callbackDone.await(10, TimeUnit.SECONDS))
      assertEquals(HowlUploadError.CANCELLED, callbackResult.get()?.error)
      assertEquals(0, uploadCalls.get())
    } finally {
      releaseSealing.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun `viewModel gates Howl upload on Beta flag and lock state, preserves lastHowlConfig on single-flight reject, cancels onCleared, and surfaces receipt or error`() {
    val recipient = AgeBech32.encodeRecipient(ByteArray(32) { (it + 7).toByte() })
    val config = HowlDebugLogContract.validateConfig("https://howl.example", recipient, "key-1")
    val otherConfig = HowlDebugLogContract.validateConfig("https://other.example", recipient, "key-2")
    val receipt = HowlUploadReceipt("collie-log-abcdefghijklmnopqrst", 1799000000L, 2048L, "howl.example")

    // Default Stable build gate: no-op.
    val stableRepo = mockk<SubmitDebugLogRepository>(relaxed = true)
    val defaultViewModel = SubmitDebugLogViewModel(stableRepo)
    defaultViewModel.onHowlUploadRequested(config)
    shadowOf(Looper.getMainLooper()).idle()
    if (!BuildConfig.TRAILBLAZER_BETA) {
      verify(exactly = 0) { stableRepo.uploadEncryptedLogToHowl(any(), any(), any()) }
      assertNull(defaultViewModel.howlReceipt.value)
      assertNull(defaultViewModel.lastHowlConfig)
    }

    // Locked state: no-op even when Beta flag is enabled.
    val lockedRepo = mockk<SubmitDebugLogRepository>(relaxed = true)
    val lockedViewModel = SubmitDebugLogViewModel(
      lockedRepo,
      { true },
      { false },
      { mockk(relaxed = true) },
      {},
      { 1_000L },
      { true }
    )
    lockedViewModel.onHowlUploadRequested(config)
    shadowOf(Looper.getMainLooper()).idle()
    verify(exactly = 0) { lockedRepo.uploadEncryptedLogToHowl(any(), any(), any()) }
    assertNull(lockedViewModel.lastHowlConfig)

    // Beta-enabled + unlocked path: transitions EXPORTING -> NORMAL and blocks concurrent save/share while in flight.
    val betaRepo = mockk<SubmitDebugLogRepository>(relaxed = true)
    var pendingCallback: Consumer<HowlUploadResult>? = null
    val cancelCount = AtomicInteger(0)
    every { betaRepo.uploadEncryptedLogToHowl(eq(config), any(), any()) } answers {
      pendingCallback = arg(2)
      Runnable { cancelCount.incrementAndGet() }
    }

    val betaViewModel = SubmitDebugLogViewModel(
      betaRepo,
      { false },
      { false },
      { mockk(relaxed = true) },
      {},
      { 1_000L },
      { true }
    )
    betaViewModel.onHowlUploadRequested(config)
    shadowOf(Looper.getMainLooper()).idle()

    assertEquals(SubmitDebugLogViewModel.Mode.EXPORTING, betaViewModel.mode.value)
    assertEquals(config, betaViewModel.lastHowlConfig)

    // Concurrent share / second upload with different config must be ignored AND must not overwrite lastHowlConfig.
    betaViewModel.onShareClicked()
    betaViewModel.onHowlUploadRequested(otherConfig)
    verify(exactly = 1) { betaRepo.uploadEncryptedLogToHowl(eq(config), any(), any()) }
    verify(exactly = 0) { betaRepo.uploadEncryptedLogToHowl(eq(otherConfig), any(), any()) }
    verify(exactly = 0) { betaRepo.exportLogForSharing(any(), any()) }
    assertEquals(config, betaViewModel.lastHowlConfig)

    pendingCallback!!.accept(HowlUploadResult.success(receipt))
    shadowOf(Looper.getMainLooper()).idle()

    assertEquals(receipt, betaViewModel.howlReceipt.value)
    assertEquals(SubmitDebugLogViewModel.Mode.NORMAL, betaViewModel.mode.value)
    assertNull(betaViewModel.errorMessageRes.value)
    assertEquals(0, cancelCount.get())

    // Failure maps to specific inline error resource.
    every { betaRepo.uploadEncryptedLogToHowl(eq(config), any(), any()) } answers {
      arg<Consumer<HowlUploadResult>>(2).accept(HowlUploadResult.failure(HowlUploadError.PAYLOAD_TOO_LARGE))
      Runnable { cancelCount.incrementAndGet() }
    }
    betaViewModel.onHowlUploadRequested(config)
    shadowOf(Looper.getMainLooper()).idle()

    assertEquals(R.string.CollieHowlDebugLog__error_too_large, betaViewModel.errorMessageRes.value)
    assertEquals(SubmitDebugLogViewModel.Mode.NORMAL, betaViewModel.mode.value)

    // Leaving the screen (onCleared) cancels any active Howl upload handle.
    val inflightCanceled = AtomicBoolean(false)
    every { betaRepo.uploadEncryptedLogToHowl(eq(config), any(), any()) } answers {
      Runnable { inflightCanceled.set(true) }
    }
    betaViewModel.onHowlUploadRequested(config)
    shadowOf(Looper.getMainLooper()).idle()
    assertEquals(SubmitDebugLogViewModel.Mode.EXPORTING, betaViewModel.mode.value)

    betaViewModel.onCleared()
    assertTrue("ViewModel.onCleared() must cancel the in-flight Howl upload", inflightCanceled.get())
  }

  @Test
  fun `HowlUploadUi formats receipt details and error mapping cleanly`() {
    val receipt = HowlUploadReceipt("collie-log-1234567890abcdefghij", 1798765432L, 4096L, "howl.example")
    assertEquals(
      "ID: collie-log-1234567890abcdefghij\nExpires: 2027-01-01T01:03:52Z",
      HowlUploadUi.formatReceiptForClipboard(receipt)
    )
    assertEquals("2027-01-01 01:03", HowlUploadUi.formatExpiryLocal(1798765432L, ZoneOffset.UTC))
    assertEquals(R.string.CollieHowlDebugLog__error_too_large, HowlUploadUi.errorMessageRes(HowlUploadError.PAYLOAD_TOO_LARGE))
    assertEquals(R.string.CollieHowlDebugLog__error_redirect, HowlUploadUi.errorMessageRes(HowlUploadError.REDIRECT_REJECTED))
    assertEquals(R.string.CollieHowlDebugLog__error_rate_limited, HowlUploadUi.errorMessageRes(HowlUploadError.RATE_LIMITED))
    assertEquals(R.string.CollieHowlDebugLog__error_quota, HowlUploadUi.errorMessageRes(HowlUploadError.SERVER_QUOTA_EXCEEDED))
    assertEquals(R.string.CollieHowlDebugLog__error_network, HowlUploadUi.errorMessageRes(HowlUploadError.NETWORK_ERROR))
    assertEquals(R.string.CollieHowlDebugLog__error_invalid_config, HowlUploadUi.errorMessageRes(HowlUploadError.INVALID_CONFIG))
    assertEquals(R.string.CollieHowlDebugLog__error_upload, HowlUploadUi.errorMessageRes(HowlUploadError.HTTP_ERROR))
    assertEquals(R.string.CollieHowlDebugLog__error_upload, HowlUploadUi.errorMessageRes(HowlUploadError.SEALING_ERROR))

    if (!BuildConfig.TRAILBLAZER_BETA) {
      assertNull(HowlUploadUi.showUploadDialog(context, null) {})
    }
  }

  private class DirectExecutorService : AbstractExecutorService() {
    @Volatile
    private var shutdown = false

    override fun shutdown() { shutdown = true }
    override fun shutdownNow(): MutableList<Runnable> { shutdown = true; return mutableListOf() }
    override fun isShutdown(): Boolean = shutdown
    override fun isTerminated(): Boolean = shutdown
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
    override fun execute(command: Runnable) { command.run() }
  }
}
