/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.content.Context
import android.content.Intent
import android.os.UserManager
import androidx.annotation.VisibleForTesting
import org.signal.core.util.AppUtil
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.crypto.MasterSecretUtil
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.service.KeyCachingService
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Runtime entry point for `remote-control/v1` push commands and startup pending-erase recovery.
 *
 * All entry points fail closed when [CollieFlags.remoteRecovery] is disabled, during Android Direct
 * Boot before first user unlock, or when validation/persistence fails.
 */
object RemoteRecoveryHandler {

  private val TAG = Log.tag(RemoteRecoveryHandler::class.java)

  fun isDirectBootLocked(context: Context): Boolean {
    val userManager = context.getSystemService(UserManager::class.java) ?: return false
    return !userManager.isUserUnlocked
  }

  fun isPassphraseLockReady(context: Context): Boolean =
    MasterSecretUtil.isPassphraseInitialized(context) && PlainTextKeyValueStore.passphraseLockEnabled

  /**
   * Intercepts `remote-control/v1` payloads before the locked-state drop gate.
   * Returns `true` if the payload was consumed by remote-control handling (accepted or rejected
   * fail-closed) so it never falls through to wake/plaintext processing.
   */
  fun handleIncomingMessage(context: Context, message: PushMessage): Boolean {
    if (!CollieFlags.remoteRecovery) return false
    if (!RemoteRecoveryProtocol.isRemoteControlPayload(message.content)) return false

    if (!message.decrypted) {
      Log.w(TAG, "Rejected unencrypted remote-control/v1 payload.")
      return true
    }
    if (isDirectBootLocked(context)) {
      Log.w(TAG, "Rejected remote-control/v1 command during Direct Boot before user unlock.")
      return true
    }

    val now = System.currentTimeMillis() / 1000L
    handleDecryptedPayload(
      context = context,
      payloadBytes = message.content,
      now = now,
      passphraseReady = isPassphraseLockReady(context),
      expectedProduct = RemoteRecoveryProtocol.expectedProduct(),
      sealer = RemoteRecoveryStore.KeyStoreSealer,
      executeLock = { triggerAppLock(context) },
      executeErase = { AppUtil.clearAllDataAndRestart(context) },
    )
    return true
  }

  @JvmStatic
  fun resumePendingEraseIfAuthorized(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    if (isDirectBootLocked(context)) return
    if (!RemoteRecoveryStore.hasSealedState(context)) return

    val now = System.currentTimeMillis() / 1000L
    val pending = RemoteRecoveryStore.revalidatePendingErase(context, now) ?: return
    Log.w(TAG, "Resuming revalidated remote erase for command ${pending.commandId}.")
    AppUtil.clearAllDataAndRestart(context)
  }

  @VisibleForTesting
  internal fun handleDecryptedPayload(
    context: Context,
    payloadBytes: ByteArray,
    now: Long,
    passphraseReady: Boolean,
    expectedProduct: String,
    sealer: RemoteRecoveryStore.Sealer,
    executeLock: () -> Unit,
    executeErase: () -> Unit,
  ): RemoteRecoveryStore.CommandDecision {
    val decision = RemoteRecoveryStore.evaluateAndCommitCommand(
      context = context,
      payloadBytes = payloadBytes,
      now = now,
      passphraseReady = passphraseReady,
      expectedProduct = expectedProduct,
      sealer = sealer,
    )
    when (decision) {
      is RemoteRecoveryStore.CommandDecision.Rejected -> {
        Log.w(TAG, "Rejected remote-control/v1 command: ${decision.reason}")
      }
      is RemoteRecoveryStore.CommandDecision.ExecuteLock -> {
        Log.i(TAG, "Executing authorized remote lock for command ${decision.command.commandId}.")
        executeLock()
      }
      is RemoteRecoveryStore.CommandDecision.ExecuteErase -> {
        val verifiedPending = RemoteRecoveryStore.revalidatePendingErase(
          context = context,
          now = now,
          expectedProduct = expectedProduct,
          sealer = sealer,
        )
        if (verifiedPending != null && verifiedPending.commandId == decision.command.commandId) {
          Log.w(TAG, "Executing authorized remote erase for command ${verifiedPending.commandId}.")
          executeErase()
        } else {
          Log.w(TAG, "Aborted remote erase: pending-erase revalidation failed.")
        }
      }
    }
    return decision
  }

  private fun triggerAppLock(context: Context) {
    if (KeyCachingService.isLocked()) {
      Log.d(TAG, "App is already locked; remote lock validated and recorded.")
      return
    }
    val intent = Intent(context, KeyCachingService::class.java).apply {
      action = KeyCachingService.CLEAR_KEY_ACTION
    }
    try {
      context.startService(intent)
    } catch (e: IllegalStateException) {
      Log.w(TAG, "Background startService blocked for remote lock; invoking direct key clear.", e)
      KeyCachingService.clearKeyForRemoteRecovery(context)
    }
  }
}
