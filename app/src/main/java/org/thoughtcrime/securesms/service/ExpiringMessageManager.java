package org.thoughtcrime.securesms.service;

import android.content.Context;

import androidx.annotation.NonNull;

import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.database.MessageTable;
import org.thoughtcrime.securesms.database.SignalDatabase;
import org.thoughtcrime.securesms.database.model.MessageRecord;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.thoughtcrime.securesms.flags.CollieFlags;

import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ExpiringMessageManager {

  private static final String TAG = Log.tag(ExpiringMessageManager.class);

  private final TreeSet<ExpiringMessageReference> expiringMessageReferences = new TreeSet<>(new ExpiringMessageComparator());
  private final ExecutorService                   executor                  = Executors.newSingleThreadExecutor();

  private final MessageTable messageTable;
  private final Context      context;

  public ExpiringMessageManager(Context context) {
    this.context      = context.getApplicationContext();
    this.messageTable = SignalDatabase.messages();

    executor.execute(new LoadTask());
    executor.execute(new ProcessTask());
  }

  public void quit() {
    executor.shutdownNow();
  }

  public void scheduleDeletion(long id, boolean mms, long expiresInMillis) {
    scheduleDeletion(id, mms, System.currentTimeMillis(), expiresInMillis);
  }

  public void scheduleDeletion(long id, boolean mms, long startedAtTimestamp, long expiresInMillis) {
    scheduleDeletionAt(id, startedAtTimestamp + expiresInMillis, false);
  }

  public void scheduleLocalEventDeletion(long id, long expiresAtMillis) {
    if (!CollieFlags.INSTANCE.getEventRetention()) return;
    scheduleDeletionAt(id, expiresAtMillis, true);
  }

  private void scheduleDeletionAt(long id, long expiresAtMillis, boolean localEvent) {
    synchronized (expiringMessageReferences) {
      expiringMessageReferences.add(new ExpiringMessageReference(id, expiresAtMillis, localEvent));
      expiringMessageReferences.notifyAll();
    }
  }

  public void scheduleDeletion(@NonNull List<MessageTable.ExpirationInfo> expirationInfos) {
    List<ExpiringMessageReference> references = expirationInfos.stream()
                                                               .map(info -> new ExpiringMessageReference(info.getId(), info.getExpireStarted() + info.getExpiresIn()))
                                                               .toList();

    synchronized (expiringMessageReferences) {
      expiringMessageReferences.addAll(references);
      expiringMessageReferences.notifyAll();
    }
  }

  public void checkSchedule() {
    synchronized (expiringMessageReferences) {
      expiringMessageReferences.notifyAll();
    }
  }

  private class LoadTask implements Runnable {
    public void run() {
      MessageTable.MmsReader mmsReader = MessageTable.mmsReaderFor(messageTable.getExpirationStartedMessages());

      MessageRecord messageRecord;

      while ((messageRecord = mmsReader.getNext()) != null) {
        long expiresAt = messageRecord.getEffectiveExpiresAtMillis();
        if (expiresAt > 0) {
          expiringMessageReferences.add(new ExpiringMessageReference(messageRecord.getId(), expiresAt));
        }
      }

      mmsReader.close();

      if (CollieFlags.INSTANCE.getEventRetention()) {
        messageTable.getLocalEventExpiryDeadlines().forEach((id, deadline) -> scheduleLocalEventDeletion(id, deadline));
      }
    }
  }

  private class ProcessTask implements Runnable {
    public void run() {
      boolean notificationUpdatePending = false;

      while (true) {
        ExpiringMessageReference expiredMessage      = null;
        boolean                  updateNotifications = false;

        synchronized (expiringMessageReferences) {
          try {
            if (notificationUpdatePending && !hasExpiredReference()) {
              updateNotifications = true;
            } else {
              while (expiringMessageReferences.isEmpty()) expiringMessageReferences.wait();

              ExpiringMessageReference nextReference = expiringMessageReferences.first();
              long                     waitTime      = nextReference.expiresAtMillis - System.currentTimeMillis();

              if (waitTime > 0) {
                ExpirationListener.setAlarm(context, waitTime);
                expiringMessageReferences.wait(waitTime);
              } else {
                expiredMessage = nextReference;
                expiringMessageReferences.remove(nextReference);
              }
            }
          } catch (InterruptedException e) {
            Log.i(TAG, "Interrupted.");
            ExpirationListener.cancelAlarm(context);
            break;
          }
        }

        if (expiredMessage != null) {
          if (expiredMessage.localEvent) {
            if (CollieFlags.INSTANCE.getEventRetention()) {
              messageTable.deleteLocalEventIfExpired(expiredMessage.id, expiredMessage.expiresAtMillis);
            }
          } else {
            boolean inActiveNotification = messageTable.isInActiveNotification(expiredMessage.id);

            messageTable.deleteMessage(expiredMessage.id);

            if (inActiveNotification) {
              notificationUpdatePending = true;
            }
          }
        }

        if (updateNotifications) {
          AppDependencies.getMessageNotifier().updateNotification(context);
          notificationUpdatePending = false;
        }
      }
    }

    private boolean hasExpiredReference() {
      return !expiringMessageReferences.isEmpty() && expiringMessageReferences.first().expiresAtMillis <= System.currentTimeMillis();
    }
  }

  private static class ExpiringMessageReference {
    private final long    id;
    private final long    expiresAtMillis;
    private final boolean localEvent;

    private ExpiringMessageReference(long id, long expiresAtMillis) {
      this(id, expiresAtMillis, false);
    }

    private ExpiringMessageReference(long id, long expiresAtMillis, boolean localEvent) {
      this.id = id;
      this.localEvent = localEvent;
      this.expiresAtMillis = expiresAtMillis;
    }

    @Override
    public boolean equals(Object other) {
      if (other == null) return false;
      if (!(other instanceof final ExpiringMessageReference that)) return false;

      return this.id == that.id && this.expiresAtMillis == that.expiresAtMillis && this.localEvent == that.localEvent;
    }

    @Override
    public int hashCode() {
      return (int)this.id ^ (int)expiresAtMillis ^ Boolean.hashCode(localEvent);
    }
  }

  private static class ExpiringMessageComparator implements Comparator<ExpiringMessageReference> {
    @Override
    public int compare(ExpiringMessageReference lhs, ExpiringMessageReference rhs) {
      if      (lhs.expiresAtMillis < rhs.expiresAtMillis) return -1;
      else if (lhs.expiresAtMillis > rhs.expiresAtMillis) return 1;
      else if (lhs.id != rhs.id) return Long.compare(lhs.id, rhs.id);
      else return Boolean.compare(lhs.localEvent, rhs.localEvent);
    }
  }

}
