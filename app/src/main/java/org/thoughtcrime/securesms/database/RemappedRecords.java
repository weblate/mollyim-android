package org.thoughtcrime.securesms.database;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import org.signal.core.models.recipients.RecipientId;
import org.signal.core.util.concurrent.SignalExecutors;
import org.signal.core.util.logging.Log;
import org.signal.network.util.Preconditions;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;

/** Resolves old recipient and thread IDs using the current database state. */
class RemappedRecords {
  private static final String TAG = Log.tag(RemappedRecords.class);
  private final Map<Object, Object> staleTrimJobs = new WeakHashMap<>();
  private final Executor trimExecutor;
  private final Runnable trim;
  private final SignalDatabase owner;

  @VisibleForTesting
  RemappedRecords(Executor trimExecutor, Runnable trim) {
    this(null, trimExecutor, trim);
  }

  RemappedRecords(@NonNull SignalDatabase owner) {
    this(owner, SignalExecutors.BOUNDED, null);
  }

  @VisibleForTesting
  RemappedRecords(SignalDatabase owner, Executor trimExecutor, Runnable trim) {
    this.owner = owner;
    this.trimExecutor = trimExecutor;
    this.trim = trim;
  }

  static RemappedRecords getInstance() {
    return SignalDatabase.getInstance().getRemappedRecordsResolver();
  }

  @NonNull Optional<RecipientId> getRecipient(@NonNull RecipientId oldId) {
    RecipientId result = database().getRemappedRecordTables().getRecipientMapping(oldId);
    scheduleStaleTrimIfNeeded(result != null);
    return Optional.ofNullable(result);
  }

  @NonNull Optional<Long> getThread(long oldId) {
    Long result = database().getRemappedRecordTables().getThreadMapping(oldId);
    scheduleStaleTrimIfNeeded(result != null);
    return Optional.ofNullable(result);
  }

  void deleteThread(long oldId, long expectedNewId) {
    ensureInTransaction(database());
    database().getRemappedRecordTables().deleteThreadMapping(oldId, expectedNewId);
  }

  boolean areAnyRemapped(@NonNull Collection<RecipientId> recipientIds) {
    boolean hasMapping = database().getRemappedRecordTables().hasRecipientMapping(recipientIds);
    scheduleStaleTrimIfNeeded(hasMapping);
    return hasMapping;
  }

  @NonNull String buildRemapDescription(@NonNull Collection<RecipientId> recipientIds) {
    Map<RecipientId, RecipientId> snapshot = database().getRemappedRecordTables().getRecipientMappings(recipientIds);
    scheduleStaleTrimIfNeeded(!snapshot.isEmpty());
    StringBuilder builder = new StringBuilder();
    for (RecipientId original : recipientIds) {
      if (snapshot.containsKey(original)) {
        builder.append(original).append(" -> ").append(snapshot.get(original)).append(" ");
      }
    }
    return builder.toString();
  }

  /** Can only be called inside of a transaction. */
  void addRecipient(@NonNull RecipientId oldId, @NonNull RecipientId newId) {
    addRecipient(database(), oldId, newId);
  }

  void addRecipient(@NonNull SignalDatabase database, @NonNull RecipientId oldId, @NonNull RecipientId newId) {
    Log.w(TAG, "[Recipient] Remapping " + oldId + " to " + newId);
    Preconditions.checkArgument(!oldId.equals(newId), "Cannot remap an ID to the same thing!");
    ensureInTransaction(database);
    database.getRemappedRecordTables().addRecipientMapping(oldId, newId);
  }

  /** Can only be called inside of a transaction. */
  void addThread(long oldId, long newId) {
    addThread(database(), oldId, newId);
  }

  void addThread(@NonNull SignalDatabase database, long oldId, long newId) {
    Log.w(TAG, "[Thread] Remapping " + oldId + " to " + newId);
    Preconditions.checkArgument(oldId != newId, "Cannot remap an ID to the same thing!");
    ensureInTransaction(database);
    database.getRemappedRecordTables().addThreadMapping(oldId, newId);
  }

  private void scheduleStaleTrimIfNeeded(boolean hasMappings) {
    if (!hasMappings) return;
    // A transactional read may roll back. Let a later committed lookup schedule cleanup.
    final SignalDatabase target;
    final SQLiteDatabase connection;
    try {
      target = database();
      connection = target.getSignalWritableDatabase();
      if (connection.inTransaction()) return;
    } catch (RuntimeException failure) {
      Log.w(TAG, "Unable to prepare remap cleanup; a later lookup may retry.", failure);
      return;
    }
    // Wrappers are recreated by SignalDatabase; the underlying connection identifies its generation.
    scheduleTrim(connection.connectionIdentity(), () -> {
      if (trim != null) trim.run();
      else target.getRemappedRecordTables().trimStaleMappings(connection);
    });
  }

  @VisibleForTesting
  void scheduleTrim(@NonNull Object generation, @NonNull Runnable action) {
    final Object job = new Object();
    synchronized (staleTrimJobs) {
      if (staleTrimJobs.containsKey(generation)) return;
      staleTrimJobs.put(generation, job);
    }
    try {
      trimExecutor.execute(() -> {
        boolean completed = false;
        try {
          action.run();
          completed = true;
        } catch (RuntimeException failure) {
          Log.w(TAG, "Unable to trim stale remaps; a later lookup may retry.", failure);
        } finally {
          if (!completed) forgetTrim(generation, job);
        }
      });
    } catch (RuntimeException failure) {
      forgetTrim(generation, job);
      Log.w(TAG, "Unable to schedule remap cleanup; a later lookup may retry.", failure);
    }
  }

  private void forgetTrim(Object generation, Object job) {
    synchronized (staleTrimJobs) {
      if (staleTrimJobs.get(generation) == job) staleTrimJobs.remove(generation);
    }
  }

  private SignalDatabase database() {
    return owner != null ? owner : SignalDatabase.getInstance();
  }

  private void ensureInTransaction(@NonNull SignalDatabase database) {
    if (!database.getSignalWritableDatabase().inTransaction()) {
      throw new IllegalStateException("Must be in a transaction!");
    }
  }
}
