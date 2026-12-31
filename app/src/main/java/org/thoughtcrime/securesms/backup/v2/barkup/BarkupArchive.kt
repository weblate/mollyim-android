/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import android.util.AtomicFile
import org.signal.archive.local.ArchivedFilesWriter
import org.signal.archive.local.proto.FilesFrame
import org.signal.core.models.backup.MediaName
import org.signal.core.util.StreamUtil
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.backup.settings.SettingsBackup
import org.thoughtcrime.securesms.backup.v2.BackupRepository
import org.thoughtcrime.securesms.backup.v2.local.BackupMediaSelection
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver.cipherLength
import org.thoughtcrime.securesms.backup.v2.local.SnapshotFileSystem
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.whispersystems.signalservice.api.crypto.AttachmentCipherOutputStream
import org.whispersystems.signalservice.internal.crypto.PaddingInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/** One durable, private V2 archive. Upload IDs are only ever reused with these exact ciphertext files. */
internal class BarkupArchive(private val root: File, private val clock: Clock = Clock.systemUTC()) {
  companion object {
    private val TAG = Log.tag(BarkupArchive::class)
    private val TIMESTAMP = DateTimeFormatter.ofPattern("uuuu-MM-dd-HH-mm-ss", Locale.US).withZone(ZoneOffset.UTC)
    private val MEMBERS = listOf(SnapshotFileSystem.METADATA_NAME, SnapshotFileSystem.MAIN_NAME, SnapshotFileSystem.FILES_NAME)
  }

  private val pending = File(root, "pending")
  private val preparing = File(root, "preparing")
  private val completed = File(root, "completed")

  /**
   * The manual queue advances only after successful jobs leave persistent storage. Retain
   * the last receipt through that boundary, even after deleting its larger staged files.
   */
  fun completedAt(scope: String): Long? {
    val receipt = File(completed, "receipt")
    if (!receipt.isFile) return null
    val record = AtomicFile(receipt).readFully().toString(Charsets.US_ASCII)
    return record.substringAfter(' ', "").toLongOrNull().takeIf { record.substringBefore(' ') == scope }
  }

  fun markCompleted(scope: String, enrollmentId: String, completedAt: Long) {
    atomicText(File(completed, "owner"), enrollmentId)
    atomicText(File(completed, "receipt"), "$scope $completedAt")
  }

  fun clearStaging() {
    for (directory in listOf(preparing, pending)) {
      if (!directory.deleteRecursively()) throw IOException("Unable to remove staged Barkup files")
    }
  }

  fun hasPending(scope: String): Boolean {
    return File(pending, "scope").takeIf(File::isFile)?.readText() == scope
  }

  fun clear() {
    if (!root.deleteRecursively()) throw IOException("Unable to remove the Barkup archive")
  }

  fun discardEnrollment(enrollmentId: String) {
    for (directory in listOf(preparing, pending, completed)) {
      val owner = File(directory, "owner").takeIf(File::isFile)?.readText()
      if (owner == enrollmentId && !directory.deleteRecursively()) throw IOException("Unable to discard the Barkup archive")
    }
  }

  fun prepare(scope: String, enrollmentId: String, remote: Map<String, Long>, selection: BackupMediaSelection = BackupMediaSelection.ALL, checkActive: () -> Unit) {
    if (hasPending(scope)) return

    if (selection == BackupMediaSelection.ALL) {
      SignalDatabase.attachments.createRemoteKeyForAttachmentsThatNeedArchiveUpload()
      SignalDatabase.attachmentMetadata.insertNewKeysForExistingAttachments()
    }

    val settings = if (CollieFlags.settingsBackup) SettingsBackup.sidecar(AppDependencies.application) else null
    prepare(scope, enrollmentId, remote, checkActive, LocalArchiver.encodeMetadata(), settings) { main, sink ->
      BackupRepository.exportForLocalBackup(
        main,
        localBackupProgressEmitter = null,
        cancellationSignal = { Thread.currentThread().isInterrupted || runCatching(checkActive).isFailure },
        recordSizeEstimate = false,
        mediaSelection = selection
      ) { attachment, source ->
        sink.add(
          remote,
          checkActive,
          name = { MediaName.forLocalBackupFilename(attachment.plaintextHash, attachment.localBackupKey.key).name },
          length = { attachment.cipherLength }
        ) { output ->
          val input = source() ?: throw BarkupSourceUnavailable()
          PaddingInputStream(input, attachment.size).use { padded ->
            AttachmentCipherOutputStream(attachment.localBackupKey.key, null, output).use { ciphertext ->
              val copied = StreamUtil.copy(padded, ciphertext, false, false)
              if (copied != PaddingInputStream.getPaddedSize(attachment.size)) throw BarkupSourceUnavailable()
            }
          }
        }
      }
    }
  }

