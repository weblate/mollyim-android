package org.thoughtcrime.securesms.logsubmit;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.annotation.VisibleForTesting;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import androidx.lifecycle.ViewModelProvider;

import org.signal.core.util.Stopwatch;
import org.signal.core.util.logging.Log;
import org.signal.remoteconfig.RemoteConfig;
import org.thoughtcrime.securesms.R;
import org.thoughtcrime.securesms.database.LogDatabase;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.thoughtcrime.securesms.flags.CollieFlags;
import org.thoughtcrime.securesms.logsubmit.howl.HowlDropBoxConfig;
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadError;
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadReceipt;
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadUi;
import org.thoughtcrime.securesms.service.KeyCachingService;
import org.thoughtcrime.securesms.util.SingleLiveEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.core.ObservableEmitter;
import io.reactivex.rxjava3.schedulers.Schedulers;

public class SubmitDebugLogViewModel extends ViewModel {

  private static final String TAG = Log.tag(SubmitDebugLogViewModel.class);

  private static final int  CHUNK_SIZE                   = 10_000;
  private static final long SLOW_PREFIX_THRESHOLD_MILLIS = 3_000L;

  private final SubmitDebugLogRepository        repo;
  private final MutableLiveData<Mode>           mode;
  private final MutableLiveData<SavedDebugLog>      savedLog;
  private final MutableLiveData<HowlUploadReceipt>  howlReceipt;
  private final MutableLiveData<Integer>            errorMessageRes;
  private final SingleLiveEvent<SavedDebugLog>      shareLogEvent;
  private final SingleLiveEvent<Long>               slowPrefixWarning;
  private final AtomicBoolean                       exportInFlight;
  private final Object                              modeLock = new Object();
  private final long                                firstViewTime;
  private final BooleanSupplier                     isLockedSupplier;
  private final BooleanSupplier                     showSlowDebugLogWarningSupplier;
  private final Supplier<LogDatabase>               logDatabaseSupplier;
  private final Runnable                            flushLogs;
  private final LongSupplier                        clock;
  private final BooleanSupplier                     howlEnabledSupplier;
  private volatile @Nullable HowlDropBoxConfig      lastHowlConfig;
  private @Nullable Runnable                        activeHowlUploadCancel;
  private boolean                                   cleared;

  private SubmitDebugLogViewModel() {
    this(new SubmitDebugLogRepository());
  }

  @VisibleForTesting
  SubmitDebugLogViewModel(@NonNull SubmitDebugLogRepository repo) {
    this(repo,
         KeyCachingService::isLocked,
         RemoteConfig::showSlowDebugLogWarning,
         () -> LogDatabase.getInstance(AppDependencies.getApplication()),
         Log::blockUntilAllWritesFinished,
         System::currentTimeMillis,
         CollieFlags.INSTANCE::getHowlEncryptedDebugLogs);
  }

  @VisibleForTesting
  SubmitDebugLogViewModel(@NonNull SubmitDebugLogRepository repo,
                          @NonNull BooleanSupplier howlEnabledSupplier)
  {
    this(repo,
         KeyCachingService::isLocked,
         RemoteConfig::showSlowDebugLogWarning,
         () -> LogDatabase.getInstance(AppDependencies.getApplication()),
         Log::blockUntilAllWritesFinished,
         System::currentTimeMillis,
         howlEnabledSupplier);
  }

  @VisibleForTesting
  SubmitDebugLogViewModel(@NonNull SubmitDebugLogRepository repo,
                          @NonNull BooleanSupplier isLockedSupplier,
                          @NonNull BooleanSupplier showSlowDebugLogWarningSupplier,
                          @NonNull Supplier<LogDatabase> logDatabaseSupplier,
                          @NonNull Runnable flushLogs,
                          @NonNull LongSupplier clock)
  {
    this(repo,
         isLockedSupplier,
         showSlowDebugLogWarningSupplier,
         logDatabaseSupplier,
         flushLogs,
         clock,
         CollieFlags.INSTANCE::getHowlEncryptedDebugLogs);
  }

  @VisibleForTesting
  SubmitDebugLogViewModel(@NonNull SubmitDebugLogRepository repo,
                          @NonNull BooleanSupplier isLockedSupplier,
                          @NonNull BooleanSupplier showSlowDebugLogWarningSupplier,
                          @NonNull Supplier<LogDatabase> logDatabaseSupplier,
                          @NonNull Runnable flushLogs,
                          @NonNull LongSupplier clock,
                          @NonNull BooleanSupplier howlEnabledSupplier)
  {
    this.repo                            = repo;
    this.mode                            = new MutableLiveData<>();
    this.savedLog                        = new MutableLiveData<>();
    this.howlReceipt                     = new MutableLiveData<>();
    this.errorMessageRes                 = new MutableLiveData<>();
    this.shareLogEvent                   = new SingleLiveEvent<>();
    this.slowPrefixWarning               = new SingleLiveEvent<>();
    this.exportInFlight                  = new AtomicBoolean(false);
    this.firstViewTime                   = clock.getAsLong();
    this.isLockedSupplier                = isLockedSupplier;
    this.showSlowDebugLogWarningSupplier = showSlowDebugLogWarningSupplier;
    this.logDatabaseSupplier             = logDatabaseSupplier;
    this.flushLogs                       = flushLogs;
    this.clock                           = clock;
    this.howlEnabledSupplier             = howlEnabledSupplier;
  }

