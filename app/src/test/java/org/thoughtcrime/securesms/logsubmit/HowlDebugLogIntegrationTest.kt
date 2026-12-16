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
import org.thoughtcrime.securesms.testutil.LogRecorder
import java.nio.charset.StandardCharsets
import java.time.ZoneOffset
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class HowlDebugLogIntegrationTest {

  private var wasUnderTest = false
  private lateinit var context: Application

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    wasUnderTest = RemoteConfig.underTest
    SignalStore.testInject(null)
    RemoteConfig.initDependencies(AppRemoteConfigDependencies)
    RemoteConfig.initialized = false
    RemoteConfig.underTest = true
    Log.initialize(LogRecorder())
  }

  @After
  fun tearDown() {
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
  fun `repository fails closed when Beta flag is disabled and seals end-to-end when enabled`() {
    val (recipient, identity) = generateRecipientAndIdentity()
    val config = HowlDebugLogContract.validateConfig("https://howl.example", recipient, "beta-key")

    var uploadedBytes: ByteArray? = null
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

    fun makeRepo(enabled: Boolean) = SubmitDebugLogRepository(
      context,
      DirectExecutorService(),
      DirectExecutorService(),
      { listOf(SimpleLogLine("===== SYSINFO =====", LogLine.Style.NONE, LogLine.Placeholder.NONE)) },
      { out, _ ->
        val line = "2026-12-16 I Collie: scrubbed diagnostic line\n".toByteArray(StandardCharsets.UTF_8)
        out.write(line)
        line.size.toLong()
      },
      { _, file -> Uri.fromFile(file) },
      { HowlDebugLogClient(mockHttp) },
      { enabled }
    )

    // Stable / disabled gate: must never touch network.
    val disabledResult = makeRepo(enabled = false).uploadEncryptedLogToHowlSync(config, System.currentTimeMillis())
    assertFalse(disabledResult.isSuccess)
    assertEquals(HowlUploadError.FEATURE_DISABLED, disabledResult.error)
    assertNull("Disabled gate must never invoke HTTP transport", uploadedBytes)

    // Beta / enabled gate: scrubs, gzips, seals age v1 X25519, uploads, and returns receipt.
    val enabledResult = makeRepo(enabled = true).uploadEncryptedLogToHowlSync(config, System.currentTimeMillis())
    assertTrue(enabledResult.isSuccess)
    assertNotNull(enabledResult.receipt)
    assertEquals("collie-log-1234567890abcdefghij", enabledResult.receipt!!.id)
    assertEquals(1799000000L, enabledResult.receipt!!.expiresAtSeconds)
    val ciphertext = checkNotNull(uploadedBytes)
    assertFalse(String(ciphertext, StandardCharsets.ISO_8859_1).contains("scrubbed diagnostic line"))
    val plaintext = String(HowlDebugLogSealer.decryptAndDecompress(identity, ciphertext), StandardCharsets.UTF_8)
    assertEquals("===== SYSINFO =====\n2026-12-16 I Collie: scrubbed diagnostic line\n", plaintext)
  }

  @Test
  fun `viewModel gates Howl upload on Beta flag, enforces single-flight, and surfaces receipt or error`() {
    val recipient = AgeBech32.encodeRecipient(ByteArray(32) { (it + 7).toByte() })
    val config = HowlDebugLogContract.validateConfig("https://howl.example", recipient, "key-1")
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

    // Beta-enabled path: transitions EXPORTING -> NORMAL and blocks concurrent save/share while in flight.
    val betaRepo = mockk<SubmitDebugLogRepository>(relaxed = true)
    var pendingCallback: Consumer<HowlUploadResult>? = null
    every { betaRepo.uploadEncryptedLogToHowl(eq(config), any(), any()) } answers {
      pendingCallback = arg(2)
    }

    val betaViewModel = SubmitDebugLogViewModel(betaRepo) { true }
    betaViewModel.onHowlUploadRequested(config)
    shadowOf(Looper.getMainLooper()).idle()

    assertEquals(SubmitDebugLogViewModel.Mode.EXPORTING, betaViewModel.mode.value)
    assertEquals(config, betaViewModel.lastHowlConfig)

    // Concurrent share / second upload must be ignored while in flight.
    betaViewModel.onShareClicked()
    betaViewModel.onHowlUploadRequested(config)
    verify(exactly = 1) { betaRepo.uploadEncryptedLogToHowl(eq(config), any(), any()) }
    verify(exactly = 0) { betaRepo.exportLogForSharing(any(), any()) }

    pendingCallback!!.accept(HowlUploadResult.success(receipt))
    shadowOf(Looper.getMainLooper()).idle()

    assertEquals(receipt, betaViewModel.howlReceipt.value)
    assertEquals(SubmitDebugLogViewModel.Mode.NORMAL, betaViewModel.mode.value)
    assertNull(betaViewModel.errorMessageRes.value)

    // Failure maps to specific inline error resource.
    every { betaRepo.uploadEncryptedLogToHowl(eq(config), any(), any()) } answers {
      arg<Consumer<HowlUploadResult>>(2).accept(HowlUploadResult.failure(HowlUploadError.PAYLOAD_TOO_LARGE))
    }
    betaViewModel.onHowlUploadRequested(config)
    shadowOf(Looper.getMainLooper()).idle()

    assertEquals(R.string.CollieHowlDebugLog__error_too_large, betaViewModel.errorMessageRes.value)
    assertEquals(SubmitDebugLogViewModel.Mode.NORMAL, betaViewModel.mode.value)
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
