/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.util.AtomicFile
import org.signal.core.util.logging.Log
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The only remote lock and erase data kept outside the encrypted database, because a locked phone needs it.
 *
 * It always exists with the same size, filled with random digests when nothing is paired, so its presence says nothing.
 * It holds no account, name, address, key or readable permission. It is sealed by a key of its own in Android's
 * keystore, in the dedicated chip when the phone has one. Even without that seal a digest reveals nothing useful:
 * the random secret it was made from is only in the encrypted database and in pushes from the owner's computer.
 *
 * Callers hold [RemoteErase]'s lock.
 */
class RemoteEraseRecord internal constructor(
  val lockDigest: ByteArray,
  val eraseDigest: ByteArray,
  val clockHighWater: Long = 0,
  val pendingEraseId: String? = null,
  val pendingEraseUntil: Long = 0,
  val handled: List<Handled> = emptyList(),
) {
  /** An erase that Android refused is tried again at start-up, but not after [pendingEraseUntil]. */
  fun hasPendingErase(now: Long): Boolean = pendingEraseId != null && now < pendingEraseUntil

  /** [forgetAfter] is when no push for this command can be accepted any more. */
  data class Handled(val commandId: String, val forgetAfter: Long)

  internal sealed interface ReadResult {
    data object Missing : ReadResult
    data object Unreadable : ReadResult
    data class Loaded(val record: RemoteEraseRecord) : ReadResult
  }

  internal enum class ResetResult {
    REPLACED,
    DELETED_FALLBACK,
    FAILED,
  }

  interface Sealer {
    fun seal(plaintext: ByteArray): ByteArray
    fun unseal(sealed: ByteArray): ByteArray
    fun destroyKey()
  }

  fun digest(action: RemoteRecoveryProtocol.Action): ByteArray =
    if (action == RemoteRecoveryProtocol.Action.LOCK) lockDigest else eraseDigest

  fun copy(
    lockDigest: ByteArray = this.lockDigest,
    eraseDigest: ByteArray = this.eraseDigest,
    clockHighWater: Long = this.clockHighWater,
    pendingEraseId: String? = this.pendingEraseId,
    pendingEraseUntil: Long = this.pendingEraseUntil,
    handled: List<Handled> = this.handled,
  ) = RemoteEraseRecord(lockDigest, eraseDigest, clockHighWater, pendingEraseId, pendingEraseUntil, handled)

  internal fun encode(): ByteArray {
    require(handled.size <= MAX_HANDLED && lockDigest.size == DIGEST && eraseDigest.size == DIGEST)
    val out = ByteBuffer.allocate(SIZE)
    out.put(VERSION).put(lockDigest).put(eraseDigest).putLong(clockHighWater)
    out.putUuid(pendingEraseId).putLong(pendingEraseUntil)
    handled.forEach { out.putUuid(it.commandId).putLong(it.forgetAfter) }
    return out.array()
  }

  companion object {
    private val TAG = Log.tag(RemoteEraseRecord::class.java)
    const val FILE_NAME = "collie-aux-state"
    const val STAGING_FILE_NAME = "collie-aux-state.staging"
    const val MAX_HANDLED = 32
    private const val DIGEST = RemoteEraseProtocol.COMMITMENT_BYTES
    private const val VERSION: Byte = 1
    internal const val SIZE = 1 + 2 * DIGEST + 8 + 16 + 8 + MAX_HANDLED * 24

    fun randomDigest(): ByteArray = ByteArray(DIGEST).also(SecureRandom()::nextBytes)

    fun unused() = RemoteEraseRecord(randomDigest(), randomDigest())

    internal fun contentHashHex(record: RemoteEraseRecord): String =
      RemoteEraseReceipt.encodeHex(java.security.MessageDigest.getInstance("SHA-256").digest(record.encode()))

    // Android never backs up or transfers this directory.
    internal fun file(context: Context) = File(context.noBackupFilesDir, FILE_NAME)

    internal fun stagingFile(context: Context) = File(context.noBackupFilesDir, STAGING_FILE_NAME)

    fun exists(context: Context): Boolean = file(context).exists()

    /** Typed read distinguishing a missing record from an unreadable or malformed one. */
    internal fun readResult(context: Context, sealer: Sealer = KeyStoreSealer): ReadResult {
      if (!exists(context)) return ReadResult.Missing
      return try {
        ReadResult.Loaded(decode(sealer.unseal(AtomicFile(file(context)).readFully())))
      } catch (e: Exception) {
        Log.w(TAG, "Remote lock and erase record is unreadable.", e)
        ReadResult.Unreadable
      }
    }

    /** Null when the record is missing or cannot be opened. Commands are then refused. */
    fun read(context: Context, sealer: Sealer = KeyStoreSealer): RemoteEraseRecord? =
      (readResult(context, sealer) as? ReadResult.Loaded)?.record

    fun write(context: Context, record: RemoteEraseRecord, sealer: Sealer = KeyStoreSealer): Boolean =
      writeToFile(file(context), record, sealer)

    /** Stages a sealed record without modifying the currently committed record file. */
    internal fun stage(context: Context, record: RemoteEraseRecord, sealer: Sealer = KeyStoreSealer): Boolean =
      writeToFile(stagingFile(context), record, sealer)

    internal fun discardStaging(context: Context): Boolean {
      val staged = stagingFile(context)
      val backup = File(staged.path + ".bak")
      val a = !staged.exists() || staged.delete()
      val b = !backup.exists() || backup.delete()
      return a && b
    }

    internal fun promoteStaged(context: Context): Boolean {
      val staged = stagingFile(context)
      val target = file(context)
      if (!staged.exists()) return false
      if (staged.renameTo(target)) {
        return target.exists() && !staged.exists()
      }
      return try {
        val bytes = AtomicFile(staged).readFully()
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
          stream.write(bytes)
          stream.fd.sync()
          atomic.finishWrite(stream)
        } catch (e: Exception) {
          atomic.failWrite(stream)
          throw e
        }
        val ok = atomic.readFully().contentEquals(bytes)
        if (ok) discardStaging(context)
        ok
      } catch (e: Exception) {
        Log.w(TAG, "Unable to promote staged remote erase record.", e)
        false
      }
    }

    /**
     * Reconciles a staged record left by a crash around revision publication:
     * - If staging is unreadable or [publishedRevision] is unavailable, preserves staging and returns false (fail closed).
     * - If staging matches [publishedRevision]'s record digest, promotes it to the committed file.
     * - If staging is readable and does not match the published revision digest, discards stale staging.
     */
    internal fun reconcileStaged(
      context: Context,
      sealer: Sealer = KeyStoreSealer,
      publishedRevision: InstallationRecovery.ProtectedRevision?,
    ): Boolean {
      val staged = stagingFile(context)
      if (!staged.exists()) return true
      val stagedRecord = try {
        decode(sealer.unseal(AtomicFile(staged).readFully()))
      } catch (e: Exception) {
        Log.w(TAG, "Staged remote lock and erase record is unreadable.", e)
        return false
      }
      if (publishedRevision == null) return false
      val expectedDigest = publishedRevision.recordDigestHex
      if (expectedDigest != null && contentHashHex(stagedRecord) == expectedDigest) {
        return promoteStaged(context)
      }
      // Every two-phase staged publication writes a non-null recordDigestHex; a readable staged
      // record that does not match a readable published revision (including a legacy revision
      // without recordDigestHex) is uncommitted and safe to discard.
      return discardStaging(context)
    }

    private fun writeToFile(file: File, record: RemoteEraseRecord, sealer: Sealer): Boolean {
      val target = AtomicFile(file)
      return try {
        val sealed = sealer.seal(record.encode())
        val stream = target.startWrite()
        try {
          stream.write(sealed)
          stream.fd.sync()
          target.finishWrite(stream)
        } catch (e: Exception) {
          target.failWrite(stream)
          throw e
        }
        // AtomicFile only logs a failed replacement and keeps the old file.
        target.readFully().contentEquals(sealed)
      } catch (e: Exception) {
        Log.w(TAG, "Remote lock and erase record could not be saved.", e)
        false
      }
    }

    /**
     * Makes every earlier copy of the record unreadable, then writes an unused replacement.
     * Distinguishes a verified replacement write from a deletion-only fallback.
     */
    internal fun resetResult(context: Context, sealer: Sealer = KeyStoreSealer): ResetResult {
      runCatching { sealer.destroyKey() }
      val stagingCleared = discardStaging(context)
      val receiptCleared = RemoteEraseReceipt.clear(context)
      if (write(context, unused(), sealer)) {
        return if (receiptCleared && stagingCleared) ResetResult.REPLACED else ResetResult.FAILED
      }
      val fileDeleted = !exists(context) || file(context).delete()
      return if (fileDeleted && receiptCleared && stagingCleared) ResetResult.DELETED_FALLBACK else ResetResult.FAILED
    }

    /** Makes every earlier copy of the record unreadable, then writes an unused one. */
    fun reset(context: Context, sealer: Sealer = KeyStoreSealer): Boolean =
      resetResult(context, sealer) != ResetResult.FAILED

    internal fun decode(bytes: ByteArray): RemoteEraseRecord {
      require(bytes.size == SIZE && bytes[0] == VERSION)
      val input = ByteBuffer.wrap(bytes, 1, SIZE - 1)
      val lock = ByteArray(DIGEST).also(input::get)
      val erase = ByteArray(DIGEST).also(input::get)
      val highWater = input.getLong()
      require(highWater >= 0L)
      val pending = input.getUuid()
      val pendingUntil = input.getLong()
      require(pendingUntil >= 0L)
      if (pending == null) {
        require(pendingUntil == 0L)
      } else {
        require(pendingUntil > 0L && isValidUuid(pending))
      }
      val handled = ArrayList<Handled>(MAX_HANDLED)
      val seen = HashSet<String>(MAX_HANDLED)
      repeat(MAX_HANDLED) {
        val id = input.getUuid()
        val until = input.getLong()
        if (id == null) {
          require(until == 0L)
        } else {
          require(until >= 0L && isValidUuid(id) && seen.add(id))
          handled += Handled(id, until)
        }
      }
      return RemoteEraseRecord(lock, erase, highWater, pending, pendingUntil, handled)
    }

    private fun isValidUuid(value: String): Boolean = runCatching {
      val parsed = UUID.fromString(value)
      parsed.toString() == value && (parsed.mostSignificantBits != 0L || parsed.leastSignificantBits != 0L)
    }.getOrDefault(false)

    private fun ByteBuffer.putUuid(value: String?): ByteBuffer {
      val uuid = value?.let(UUID::fromString) ?: UUID(0, 0)
      return putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits)
    }

    private fun ByteBuffer.getUuid(): String? =
      UUID(getLong(), getLong()).takeUnless { it.mostSignificantBits == 0L && it.leastSignificantBits == 0L }?.toString()
  }

  /** Must work while the phone is locked, so the key does not require an unlocked device or a fingerprint. */
  object KeyStoreSealer : Sealer {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "CollieAuxState"
    private const val IV_BYTES = 12

    override fun seal(plaintext: ByteArray): ByteArray {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, key() ?: createKey())
      return cipher.iv.also { check(it.size == IV_BYTES) } + cipher.doFinal(plaintext)
    }

    override fun unseal(sealed: ByteArray): ByteArray {
      require(sealed.size > IV_BYTES)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, checkNotNull(key()), GCMParameterSpec(128, sealed, 0, IV_BYTES))
      return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    override fun destroyKey() = keyStore().deleteEntry(ALIAS)

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun key(): SecretKey? = keyStore().getKey(ALIAS, null) as SecretKey?

    private fun createKey(): SecretKey {
      if (Build.VERSION.SDK_INT >= 28) {
        runCatching { return generate(strongBox = true) }
      }
      return generate(strongBox = false)
    }

    private fun generate(strongBox: Boolean): SecretKey {
      val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .apply { if (strongBox && Build.VERSION.SDK_INT >= 28) setIsStrongBoxBacked(true) }
        .build()
      return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }
  }
}