  /** Shared by the live export and the conformance fixture's Android V2 writer. */
  internal fun prepare(
    scope: String,
    enrollmentId: String,
    remote: Map<String, Long>,
    checkActive: () -> Unit,
    metadata: ByteArray,
    settings: ByteArray? = null,
    exportMain: (OutputStream, MediaSink) -> Unit
  ) {
    if (hasPending(scope)) return
    clear()
    checkActive()
    try {
      val media = File(preparing, "media")
      if (!media.mkdirs()) throw IOException("Unable to create the Barkup archive")
      durableWrite(File(preparing, "owner")) { it.write(enrollmentId.toByteArray(Charsets.US_ASCII)) }
      durableWrite(File(preparing, MEMBERS[0])) { it.write(metadata) }

      if (settings != null) durableWrite(File(preparing, SnapshotFileSystem.SETTINGS_NAME)) { it.write(settings) }
      val sink = MediaSink(media)
      durableWrite(File(preparing, MEMBERS[1])) { exportMain(KeepOpen(it), sink) }
      sink.checkFailure()
      checkActive()
      durableWrite(File(preparing, "plan")) { output ->
        output.bufferedWriter(Charsets.US_ASCII).let { writer ->
          sink.plan.toSortedMap().forEach { (name, length) ->
            writer.append(name).append(' ').append(length.toString()).append('\n')
          }
          writer.flush()
        }
      }
      durableWrite(File(preparing, "scope")) { it.write(scope.toByteArray(Charsets.US_ASCII)) }
      if (!preparing.renameTo(pending)) throw IOException("Unable to commit the Barkup archive")
    } finally {
      preparing.deleteRecursively()
    }
  }

  fun publish(scope: String, client: BarkupClient, checkActive: () -> Unit) {
    if (!hasPending(scope)) throw IOException("Missing Barkup archive")
    checkActive()
    val timestamp = timestamp()
    val attempt = File(pending, "remote-$timestamp")
    val claimed = File(attempt, "claimed")
    var claimedInCurrentAttempt = false
    val members = MEMBERS.associateWith { File(pending, it) }.toMutableMap()
    val settings = File(pending, SnapshotFileSystem.SETTINGS_NAME)
    val unsupported = File(attempt, "settings.unsupported")
    if (CollieFlags.settingsBackup && settings.isFile && !unsupported.isFile) members[settings.name] = settings

    try {
      if (members.values.all(File::isFile) && client.matchesSnapshot(timestamp, members)) return
      if (!claimed.isFile) {
        client.beginSnapshot(timestamp)
        claimedInCurrentAttempt = true
        mark(claimed)
      }

      val serverMedia = client.mediaInventory()
      val manifest = File(pending, SnapshotFileSystem.FILES_NAME)
      val plan = File(pending, "plan")
      val owner = File(pending, "owner").readText(Charsets.US_ASCII)
      val progress = BarkupMediaCounter(owner)
      // Staged files belong to this increment, even after a retry finds them on the server.
      plan.forEachLine(Charsets.US_ASCII) { line ->
        checkActive()
        val name = line.substringBefore(' ')
        val length = line.substringAfter(' ', "").toLongOrNull()
        if (!BARKUP_MEDIA_NAME.matches(name) || length == null || length <= 0L) throw IOException("Invalid Barkup media plan")
        val staged = File(pending, "media/$name").isFile
        val present = serverMedia[name] == length
        if (!staged && !present) throw BarkupMissingMedia()
        progress.include(length, staged, present && File(pending, "confirmed/$name").isFile)
      }
      fun report(offset: Long = 0, finishing: Boolean = false) {
        client.activeRoute?.let { BarkupProgress.latest.value = progress.snapshot(it.host, offset, finishing) }
      }
      report()
      plan.forEachLine(Charsets.US_ASCII) { line ->
        checkActive()
        val name = line.substringBefore(' ')
        val length = line.substringAfter(' ', "").toLongOrNull()
        if (!BARKUP_MEDIA_NAME.matches(name) || length == null || length <= 0L) throw IOException("Invalid Barkup media plan")
        val ciphertext = File(pending, "media/$name")
        val done = File(pending, "confirmed/$name")
        if (serverMedia[name] == length && (!ciphertext.isFile || done.isFile)) return@forEachLine
        if (!ciphertext.isFile) throw BarkupMissingMedia()
        if (ciphertext.length() != length) throw IOException("Invalid staged Barkup media")
        client.uploadMedia(name, ciphertext, FileSession(File(pending, "uploads/$name"))) { report(it) }
        progress.complete(length)
        report()
        mark(done)
      }

      report(finishing = true)
      // The manifest is created only after all its media objects have been confirmed.
      if (!manifest.isFile) {
        val temporaryManifest = File(pending, "files.tmp")
        durableWrite(temporaryManifest) { output ->
          ArchivedFilesWriter(KeepOpen(output)).use { writer ->
            plan.forEachLine(Charsets.US_ASCII) { writer.write(FilesFrame(mediaName = it.substringBefore(' '))) }
          }
        }
        if (!temporaryManifest.renameTo(manifest)) throw IOException("Unable to commit the Barkup manifest")
      }
      for ((member, file) in members.toMap()) {
        val done = File(attempt, "$member.done")
        if (!done.isFile) {
          try {
            client.uploadMember(timestamp, member, file, FileSession(File(attempt, "$member.session")))
          } catch (error: BarkupHttpException) {
            // Older servers only route the three mandatory Signal members.
            if (member != SnapshotFileSystem.SETTINGS_NAME || error.status !in setOf(400, 404, 405, 422)) throw error
            mark(unsupported)
            members.remove(member)
            continue
          }
          mark(done)
        }
      }

      checkActive()
      client.finalizeSnapshot(timestamp, members)
    } catch (error: BarkupHttpException) {
      // A lost begin or session creation response can leave an unowned or blocked timestamp.
      if (error.status == 404 || error.status == 409 || error.status == 422) {
        val next = TIMESTAMP.format(clock.instant())
        if (next > timestamp) {
          // Only abort stages claimed in this publish() call; a saved marker can outlive server expiry.
          if (claimedInCurrentAttempt) {
            claimedInCurrentAttempt = false
            abortSnapshotBestEffort(client, timestamp)
          }
          atomicText(File(pending, "timestamp"), next)
          attempt.deleteRecursively()
        }
      }
      throw error
    } finally {
      BarkupProgress.latest.value = null
    }
  }

