/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.content.Context
import androidx.core.util.AtomicFile
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.signal.core.util.logging.Log
import java.io.File
import java.security.MessageDigest

/**
 * Separately sealed, versioned verification receipt for an accepted `remote-control/v2` pending
 * erase command, stored outside the encrypted chat database.
 *
 * Uses two-phase staging (`collie-aux-receipt.staging` -> `collie-aux-receipt`) so a failed
 * replacement record write never destroys a previously committed valid receipt.
 * Never stores `pairingSecret` or any device private key.
 */
internal data class RemoteEraseReceipt(
  val version: Int = VERSION,
  val commitmentHex: String,
  val product: String,
  val installationId: String,
  val enrollmentGeneration: Long,
  val commandId: String,
  val action: RemoteRecoveryProtocol.Action,
  val deliveryMode: RemoteRecoveryProtocol.DeliveryMode,
  val controllerPublicKey: String,
  val commandFrame: String,
  val usableUntil: Long,
  val protectedRevision: String?,
) {

  sealed interface ReadResult {
    data object Missing : ReadResult
    data object Unreadable : ReadResult
    data class Loaded(val receipt: RemoteEraseReceipt) : ReadResult
  }

  sealed interface Verification {
    data object Valid : Verification
    /** All evidence is authentic, but the committed retry deadline has passed. */
    data object Expired : Verification
    data class Invalid(val reason: String) : Verification
  }

  fun verifyForRetry(
    record: RemoteEraseRecord,
    now: Long,
    expectedProduct: String,
    expectedRevision: String?,
  ): Verification {
    if (version != VERSION) return Verification.Invalid("unsupported_receipt_version")
    if (action != RemoteRecoveryProtocol.Action.ERASE) return Verification.Invalid("action_mismatch")
    if (product != expectedProduct) return Verification.Invalid("product_mismatch")
    if (record.pendingEraseId == null || record.pendingEraseId != commandId) return Verification.Invalid("command_mismatch")
    if (record.pendingEraseUntil != usableUntil) return Verification.Invalid("deadline_mismatch")
    if (record.handled.none { it.commandId == commandId }) return Verification.Invalid("missing_replay_membership")
    if (expectedRevision == null || protectedRevision != expectedRevision) return Verification.Invalid("revision_mismatch")

    val expectedDigest = record.digest(RemoteRecoveryProtocol.Action.ERASE)
    val receiptDigest = decodeHex(commitmentHex) ?: return Verification.Invalid("invalid_commitment")
    if (!MessageDigest.isEqual(expectedDigest, receiptDigest)) return Verification.Invalid("commitment_mismatch")

    if (record.clockHighWater > now + RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS) {
      return Verification.Invalid("clock_rollback")
    }

    val pubKey = RemoteRecoveryProtocol.parseCanonicalPublicKey(controllerPublicKey)
      ?: return Verification.Invalid("invalid_controller_key")
    val frame = RemoteRecoveryProtocol.decodeCanonicalBase64Url(commandFrame)?.takeIf { it.size > 64 }
      ?: return Verification.Invalid("invalid_command_frame")
    val transcript = frame.copyOf(frame.size - 64)
    val signature = frame.copyOfRange(frame.size - 64, frame.size)
    val decoded = when (val result = RemoteRecoveryProtocol.decodeTranscript(transcript)) {
      is RemoteRecoveryProtocol.TranscriptDecode.Ok -> result.command
      is RemoteRecoveryProtocol.TranscriptDecode.Error -> return Verification.Invalid(result.code)
    }
    if (decoded.action != RemoteRecoveryProtocol.Action.ERASE ||
      decoded.product != product ||
      decoded.installationId != installationId ||
      decoded.enrollmentGeneration != enrollmentGeneration ||
      decoded.commandId != commandId ||
      decoded.deliveryMode != deliveryMode
    ) {
      return Verification.Invalid("transcript_mismatch")
    }
    if (!RemoteRecoveryProtocol.verifyEd25519(pubKey, transcript, signature)) {
      return Verification.Invalid("invalid_signature")
    }
    if (!record.hasPendingErase(now)) return Verification.Expired
    if (decoded.deliveryMode == RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL) {
      if (decoded.expiresAt <= decoded.issuedAt || now >= decoded.expiresAt) {
        return Verification.Invalid("expired")
      }
    }
    return Verification.Valid
  }

  internal fun serialize(): ByteArray {
    val root = mapper.createObjectNode()
      .put("version", version)
      .put("commitment_hex", commitmentHex)
      .put("product", product)
      .put("installation_id", installationId)
      .put("enrollment_generation", enrollmentGeneration)
      .put("command_id", commandId)
      .put("action", action.wireName)
      .put("delivery_mode", deliveryMode.wireName)
      .put("controller_public_key", controllerPublicKey)
      .put("command_frame", commandFrame)
      .put("usable_until", usableUntil)
    if (protectedRevision != null) {
      root.put("protected_revision", protectedRevision)
    } else {
      root.putNull("protected_revision")
    }
    return mapper.writeValueAsBytes(root)
  }

  companion object {
    private val TAG = Log.tag(RemoteEraseReceipt::class.java)
    const val FILE_NAME = "collie-aux-receipt"
    const val STAGING_FILE_NAME = "collie-aux-receipt.staging"
    const val VERSION = 1
    private val mapper = ObjectMapper(JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))

    internal fun file(context: Context): File = File(context.noBackupFilesDir, FILE_NAME)

    internal fun stagingFile(context: Context): File = File(context.noBackupFilesDir, STAGING_FILE_NAME)

    internal fun exists(context: Context): Boolean = file(context).exists() || stagingFile(context).exists()

    /**
     * Reads the active verification receipt. If a crash occurred right after record and revision
     * publication before staged promotion completed, recovers the matching staged receipt only when
     * [expectedCommandId], [expectedUsableUntil], and [expectedRevisionId] all match; otherwise
     * leaves the previously committed receipt intact and discards stale staging.
     */
    internal fun readResult(
      context: Context,
      sealer: RemoteEraseRecord.Sealer = RemoteEraseRecord.KeyStoreSealer,
      expectedCommandId: String? = null,
      expectedUsableUntil: Long? = null,
      expectedRevisionId: String? = null,
    ): ReadResult {
      val committedFile = file(context)
      val stagedFile = stagingFile(context)

      if (expectedCommandId != null && expectedUsableUntil != null && expectedRevisionId != null && stagedFile.exists()) {
        val stagedRead = readSingleFile(stagedFile, sealer)
        if (stagedRead is ReadResult.Unreadable) {
          return ReadResult.Unreadable
        }
        val matchesRecord = stagedRead is ReadResult.Loaded &&
          stagedRead.receipt.commandId == expectedCommandId &&
          stagedRead.receipt.usableUntil == expectedUsableUntil &&
          stagedRead.receipt.protectedRevision == expectedRevisionId
        if (matchesRecord) {
          promoteStaged(context)
          return stagedRead
        }
        // Staged file was readable and does not match committed record + published revision (crash before publication):
        // discard stale staging when a committed receipt exists so the original receipt is preserved.
        if (committedFile.exists()) {
          discardStaging(context)
        }
      }

      if (committedFile.exists()) {
        return readSingleFile(committedFile, sealer)
      }

      return ReadResult.Missing
    }

    private fun readSingleFile(f: File, sealer: RemoteEraseRecord.Sealer): ReadResult = try {
      val plaintext = sealer.unseal(AtomicFile(f).readFully())
      val parsed = parse(plaintext) ?: return ReadResult.Unreadable
      ReadResult.Loaded(parsed)
    } catch (e: Exception) {
      Log.w(TAG, "Remote erase verification receipt is unreadable.", e)
      ReadResult.Unreadable
    }

    /**
     * Reconcile a first, unpublished erase or finish a published expiry. A normal paired
     * revision cannot erase an orphaned receipt. Only the exact expired publication retains
     * that receipt's revision id and binds the now non-pending record.
     */
    internal fun reconcileStaging(
      context: Context,
      sealer: RemoteEraseRecord.Sealer,
      committedRecord: RemoteEraseRecord?,
      tx: InstallationRecovery.Transaction,
    ): Boolean {
      if (!tx.revisionsReadable) return false
      if (committedRecord == null) return true
      val revision = tx.currentRevision(InstallationRecovery.Source.V2)
      if (revision?.status == InstallationRecovery.RecoveryStatus.PENDING) return true

      val committed = file(context)
      if (committedRecord.pendingEraseId != null) {
        // A pre-receipt installation may have crashed staging its first matching delivery.
        // With no publication and no committed receipt, only that readable stage is expendable.
        if (revision != null || committed.exists()) return true
        val stage = stagingFile(context)
        if (!stage.exists()) return true
        val receipt = (readSingleFile(stage, sealer) as? ReadResult.Loaded)?.receipt ?: return false
        if (receipt.commandId != committedRecord.pendingEraseId) return false
        return discardStaging(context)
      }
      if (committed.exists()) {
        if (revision?.status != InstallationRecovery.RecoveryStatus.PAIRED ||
          revision.recordDigestHex != RemoteEraseRecord.contentHashHex(committedRecord)
        ) return true
        val receipt = (readSingleFile(committed, sealer) as? ReadResult.Loaded)?.receipt ?: return false
        if (receipt.protectedRevision != revision.id ||
          !revision.id.startsWith("v2:pending:${receipt.commandId}:${receipt.usableUntil}:")
        ) return true
        if (!committed.delete()) return false
      }

      val staged = stagingFile(context)
      if (!staged.exists()) return true
      if (readSingleFile(staged, sealer) !is ReadResult.Loaded) return false
      return discardStaging(context)
    }

    /**
     * Ensures any previously published staged receipt matching the active pending record and
     * revision is promoted to the committed receipt file before staging is reused. Returns false
     * if staging exists and cannot be classified against authoritative revision state, is
     * unreadable, or promotion fails.
     */
    internal fun ensurePublishedStagedPromoted(
      context: Context,
      sealer: RemoteEraseRecord.Sealer,
      expectedCommandId: String?,
      expectedUsableUntil: Long?,
      publishedRevision: InstallationRecovery.ProtectedRevision?,
    ): Boolean {
      val stagedFile = stagingFile(context)
      if (!stagedFile.exists()) return true
      if (publishedRevision == null) return false
      val stagedRead = readSingleFile(stagedFile, sealer)
      if (stagedRead is ReadResult.Unreadable) return false
      val matchesCurrent = stagedRead is ReadResult.Loaded &&
        publishedRevision.status == InstallationRecovery.RecoveryStatus.PENDING &&
        expectedCommandId != null &&
        expectedUsableUntil != null &&
        publishedRevision.pendingRef == expectedCommandId &&
        stagedRead.receipt.commandId == expectedCommandId &&
        stagedRead.receipt.usableUntil == expectedUsableUntil &&
        stagedRead.receipt.protectedRevision == publishedRevision.id
      if (!matchesCurrent) return true
      return promoteStaged(context)
    }

    /** Stages and verifies a new receipt without touching the currently committed receipt. */
    internal fun stage(
      context: Context,
      receipt: RemoteEraseReceipt,
      sealer: RemoteEraseRecord.Sealer = RemoteEraseRecord.KeyStoreSealer,
    ): Boolean = writeToFile(stagingFile(context), receipt, sealer)

    /** Atomically promotes the staged receipt into the committed slot after record publication. */
    internal fun promoteStaged(context: Context): Boolean {
      val staged = stagingFile(context)
      if (!staged.exists()) return false
      val committed = file(context)
      return try {
        val bytes = AtomicFile(staged).readFully()
        val target = AtomicFile(committed)
        val stream = target.startWrite()
        try {
          stream.write(bytes)
          stream.fd.sync()
          target.finishWrite(stream)
        } catch (e: Exception) {
          target.failWrite(stream)
          throw e
        }
        val ok = target.readFully().contentEquals(bytes)
        if (ok) {
          runCatching { staged.delete() }
        }
        ok
      } catch (e: Exception) {
        Log.w(TAG, "Unable to promote staged remote erase receipt.", e)
        false
      }
    }

    internal fun discardStaging(context: Context): Boolean {
      val staged = stagingFile(context)
      if (!staged.exists()) return true
      return runCatching { staged.delete() && !staged.exists() }.getOrDefault(false)
    }

    internal fun write(
      context: Context,
      receipt: RemoteEraseReceipt,
      sealer: RemoteEraseRecord.Sealer = RemoteEraseRecord.KeyStoreSealer,
    ): Boolean = writeToFile(file(context), receipt, sealer)

    private fun writeToFile(
      f: File,
      receipt: RemoteEraseReceipt,
      sealer: RemoteEraseRecord.Sealer,
    ): Boolean {
      val target = AtomicFile(f)
      return try {
        val sealed = sealer.seal(receipt.serialize())
        val stream = target.startWrite()
        try {
          stream.write(sealed)
          stream.fd.sync()
          target.finishWrite(stream)
        } catch (e: Exception) {
          target.failWrite(stream)
          throw e
        }
        target.readFully().contentEquals(sealed)
      } catch (e: Exception) {
        Log.w(TAG, "Remote erase verification receipt could not be saved.", e)
        false
      }
    }

    internal fun clear(context: Context): Boolean {
      val committedOk = file(context).let { !it.exists() || runCatching { it.delete() && !it.exists() }.getOrDefault(false) }
      val stagedOk = discardStaging(context)
      return committedOk && stagedOk
    }

    internal fun encodeHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun decodeHex(hex: String): ByteArray? {
      if (hex.length != RemoteEraseProtocol.COMMITMENT_BYTES * 2) return null
      val out = ByteArray(RemoteEraseProtocol.COMMITMENT_BYTES)
      for (i in out.indices) {
        val hi = Character.digit(hex[i * 2], 16)
        val lo = Character.digit(hex[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
      }
      return out
    }

    internal fun parse(bytes: ByteArray): RemoteEraseReceipt? = try {
      mapper.factory.createParser(bytes).use { parser ->
        val root = mapper.readTree<JsonNode>(parser) ?: return null
        if (parser.nextToken() != null || !root.isObject) return null
        val version = root["version"]?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.asInt() ?: return null
        if (version != VERSION) return null
        val commitmentHex = root["commitment_hex"]?.takeIf { it.isTextual }?.asText()?.takeIf { decodeHex(it) != null } ?: return null
        val product = root["product"]?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() } ?: return null
        val installationId = root["installation_id"]?.takeIf { it.isTextual }?.asText()
          ?.takeIf { RemoteRecoveryProtocol.isValidUuidV4(it) } ?: return null
        val generation = root["enrollment_generation"]?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()
          ?.takeIf { it >= 1L } ?: return null
        val commandId = root["command_id"]?.takeIf { it.isTextual }?.asText()
          ?.takeIf { RemoteRecoveryProtocol.isValidUuidV4(it) } ?: return null
        val action = when (root["action"]?.takeIf { it.isTextual }?.asText()) {
          RemoteRecoveryProtocol.Action.LOCK.wireName -> RemoteRecoveryProtocol.Action.LOCK
          RemoteRecoveryProtocol.Action.ERASE.wireName -> RemoteRecoveryProtocol.Action.ERASE
          else -> return null
        }
        val deliveryMode = when (root["delivery_mode"]?.takeIf { it.isTextual }?.asText()) {
          RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL.wireName -> RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL
          RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT.wireName -> RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT
          else -> return null
        }
        val controllerPublicKey = root["controller_public_key"]?.takeIf { it.isTextual }?.asText()
          ?.takeIf { RemoteRecoveryProtocol.parseCanonicalPublicKey(it) != null } ?: return null
        val commandFrame = root["command_frame"]?.takeIf { it.isTextual }?.asText()
          ?.takeIf { (RemoteRecoveryProtocol.decodeCanonicalBase64Url(it)?.size ?: 0) > 64 } ?: return null
        val usableUntil = root["usable_until"]?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()
          ?.takeIf { it > 0L } ?: return null
        val revNode = root["protected_revision"] ?: return null
        val protectedRevision = when {
          revNode.isNull -> null
          revNode.isTextual -> revNode.asText().takeIf { it.isNotEmpty() } ?: return null
          else -> return null
        }
        RemoteEraseReceipt(
          version = version,
          commitmentHex = commitmentHex,
          product = product,
          installationId = installationId,
          enrollmentGeneration = generation,
          commandId = commandId,
          action = action,
          deliveryMode = deliveryMode,
          controllerPublicKey = controllerPublicKey,
          commandFrame = commandFrame,
          usableUntil = usableUntil,
          protectedRevision = protectedRevision,
        )
      }
    } catch (_: Exception) {
      null
    }
  }
}