  private void postNonExportMode(@NonNull Mode newMode) {
    synchronized (modeLock) {
      if (!exportInFlight.get()) {
        mode.postValue(newMode);
      }
    }
  }

  @NonNull Observable<List<String>> getLogLinesObservable() {
    return Observable.<List<String>>create(emitter -> {
      Stopwatch stopwatch = new Stopwatch("log-loading");
      try {
        postNonExportMode(Mode.LOADING);

        long prefixStartTime = clock.getAsLong();
        repo.getPrefixLogLines(prefixLines -> {
          try {
            long prefixDurationMillis = clock.getAsLong() - prefixStartTime;
            if (prefixDurationMillis > SLOW_PREFIX_THRESHOLD_MILLIS && shouldShowSlowPrefixWarning()) {
              slowPrefixWarning.postValue(prefixDurationMillis);
            }

            List<String> prefixStrings = new ArrayList<>();
            for (LogLine line : prefixLines) {
              prefixStrings.add(line.getText());
            }
            if (!emitter.isDisposed()) {
              emitter.onNext(new ArrayList<>(prefixStrings));
            }
            stopwatch.split("prefix");

            if (isLockedSupplier.getAsBoolean()) {
              completeWithPrefixOnly(emitter);
              return;
            }

            flushLogs.run();
            stopwatch.split("flush");

            LogDatabase logDatabase = logDatabaseSupplier.get();
            logDatabase.logs().trimToSize();
            stopwatch.split("trim-old");

            List<String> currentChunk = new ArrayList<>();
            logDatabase.getReadableDatabase().beginTransactionNonExclusive();
            try {
              try (LogDatabase.LogTable.CursorReader logReader = (LogDatabase.LogTable.CursorReader) logDatabase.logs().getAllBeforeTime(firstViewTime)) {
                stopwatch.split("initial-query");

                int count = 0;
                while (logReader.hasNext() && !emitter.isDisposed()) {
                  String next = logReader.next();
                  currentChunk.add(next);
                  count++;

                  if (count >= CHUNK_SIZE) {
                    emitter.onNext(currentChunk);
                    count = 0;
                    currentChunk = new ArrayList<>();
                  }
                }

                // Send final chunk if any remaining
                if (!emitter.isDisposed() && count > 0) {
                  emitter.onNext(currentChunk);
                }

                if (!emitter.isDisposed()) {
                  postNonExportMode(Mode.NORMAL);
                  emitter.onComplete();
                }

                stopwatch.split("lines");
                stopwatch.stop(TAG);
              }
              logDatabase.getReadableDatabase().setTransactionSuccessful();
            } finally {
              logDatabase.getReadableDatabase().endTransaction();
            }
          } catch (Exception e) {
            if (isLockedSupplier.getAsBoolean()) {
              Log.w(TAG, "Unable to read persisted logs while locked; showing prefix logs only.", e);
              completeWithPrefixOnly(emitter);
            } else if (!emitter.isDisposed()) {
              Log.e(TAG, "Error loading log lines", e);
              postNonExportMode(Mode.NORMAL);
              emitter.onError(e);
            }
          } catch (AssertionError e) {
            if (isLockedSupplier.getAsBoolean()) {
              Log.w(TAG, "Keystore or log database unavailable while locked; showing prefix logs only.", e);
              completeWithPrefixOnly(emitter);
            } else {
              throw e;
            }
          }
        });
      } catch (Exception e) {
        if (!emitter.isDisposed()) {
          Log.e(TAG, "Error creating log lines observable", e);
          postNonExportMode(Mode.NORMAL);
          emitter.onError(e);
        }
      }
    }).subscribeOn(Schedulers.io());
  }

  private boolean shouldShowSlowPrefixWarning() {
    if (isLockedSupplier.getAsBoolean()) {
      return false;
    }
    try {
      return showSlowDebugLogWarningSupplier.getAsBoolean();
    } catch (RuntimeException e) {
      Log.w(TAG, "Unable to read slow debug log warning flag.", e);
      return false;
    }
  }

  private void completeWithPrefixOnly(@NonNull ObservableEmitter<List<String>> emitter) {
    if (!emitter.isDisposed()) {
      postNonExportMode(Mode.NORMAL);
      emitter.onComplete();
    }
  }

  @NonNull LiveData<Mode> getMode() {
    return mode;
  }

  @NonNull LiveData<SavedDebugLog> getSavedLog() {
    return savedLog;
  }

  @NonNull LiveData<HowlUploadReceipt> getHowlReceipt() {
    return howlReceipt;
  }

