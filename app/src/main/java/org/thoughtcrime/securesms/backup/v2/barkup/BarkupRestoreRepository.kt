/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okio.ByteString.Companion.encodeUtf8
import org.signal.archive.local.proto.Metadata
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
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Authenticated Barkup v1 session obtained from a pairing/restore offer or an active enrollment. */
internal class BarkupRestoreSession(
  api: HttpUrl,
  val token: String,
  val deviceId: String? = null,
  val privateRoutes: BarkupPrivateRoutes? = null
) {
  val api: HttpUrl = barkupApi(api.toString())

  init {
    require(BEARER_TOKEN.matches(token)) { "Invalid Barkup token" }
  }

  companion object {
    fun fromEnrollment(enrollment: CollieBarkupValues.Enrollment): BarkupRestoreSession {
      return BarkupRestoreSession(api = enrollment.api, token = enrollment.token, privateRoutes = enrollment.privateRoutes)
    }

    fun fromCredentials(api: HttpUrl, credentials: BarkupCredentials): BarkupRestoreSession {
      return BarkupRestoreSession(api = api, token = credentials.token, deviceId = credentials.deviceId, privateRoutes = credentials.privateRoutes)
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
  },
  private val maxMainBytes: Long = DEFAULT_MAX_MAIN_BYTES,
  private val maxMediaFileBytes: Long = DEFAULT_MAX_MEDIA_FILE_BYTES,
  private val minFreeSpaceBytes: Long = DEFAULT_MIN_FREE_SPACE_BYTES,
  private val downloadChunkBytes: Long = BarkupClient.DEFAULT_DOWNLOAD_CHUNK_BYTES,
  private val usableSpaceProvider: (File) -> Long = { it.usableSpace }
) {
  companion object {
    internal const val STAGING_DIR_NAME = "barkup-restore"
    internal const val MAX_METADATA_BYTES = 64 * 1024L
    internal const val MAX_FILES_MANIFEST_BYTES = 16 * 1024 * 1024L
    internal const val MAX_FILES_MANIFEST_ENTRIES = 200_000
    internal const val DEFAULT_MAX_MAIN_BYTES = 2L * 1024 * 1024 * 1024
    internal const val DEFAULT_MAX_MEDIA_FILE_BYTES = 1L * 1024 * 1024 * 1024
    internal const val DEFAULT_MIN_FREE_SPACE_BYTES = 64L * 1024 * 1024
    private const val MAX_MANIFEST_FRAME_BYTES = 128
    private const val CANONICAL_FILES_FRAME_BYTES = 66
    private const val FILES_FRAME_TAG_MEDIA_NAME: Byte = 0x0a
    private const val FILES_FRAME_MEDIA_NAME_LEN: Byte = 0x40
    private val stagingLocks = ConcurrentHashMap<String, ReentrantLock>()

    fun createDefault(): BarkupRestoreRepository {
      return BarkupRestoreRepository(File(AppDependencies.application.noBackupFilesDir, STAGING_DIR_NAME))
    }

    internal fun stagingIdentity(session: BarkupRestoreSession, timestamp: String): String {
      return "${session.api}\u0000${session.token}\u0000$timestamp".encodeUtf8().sha256().hex()
    }

    /**
     * Strictly parses Barkup v1 length-delimited `FilesFrame` records (`0x0a 0x40` + 64 lowercase ASCII hex bytes),
     * failing closed on truncation, unknown/duplicate fields, non-canonical or overflowing varints, oversized manifests,
     * excessive entry counts, symlinks, or invalid names.
     */
    internal fun parseFilesManifest(
      filesManifest: File,
      maxBytes: Long = MAX_FILES_MANIFEST_BYTES,
      maxEntries: Int = MAX_FILES_MANIFEST_ENTRIES
    ): List<String> {
      require(maxBytes >= 0L) { "Invalid maxBytes" }
      require(maxEntries >= 0) { "Invalid maxEntries" }
      val manifestPath = filesManifest.toPath()
      if (Files.isSymbolicLink(manifestPath)) {
        throw IOException("Barkup files manifest must not be a symbolic link")
      }
      if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Barkup files manifest is not a regular file")
      }
      if (filesManifest.length() > maxBytes) {
        throw IOException("Barkup files manifest exceeds size limit")
      }

      val names = LinkedHashSet<String>()
      var frameCount = 0
      filesManifest.inputStream().buffered().use { raw ->
        val input = BoundedInput(raw, maxBytes)
        while (true) {
          val length = readVarInt32OrEof(input) ?: break
          if (length <= 0 || length > MAX_MANIFEST_FRAME_BYTES) {
            throw IOException("Invalid Barkup manifest frame length")
          }
          val frameBytes = ByteArray(length)
          readExact(input, frameBytes)
          val mediaName = decodeCanonicalFilesFrame(frameBytes)
          frameCount += 1
          if (frameCount > maxEntries) {
            throw IOException("Barkup files manifest exceeds entry limit")
          }
          names.add(mediaName)
        }
      }
      return names.toList()
    }

    private fun decodeCanonicalFilesFrame(frameBytes: ByteArray): String {
      if (frameBytes.size != CANONICAL_FILES_FRAME_BYTES ||
        frameBytes[0] != FILES_FRAME_TAG_MEDIA_NAME ||
        frameBytes[1] != FILES_FRAME_MEDIA_NAME_LEN
      ) {
        throw IOException("Invalid Barkup manifest frame")
      }
      for (index in 2 until CANONICAL_FILES_FRAME_BYTES) {
        val byte = frameBytes[index].toInt() and 0xFF
        val isHexDigit = (byte in '0'.code..'9'.code) || (byte in 'a'.code..'f'.code)
        if (!isHexDigit) {
          throw IOException("Invalid Barkup manifest media name")
        }
      }
      return String(frameBytes, 2, 64, Charsets.US_ASCII)
    }

    private fun readVarInt32OrEof(input: BoundedInput): Int? {
      var result = 0
      var shift = 0
      while (shift < 32) {
        val next = input.readByte()
        if (next == -1) {
          if (shift == 0) return null
          throw EOFException("Truncated Barkup manifest varint")
        }
        if (shift == 28 && next > 0x07) {
          throw IOException("Overflowing Barkup manifest varint")
        }
        if (shift > 0 && next == 0x00) {
          throw IOException("Non-canonical overlong Barkup manifest varint")
        }
        result = result or ((next and 0x7F) shl shift)
        if ((next and 0x80) == 0) {
          return result
        }
        shift += 7
      }
      throw IOException("Invalid Barkup manifest varint")
    }

    private fun readExact(input: BoundedInput, destination: ByteArray) {
      var offset = 0
      while (offset < destination.size) {
        val read = input.read(destination, offset, destination.size - offset)
        if (read == -1) throw EOFException("Truncated Barkup manifest frame")
        offset += read
      }
    }

    private class BoundedInput(
      private val delegate: InputStream,
      private val maxBytes: Long
    ) {
      private var bytesRead = 0L

      fun readByte(): Int {
        val value = delegate.read()
        if (value != -1) {
          bytesRead += 1
          if (bytesRead > maxBytes) {
            throw IOException("Barkup files manifest exceeds size limit")
          }
        }
        return value
      }

      fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = delegate.read(buffer, offset, length)
        if (read > 0) {
          bytesRead += read
          if (bytesRead > maxBytes) {
            throw IOException("Barkup files manifest exceeds size limit")
          }
        }
        return read
      }
    }
  }

  init {
    require(maxMainBytes > 0L) { "Invalid maxMainBytes" }
    require(maxMediaFileBytes > 0L) { "Invalid maxMediaFileBytes" }
    require(minFreeSpaceBytes >= 0L) { "Invalid minFreeSpaceBytes" }
    require(downloadChunkBytes > 0L) { "Invalid downloadChunkBytes" }
  }

  private val activeDir = File(stagingRoot, "active")
  private val stateDir = File(activeDir, "state")
  private val signalBackupsDir = File(activeDir, ArchiveFileSystem.MAIN_DIRECTORY_NAME)
  private val filesDir = File(signalBackupsDir, "files")
  private val handoffsDir = File(stagingRoot, "handoffs")

  private fun requireEnabled() {
    if (!isEnabled()) throw BarkupRestoreDisabledException()
  }

  private fun guardedCheckActive(checkActive: () -> Unit): () -> Unit = {
    requireEnabled()
    checkActive()
  }

  private inline fun <T> withClient(
    session: BarkupRestoreSession,
    noinline checkActive: () -> Unit,
    block: (BarkupClient) -> T
  ): T {
    val activeCheck = guardedCheckActive(checkActive)
    activeCheck()
    val http = httpFactory()
    val client = BarkupClient(
      api = session.api,
      token = session.token,
      privateRoutes = session.privateRoutes,
      http = http,
      checkActive = activeCheck,
      downloadChunkBytes = downloadChunkBytes
    )
    return try {
      block(client)
    } finally {
      closeOwnedClient(client, http)
    }
  }

  private inline fun <T> withUnauthenticatedClient(
    offer: BarkupOffer,
    noinline checkActive: () -> Unit,
    block: (BarkupClient) -> T
  ): T {
    val activeCheck = guardedCheckActive(checkActive)
    activeCheck()
    val http = httpFactory()
    val client = BarkupClient(
      api = offer.api,
      privateRoutes = offer.privateRoutes,
      http = http,
      checkActive = activeCheck,
      downloadChunkBytes = downloadChunkBytes
    )
    return try {
      block(client)
    } finally {
      closeOwnedClient(client, http)
    }
  }

  private fun closeOwnedClient(client: BarkupClient, http: OkHttpClient) {
    runCatching { client.cancel() }
    runCatching { http.dispatcher.cancelAll() }
    runCatching { http.dispatcher.executorService.shutdown() }
    runCatching { http.connectionPool.evictAll() }
    runCatching { http.cache?.close() }
  }

  /** Redeems a `collie_barkup_pairing: 1` offer (including `pair create --restore-device <id>`). */
  fun redeemOffer(
    offerText: String,
    now: Instant = Instant.now(),
    checkActive: () -> Unit = {}
  ): BarkupRestoreSession {
    val activeCheck = guardedCheckActive(checkActive)
    activeCheck()
    val offer = BarkupOffer.parse(offerText, now)
    return withUnauthenticatedClient(offer, activeCheck) { client ->
      val credentials = client.redeem(offer)
      BarkupRestoreSession.fromCredentials(offer.api, credentials)
    }
  }

  /** Cancellable variant of [redeemOffer] for coroutine callers. */
  suspend fun redeemOfferCancellable(
    offerText: String,
    now: Instant = Instant.now(),
    checkActive: () -> Unit = {}
  ): BarkupRestoreSession {
    val activeCheck = guardedCheckActive(checkActive)
    activeCheck()
    val offer = BarkupOffer.parse(offerText, now)
    return withUnauthenticatedClient(offer, activeCheck) { client ->
      val credentials = client.redeemCancellable(offer)
      BarkupRestoreSession.fromCredentials(offer.api, credentials)
    }
  }

  /** Returns a restore session from the active account's Barkup pairing, or null when disabled or unpaired. */
  fun activeSession(): BarkupRestoreSession? {
    if (!isEnabled()) return null
    val enrollment = activeEnrollmentProvider() ?: return null
    return BarkupRestoreSession.fromEnrollment(enrollment)
  }

  /** Lists finalized snapshot timestamps sorted newest-first. */
  fun listSnapshots(session: BarkupRestoreSession, checkActive: () -> Unit = {}): List<String> {
    val activeCheck = guardedCheckActive(checkActive)
    return withClient(session, activeCheck) { client ->
      client.snapshots().sortedDescending()
    }
  }

  /** Discovers the newest finalized snapshot timestamp via `GET /v1/snapshots`. */
  fun discoverLatestSnapshot(session: BarkupRestoreSession, checkActive: () -> Unit = {}): String? {
    val activeCheck = guardedCheckActive(checkActive)
    return withClient(session, activeCheck) { client ->
      client.snapshots().maxOrNull()
    }
  }

  /**
   * Downloads snapshot `metadata` and `main`, verifies `metadata.version <= LocalArchiver.VERSION`
   * (and decryption via [messageBackupKey] when supplied) BEFORE fetching and parsing the unauthenticated
   * `files` manifest, and optionally downloads all referenced media into canonical V2 `SignalBackups/` layout
   * using chunked resumable HTTP Range transfers.
   */
  fun fetchSnapshot(
    session: BarkupRestoreSession,
    timestamp: String? = null,
    downloadMedia: Boolean = true,
    checkActive: () -> Unit = {},
    context: Context? = null,
    messageBackupKey: MessageBackupKey? = null
  ): BarkupStagedSnapshot {
    val activeCheck = guardedCheckActive(checkActive)
    activeCheck()
    if (messageBackupKey != null) {
      requireNotNull(context) { "Context is required to verify snapshot decryption" }
    }
    return withStagingLock {
      withClient(session, activeCheck) { client ->
        val targetTimestamp = timestamp ?: client.snapshots().maxOrNull() ?: throw BarkupNoSnapshotsException()
        require(BARKUP_TIMESTAMP.matches(targetTimestamp)) { "Invalid Barkup snapshot timestamp" }

        val headerStaged = fetchVerifiedHeaderLocked(
          session = session,
          client = client,
          targetTimestamp = targetTimestamp,
          activeCheck = activeCheck,
          onUnsupportedVersion = { backupVersion ->
            deleteTreeNoFollow(activeDir)
            throw BarkupUnsupportedVersionException(backupVersion, LocalArchiver.VERSION)
          }
        )

        if (messageBackupKey != null) {
          if (!canDecryptSnapshotInternal(requireNotNull(context), headerStaged, messageBackupKey)) {
            deleteTreeNoFollow(activeDir)
            throw BarkupInvalidKeyException()
          }
        }

        val stagedWithoutMedia = fetchFilesManifestLocked(client, headerStaged, activeCheck)
        if (downloadMedia) {
          fetchSnapshotMediaLocked(session, client, stagedWithoutMedia, activeCheck)
        } else {
          stagedWithoutMedia
        }
      }
    }
  }

  /** Downloads all media referenced by [staged] into `SignalBackups/files/<shard>/<name>` with Range resume. */
  fun fetchSnapshotMedia(
    session: BarkupRestoreSession,
    staged: BarkupStagedSnapshot,
    checkActive: () -> Unit = {}
  ): BarkupStagedSnapshot {
    val activeCheck = guardedCheckActive(checkActive)
    activeCheck()
    validateStagedForMediaFetch(staged)
    return withStagingLock {
      withClient(session, activeCheck) { client ->
        fetchSnapshotMediaLocked(session, client, staged, activeCheck)
      }
    }
  }

  /** Streams each media object referenced by [filesManifest] directly from `GET /v1/files/<shard>/<name>` to [openSink]. */
  fun streamSnapshotMedia(
    session: BarkupRestoreSession,
    filesManifest: File,
    checkActive: () -> Unit = {},
    openSink: (mediaName: String) -> OutputStream
  ): List<String> {
    val activeCheck = guardedCheckActive(checkActive)
    activeCheck()
    val mediaNames = parseFilesManifest(filesManifest)
    withClient(session, activeCheck) { client ->
      for (mediaName in mediaNames) {
        activeCheck()
        openSink(mediaName).use { sink ->
          client.downloadMediaChunked(mediaName.take(2), mediaName, sink, maxBytes = maxMediaFileBytes)
        }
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
    return canDecryptSnapshotInternal(context, staged, messageBackupKey)
  }

  /**
   * End-to-end Barkup restore into Collie's V2 archive restore pipeline:
   * 1. Discovers the newest finalized snapshot (or uses [timestamp]) and fetches `metadata` + `main`.
   * 2. Verifies `metadata.version <= LocalArchiver.VERSION` and [messageBackupKey] decrypts `main` BEFORE fetching `files`.
   * 3. Fetches and parses `files` manifest, then downloads referenced media objects via chunked Range transfers.
   * 4. Promotes staged files to an isolated handoff directory so subsequent restores cannot interfere with async media jobs.
   * 5. Imports the V2 archive via [LocalArchiver.import], invoking [onMediaStaged] inside [runImport] right after `importBackup()` succeeds.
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
  ): RestoreResult = withContext(Dispatchers.IO) {
    val coroutineContext = currentCoroutineContext()
    coroutineContext.ensureActive()
    val activeCheck = guardedCheckActive {
      coroutineContext.ensureActive()
      checkActive()
    }
    activeCheck()

    val job = coroutineContext[Job]
    val handoffStaged: BarkupStagedSnapshot = withStagingLock {
      val http = httpFactory()
      val client = BarkupClient(
        api = session.api,
        token = session.token,
        privateRoutes = session.privateRoutes,
        http = http,
        checkActive = activeCheck,
        downloadChunkBytes = downloadChunkBytes
      )
      val cancelHandle = job?.invokeOnCompletion { cause ->
        if (cause != null) {
          client.cancel()
        }
      }
      try {
        coroutineContext.ensureActive()
        val targetTimestamp = timestamp ?: client.snapshots().maxOrNull() ?: throw BarkupNoSnapshotsException()
        require(BARKUP_TIMESTAMP.matches(targetTimestamp)) { "Invalid Barkup snapshot timestamp" }

        coroutineContext.ensureActive()
        var versionMismatch: LocalArchiver.RestoreFailure.VersionMismatch? = null
        val headerStaged = fetchVerifiedHeaderLocked(
          session = session,
          client = client,
          targetTimestamp = targetTimestamp,
          activeCheck = activeCheck,
          onUnsupportedVersion = { backupVersion ->
            deleteTreeNoFollow(activeDir)
            versionMismatch = LocalArchiver.RestoreFailure.VersionMismatch(backupVersion, LocalArchiver.VERSION)
          }
        )
        versionMismatch?.let { return@withContext RestoreResult.failure(it) }

        coroutineContext.ensureActive()
        if (!canDecryptSnapshotInternal(context, headerStaged, messageBackupKey)) {
          deleteTreeNoFollow(activeDir)
          return@withContext RestoreResult.failure(LocalArchiver.RestoreFailure.ImportFailed)
        }

        coroutineContext.ensureActive()
        val stagedWithoutMedia = fetchFilesManifestLocked(client, headerStaged, activeCheck)

        coroutineContext.ensureActive()
        val stagedComplete = fetchSnapshotMediaLocked(session, client, stagedWithoutMedia, activeCheck)

        coroutineContext.ensureActive()
        if (CollieFlags.settingsBackup) {
          val settings = requireContainedInStaging(File(stagedComplete.snapshotDir, SnapshotFileSystem.SETTINGS_NAME))
          Files.deleteIfExists(settings.toPath())
          try {
            Files.newOutputStream(settings.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { output ->
              client.downloadSnapshotMember(targetTimestamp, SnapshotFileSystem.SETTINGS_NAME, output, maxBytes = 9L * 1024 * 1024)
            }
          } catch (error: IOException) {
            coroutineContext.ensureActive()
            // An absent member is normal. An incomplete one triggers the non-fatal restore warning.
            if (error is BarkupHttpException && error.status in setOf(400, 404, 405, 422)) Files.deleteIfExists(settings.toPath())
          }
          activeCheck()
        }
        promoteActiveToHandoffLocked(stagedComplete)
      } catch (error: IOException) {
        coroutineContext.ensureActive()
        throw error
      } finally {
        cancelHandle?.dispose()
        closeOwnedClient(client, http)
      }
    }

    coroutineContext.ensureActive()
    activeCheck()

    var mediaHandedOff = false
    val result = try {
      LocalArchiver.import(
        snapshotFileSystem = handoffStaged.openSnapshotFileSystem(context),
        selfData = selfData,
        messageBackupKey = messageBackupKey,
        runImport = { importBackup ->
          runImport {
            coroutineContext.ensureActive()
            activeCheck()
            val importResult = importBackup()
            if (importResult is ImportResult.Success) {
              onMediaStaged(handoffStaged.archiveRoot)
              mediaHandedOff = true
            }
            importResult
          }
        }
      )
    } catch (error: Throwable) {
      if (!mediaHandedOff) {
        withStagingLock { deleteTreeNoFollow(handoffStaged.archiveRoot) }
      }
      throw error
    }
    if (result !is Result.Success && !mediaHandedOff) {
      withStagingLock { deleteTreeNoFollow(handoffStaged.archiveRoot) }
    }
    result
  }

  /** Safely removes all staged Barkup files without traversing symbolic links, including dangling symlinks. */
  fun clearStaging() {
    withStagingLock(allowSymlinkRoot = true) {
      deleteTreeNoFollow(stagingRoot)
    }
  }

  private fun fetchVerifiedHeaderLocked(
    session: BarkupRestoreSession,
    client: BarkupClient,
    targetTimestamp: String,
    activeCheck: () -> Unit,
    onUnsupportedVersion: (Int) -> Unit
  ): BarkupStagedSnapshot {
    prepareStagingForIdentityLocked(session, targetTimestamp)
    val snapshotDir = File(signalBackupsDir, "${ArchiveFileSystem.BACKUP_DIRECTORY_PREFIX}-$targetTimestamp")
    ensureDirectory(signalBackupsDir)
    ensureDirectory(snapshotDir)
    ensureDirectory(filesDir)

    val membersDoneDir = File(stateDir, "members")
    ensureDirectory(membersDoneDir)

    // 1. Download metadata first (bounded to 64 KiB) and validate its version before downloading main or files.
    activeCheck()
    val metadataFile = File(snapshotDir, SnapshotFileSystem.METADATA_NAME)
    val metadataDone = File(membersDoneDir, "${SnapshotFileSystem.METADATA_NAME}.done")
    requireContainedInStaging(metadataFile)
    requireContainedInStaging(metadataDone)
    if (!isRegularFileNoFollow(metadataDone) || !isRegularFileNoFollow(metadataFile)) {
      client.downloadSnapshotMemberToFile(
        timestamp = targetTimestamp,
        member = SnapshotFileSystem.METADATA_NAME,
        destination = metadataFile,
        resume = true,
        maxBytes = MAX_METADATA_BYTES,
        checkCapacity = { requireFreeSpace(snapshotDir, it) }
      )
      writeMarker(metadataDone)
    }
    val metadata = readAndValidateMetadata(metadataFile)
    if (metadata.version > LocalArchiver.VERSION) {
      onUnsupportedVersion(metadata.version)
      return BarkupStagedSnapshot(
        timestamp = targetTimestamp,
        archiveRoot = activeDir,
        signalBackupsDir = signalBackupsDir,
        snapshotDir = snapshotDir,
        metadataFile = metadataFile,
        mainFile = File(snapshotDir, SnapshotFileSystem.MAIN_NAME),
        filesManifest = File(snapshotDir, SnapshotFileSystem.FILES_NAME),
        referencedMedia = emptyList(),
        mediaFiles = emptyMap()
      )
    }

    // 2. Download main archive (bounded + free-space checked) BEFORE requesting the unauthenticated files manifest.
    activeCheck()
    val mainFile = File(snapshotDir, SnapshotFileSystem.MAIN_NAME)
    val mainDone = File(membersDoneDir, "${SnapshotFileSystem.MAIN_NAME}.done")
    requireContainedInStaging(mainFile)
    requireContainedInStaging(mainDone)
    if (!isRegularFileNoFollow(mainDone) || !isRegularFileNoFollow(mainFile)) {
      client.downloadSnapshotMemberToFile(
        timestamp = targetTimestamp,
        member = SnapshotFileSystem.MAIN_NAME,
        destination = mainFile,
        resume = true,
        maxBytes = maxMainBytes,
        checkCapacity = { requireFreeSpace(snapshotDir, it) }
      )
      writeMarker(mainDone)
    }

    return BarkupStagedSnapshot(
      timestamp = targetTimestamp,
      archiveRoot = activeDir,
      signalBackupsDir = signalBackupsDir,
      snapshotDir = snapshotDir,
      metadataFile = metadataFile,
      mainFile = mainFile,
      filesManifest = File(snapshotDir, SnapshotFileSystem.FILES_NAME),
      referencedMedia = emptyList(),
      mediaFiles = emptyMap()
    )
  }

  private fun fetchFilesManifestLocked(
    client: BarkupClient,
    headerStaged: BarkupStagedSnapshot,
    activeCheck: () -> Unit
  ): BarkupStagedSnapshot {
    activeCheck()
    val membersDoneDir = File(stateDir, "members")
    ensureDirectory(membersDoneDir)
    val filesManifest = headerStaged.filesManifest
    val filesDone = File(membersDoneDir, "${SnapshotFileSystem.FILES_NAME}.done")
    requireContainedInStaging(filesManifest)
    requireContainedInStaging(filesDone)

    val alreadyMarkedDone = isRegularFileNoFollow(filesDone) && isRegularFileNoFollow(filesManifest)
    if (!alreadyMarkedDone) {
      client.downloadSnapshotMemberToFile(
        timestamp = headerStaged.timestamp,
        member = SnapshotFileSystem.FILES_NAME,
        destination = filesManifest,
        resume = true,
        maxBytes = MAX_FILES_MANIFEST_BYTES,
        checkCapacity = { requireFreeSpace(headerStaged.snapshotDir, it) }
      )
    }
    val referencedMedia = try {
      parseFilesManifest(filesManifest)
    } catch (error: Throwable) {
      runCatching { Files.deleteIfExists(filesManifest.toPath()) }
      runCatching { Files.deleteIfExists(filesDone.toPath()) }
      throw error
    }
    if (!alreadyMarkedDone) {
      writeMarker(filesDone)
    }
    return headerStaged.copy(referencedMedia = referencedMedia)
  }

  private fun validateStagedForMediaFetch(staged: BarkupStagedSnapshot) {
    require(BARKUP_TIMESTAMP.matches(staged.timestamp)) { "Invalid Barkup snapshot timestamp" }
    for (mediaName in staged.referencedMedia) {
      require(BARKUP_MEDIA_NAME.matches(mediaName)) { "Invalid Barkup media name" }
    }
    requireContainedInStaging(staged.archiveRoot)
    requireContainedInStaging(staged.signalBackupsDir)
    requireContainedInStaging(staged.snapshotDir)
    val expectedArchiveRoot = activeDir.canonicalFile
    val expectedSignalBackups = signalBackupsDir.canonicalFile
    val expectedSnapshotDir = File(signalBackupsDir, "${ArchiveFileSystem.BACKUP_DIRECTORY_PREFIX}-${staged.timestamp}").canonicalFile
    if (staged.archiveRoot.canonicalFile != expectedArchiveRoot ||
      staged.signalBackupsDir.canonicalFile != expectedSignalBackups ||
      staged.snapshotDir.canonicalFile != expectedSnapshotDir
    ) {
      throw IOException("Barkup staged snapshot does not belong to active staging directory")
    }
  }

  private fun fetchSnapshotMediaLocked(
    session: BarkupRestoreSession,
    client: BarkupClient,
    staged: BarkupStagedSnapshot,
    activeCheck: () -> Unit
  ): BarkupStagedSnapshot {
    validateStagedForMediaFetch(staged)
    verifyStagingIdentityLocked(session, staged.timestamp)

    val mediaDoneDir = File(stateDir, "media")
    ensureDirectory(mediaDoneDir)
    ensureDirectory(filesDir)
    val downloaded = LinkedHashMap<String, File>(staged.referencedMedia.size)

    for (mediaName in staged.referencedMedia) {
      activeCheck()
      val shard = mediaName.take(2)
      val shardDir = File(filesDir, shard)
      val destination = File(shardDir, mediaName)
      val doneMarker = File(mediaDoneDir, "$mediaName.done")
      requireContainedInStaging(shardDir)
      requireContainedInStaging(destination)
      requireContainedInStaging(doneMarker)
      ensureDirectory(shardDir)

      if (!isRegularFileNoFollow(doneMarker) || !isRegularFileNoFollow(destination)) {
        client.downloadMediaToFile(
          shard = shard,
          name = mediaName,
          destination = destination,
          resume = true,
          maxBytes = maxMediaFileBytes,
          checkCapacity = { requireFreeSpace(shardDir, it) }
        )
        writeMarker(doneMarker)
      }
      downloaded[mediaName] = destination
    }

    return staged.copy(mediaFiles = downloaded)
  }

  private fun promoteActiveToHandoffLocked(staged: BarkupStagedSnapshot): BarkupStagedSnapshot {
    ensureDirectory(handoffsDir)
    val handoffRoot = File(handoffsDir, "${staged.timestamp}-${UUID.randomUUID()}")
    requireContainedInStaging(handoffRoot)
    ensureDirectory(handoffRoot)

    val targetSignalBackups = File(handoffRoot, ArchiveFileSystem.MAIN_DIRECTORY_NAME)
    requireContainedInStaging(targetSignalBackups)
    requireContainedInStaging(signalBackupsDir)
    try {
      Files.move(signalBackupsDir.toPath(), targetSignalBackups.toPath(), StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
      Files.move(signalBackupsDir.toPath(), targetSignalBackups.toPath())
    }
    deleteTreeNoFollow(activeDir)

    val snapshotDir = File(targetSignalBackups, "${ArchiveFileSystem.BACKUP_DIRECTORY_PREFIX}-${staged.timestamp}")
    val handoffFilesDir = File(targetSignalBackups, "files")
    val mediaFiles = staged.referencedMedia.associateWith { mediaName ->
      File(File(handoffFilesDir, mediaName.take(2)), mediaName)
    }
    return BarkupStagedSnapshot(
      timestamp = staged.timestamp,
      archiveRoot = handoffRoot,
      signalBackupsDir = targetSignalBackups,
      snapshotDir = snapshotDir,
      metadataFile = File(snapshotDir, SnapshotFileSystem.METADATA_NAME),
      mainFile = File(snapshotDir, SnapshotFileSystem.MAIN_NAME),
      filesManifest = File(snapshotDir, SnapshotFileSystem.FILES_NAME),
      referencedMedia = staged.referencedMedia,
      mediaFiles = mediaFiles
    )
  }

  private fun canDecryptSnapshotInternal(
    context: Context,
    staged: BarkupStagedSnapshot,
    messageBackupKey: MessageBackupKey
  ): Boolean {
    val metadata = runCatching { readAndValidateMetadata(staged.metadataFile) }.getOrNull() ?: return false
    if (metadata.version > LocalArchiver.VERSION || metadata.backupId == null) {
      return false
    }
    val mainPath = staged.mainFile.toPath()
    if (Files.isSymbolicLink(mainPath) || !Files.isRegularFile(mainPath, LinkOption.NOFOLLOW_LINKS)) {
      return false
    }
    return LocalArchiver.canDecryptMainArchive(staged.openSnapshotFileSystem(context), messageBackupKey)
  }

  private fun readAndValidateMetadata(metadataFile: File): Metadata {
    val path = metadataFile.toPath()
    if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      throw IOException("Barkup metadata is not a regular file")
    }
    if (metadataFile.length() > MAX_METADATA_BYTES) {
      throw IOException("Barkup metadata exceeds size limit")
    }
    val bytes = metadataFile.readBytes()
    if (bytes.size > MAX_METADATA_BYTES) {
      throw IOException("Barkup metadata exceeds size limit")
    }
    return try {
      Metadata.ADAPTER.decode(bytes)
    } catch (error: IOException) {
      throw IOException("Invalid Barkup metadata", error)
    }
  }

  private fun prepareStagingForIdentityLocked(session: BarkupRestoreSession, timestamp: String) {
    val expected = stagingIdentity(session, timestamp)
    canonicalRootPath()
    if (Files.isSymbolicLink(activeDir.toPath()) ||
      (Files.exists(activeDir.toPath(), LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(activeDir.toPath(), LinkOption.NOFOLLOW_LINKS))
    ) {
      deleteTreeNoFollow(activeDir)
    }
    val marker = File(stateDir, "identity")
    val existing = if (Files.exists(activeDir.toPath(), LinkOption.NOFOLLOW_LINKS) &&
      !Files.isSymbolicLink(stateDir.toPath()) &&
      !Files.isSymbolicLink(marker.toPath()) &&
      Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS) &&
      marker.length() == 64L
    ) {
      runCatching { marker.readText(Charsets.US_ASCII) }.getOrNull()
    } else {
      null
    }
    if (existing != expected) {
      deleteTreeNoFollow(activeDir)
      ensureDirectory(activeDir)
      ensureDirectory(stateDir)
      atomicText(marker, expected)
    }
  }

  private fun verifyStagingIdentityLocked(session: BarkupRestoreSession, timestamp: String) {
    val expected = stagingIdentity(session, timestamp)
    val marker = File(stateDir, "identity")
    requireContainedInStaging(marker)
    val actual = if (isRegularFileNoFollow(marker) && marker.length() == 64L) {
      runCatching { marker.readText(Charsets.US_ASCII) }.getOrNull()
    } else {
      null
    }
    if (actual != expected) {
      throw IOException("Barkup staging identity does not match session")
    }
  }

  private inline fun <T> withStagingLock(allowSymlinkRoot: Boolean = false, block: () -> T): T {
    val lockKey = if (allowSymlinkRoot && Files.isSymbolicLink(stagingRoot.toPath())) {
      stagingRoot.toPath().toAbsolutePath().normalize().toString()
    } else {
      canonicalRootPath().toString()
    }
    val lock = stagingLocks.computeIfAbsent(lockKey) { ReentrantLock() }
    return lock.withLock(block)
  }

  private fun canonicalRootPath(): Path {
    val rootPath = stagingRoot.toPath()
    if (Files.isSymbolicLink(rootPath)) {
      throw IOException("Barkup staging root must not be a symbolic link")
    }
    return stagingRoot.canonicalFile.toPath()
  }

  private fun requireContainedInStaging(target: File, allowRootItself: Boolean = false): File {
    val canonicalRoot = canonicalRootPath()
    val normalizedRoot = stagingRoot.toPath().toAbsolutePath().normalize()
    val normalizedTarget = target.toPath().toAbsolutePath().normalize()
    if (normalizedTarget.startsWith(normalizedRoot)) {
      var current = normalizedRoot
      if (Files.isSymbolicLink(current)) {
        throw IOException("Barkup staging path must not traverse a symbolic link")
      }
      val relative = normalizedRoot.relativize(normalizedTarget)
      if (relative.toString().isNotEmpty()) {
        for (part in relative) {
          current = current.resolve(part)
          if (Files.isSymbolicLink(current)) {
            throw IOException("Barkup staging path must not traverse a symbolic link")
          }
        }
      }
    } else if (Files.isSymbolicLink(normalizedTarget)) {
      throw IOException("Barkup staging path must not be a symbolic link")
    }

    val canonicalTarget = target.canonicalFile.toPath()
    val contained = if (allowRootItself) {
      canonicalTarget.startsWith(canonicalRoot)
    } else {
      canonicalTarget.startsWith(canonicalRoot) && canonicalTarget != canonicalRoot
    }
    if (!contained) {
      throw IOException("Barkup staging path escapes staging root")
    }
    var canonicalCurrent = canonicalRoot
    val canonicalRelative = canonicalRoot.relativize(canonicalTarget)
    if (canonicalRelative.toString().isNotEmpty()) {
      for (part in canonicalRelative) {
        canonicalCurrent = canonicalCurrent.resolve(part)
        if (Files.isSymbolicLink(canonicalCurrent)) {
          throw IOException("Barkup staging path must not traverse a symbolic link")
        }
      }
    }
    return target
  }

  private fun ensureDirectory(dir: File) {
    requireContainedInStaging(dir, allowRootItself = (dir == stagingRoot))
    val path = dir.toPath()
    if (Files.isSymbolicLink(path)) {
      throw IOException("Barkup restore directory must not be a symbolic link")
    }
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
      if (!dir.mkdirs() && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Unable to create Barkup restore directory")
      }
    } else if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
      throw IOException("Barkup restore path is not a directory")
    }
    requireContainedInStaging(dir, allowRootItself = (dir == stagingRoot))
  }

  private fun isRegularFileNoFollow(file: File): Boolean {
    val path = file.toPath()
    return !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
  }

  private fun requireFreeSpace(directory: File, requiredBytes: Long) {
    require(requiredBytes >= 0L) { "Invalid requiredBytes" }
    val probe = existingAncestor(directory)
    val available = usableSpaceProvider(probe)
    val needed = if (requiredBytes > Long.MAX_VALUE - minFreeSpaceBytes) {
      Long.MAX_VALUE
    } else {
      requiredBytes + minFreeSpaceBytes
    }
    if (available < needed) {
      throw IOException("Insufficient storage space for Barkup download")
    }
  }

  private fun existingAncestor(file: File): File {
    var current: File? = file
    while (current != null && !current.exists()) {
      current = current.parentFile
    }
    return current ?: file
  }

  private fun writeMarker(file: File) = atomicText(file, "1")

  private fun atomicText(file: File, text: String) {
    requireContainedInStaging(file)
    val parent = file.parentFile ?: throw IOException("Missing parent directory for Barkup restore state")
    ensureDirectory(parent)
    val temp = File(parent, ".${file.name}.${UUID.randomUUID()}.tmp")
    requireContainedInStaging(temp)
    try {
      FileOutputStream(temp, false).use { output ->
        output.write(text.toByteArray(Charsets.US_ASCII))
        output.fd.sync()
      }
      if (Files.isSymbolicLink(file.toPath())) {
        throw IOException("Barkup restore state target must not be a symbolic link")
      }
      try {
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      } catch (_: AtomicMoveNotSupportedException) {
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
      }
    } finally {
      runCatching { Files.deleteIfExists(temp.toPath()) }
    }
  }

  private fun deleteTreeNoFollow(root: File) {
    val start = root.toPath()
    if (Files.isSymbolicLink(start)) {
      Files.deleteIfExists(start)
      return
    }
    if (!Files.exists(start, LinkOption.NOFOLLOW_LINKS)) {
      return
    }
    Files.walkFileTree(
      start,
      object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
          Files.deleteIfExists(file)
          return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
          if (Files.isSymbolicLink(file)) {
            Files.deleteIfExists(file)
            return FileVisitResult.CONTINUE
          }
          throw exc
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
          if (exc != null) throw exc
          Files.deleteIfExists(dir)
          return FileVisitResult.CONTINUE
        }
      }
    )
  }
}

internal class BarkupRestoreDisabledException : IOException("Barkup remote restore is not enabled")
internal class BarkupNoSnapshotsException : IOException("No finalized Barkup snapshots available")
internal class BarkupInvalidKeyException : IOException("Unable to decrypt Barkup snapshot with recovery key")
internal class BarkupUnsupportedVersionException(val backupVersion: Int, val supportedVersion: Int) :
  IOException("Unsupported Barkup archive version $backupVersion (supported: $supportedVersion)")
