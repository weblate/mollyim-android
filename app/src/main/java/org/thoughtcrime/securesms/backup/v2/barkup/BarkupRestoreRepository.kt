/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.signal.archive.local.proto.FilesFrame
import org.signal.core.models.backup.MessageBackupKey
import org.signal.core.util.Result
import org.thoughtcrime.securesms.backup.v2.BackupRepository
import org.thoughtcrime.securesms.backup.v2.ImportResult
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.backup.v2.local.RestoreResult
import org.thoughtcrime.securesms.backup.v2.local.SnapshotFileSystem
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.jobs.LocalBackupRestoreMediaJob
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

/** Authenticated Barkup v1 session obtained from a pairing/restore offer or an active enrollment. */
internal class BarkupRestoreSession(
  val api: HttpUrl,
  val token: String,
  val deviceId: String? = null
) {
  companion object {
    fun fromEnrollment(enrollment: CollieBarkupValues.Enrollment): BarkupRestoreSession {
      return BarkupRestoreSession(api = enrollment.api, token = enrollment.token)
    }

    fun fromCredentials(api: HttpUrl, credentials: BarkupCredentials): BarkupRestoreSession {
      return BarkupRestoreSession(api = api, token = credentials.token, deviceId = credentials.deviceId)
    }
  }
}

/** Staged V2 archive snapshot fetched from Collie Barkup in canonical SignalBackups layout. */
internal data class BarkupStagedSnapshot(
  val timestamp: String,
  val archiveRoot: File,
  val signalBackupsDir: File,
  val snapshotDir: File,
  val metadataFile: File,
  val mainFile: File,
  val filesManifest: File,
  val referencedMedia: List<String>,
  val mediaFiles: Map<String, File>
) {
  fun openArchiveFileSystem(context: Context): ArchiveFileSystem {
    return ArchiveFileSystem.openForRestore(context, DocumentFile.fromFile(archiveRoot))
      ?: throw IOException("Unable to open staged Barkup archive")
  }

  fun openSnapshotFileSystem(context: Context): SnapshotFileSystem {
    return SnapshotFileSystem(context, DocumentFile.fromFile(snapshotDir))
  }
}

/**
 * Orchestrates Collie Barkup v1 remote restore into Collie's V2 archive restore pipeline.
 * Strictly gated behind [CollieFlags.barkupRemoteBackup].
 */
