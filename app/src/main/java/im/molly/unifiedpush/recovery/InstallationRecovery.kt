/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.core.util.AtomicFile
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.flags.CollieFlags
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installation-level recovery authority boundary shared by `remote-control/v1` and `remote-control/v2`.
 *
 * Strict lock order (acyclic DAG):
 *   RemoteErase.lock -> UnifiedPushLifecycle.monitor -> InstallationAdmission.transact
 *
 * Tracks the revisions committed by both recovery protocols and serializes erase attempts.
 */
object InstallationRecovery {

  private val TAG = Log.tag(InstallationRecovery::class.java)
  const val REVISION_FILE_NAME = "collie-recovery-revision"

  internal enum class RecoveryStatus {
    CLEAR,
    PAIRED,
    PENDING,
    RECOVERY_REQUIRED,
  }

  internal enum class Source {
    V1,
    V2,
  }

  internal enum class Operation {
    INSPECT,
    PAIR,
    CHANGE_PERMISSIONS,
    REVOKE,
    RESOLVE_FENCED,
    ACCEPT_COMMAND,
    RETRY_PENDING,
    RECONCILE,
  }

  internal data class ProtectedRevision(
    val source: Source,
    val id: String,
    val status: RecoveryStatus,
    val pendingRef: String? = null,
    val recordDigestHex: String? = null,
  )

  internal interface Transaction {
    /** A null revision proves absence only when this is true. */
    val revisionsReadable: Boolean
    val legacyPairingAllowed: Boolean
    val canResolveFencedRecovery: Boolean get() = false
    val canImportLegacyV1: Boolean get() = false
    fun currentRevision(source: Source): ProtectedRevision?

    fun requiresRepair(source: Source): Boolean =
      !revisionsReadable || currentRevision(source)?.status == RecoveryStatus.RECOVERY_REQUIRED

    /** Check the live installation scope and the caller's validated record before any command effect. */
    fun authorizesCommand(source: Source, expected: ProtectedRevision?): Boolean = false

    fun publishRecovery(revision: ProtectedRevision): Boolean
  }

  internal interface InstallationAdmission {
    fun <T> transact(
      context: Context,
      operation: Operation,
      block: (Transaction) -> T,
    ): T
  }

