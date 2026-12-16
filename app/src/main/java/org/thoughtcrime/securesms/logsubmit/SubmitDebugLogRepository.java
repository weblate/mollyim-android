package org.thoughtcrime.securesms.logsubmit;

import android.app.Application;
import android.content.Context;
import android.net.Uri;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import org.signal.core.util.concurrent.SignalExecutors;
import org.signal.core.util.logging.Log;
import org.signal.core.util.logging.Scrubber;
import org.signal.remoteconfig.RemoteConfig;
import org.thoughtcrime.securesms.BuildConfig;
import org.thoughtcrime.securesms.database.LogDatabase;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.thoughtcrime.securesms.flags.CollieFlags;
import org.thoughtcrime.securesms.logsubmit.howl.HowlDebugLogClient;
import org.thoughtcrime.securesms.logsubmit.howl.HowlDebugLogContract;
import org.thoughtcrime.securesms.logsubmit.howl.HowlDebugLogSealer;
import org.thoughtcrime.securesms.logsubmit.howl.HowlDropBoxConfig;
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadError;
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadException;
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadReceipt;
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadResult;
import org.thoughtcrime.securesms.net.Networking;
import org.thoughtcrime.securesms.service.KeyCachingService;
import org.thoughtcrime.securesms.util.FileProviderUtil;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Handles retrieving, scrubbing, and locally exporting debug logs.
 *
 * Adding a new log section:
 * - Create a new {@link LogSection}.
 * - Add it to {@link #SECTIONS}. The order of the list is the order the sections are displayed.
 */
public class SubmitDebugLogRepository {

  private static final String TAG = Log.tag(SubmitDebugLogRepository.class);

  private static final char   TITLE_DECORATION = '=';
  private static final int    MIN_DECORATIONS  = 5;
  private static final int    SECTION_SPACING  = 3;
  private static final byte[] NEWLINE_BYTES    = "\n".getBytes(StandardCharsets.UTF_8);

  /** Ordered list of log sections. */
  private static final List<LogSection> SECTIONS = new ArrayList<LogSection>() {{
    add(new LogSectionSystemInfo());
    add(new LogSectionJobs());
    add(new LogSectionConstraints());
    add(new LogSectionCapabilities());
    add(new LogSectionMemory());
    add(new LogSectionLocalMetrics());
    add(new LogSectionRemoteConfig());
    add(new LogSectionPin());
    if (Build.VERSION.SDK_INT >= 28) {
      add(new LogSectionPower());
    }
    if (Build.VERSION.SDK_INT >= 30) {
      add(new LogSectionProcessExits());
    }
    add(new LogSectionBattery());
    add(new LogSectionNotifications());
    add(new LogSectionNotificationProfiles());
    add(new LogSectionExoPlayerPool());
    add(new LogSectionKeyPreferences());
    add(new LogSectionStories());
    add(new LogSectionChatFolders());
    add(new LogSectionRemoteBackups());
    add(new LogSectionPermissions());
    add(new LogSectionThreads());
    add(new LogSectionSuspiciousThreadDump());
    add(new LogSectionCurrentThreadDump());
    if (RemoteConfig.internalUser()) {
      add(new LogSectionSenderKey());
    }
    add(new LogSectionDatabaseSchema());
    add(new LogSectionRemappedRecords());
    add(new LogSectionDatabaseIssues());
    add(new LogSectionLogcat());
    add(new LogSectionLoggerHeader());
    // MOLLY: For new sections, override getContentLocked() if content must be visible while locked.
  }};

  private final Application                       context;
  private final ExecutorService                   executor;
  private final ExecutorService                   exportExecutor;
  private final Supplier<List<LogLine>>           prefixLinesSupplier;
  private final DatabaseLinesWriter               databaseLinesWriter;
  private final BiFunction<Context, File, Uri>    shareUriProvider;
  private final Supplier<HowlDebugLogClient>      howlClientSupplier;
  private final BooleanSupplier                   howlEnabledSupplier;
  private final BooleanSupplier                   isLockedSupplier;
  private final boolean                           allowLoopbackHttp;

  @FunctionalInterface
  @VisibleForTesting
  interface DatabaseLinesWriter {
    long writeLines(@NonNull OutputStream outputStream, long untilTime) throws IOException;
  }

  public SubmitDebugLogRepository() {
    this(AppDependencies.getApplication(),
         SignalExecutors.SERIAL,
         SignalExecutors.UNBOUNDED,
         null,
         null,
         FileProviderUtil::getUriFor,
         () -> new HowlDebugLogClient(HowlDebugLogContract.MAX_UPLOAD_BYTES, BuildConfig.DEBUG),
         CollieFlags.INSTANCE::getHowlEncryptedDebugLogs,
         KeyCachingService::isLocked,
         BuildConfig.DEBUG);
  }

  @VisibleForTesting
  SubmitDebugLogRepository(@NonNull Application context,
                           @NonNull ExecutorService executor,
                           @NonNull ExecutorService exportExecutor,
                           @NonNull Supplier<List<LogLine>> prefixLinesSupplier,
                           @Nullable DatabaseLinesWriter databaseLinesWriter,
                           @NonNull BiFunction<Context, File, Uri> shareUriProvider)
  {
    this(context,
         executor,
         exportExecutor,
         prefixLinesSupplier,
         databaseLinesWriter,
         shareUriProvider,
         () -> new HowlDebugLogClient(HowlDebugLogContract.MAX_UPLOAD_BYTES, BuildConfig.DEBUG),
         CollieFlags.INSTANCE::getHowlEncryptedDebugLogs,
         KeyCachingService::isLocked,
         BuildConfig.DEBUG);
  }

  @VisibleForTesting
  SubmitDebugLogRepository(@NonNull Application context,
                           @NonNull ExecutorService executor,
                           @NonNull ExecutorService exportExecutor,
                           @NonNull Supplier<List<LogLine>> prefixLinesSupplier,
                           @Nullable DatabaseLinesWriter databaseLinesWriter,
                           @NonNull BiFunction<Context, File, Uri> shareUriProvider,
                           @NonNull Supplier<HowlDebugLogClient> howlClientSupplier,
                           @NonNull BooleanSupplier howlEnabledSupplier)
  {
    this(context,
         executor,
         exportExecutor,
         prefixLinesSupplier,
         databaseLinesWriter,
         shareUriProvider,
         howlClientSupplier,
         howlEnabledSupplier,
         KeyCachingService::isLocked,
         BuildConfig.DEBUG);
  }

  @VisibleForTesting
  SubmitDebugLogRepository(@NonNull Application context,
                           @NonNull ExecutorService executor,
                           @NonNull ExecutorService exportExecutor,
                           @Nullable Supplier<List<LogLine>> prefixLinesSupplier,
                           @Nullable DatabaseLinesWriter databaseLinesWriter,
                           @NonNull BiFunction<Context, File, Uri> shareUriProvider,
                           @NonNull Supplier<HowlDebugLogClient> howlClientSupplier,
                           @NonNull BooleanSupplier howlEnabledSupplier,
                           @NonNull BooleanSupplier isLockedSupplier,
                           boolean allowLoopbackHttp)
  {
    this.context             = context;
    this.executor            = executor;
    this.exportExecutor      = exportExecutor;
    this.prefixLinesSupplier = prefixLinesSupplier != null ? prefixLinesSupplier : this::getPrefixLogLinesInternal;
    this.databaseLinesWriter = databaseLinesWriter != null ? databaseLinesWriter : this::writeDatabaseLinesDefault;
    this.shareUriProvider    = shareUriProvider;
    this.howlClientSupplier  = howlClientSupplier;
    this.howlEnabledSupplier = howlEnabledSupplier;
    this.isLockedSupplier    = isLockedSupplier;
    this.allowLoopbackHttp   = allowLoopbackHttp;
  }

  public void getPrefixLogLines(@NonNull Consumer<List<LogLine>> callback) {
    executor.execute(() -> callback.accept(prefixLinesSupplier.get()));
  }

  public void writeLogToDisk(@NonNull Uri destinationUri,
                             long untilTime,
                             @NonNull String fallbackFileName,
                             @NonNull Consumer<Optional<SavedDebugLog>> callback)
  {
    exportExecutor.execute(() -> callback.accept(writeLogToDiskSync(destinationUri, untilTime, fallbackFileName)));
  }

  @WorkerThread
  public @NonNull Optional<SavedDebugLog> writeLogToDiskSync(@NonNull Uri destinationUri,
                                                             long untilTime,
                                                             @NonNull String fallbackFileName)
  {
    long writtenBytes;
    try (OutputStream outputStream = openWritableOutputStream(destinationUri)) {
      if (outputStream == null) {
        Log.w(TAG, "Unable to open output stream for debug log destination.");
        return Optional.empty();
      }
      writtenBytes = writePlainTextLog(outputStream, untilTime);
      outputStream.flush();
    } catch (IOException | RuntimeException e) {
      Log.w(TAG, "Failed to write debug log to disk.", e);
      return Optional.empty();
    }

    return Optional.of(CollieDebugLogSupport.resolveSavedLogMetadata(context, destinationUri, fallbackFileName, writtenBytes));
  }

  public void exportLogForSharing(long untilTime, @NonNull Consumer<Optional<SavedDebugLog>> callback) {
    exportExecutor.execute(() -> callback.accept(exportLogForSharingSync(untilTime)));
  }

  @WorkerThread
  public @NonNull Optional<SavedDebugLog> exportLogForSharingSync(long untilTime) {
    File tempFile = null;
    try {
      File shareDir = CollieDebugLogSupport.getShareDirectory(context);
      tempFile = CollieDebugLogSupport.createTempShareFile(shareDir);

      long writtenBytes;
      try (FileOutputStream outputStream = new FileOutputStream(tempFile, false)) {
        writtenBytes = writePlainTextLog(outputStream, untilTime);
        outputStream.flush();
      }

      String fileName  = CollieDebugLogSupport.createDefaultLogFilename();
      File   finalFile = CollieDebugLogSupport.finalizeTempShareFile(shareDir, tempFile, fileName);
      tempFile = null;

      Uri shareUri = shareUriProvider.apply(context, finalFile);
      return Optional.of(new SavedDebugLog(shareUri, finalFile.getName(), writtenBytes, finalFile.getName()));
    } catch (IOException | RuntimeException e) {
      Log.w(TAG, "Failed to export debug log for sharing.", e);
      deleteQuietly(tempFile);
      return Optional.empty();
    }
  }

  public @NonNull Runnable uploadEncryptedLogToHowl(@NonNull HowlDropBoxConfig config,
                                                    long untilTime,
                                                    @NonNull Consumer<HowlUploadResult> callback)
  {
    final AtomicBoolean                       cancelled         = new AtomicBoolean(false);
    final AtomicBoolean                       started           = new AtomicBoolean(false);
    final AtomicBoolean                       callbackDelivered = new AtomicBoolean(false);
    final AtomicReference<HowlDebugLogClient> activeClient      = new AtomicReference<>();
    final AtomicReference<Future<?>>          taskFuture        = new AtomicReference<>();

    try {
      Future<?> future = exportExecutor.submit(() -> {
        if (!started.compareAndSet(false, true)) {
          return;
        }
        HowlUploadResult result = HowlUploadResult.failure(HowlUploadError.SEALING_ERROR);
        try {
          result = uploadEncryptedLogToHowlSync(config, untilTime, cancelled::get, activeClient);
        } catch (Throwable t) {
          if (cancelled.get() || Thread.currentThread().isInterrupted()) {
            result = HowlUploadResult.failure(HowlUploadError.CANCELLED);
          } else {
            Log.w(TAG, "Unexpected failure during Howl encrypted debug log upload.", t);
            result = HowlUploadResult.failure(HowlUploadError.SEALING_ERROR);
          }
          if (t instanceof Error) {
            if (callbackDelivered.compareAndSet(false, true)) {
              callback.accept(result);
            }
            throw (Error) t;
          }
        } finally {
          // Clear any interrupt flag left by Future.cancel(true) before returning the worker thread to its pool.
          Thread.interrupted();
          if (callbackDelivered.compareAndSet(false, true)) {
            callback.accept(result);
          }
        }
      });
      taskFuture.set(future);
      if (cancelled.get()) {
        future.cancel(true);
      }
    } catch (RuntimeException e) {
      Log.w(TAG, "Failed to schedule Howl encrypted debug log upload.", e);
      if (callbackDelivered.compareAndSet(false, true)) {
        callback.accept(HowlUploadResult.failure(HowlUploadError.SEALING_ERROR));
      }
      return () -> {};
    }

    return () -> {
      cancelled.set(true);
      HowlDebugLogClient client = activeClient.get();
      if (client != null) {
        client.cancel();
      }
      Future<?> future = taskFuture.get();
      if (future != null) {
        future.cancel(true);
      }
      if (started.compareAndSet(false, true) && callbackDelivered.compareAndSet(false, true)) {
        callback.accept(HowlUploadResult.failure(HowlUploadError.CANCELLED));
      }
    };
  }

  @WorkerThread
  public @NonNull HowlUploadResult uploadEncryptedLogToHowlSync(@NonNull HowlDropBoxConfig config,
                                                                long untilTime)
  {
    return uploadEncryptedLogToHowlSync(config, untilTime, () -> false, null);
  }

  @WorkerThread
  private @NonNull HowlUploadResult uploadEncryptedLogToHowlSync(@NonNull HowlDropBoxConfig config,
                                                                 long untilTime,
                                                                 @NonNull BooleanSupplier isCancelled,
                                                                 @Nullable AtomicReference<HowlDebugLogClient> activeClient)
  {
    if (!howlEnabledSupplier.getAsBoolean() || isLockedSupplier.getAsBoolean()) {
      return HowlUploadResult.failure(HowlUploadError.FEATURE_DISABLED);
    }

    if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
      return HowlUploadResult.failure(HowlUploadError.CANCELLED);
    }

    final HowlDropBoxConfig validatedConfig;
    try {
      validatedConfig = HowlDebugLogContract.validateConfig(
          config.endpointUrl.toString(),
          config.recipient,
          config.keyId,
          allowLoopbackHttp
      );
    } catch (HowlUploadException e) {
      Log.w(TAG, "Invalid Howl debug log upload configuration.", e);
      return HowlUploadResult.failure(e.getError(), e.getHttpStatus());
    } catch (IllegalArgumentException e) {
      Log.w(TAG, "Invalid Howl debug log upload configuration.", e);
      return HowlUploadResult.failure(HowlUploadError.INVALID_CONFIG);
    }

    if (!Networking.isEnabled() || Networking.getProxy() == Networking.getDUMMY_PROXY()) {
      Log.w(TAG, "Refusing Howl debug log seal/upload because Collie networking is disabled or proxy is unavailable.");
      return HowlUploadResult.failure(HowlUploadError.NETWORK_ERROR);
    }

    final byte[] ciphertext;
    try {
      ciphertext = HowlDebugLogSealer.compressAndSeal(
          validatedConfig.recipient,
          HowlDebugLogContract.MAX_UPLOAD_BYTES,
          new SecureRandom(),
          () -> isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted(),
          outputStream -> writePlainTextLog(outputStream, untilTime, isCancelled)
      );
    } catch (HowlUploadException e) {
      Log.w(TAG, "Failed to seal encrypted debug log for Howl: " + e.getError(), e);
      return HowlUploadResult.failure(e.getError(), e.getHttpStatus());
    } catch (IllegalArgumentException e) {
      Log.w(TAG, "Invalid Howl debug log recipient configuration.", e);
      return HowlUploadResult.failure(HowlUploadError.INVALID_CONFIG);
    } catch (IOException | RuntimeException e) {
      if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
        return HowlUploadResult.failure(HowlUploadError.CANCELLED);
      }
      Log.w(TAG, "Failed to read or seal debug log for Howl.", e);
      return HowlUploadResult.failure(HowlUploadError.SEALING_ERROR);
    }

    if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
      return HowlUploadResult.failure(HowlUploadError.CANCELLED);
    }
    if (isLockedSupplier.getAsBoolean()) {
      return HowlUploadResult.failure(HowlUploadError.FEATURE_DISABLED);
    }

    final HowlDebugLogClient client = howlClientSupplier.get();
    if (activeClient != null) {
      activeClient.set(client);
    }
    try {
      if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
        client.cancel();
        return HowlUploadResult.failure(HowlUploadError.CANCELLED);
      }
      HowlUploadReceipt receipt = client.upload(validatedConfig, ciphertext);
      return HowlUploadResult.success(receipt);
    } catch (HowlUploadException e) {
      Log.w(TAG, "Failed to upload encrypted debug log to Howl: " + e.getError(), e);
      return HowlUploadResult.failure(e.getError(), e.getHttpStatus());
    } catch (RuntimeException e) {
      if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
        return HowlUploadResult.failure(HowlUploadError.CANCELLED);
      }
      Log.w(TAG, "Unexpected failure uploading encrypted debug log to Howl.", e);
      return HowlUploadResult.failure(HowlUploadError.NETWORK_ERROR);
    } finally {
      if (activeClient != null) {
        activeClient.compareAndSet(client, null);
      }
      client.close();
    }
  }

  @WorkerThread
  private @Nullable OutputStream openWritableOutputStream(@NonNull Uri destinationUri) throws IOException {
    try {
      return context.getContentResolver().openOutputStream(destinationUri, "wt");
    } catch (IllegalArgumentException | FileNotFoundException e) {
      return context.getContentResolver().openOutputStream(destinationUri, "w");
    }
  }

  @WorkerThread
  private long writePlainTextLog(@NonNull OutputStream outputStream, long untilTime) throws IOException {
    return writePlainTextLog(outputStream, untilTime, () -> false);
  }

  @WorkerThread
  private long writePlainTextLog(@NonNull OutputStream outputStream,
                                 long untilTime,
                                 @NonNull BooleanSupplier isCancelled) throws IOException
  {
    if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
      throw new InterruptedIOException("Debug log export cancelled");
    }
    BufferedOutputStream bufferedStream = new BufferedOutputStream(outputStream, 16 * 1024);
    StringBuilder        prefixLines    = linesToStringBuilder(prefixLinesSupplier.get());
    if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
      throw new InterruptedIOException("Debug log export cancelled");
    }
    byte[]               prefixBytes    = prefixLines.toString().getBytes(StandardCharsets.UTF_8);

    bufferedStream.write(prefixBytes);
    long writtenBytes = prefixBytes.length;
    writtenBytes += databaseLinesWriter.writeLines(bufferedStream, untilTime);
    if (isCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
      throw new InterruptedIOException("Debug log export cancelled");
    }
    bufferedStream.flush();
    return writtenBytes;
  }

  @WorkerThread
  private long writeDatabaseLinesDefault(@NonNull OutputStream outputStream, long untilTime) throws IOException {
    if (KeyCachingService.isLocked()) {
      return 0L;
    }

    Log.blockUntilAllWritesFinished();

    long writtenBytes = 0L;
    try {
      LogDatabase logDatabase = LogDatabase.getInstance(context);
      logDatabase.logs().trimToSize();
      try (LogDatabase.LogTable.Reader reader = logDatabase.logs().getAllBeforeTime(untilTime)) {
        while (reader.hasNext()) {
          if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Debug log export cancelled");
          }
          byte[] lineBytes = reader.next().getBytes(StandardCharsets.UTF_8);
          outputStream.write(lineBytes);
          outputStream.write(NEWLINE_BYTES);
          writtenBytes += lineBytes.length + NEWLINE_BYTES.length;
        }
      }
    } catch (IllegalStateException e) {
      if (!KeyCachingService.isLocked()) {
        Log.e(TAG, "Failed to read log database row!", e);
        throw new IOException("Failed to read log database while unlocked", e);
      }
    } catch (RuntimeException | AssertionError e) {
      if (!KeyCachingService.isLocked()) {
        throw e;
      }
      Log.w(TAG, "Unable to read persisted logs while locked; writing prefix logs only.", e);
    }
    return writtenBytes;
  }

  private static void deleteQuietly(@Nullable File file) {
    if (file != null && file.exists() && !file.delete()) {
      Log.w(TAG, "Failed to delete temporary debug log file: " + file.getName());
    }
  }

  @WorkerThread
  private @NonNull List<LogLine> getPrefixLogLinesInternal() {
    long startTime = System.currentTimeMillis();

    int maxTitleLength = SECTIONS.stream().reduce(0, (max, section) -> Math.max(max, section.getTitle().length()), Integer::sum);

    List<Future<List<LogLine>>> futures = new ArrayList<>(SECTIONS.size());
    for (LogSection section : SECTIONS) {
      futures.add(SignalExecutors.BOUNDED.submit(() -> getLinesForSection(context, section, maxTitleLength)));
    }

    List<LogLine> allLines = new ArrayList<>();
    for (int i = 0; i < futures.size(); i++) {
      List<LogLine> lines;
      try {
        lines = futures.get(i).get();
      } catch (InterruptedException | ExecutionException e) {
        Log.w(TAG, "Failed to read section " + SECTIONS.get(i).getTitle(), e);
        lines = new ArrayList<>();
      }

      allLines.addAll(lines);

      if (i != futures.size() - 1) {
        for (int j = 0; j < SECTION_SPACING; j++) {
          allLines.add(SimpleLogLine.EMPTY);
        }
      }
    }

    List<LogLine> withIds = new ArrayList<>(allLines.size());

    for (int i = 0; i < allLines.size(); i++) {
      withIds.add(new CompleteLogLine(i, allLines.get(i)));
    }

    Log.d(TAG, "Total time: " + (System.currentTimeMillis() - startTime) + " ms");

    return withIds;
  }

  @WorkerThread
  private static @NonNull List<LogLine> getLinesForSection(@NonNull Context context, @NonNull LogSection section, int maxTitleLength) {
    long startTime = System.currentTimeMillis();

    List<LogLine> out = new ArrayList<>();
    out.add(new SimpleLogLine(formatTitle(section.getTitle(), maxTitleLength), LogLine.Style.NONE, LogLine.Placeholder.NONE));

    if (section.hasContent()) {
      CharSequence content = Scrubber.scrub(LogSection.resolveContent(context, section, KeyCachingService.isLocked()));

      List<LogLine> lines = Stream.of(Pattern.compile("\\n").split(content))
                                  .map(s -> new SimpleLogLine(s, LogStyleParser.parseStyle(s), LogStyleParser.parsePlaceholderType(s)))
                                  .map(line -> (LogLine) line).collect(Collectors.toList());

      out.addAll(lines);
    }

    Log.d(TAG, "[" + section.getTitle() + "] Took " + (System.currentTimeMillis() - startTime) + " ms");

    return out;
  }

  private static @NonNull String formatTitle(@NonNull String title, int maxTitleLength) {
    int neededPadding = maxTitleLength - title.length();
    int leftPadding   = neededPadding  / 2;
    int rightPadding  = neededPadding  - leftPadding;

    StringBuilder out = new StringBuilder();

    for (int i = 0; i < leftPadding + MIN_DECORATIONS; i++) {
      out.append(TITLE_DECORATION);
    }

    out.append(' ').append(title).append(' ');

    for (int i = 0; i < rightPadding + MIN_DECORATIONS; i++) {
      out.append(TITLE_DECORATION);
    }

    return out.toString();
  }

  private static @NonNull StringBuilder linesToStringBuilder(@NonNull List<LogLine> lines) {
    StringBuilder stringBuilder = new StringBuilder();
    for (LogLine line : lines) {
      if (line.getPlaceholderType() == LogLine.Placeholder.NONE) {
        stringBuilder.append(line.getText()).append('\n');
      }
    }

    return stringBuilder;
  }
}