internal class BarkupRestoreRepository(
  private val stagingRoot: File,
  private val httpFactory: () -> OkHttpClient = BarkupClient::newHttpClient,
  private val isEnabled: () -> Boolean = { CollieFlags.barkupRemoteBackup },
  private val activeEnrollmentProvider: () -> CollieBarkupValues.Enrollment? = {
    CollieRemoteArchiveJob.account()?.let(SignalStore.collieBarkup::enrollment)
  }
) {
  companion object {
    internal const val STAGING_DIR_NAME = "barkup-restore"
    private const val MAX_MANIFEST_FRAME_BYTES = 1024
    private val SNAPSHOT_MEMBERS = listOf(
      SnapshotFileSystem.METADATA_NAME,
      SnapshotFileSystem.MAIN_NAME,
      SnapshotFileSystem.FILES_NAME
    )

    fun createDefault(): BarkupRestoreRepository {
      return BarkupRestoreRepository(File(AppDependencies.application.noBackupFilesDir, STAGING_DIR_NAME))
    }

    /** Strictly parses length-delimited [FilesFrame] records, failing closed on truncation, unknown fields, or invalid names. */
    internal fun parseFilesManifest(filesManifest: File): List<String> {
      val names = LinkedHashSet<String>()
      filesManifest.inputStream().buffered().use { input ->
        while (true) {
          val length = readVarInt32OrEof(input) ?: break
          if (length <= 0 || length > MAX_MANIFEST_FRAME_BYTES) {
            throw IOException("Invalid Barkup manifest frame length")
          }
          val frameBytes = ByteArray(length)
          readExact(input, frameBytes)
          val frame = try {
            FilesFrame.ADAPTER.decode(frameBytes)
          } catch (error: IOException) {
            throw IOException("Invalid Barkup manifest frame", error)
          }
          if (frame.unknownFields.size > 0) {
            throw IOException("Unexpected fields in Barkup manifest frame")
          }
          val mediaName = frame.mediaName
          if (mediaName == null || !BARKUP_MEDIA_NAME.matches(mediaName)) {
            throw IOException("Invalid Barkup manifest media name")
          }
          names.add(mediaName)
        }
      }
      return names.toList()
    }

    private fun readVarInt32OrEof(input: InputStream): Int? {
      var result = 0
      var shift = 0
      while (shift < 32) {
        val next = input.read()
        if (next == -1) {
          if (shift == 0) return null
          throw EOFException("Truncated Barkup manifest varint")
        }
        result = result or ((next and 0x7F) shl shift)
        if ((next and 0x80) == 0) {
          return result
        }
        shift += 7
      }
      throw IOException("Invalid Barkup manifest varint")
    }

    private fun readExact(input: InputStream, destination: ByteArray) {
      var offset = 0
      while (offset < destination.size) {
        val read = input.read(destination, offset, destination.size - offset)
        if (read == -1) throw EOFException("Truncated Barkup manifest frame")
        offset += read
      }
    }
  }

  private val stateDir = File(stagingRoot, "state")
  private val signalBackupsDir = File(stagingRoot, ArchiveFileSystem.MAIN_DIRECTORY_NAME)
  private val filesDir = File(signalBackupsDir, "files")

  private fun requireEnabled() {
    if (!isEnabled()) throw BarkupRestoreDisabledException()
  }

  private fun guardedCheckActive(checkActive: () -> Unit): () -> Unit = {
    requireEnabled()
    checkActive()
  }

  /** Redeems a `collie_barkup_pairing: 1` offer (including `pair create --restore-device <id>`). */
  fun redeemOffer(
    offerText: String,
    now: Instant = Instant.now(),
    checkActive: () -> Unit = {}
  ): BarkupRestoreSession {
    requireEnabled()
    val offer = BarkupOffer.parse(offerText, now)
    val client = BarkupClient(offer.api, http = httpFactory(), checkActive = guardedCheckActive(checkActive))
    val credentials = client.redeem(offer)
    return BarkupRestoreSession.fromCredentials(offer.api, credentials)
  }

  /** Cancellable variant of [redeemOffer] for coroutine callers. */
  suspend fun redeemOfferCancellable(
    offerText: String,
    now: Instant = Instant.now(),
    checkActive: () -> Unit = {}
  ): BarkupRestoreSession {
    requireEnabled()
    val offer = BarkupOffer.parse(offerText, now)
    val client = BarkupClient(offer.api, http = httpFactory(), checkActive = guardedCheckActive(checkActive))
    val credentials = client.redeemCancellable(offer)
    return BarkupRestoreSession.fromCredentials(offer.api, credentials)
  }

  /** Returns a restore session from the active account's Barkup pairing, or null when disabled or unpaired. */
  fun activeSession(): BarkupRestoreSession? {
    if (!isEnabled()) return null
    val enrollment = activeEnrollmentProvider() ?: return null
    return BarkupRestoreSession.fromEnrollment(enrollment)
  }

  internal fun clientFor(session: BarkupRestoreSession, checkActive: () -> Unit = {}): BarkupClient {
    requireEnabled()
    return BarkupClient(session.api, session.token, httpFactory(), guardedCheckActive(checkActive))
  }

  /** Lists finalized snapshot timestamps sorted newest-first. */
  fun listSnapshots(session: BarkupRestoreSession, checkActive: () -> Unit = {}): List<String> {
    requireEnabled()
    return clientFor(session, checkActive).snapshots().sortedDescending()
  }

  /** Discovers the newest finalized snapshot timestamp via `GET /v1/snapshots`. */
  fun discoverLatestSnapshot(session: BarkupRestoreSession, checkActive: () -> Unit = {}): String? {
    requireEnabled()
    return clientFor(session, checkActive).snapshots().maxOrNull()
  }

  /**
   * Downloads snapshot `metadata`, `main`, and `files` manifest (and optionally all referenced media)
   * into canonical V2 `SignalBackups/` layout using resumable HTTP Range transfers.
   */
  fun fetchSnapshot(
    session: BarkupRestoreSession,
    timestamp: String? = null,
    downloadMedia: Boolean = true,
    checkActive: () -> Unit = {}
  ): BarkupStagedSnapshot {
    requireEnabled()
    val client = clientFor(session, checkActive)
    val targetTimestamp = timestamp ?: client.snapshots().maxOrNull() ?: throw BarkupNoSnapshotsException()
    require(BARKUP_TIMESTAMP.matches(targetTimestamp)) { "Invalid Barkup snapshot timestamp" }

    prepareStagingForTimestamp(targetTimestamp)
    val snapshotDir = File(signalBackupsDir, "${ArchiveFileSystem.BACKUP_DIRECTORY_PREFIX}-$targetTimestamp")
    ensureDirectory(snapshotDir)
    ensureDirectory(filesDir)

    val membersDoneDir = File(stateDir, "members")
    ensureDirectory(membersDoneDir)
    for (member in SNAPSHOT_MEMBERS) {
      checkActive()
      val memberFile = File(snapshotDir, member)
      val doneMarker = File(membersDoneDir, "$member.done")
      if (!doneMarker.isFile || !memberFile.isFile) {
        client.downloadSnapshotMemberToFile(targetTimestamp, member, memberFile, resume = true)
        writeMarker(doneMarker)
      }
    }

    val metadataFile = File(snapshotDir, SnapshotFileSystem.METADATA_NAME)
    val mainFile = File(snapshotDir, SnapshotFileSystem.MAIN_NAME)
    val filesManifest = File(snapshotDir, SnapshotFileSystem.FILES_NAME)
    val referencedMedia = parseFilesManifest(filesManifest)

    val stagedWithoutMedia = BarkupStagedSnapshot(
      timestamp = targetTimestamp,
      archiveRoot = stagingRoot,
      signalBackupsDir = signalBackupsDir,
      snapshotDir = snapshotDir,
      metadataFile = metadataFile,
      mainFile = mainFile,
      filesManifest = filesManifest,
      referencedMedia = referencedMedia,
      mediaFiles = emptyMap()
    )

    return if (downloadMedia) {
      fetchSnapshotMedia(client, stagedWithoutMedia, checkActive)
    } else {
      stagedWithoutMedia
    }
  }

  /** Downloads all media referenced by [staged] into `SignalBackups/files/<shard>/<name>` with Range resume. */
  fun fetchSnapshotMedia(
    session: BarkupRestoreSession,
    staged: BarkupStagedSnapshot,
    checkActive: () -> Unit = {}
  ): BarkupStagedSnapshot {
    requireEnabled()
    return fetchSnapshotMedia(clientFor(session, checkActive), staged, checkActive)
  }

  private fun fetchSnapshotMedia(
    client: BarkupClient,
    staged: BarkupStagedSnapshot,
    checkActive: () -> Unit
  ): BarkupStagedSnapshot {
    val mediaDoneDir = File(stateDir, "media")
    ensureDirectory(mediaDoneDir)
    val downloaded = LinkedHashMap<String, File>(staged.referencedMedia.size)

    for (mediaName in staged.referencedMedia) {
      checkActive()
      val shard = mediaName.take(2)
      val destination = File(File(filesDir, shard), mediaName)
      val doneMarker = File(mediaDoneDir, "$mediaName.done")
      if (!doneMarker.isFile || !destination.isFile) {
        client.downloadMediaToFile(shard, mediaName, destination, resume = true)
        writeMarker(doneMarker)
      }
      downloaded[mediaName] = destination
    }

    return staged.copy(mediaFiles = downloaded)
  }

  /** Streams each media object referenced by [filesManifest] directly from `GET /v1/files/<shard>/<name>` to [openSink]. */
  fun streamSnapshotMedia(
    session: BarkupRestoreSession,
    filesManifest: File,
    checkActive: () -> Unit = {},
    openSink: (mediaName: String) -> OutputStream
  ): List<String> {
    requireEnabled()
    val mediaNames = parseFilesManifest(filesManifest)
    val client = clientFor(session, checkActive)
    for (mediaName in mediaNames) {
      checkActive()
      openSink(mediaName).use { sink ->
        client.downloadMedia(mediaName.take(2), mediaName, sink)
      }
    }
    return mediaNames
  }

  /** Verifies that [messageBackupKey] can decrypt and authenticate the staged snapshot's main archive. */
  fun canDecryptSnapshot(
    context: Context,
    staged: BarkupStagedSnapshot,
    messageBackupKey: MessageBackupKey
  ): Boolean {
    requireEnabled()
    return LocalArchiver.canDecryptMainArchive(staged.openSnapshotFileSystem(context), messageBackupKey)
  }

  /**
   * End-to-end Barkup restore into Collie's V2 archive restore pipeline:
   * 1. Discovers the newest finalized snapshot (or uses [timestamp]) and fetches `metadata`, `main`, and `files`.
   * 2. Verifies [messageBackupKey] decrypts `main` before downloading media.
   * 3. Downloads referenced media objects via `GET /v1/files/<shard>/<name>` (Range-resumable).
   * 4. Imports the V2 archive via [LocalArchiver.import] and hands off staged media to [onMediaStaged].
   */
  suspend fun importSnapshot(
    context: Context,
    session: BarkupRestoreSession,
    selfData: BackupRepository.SelfData,
    messageBackupKey: MessageBackupKey,
    timestamp: String? = null,
    checkActive: () -> Unit = {},
    onMediaStaged: (File) -> Unit = { archiveRoot ->
      AppDependencies.jobManager.add(LocalBackupRestoreMediaJob.create(Uri.fromFile(archiveRoot)))
    },
    runImport: suspend (() -> ImportResult) -> ImportResult
  ): RestoreResult {
    requireEnabled()
    val stagedHeader = fetchSnapshot(session, timestamp, downloadMedia = false, checkActive = checkActive)
    if (!canDecryptSnapshot(context, stagedHeader, messageBackupKey)) {
      return RestoreResult.failure(LocalArchiver.RestoreFailure.ImportFailed)
    }
    val stagedComplete = fetchSnapshotMedia(session, stagedHeader, checkActive)
    val result = LocalArchiver.import(
      snapshotFileSystem = stagedComplete.openSnapshotFileSystem(context),
      selfData = selfData,
      messageBackupKey = messageBackupKey,
      runImport = runImport
    )
    if (result is Result.Success) {
      onMediaStaged(stagedComplete.archiveRoot)
    }
    return result
  }

  fun clearStaging() {
    if (stagingRoot.exists() && !stagingRoot.deleteRecursively()) {
      throw IOException("Unable to clear Barkup restore staging directory")
    }
  }

  private fun prepareStagingForTimestamp(timestamp: String) {
    val marker = File(stateDir, "timestamp")
    val existing = if (marker.isFile) {
      runCatching { marker.readText(Charsets.US_ASCII) }.getOrNull()
    } else {
      null
    }
    if (existing != timestamp) {
      clearStaging()
      ensureDirectory(stateDir)
      atomicText(marker, timestamp)
    }
  }

  private fun ensureDirectory(dir: File) {
    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
      throw IOException("Unable to create Barkup restore directory")
    }
  }

  private fun writeMarker(file: File) = atomicText(file, "1")

  private fun atomicText(file: File, text: String) {
    val parent = file.parentFile ?: throw IOException("Missing parent directory for Barkup restore state")
    ensureDirectory(parent)
    val temp = File(parent, "${file.name}.tmp")
    FileOutputStream(temp, false).use { output ->
      output.write(text.toByteArray(Charsets.US_ASCII))
      output.fd.sync()
    }
    if (!temp.renameTo(file)) {
      temp.delete()
      throw IOException("Unable to persist Barkup restore state")
    }
  }
}

internal class BarkupRestoreDisabledException : IOException("Barkup remote restore is not enabled")
internal class BarkupNoSnapshotsException : IOException("No finalized Barkup snapshots available")
