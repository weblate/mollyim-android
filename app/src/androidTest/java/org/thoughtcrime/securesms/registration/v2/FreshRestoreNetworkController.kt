/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.registration.v2

import kotlinx.coroutines.awaitCancellation
import org.signal.core.models.AccountEntropyPool
import org.signal.core.models.ServiceId.ACI
import org.signal.libsignal.net.RequestResult
import org.signal.libsignal.zkgroup.receipts.ReceiptCredentialPresentation
import org.signal.network.api.RegistrationApiV2.AccountAttributes
import org.signal.network.api.RegistrationApiV2.PreKeyCollection
import org.signal.network.api.RegistrationApiV2.RegisterAccountError
import org.signal.network.api.RegistrationApiV2.RegisterAccountResponse
import org.signal.registration.NetworkController
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/**
 * Stands in for the Signal service while a synthetic account is registered again. It knows one account and one
 * recovery password, as the service would.
 *
 * Any call that the restore flow should not make is kept in [problem] and never answered, so the test can fail with
 * the name of the method. Throwing here would only crash the app's process. No argument is ever kept or logged.
 */
internal class FreshRestoreNetworkController private constructor(
  private val real: NetworkController,
  private val seed: FreshRestoreSeed,
  private val beforeFirstAnswer: suspend () -> Unit,
  private val problems: CopyOnWriteArrayList<String>
) : NetworkController by rejectEverything(problems) {

  constructor(real: NetworkController, seed: FreshRestoreSeed, beforeFirstAnswer: suspend () -> Unit = {}) :
    this(real, seed, beforeFirstAnswer, CopyOnWriteArrayList())

  private val calls = AtomicInteger()

  val problem: String? get() = problems.firstOrNull()
  val registerCalls: Int get() = calls.get()

  /** The service only accepts the password from the latest registration. */
  @Volatile
  var acceptedPassword: String? = null
    private set

  override fun enableNetworkForRegistration() = real.enableNetworkForRegistration()

  override suspend fun getFcmToken(): String? = null

  override suspend fun enqueueAccountAttributesSyncJob() = Unit

  override suspend fun enqueueSvrGuessResetJobIfPossible(): Boolean = false

  override suspend fun registerAccount(
    e164: String?,
    password: String,
    sessionId: String?,
    recoveryPassword: String?,
    receiptCredentialPresentation: ReceiptCredentialPresentation?,
    attributes: AccountAttributes,
    aciPreKeys: PreKeyCollection,
    pniPreKeys: PreKeyCollection?,
    fcmToken: String?,
    skipDeviceTransfer: Boolean,
    aci: ACI?,
    totp: Int?,
    webAuthnResponse: String?
  ): RequestResult<RegisterAccountResponse, RegisterAccountError> {
    val call = calls.incrementAndGet()
    val expectedRecoveryPassword = AccountEntropyPool(seed.aep).deriveMasterKey().deriveRegistrationRecoveryPassword()
    if (e164 != seed.e164) return reject("registerAccount was given another phone number")
    if (recoveryPassword != expectedRecoveryPassword) return reject("registerAccount was not given the account's recovery password")

    if (call == 1) {
      try {
        beforeFirstAnswer()
      } catch (e: IllegalStateException) {
        return reject(e.message ?: "The step before the registration answer failed")
      }
    }
    acceptedPassword = password
    return RequestResult.Success(
      RegisterAccountResponse(
        aci = seed.aci,
        pni = seed.pni,
        e164 = seed.e164,
        usernameHash = null,
        usernameLinkHandle = null,
        storageCapable = false,
        entitlements = null,
        reregistration = true
      )
    )
  }

  private suspend fun reject(message: String): Nothing {
    problems += message
    awaitCancellation()
  }

  private companion object {
    fun rejectEverything(problems: MutableList<String>): NetworkController {
      val handler = InvocationHandler { _, method, arguments ->
        problems += "Unexpected Signal network call: ${method.name}"
        if (arguments?.lastOrNull() is Continuation<*>) COROUTINE_SUSPENDED else throw AssertionError(problems.last())
      }
      return Proxy.newProxyInstance(NetworkController::class.java.classLoader, arrayOf(NetworkController::class.java), handler) as NetworkController
    }
  }
}