  @Nullable HowlDropBoxConfig getLastHowlConfig() {
    return lastHowlConfig;
  }

  @NonNull LiveData<Integer> getErrorMessageRes() {
    return errorMessageRes;
  }

  @NonNull LiveData<SavedDebugLog> getShareLogEvent() {
    return shareLogEvent;
  }

  @NonNull LiveData<Long> getSlowPrefixWarning() {
    return slowPrefixWarning;
  }

  void onDiskSaveLocationReady(@Nullable Uri uri) {
    onDiskSaveLocationReady(uri, CollieDebugLogSupport.createDefaultLogFilename());
  }

  void onDiskSaveLocationReady(@Nullable Uri uri, @NonNull String fallbackFileName) {
    if (uri == null) {
      Log.w(TAG, "Null URI!");
      postNonExportMode(Mode.NORMAL);
      errorMessageRes.postValue(R.string.CollieDebugLog__error_save);
      return;
    }

    synchronized (modeLock) {
      if (!exportInFlight.compareAndSet(false, true)) {
        return;
      }

      errorMessageRes.postValue(null);
      mode.postValue(Mode.EXPORTING);
    }

    repo.writeLogToDisk(uri, firstViewTime, fallbackFileName, result -> {
      synchronized (modeLock) {
        exportInFlight.set(false);
        mode.postValue(Mode.NORMAL);
      }
      if (result.isPresent()) {
        savedLog.postValue(result.get());
      } else {
        errorMessageRes.postValue(R.string.CollieDebugLog__error_save);
      }
    });
  }

  void onShareClicked() {
    onShareClicked(false);
  }

  void onShareFreshExportClicked() {
    onShareClicked(true);
  }

  private void onShareClicked(boolean forceFreshExport) {
    if (!forceFreshExport) {
      SavedDebugLog existing = savedLog.getValue();
      if (existing != null) {
        errorMessageRes.postValue(null);
        shareLogEvent.postValue(existing);
        return;
      }
    }

    synchronized (modeLock) {
      if (!exportInFlight.compareAndSet(false, true)) {
        return;
      }

      errorMessageRes.postValue(null);
      mode.postValue(Mode.EXPORTING);
    }

    repo.exportLogForSharing(firstViewTime, result -> {
      synchronized (modeLock) {
        exportInFlight.set(false);
        mode.postValue(Mode.NORMAL);
      }
      if (result.isPresent()) {
        shareLogEvent.postValue(result.get());
      } else {
        errorMessageRes.postValue(R.string.CollieDebugLog__error_share);
      }
    });
  }

  void onHowlUploadRequested(@NonNull HowlDropBoxConfig config) {
    if (!howlEnabledSupplier.getAsBoolean() || isLockedSupplier.getAsBoolean()) {
      return;
    }

    synchronized (modeLock) {
      if (cleared || !exportInFlight.compareAndSet(false, true)) {
        return;
      }

      lastHowlConfig = config;
      errorMessageRes.postValue(null);
      mode.postValue(Mode.EXPORTING);
    }

    final boolean[] completed = new boolean[] { false };
    Runnable cancelHandle = repo.uploadEncryptedLogToHowl(config, firstViewTime, result -> {
      boolean isCleared;
      synchronized (modeLock) {
        completed[0] = true;
        activeHowlUploadCancel = null;
        exportInFlight.set(false);
        isCleared = cleared;
        if (!isCleared) {
          mode.postValue(Mode.NORMAL);
        }
      }
      if (isCleared) {
        return;
      }
      if (result.isSuccess() && result.receipt != null) {
        howlReceipt.postValue(result.receipt);
      } else if (result.error != HowlUploadError.CANCELLED) {
        errorMessageRes.postValue(HowlUploadUi.errorMessageRes(result.error));
      }
    });

    boolean shouldCancelImmediately = false;
    synchronized (modeLock) {
      if (!completed[0]) {
        if (cleared) {
          shouldCancelImmediately = true;
        } else {
          activeHowlUploadCancel = cancelHandle;
        }
      }
    }
    if (shouldCancelImmediately && cancelHandle != null) {
      cancelHandle.run();
    }
  }

  @Override
  @VisibleForTesting
  protected void onCleared() {
    Runnable cancelHandle;
    synchronized (modeLock) {
      cleared = true;
      cancelHandle = activeHowlUploadCancel;
      activeHowlUploadCancel = null;
    }
    if (cancelHandle != null) {
      cancelHandle.run();
    }
    super.onCleared();
  }

  void onInlineError(@StringRes int messageRes) {
    errorMessageRes.postValue(messageRes);
  }

  void clearError() {
    errorMessageRes.postValue(null);
  }

  enum Mode {
    NORMAL, LOADING, EXPORTING
  }

  public static class Factory extends ViewModelProvider.NewInstanceFactory {
    @Override
    public @NonNull <T extends ViewModel> T create(@NonNull Class<T> modelClass) {
      //noinspection ConstantConditions
      return modelClass.cast(new SubmitDebugLogViewModel());
    }
  }
}