  /**
   * Durable single-installation admission implementation backed by an atomic no-backup revision file.
   * Persists v1 and v2 protected revisions independently so startup retries survive process death
   * and v1 mutations never overwrite v2's revision.
   */
  private class SingleInstallationAdmission : InstallationAdmission {
    private val stateLock = Any()
    private val mapper = ObjectMapper(JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    private data class StoredRevisions(
      val v1: ProtectedRevision?,
      val v2: ProtectedRevision?,
    )

    private sealed interface DiskRevisions {
      data object Missing : DiskRevisions
      data object Unreadable : DiskRevisions
      data class Loaded(val revisions: StoredRevisions) : DiskRevisions
    }

    override fun <T> transact(
      context: Context,
      operation: Operation,
      block: (Transaction) -> T,
    ): T = synchronized(stateLock) {
      var diskState = readDisk(context)
      val tx = object : Transaction {
        override val revisionsReadable: Boolean
          get() = diskState !is DiskRevisions.Unreadable
        override val legacyPairingAllowed: Boolean
          get() = !requiresRepair(Source.V1) && !requiresRepair(Source.V2)
        override val canImportLegacyV1: Boolean
          get() = operation == Operation.RETRY_PENDING && revisionsReadable && currentRevision(Source.V1) == null
        override val canResolveFencedRecovery: Boolean
          get() = operation == Operation.RESOLVE_FENCED && diskState !is DiskRevisions.Unreadable

        override fun authorizesCommand(source: Source, expected: ProtectedRevision?): Boolean {
          if (operation != Operation.ACCEPT_COMMAND && operation != Operation.RETRY_PENDING) return false
          if (requiresRepair(source)) return false
          val published = currentRevision(source)
          // Older pairings have no revision. Only a fresh verified delivery can use one.
          // Startup import verifies and publishes the signed V1 envelope before retrying.
          if (published == null) {
            return operation == Operation.ACCEPT_COMMAND && when (source) {
              Source.V1 -> expected?.source == source && expected.status == RecoveryStatus.PAIRED
              Source.V2 -> expected == null
            }
          }
          // Versions before record hashes still bind the pending request and revision id.
          return if (source == Source.V2 && published.recordDigestHex == null) {
            published == expected?.copy(recordDigestHex = null)
          } else {
            published == expected
          }
        }

        override fun currentRevision(source: Source): ProtectedRevision? {
          val revisions = (diskState as? DiskRevisions.Loaded)?.revisions ?: return null
          return when (source) {
            Source.V1 -> revisions.v1
            Source.V2 -> revisions.v2
          }
        }

        override fun publishRecovery(revision: ProtectedRevision): Boolean {
          if (operation != Operation.RESOLVE_FENCED && requiresRepair(revision.source)) return false
          val base = when (val current = diskState) {
            is DiskRevisions.Unreadable -> return false
            is DiskRevisions.Missing -> StoredRevisions(null, null)
            is DiskRevisions.Loaded -> current.revisions
          }
          val next = when (revision.source) {
            Source.V1 -> base.copy(v1 = revision)
            Source.V2 -> base.copy(v2 = revision)
          }
          if (!writeDisk(context, next)) return false
          diskState = DiskRevisions.Loaded(next)
          return true
        }
      }
      block(tx)
    }

    /** Only the locally authenticated, combined removal may replace a damaged document. */
    fun prepareRemoval(context: Context, v1Sealer: RemoteRecoveryStore.Sealer): Boolean = synchronized(stateLock) {
      check(Thread.holdsLock(UnifiedPushLifecycle.monitor))
      if (readDisk(context) !is DiskRevisions.Unreadable) return true
      val v1 = inspectV1Locked(context, v1Sealer)
      if (!canReplaceDamagedRevisions(context, v1)) return false

      // While either removal is incomplete, a restart must preserve its fence. This is
      // never a shortcut to a new pairing or proof that the old grant was already revoked.
      val replacement = StoredRevisions(
        v1 = if (v1 == RecoveryStatus.CLEAR) null else removalFence(Source.V1),
        v2 = removalFence(Source.V2),
      )
      writeDisk(context, replacement) && readDisk(context) == DiskRevisions.Loaded(replacement)
    }

    private fun file(context: Context): File = File(context.noBackupFilesDir, REVISION_FILE_NAME)

    private fun readDisk(context: Context): DiskRevisions {
      val f = file(context)
      if (Files.notExists(f.toPath()) && Files.notExists(File(f.path + ".bak").toPath())) return DiskRevisions.Missing
      return try {
        val root = mapper.readTree(AtomicFile(f).readFully()) ?: return DiskRevisions.Unreadable
        val versionNode = root["version"]
        if (!root.isObject || versionNode == null || !versionNode.isIntegralNumber || !versionNode.canConvertToInt() || versionNode.asInt() != 1) {
          return DiskRevisions.Unreadable
        }
        val v1Node = root["v1"] ?: return DiskRevisions.Unreadable
        val v2Node = root["v2"] ?: return DiskRevisions.Unreadable
        val v1 = if (v1Node.isNull) null else parseRev(v1Node, Source.V1) ?: return DiskRevisions.Unreadable
        val v2 = if (v2Node.isNull) null else parseRev(v2Node, Source.V2) ?: return DiskRevisions.Unreadable
        DiskRevisions.Loaded(StoredRevisions(v1 = v1, v2 = v2))
      } catch (e: Exception) {
        Log.w(TAG, "Unable to read installation recovery revision state.", e)
        DiskRevisions.Unreadable
      }
    }

    private fun writeDisk(context: Context, revisions: StoredRevisions): Boolean {
      val target = AtomicFile(file(context))
      return try {
        val root = mapper.createObjectNode().put("version", 1)
        revisions.v1?.let { root.set<JsonNode>("v1", toNode(it)) } ?: root.putNull("v1")
        revisions.v2?.let { root.set<JsonNode>("v2", toNode(it)) } ?: root.putNull("v2")
        val bytes = mapper.writeValueAsBytes(root)
        val stream = target.startWrite()
        try {
          stream.write(bytes)
          stream.fd.sync()
          target.finishWrite(stream)
        } catch (e: Exception) {
          target.failWrite(stream)
          throw e
        }
        target.readFully().contentEquals(bytes)
      } catch (e: Exception) {
        Log.w(TAG, "Unable to persist installation recovery revision state.", e)
        false
      }
    }

    private fun toNode(rev: ProtectedRevision): JsonNode = mapper.createObjectNode()
      .put("id", rev.id)
      .put("status", rev.status.name)
      .apply {
        if (rev.pendingRef != null) put("pending_ref", rev.pendingRef) else putNull("pending_ref")
        if (rev.recordDigestHex != null) put("record_digest_hex", rev.recordDigestHex) else putNull("record_digest_hex")
      }

    private val sha256HexRegex = Regex("^[0-9a-fA-F]{64}$")

    private fun parseRev(node: JsonNode?, source: Source): ProtectedRevision? {
      if (node == null || !node.isObject) return null
      val id = node["id"]?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() } ?: return null
      val statusName = node["status"]?.takeIf { it.isTextual }?.asText() ?: return null
      val status = runCatching { RecoveryStatus.valueOf(statusName) }.getOrNull() ?: return null
      val pendingRefNode = node["pending_ref"]
      val pendingRef = if (pendingRefNode == null || pendingRefNode.isNull) {
        null
      } else {
        pendingRefNode.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() } ?: return null
      }
      val digestNode = node["record_digest_hex"]
      val digestHex = if (digestNode == null || digestNode.isNull) {
        null
      } else {
        digestNode.takeIf { it.isTextual }?.asText()?.takeIf { sha256HexRegex.matches(it) } ?: return null
      }
      if ((status == RecoveryStatus.PENDING) != (pendingRef != null)) return null
      return ProtectedRevision(source, id, status, pendingRef, digestHex)
    }
  }

  private val eraseInFlight = AtomicBoolean(false)

  @Volatile
  internal var admission: InstallationAdmission = SingleInstallationAdmission()
    private set

  @VisibleForTesting
  internal fun setAdmissionForTest(admission: InstallationAdmission?) {
    this.admission = admission ?: SingleInstallationAdmission()
  }

  @VisibleForTesting
  internal fun resetForTest(context: Context) {
    eraseInFlight.set(false)
    File(context.noBackupFilesDir, REVISION_FILE_NAME).delete()
    setAdmissionForTest(null)
  }

  /** Installation-wide single-flight execution claim shared by v1 and v2 erase paths. */
  internal fun tryClaimEraseExecution(): Boolean = eraseInFlight.compareAndSet(false, true)

  internal fun releaseEraseExecution() {
    eraseInFlight.set(false)
  }

  internal fun isEraseInFlight(): Boolean = eraseInFlight.get()

  /**
   * Executes [block] holding the recovery locks in their invariant order (`RemoteErase.lock`
   * followed by `UnifiedPushLifecycle.monitor`). Never exposes the monitors directly.
   */
  internal fun <T> withRecoveryLocked(context: Context, block: () -> T): T =
    RemoteErase.withLock {
      synchronized(UnifiedPushLifecycle.monitor) {
        block()
      }
    }

  internal class Inspection(
    val status: RecoveryStatus,
    val pairing: RemoteErasePairing?,
    val earlierPairing: Boolean,
    val canRemove: Boolean,
    val v1Status: RecoveryStatus = status,
    val v2Status: RecoveryStatus = status,
    val unlocked: Boolean = true,
  )

  /** Read both generations and the actions the owner can take in the same transaction. */
  internal fun inspect(
    context: Context,
    v1Sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer,
    v2Sealer: RemoteEraseRecord.Sealer = RemoteErase.sealer,
  ): Inspection = withRecoveryLocked(context) {
    admission.transact(context, Operation.INSPECT) { tx ->
      val unlocked = RemoteErase.host.isUnlocked()
      val v1Raw = inspectV1Locked(context, v1Sealer)
      val v1 = if (tx.currentRevision(Source.V1)?.status == RecoveryStatus.PENDING && v1Raw != RecoveryStatus.PENDING) {
        RecoveryStatus.RECOVERY_REQUIRED
      } else {
        v1Raw
      }
      val parsed = if (unlocked) RemoteErase.readPairingLocked() else null
      val v2 = inspectV2Locked(context, tx, v2Sealer, parsed)
      val status = when {
        tx.requiresRepair(Source.V1) || tx.requiresRepair(Source.V2) -> RecoveryStatus.RECOVERY_REQUIRED
        else -> combine(v1, v2)
      }
      Inspection(
        status = status,
        pairing = (parsed as? RemoteErasePairing.ParseResult.Loaded)?.pairing?.takeUnless { it.removed },
        earlierPairing = v1Raw != RecoveryStatus.CLEAR,
        canRemove = parsed != null && parsed !is RemoteErasePairing.ParseResult.Malformed && !isEraseInFlight() &&
          (tx.revisionsReadable || canReplaceDamagedRevisions(context, v1Raw)),
        v1Status = v1,
        v2Status = v2,
        unlocked = unlocked,
      )
    }
  }

  private fun canReplaceDamagedRevisions(context: Context, v1: RecoveryStatus): Boolean =
    v1 != RecoveryStatus.RECOVERY_REQUIRED && v1 != RecoveryStatus.PENDING && RemoteErase.canDiscardRevisionsLocked(context)

  private fun combine(first: RecoveryStatus, second: RecoveryStatus): RecoveryStatus = when {
    first == RecoveryStatus.RECOVERY_REQUIRED || second == RecoveryStatus.RECOVERY_REQUIRED -> RecoveryStatus.RECOVERY_REQUIRED
    first == RecoveryStatus.PENDING || second == RecoveryStatus.PENDING -> RecoveryStatus.PENDING
    first == RecoveryStatus.PAIRED || second == RecoveryStatus.PAIRED -> RecoveryStatus.PAIRED
    else -> RecoveryStatus.CLEAR
  }

  internal fun canReplaceV1Locked(context: Context, sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer): Boolean =
    when (inspectV1Locked(context, sealer)) {
      RecoveryStatus.CLEAR, RecoveryStatus.PAIRED -> true
      RecoveryStatus.PENDING, RecoveryStatus.RECOVERY_REQUIRED -> false
    }

  private fun inspectV1Locked(
    context: Context,
    sealer: RemoteRecoveryStore.Sealer,
  ): RecoveryStatus {
    if (RemoteRecoveryStore.isPersistenceUncertain()) {
      return RecoveryStatus.RECOVERY_REQUIRED
    }
    return when (val snap = RemoteRecoveryStore.snapshotLocked(context, sealer)) {
      is RemoteRecoveryStore.Snapshot.Uninitialized -> RecoveryStatus.CLEAR
      is RemoteRecoveryStore.Snapshot.Corrupt -> RecoveryStatus.RECOVERY_REQUIRED
      is RemoteRecoveryStore.Snapshot.Loaded -> RemoteRecoveryStore.statusForState(snap.state)
    }
  }

  private fun inspectV2Locked(
    context: Context,
    tx: Transaction,
    sealer: RemoteEraseRecord.Sealer,
    parsed: RemoteErasePairing.ParseResult?,
  ): RecoveryStatus {
    if (RemoteErase.needsReconciliation) {
      return RecoveryStatus.RECOVERY_REQUIRED
    }
    val v2Rev = tx.currentRevision(Source.V2)
    if (!RemoteEraseRecord.reconcileStaged(context, sealer, tx)) {
      return RecoveryStatus.RECOVERY_REQUIRED
    }
    val recordResult = RemoteEraseRecord.readResult(context, sealer)
    if (recordResult is RemoteEraseRecord.ReadResult.Unreadable) {
      return RecoveryStatus.RECOVERY_REQUIRED
    }
    val record = (recordResult as? RemoteEraseRecord.ReadResult.Loaded)?.record
    if (!RemoteEraseReceipt.reconcileStaging(context, sealer, record, tx)) {
      return RecoveryStatus.RECOVERY_REQUIRED
    }
    if (record?.pendingEraseId != null) {
      return if (RemoteErase.hasPendingProof(context, record, v2Rev, RemoteErase.host.now(), sealer)) {
        RecoveryStatus.PENDING
      } else {
        RecoveryStatus.RECOVERY_REQUIRED
      }
    }
    if (v2Rev?.status == RecoveryStatus.PENDING || RemoteEraseReceipt.exists(context) ||
      (record != null && v2Rev?.recordDigestHex != null && v2Rev.recordDigestHex != RemoteEraseRecord.contentHashHex(record))
    ) return RecoveryStatus.RECOVERY_REQUIRED

    return when (parsed) {
      null, is RemoteErasePairing.ParseResult.Malformed -> RecoveryStatus.RECOVERY_REQUIRED
      is RemoteErasePairing.ParseResult.Absent -> {
        if (record == null) {
          RecoveryStatus.CLEAR
        } else {
          // A readable non-pending record only proves CLEAR if its exact digest matches a verified cleared revision.
          if (v2Rev?.status == RecoveryStatus.CLEAR && v2Rev.recordDigestHex != null) {
            RecoveryStatus.CLEAR
          } else {
            RecoveryStatus.RECOVERY_REQUIRED
          }
        }
      }
      is RemoteErasePairing.ParseResult.Loaded -> {
        val pairing = parsed.pairing
        if (pairing.removed) {
          if (record != null && RemoteErase.recordMatchesAnyActiveDigest(pairing, record)) {
            RecoveryStatus.RECOVERY_REQUIRED
          } else {
            RecoveryStatus.PAIRED
          }
        } else {
          if (record == null || !RemoteErase.recordMatchesPairing(pairing, record)) {
            RecoveryStatus.RECOVERY_REQUIRED
          } else {
            RecoveryStatus.PAIRED
          }
        }
      }
    }
  }

  internal fun removalFence(source: Source): ProtectedRevision =
    ProtectedRevision(source, "removing:${source.name}", RecoveryStatus.RECOVERY_REQUIRED)

  /** Called only by the confirmed Remove action, after local phone authentication. */
  internal fun removeAfterAuthentication(
    context: Context,
    v1Sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer,
  ): Boolean = withRecoveryLocked(context) {
    if (!RemoteErase.host.isUnlocked() || isEraseInFlight() || RemoteErase.readPairingLocked() is RemoteErasePairing.ParseResult.Malformed) {
      return@withRecoveryLocked false
    }
    val owner = admission
    if (owner is SingleInstallationAdmission && !owner.prepareRemoval(context, v1Sealer)) return@withRecoveryLocked false
    if (!owner.transact(context, Operation.RESOLVE_FENCED) { it.canResolveFencedRecovery }) return@withRecoveryLocked false
    val needsV1 = RemoteRecoveryStore.snapshotLocked(context, v1Sealer) !is RemoteRecoveryStore.Snapshot.Uninitialized ||
      owner.transact(context, Operation.INSPECT) { it.currentRevision(Source.V1)?.status?.let { status -> status != RecoveryStatus.CLEAR } == true }
    if (needsV1 && RemoteRecoveryStore.resolveFencedRecovery(context, sealer = v1Sealer) !is RemoteRecoveryStore.MutationResult.Updated) {
      return@withRecoveryLocked false
    }
    RemoteErase.remove(context)
  }

  /**
   * Combined passphrase-disable hook preserving lock order (`RemoteErase.lock` then `UnifiedPushLifecycle.monitor`).
   * Returns `true` when all persisted updates (or verified no-ops) succeeded.
   */
  @JvmStatic
  fun onPassphraseLockDisabled(context: Context): Boolean {
    if (!CollieFlags.remoteRecovery) return true
    return withRecoveryLocked(context) {
      val v2Ok = RemoteErase.onPassphraseDisabledLocked(context)
      val v1Outcome = RemoteRecoveryStore.onPassphraseLockDisabledOutcomeLocked(
        context = context,
        expectedProduct = RemoteRecoveryProtocol.expectedProduct(),
        sealer = RemoteRecoveryStore.KeyStoreSealer,
      )
      val v1Ok = v1Outcome !is RemoteRecoveryStore.HookOutcome.Failed
      if (!v2Ok || !v1Ok) {
        Log.w(TAG, "Passphrase-disable recovery update failed (v2Ok=$v2Ok, v1Outcome=$v1Outcome).")
      }
      v2Ok && v1Ok
    }
  }

  /** Read-only preflight for registration. Check both owners before mutating either one. */
  internal fun canChangeAccount(context: Context, newAci: String): Boolean = withRecoveryLocked(context) {
    canChangeAccountLocked(context, newAci, RemoteRecoveryStore.KeyStoreSealer)
  }

  private fun canChangeAccountLocked(context: Context, newAci: String, v1Sealer: RemoteRecoveryStore.Sealer): Boolean {
    if (!RemoteErase.host.isUnlocked() || isEraseInFlight()) return false
    if (!canReplaceV1Locked(context, v1Sealer)) return false
    val sameV2Account = (RemoteErase.readPairingLocked() as? RemoteErasePairing.ParseResult.Loaded)?.pairing?.accountId == newAci
    if (!sameV2Account && !RemoteErase.canDiscardRevisionsLocked(context)) return false
    return admission.transact(context, Operation.INSPECT) { tx ->
      !tx.requiresRepair(Source.V1) && !tx.requiresRepair(Source.V2) &&
        tx.currentRevision(Source.V1)?.status != RecoveryStatus.PENDING &&
        (sameV2Account || tx.currentRevision(Source.V2)?.status != RecoveryStatus.PENDING)
    }
  }

  /** Called with the registration writer held, before the first replacement identity write. */
  internal fun onAccountChanging(
    context: Context,
    previousAci: String?,
    newAci: String,
    v1Sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer,
  ): Boolean {
    if (!CollieFlags.remoteRecovery || previousAci == newAci) return true
    return withRecoveryLocked(context) {
      if (!canChangeAccountLocked(context, newAci, v1Sealer)) return@withRecoveryLocked false
      if (previousAci != null) {
        val v1 = RemoteRecoveryStore.onAccountOrReceiverResetOutcomeLocked(
          context = context,
          expectedProduct = RemoteRecoveryProtocol.expectedProduct(),
          sealer = v1Sealer,
        )
        if (v1 is RemoteRecoveryStore.HookOutcome.Failed) return@withRecoveryLocked false
      }
      RemoteErase.onAccountChangingLocked(context, newAci)
    }
  }

  /**
   * Reconciles deferred startup recovery authority right after `SignalStore` and
   * `UnifiedPushAccountTransition` initialize, without touching `AppDependencies` (jobs/offers).
   */
  @JvmStatic
  fun reconcileAuthorityAfterUnlock(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    RemoteRecoveryHandler.reconcileDeferredStartup(context)
    RemoteErase.reconcileAuthorityOnly(context)
  }

  /**
   * Runs post-`AppDependencies` registration, offer publication, and reconnect checks after
   * `AppDependencies` is initialized.
   */
  @JvmStatic
  fun publishAfterAppDependencies(context: Context) {
    if (!CollieFlags.remoteRecovery) return
    RemoteRecoveryHandler.reconcileDeferredReconnect(context)
    RemoteErase.onUnlocked(context)
  }
}