  private fun abortSnapshotBestEffort(client: BarkupClient, timestamp: String) {
    try {
      client.abortSnapshot(timestamp)
    } catch (_: BarkupInactive) {
      // Leave abandoned stage cleanup to server expiry once enrollment is no longer active.
    } catch (error: BarkupHttpException) {
      Log.w(TAG, "Barkup snapshot abort returned HTTP ${error.status}; continuing rollover")
    } catch (error: IOException) {
      Log.w(TAG, "Barkup snapshot abort failed (${error.javaClass.simpleName}); continuing rollover")
    }
  }

  private fun timestamp(): String {
    val file = File(pending, "timestamp")
    val existing = if (file.isFile) AtomicFile(file).readFully().toString(Charsets.US_ASCII) else null
    if (existing != null) {
      if (!BARKUP_TIMESTAMP.matches(existing)) throw IOException("Invalid saved Barkup snapshot timestamp")
      return existing
    }
    return TIMESTAMP.format(clock.instant()).also { atomicText(file, it) }
  }

  internal class MediaSink(private val media: File) {
    private val failure = AtomicReference<Throwable?>()
    val plan = ConcurrentHashMap<String, Long>()

    /** Every exception is contained until BackupRepository's workers have all returned. */
    fun add(remote: Map<String, Long>, checkActive: () -> Unit, name: () -> String, length: () -> Long, encrypt: (OutputStream) -> Unit) {
      try {
        if (failure.get() != null) return
        checkActive()
        val mediaName = name()
        val expected = length()
        if (!BARKUP_MEDIA_NAME.matches(mediaName) || expected <= 0L) throw IOException("Invalid Barkup attachment")
        val previous = plan.putIfAbsent(mediaName, expected)
        if (previous != null && previous != expected) throw IOException("Inconsistent Barkup attachment length")
        if (previous != null) return

        val remoteLength = remote[mediaName]
        if (remoteLength == expected) return
        if (remoteLength != null) throw IOException("Barkup has conflicting media")
        val ciphertext = File(media, mediaName)
        durableWrite(ciphertext) { encrypt(KeepOpen(it)) }
        if (ciphertext.length() != expected) throw IOException("Invalid Barkup ciphertext length")
      } catch (error: Throwable) {
        failure.compareAndSet(null, error)
      }
    }

    fun checkFailure() {
      val error = failure.get() ?: return
      if (error is BarkupInactive || error is BarkupSourceUnavailable) throw error
      throw IOException("Unable to stage a Barkup attachment", error)
    }
  }

  private class FileSession(private val file: File) : BarkupUploadSession {
    override fun read(): String? {
      return if (file.isFile) AtomicFile(file).readFully().toString(Charsets.US_ASCII) else null
    }

    override fun save(id: String) {
      atomicText(file, id)
    }

    override fun clear() {
      AtomicFile(file).delete()
    }
  }

  /** Export and cipher writers close their stream before the enclosing write syncs it. */
  private class KeepOpen(private val delegate: OutputStream) : OutputStream() {
    override fun write(value: Int) = delegate.write(value)
    override fun write(bytes: ByteArray, off: Int, len: Int) = delegate.write(bytes, off, len)
    override fun flush() = delegate.flush()
  }
}

private fun durableWrite(file: File, write: (FileOutputStream) -> Unit) {
  FileOutputStream(file).use { output ->
    write(output)
    output.fd.sync()
  }
}

private fun atomicText(file: File, text: String) {
  val atomic = AtomicFile(file)
  val stream = atomic.startWrite()
  try {
    stream.write(text.toByteArray(Charsets.US_ASCII))
    atomic.finishWrite(stream)
  } catch (error: Throwable) {
    atomic.failWrite(stream)
    throw error
  }
}

private fun mark(file: File) = atomicText(file, "1")

internal class BarkupInactive : IOException("Barkup is no longer enabled for this account")
internal class BarkupSourceUnavailable : IOException("Selected media is unavailable on this phone")
internal class BarkupMissingMedia : IOException("Previously present Barkup media must be exported again")
