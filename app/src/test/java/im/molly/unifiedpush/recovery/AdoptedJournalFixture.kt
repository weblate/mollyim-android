/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.content.Context
import org.signal.storage.database.DatabaseSecretSealer
import org.thoughtcrime.securesms.account.AccountLifecycleJournal
import java.io.File
import java.util.Base64
import java.util.UUID

internal val adoptedJournalTestSealer: DatabaseSecretSealer = object : DatabaseSecretSealer {
  override fun seal(secret: ByteArray): String = Base64.getEncoder().encodeToString(secret)
  override fun unseal(sealed: String): ByteArray = Base64.getDecoder().decode(sealed)
}

internal fun openAdoptedJournal(
  context: Context,
  directory: File,
  v1Sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer,
  v2Sealer: RemoteEraseRecord.Sealer = RemoteErase.sealer,
): AccountLifecycleJournal = AccountLifecycleJournal.forTesting(
  context = context,
  directory = directory,
  sealer = adoptedJournalTestSealer,
  legacyAccountPresent = { true },
  sourceInspector = { ctx ->
    val inspected = InstallationRecovery.inspect(ctx, v1Sealer = v1Sealer, v2Sealer = v2Sealer)
    AccountLifecycleJournal.InspectedSources(
      overall = inspected.status,
      v1 = inspected.v1Status,
      v2 = inspected.v2Status,
      unlocked = inspected.unlocked,
    )
  },
)

/** Exercise the real recovery callers with an isolated, journal-backed installation. */
internal fun withAdoptedJournal(
  context: Context,
  v1Sealer: RemoteRecoveryStore.Sealer = RemoteRecoveryStore.KeyStoreSealer,
  v2Sealer: RemoteEraseRecord.Sealer = RemoteErase.sealer,
  test: (AccountLifecycleJournal) -> Unit,
) {
  val dir = File(context.noBackupFilesDir, "catalog-test-${UUID.randomUUID()}")
  val journal = openAdoptedJournal(context, dir, v1Sealer = v1Sealer, v2Sealer = v2Sealer)
  try {
    InstallationRecovery.setAdmissionForTest(journal)
    check(journal.reconcileRecovery() == InstallationRecovery.RecoveryStatus.CLEAR)
    test(journal)
  } finally {
    InstallationRecovery.resetForTest(context)
    dir.deleteRecursively()
  }
}

internal fun AccountLifecycleJournal.withUnreadableSnapshot(test: () -> Unit) {
  val pointer = checkNotNull(installationState().recoveryRevision)
  val sealed = withCatalog { db ->
    db.rawQuery("SELECT sealed FROM recovery_revisions WHERE revision_id = ?", arrayOf(pointer)).use {
      check(it.moveToFirst())
      it.getString(0)
    }.also {
      db.execSQL("UPDATE recovery_revisions SET sealed = '!' WHERE revision_id = ?", arrayOf(pointer))
    }
  }
  try {
    test()
  } finally {
    withCatalog { db ->
      db.execSQL("UPDATE recovery_revisions SET sealed = ? WHERE revision_id = ?", arrayOf(sealed, pointer))
    }
  }
}
