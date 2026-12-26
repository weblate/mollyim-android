/*
 * Copyright (C) 2011 Whisper Systems
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.thoughtcrime.securesms.service;

import android.app.AlarmManager;
import android.app.ForegroundServiceStartNotAllowedException;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.MainThread;
import androidx.core.app.NotificationCompat;

import org.signal.core.util.ServiceUtil;
import org.signal.core.util.concurrent.SignalExecutors;
import org.signal.core.util.eventbus.EventBus;
import org.signal.core.util.logging.Log;
import org.signal.devicetransfer.TransferStatus;
import org.signal.locale.AppLocale;
import org.signal.storage.keyvalue.PlainTextKeyValueStore;
import org.thoughtcrime.securesms.BuildConfig;
import org.thoughtcrime.securesms.DummyActivity;
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOffers;
import org.thoughtcrime.securesms.flags.CollieFlags;
import org.thoughtcrime.securesms.glide.isolated.IsolatedThumbnailDecoder;
import org.thoughtcrime.securesms.MainActivity;
import org.thoughtcrime.securesms.R;
import org.thoughtcrime.securesms.crypto.MasterSecret;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.thoughtcrime.securesms.events.WebRtcViewModel;
import org.thoughtcrime.securesms.keyvalue.SignalStore;
import org.thoughtcrime.securesms.migrations.ApplicationMigrations;
import org.thoughtcrime.securesms.notifications.NotificationChannels;
import org.thoughtcrime.securesms.notifications.NotificationIds;
import org.thoughtcrime.securesms.util.DynamicTheme;

import java.util.concurrent.TimeUnit;

/**
 * Small service that stays running to keep a key cached in memory.
 *
 * @author Moxie Marlinspike
 */

public class KeyCachingService extends Service {

  private static final String TAG = Log.tag(KeyCachingService.class);

  public  static final String KEY_PERMISSION           = BuildConfig.APPLICATION_ID + ".ACCESS_SECRETS";
  public  static final String CLEAR_KEY_EVENT          = BuildConfig.APPLICATION_ID + ".service.action.CLEAR_KEY_EVENT";
  private static final String PASSPHRASE_EXPIRED_EVENT = BuildConfig.APPLICATION_ID + ".service.action.PASSPHRASE_EXPIRED_EVENT";
  public  static final String CLEAR_KEY_ACTION         = BuildConfig.APPLICATION_ID + ".service.action.CLEAR_KEY";
  public  static final String LOCALE_CHANGE_EVENT      = BuildConfig.APPLICATION_ID + ".service.action.LOCALE_CHANGE_EVENT";

  public static final String EXTRA_KEY_EXPIRED = "extra.key_expired";

  private final IBinder binder  = new KeySetBinder();

  private static final long INACTIVITY_RETRY_MS = 5_000L;

  // Accessed on the main thread by the service, activities and the settings screen.
  private static KeyCachingService activeService;

  private final Handler inactivityHandler = new Handler(Looper.getMainLooper());
  private final Runnable inactivityExpiration = this::onInactivityExpired;
  private long inactivityTimeoutMillis;
  private long lastAppInteraction;
  private boolean screenOff;

  private boolean pendingAlarm;
  private boolean foregroundPromotionFailed;

  private static MasterSecret masterSecret;

  private static volatile boolean locking;
  private static final java.util.concurrent.atomic.AtomicLong lockGeneration = new java.util.concurrent.atomic.AtomicLong(0L);

  public static long getLockGeneration() {
    return lockGeneration.get();
  }

  public KeyCachingService() {}

  public static synchronized boolean isLocked() {
    return masterSecret == null || locking;
  }

  public static synchronized MasterSecret getMasterSecret() {
    if (masterSecret == null) {
      throw new IllegalStateException();
    }
    return masterSecret.clone();
  }

  public static synchronized void setMasterSecret(final MasterSecret newMasterSecret) {
    masterSecret = newMasterSecret;
  }

  public static synchronized void clearMasterSecret() {
    if (masterSecret != null) {
      masterSecret.close();
      masterSecret = null;
    }
    locking = false;
    if (CollieFlags.INSTANCE.getAndroidAuto()) {
      org.thoughtcrime.securesms.notifications.connected.NotificationActionGuard.onLock();
    }
  }

  public static void onAppInteraction() {
    if (activeService != null && activeService.inactivityTimeoutMillis > 0) {
      activeService.lastAppInteraction = SystemClock.uptimeMillis();
    }
  }

  public static void onInactivitySettingsChanged() {
    if (activeService != null) {
      activeService.refreshInactivityTimeout();
    }
  }

  /** Reconcile an alarm even if the screen went off while the import was running. */
  @MainThread
  public static void onScreenOffSettingsChanged() {
    KeyCachingService service = activeService;
    if (service != null && !isLocked() && (service.foregroundPromotionFailed || !service.isDeviceInteractive())) {
      service.cancelTimeout();
      service.startTimeoutIfAppropriate();
    }
  }

  @MainThread
  static void onUsbModesConnected(Context context, int risingModes) {
    if (!isLocked() && PlainTextKeyValueStore.getPassphraseLockEnabled() &&
        (SignalStore.molly().getUsbLockModes() & risingModes) != 0 && canLock(context)) {
      if (activeService != null) {
        activeService.cancelTimeout();
      } else {
        cancelScheduledTimeout(context);
      }
      broadcastLock(context, false);
    }
  }

  public static void clearKeyForRemoteRecovery(Context context) {
    if (!isLocked() && canLock(context)) {
      if (activeService != null) {
        activeService.cancelTimeout();
      } else {
        cancelScheduledTimeout(context);
      }
      broadcastLock(context, false);
    }
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent == null || (intent.getAction() != null && isLocked())) {
      return START_NOT_STICKY;
    }
    if (intent.getAction() == null && isLocked()) {
      Log.w(TAG, "Refuse to cache keys while the app is locked.");
      stopSelf(startId);
      return START_NOT_STICKY;
    }
    Log.d(TAG, "onStartCommand, " + intent.getAction());

    if (intent.getAction() != null) {
      switch (intent.getAction()) {
        case CLEAR_KEY_ACTION -> handleClearKey(false);
        case PASSPHRASE_EXPIRED_EVENT -> {
          if (isScreenOffLockEnabled()) {
            handleClearKey(true);
          } else {
            cancelTimeout();
          }
        }
        case LOCALE_CHANGE_EVENT -> handleLocaleChanged();
      }
    } else {
      handleCacheKey();
    }

    return START_NOT_STICKY;
  }

  @Override
  public void onCreate() {
    super.onCreate();
    Log.d(TAG, "onCreate");
    activeService = this;
    screenOff = !ServiceUtil.getPowerManager(this).isInteractive();
    registerScreenReceiver();
    refreshInactivityTimeout();
  }

  @Override
  public void onDestroy() {
    super.onDestroy();
    Log.w(TAG, "KCS Is Being Destroyed!");
    if (activeService == this) {
      activeService = null;
    }
    inactivityHandler.removeCallbacks(inactivityExpiration);
    unregisterScreenReceiver();
    if (locking) {
      clearMasterSecret();
    }
  }

  /**
   * Workaround for Android bug:
   * https://code.google.com/p/android/issues/detail?id=53313
   */
  @Override
  public void onTaskRemoved(Intent rootIntent) {
    Intent intent = new Intent(this, DummyActivity.class);
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    startActivity(intent);
  }

  private void handleCacheKey() {
    Log.i(TAG, "handleCacheKey");

    foregroundService();

    refreshInactivityTimeout();
    if (!isDeviceInteractive()) {
      startTimeoutIfAppropriate();
    }

    SignalExecutors.BOUNDED.execute(() -> {
      if (!ApplicationMigrations.isUpdate(KeyCachingService.this)) {
        AppDependencies.getMessageNotifier().updateNotification(KeyCachingService.this);
      }
    });
  }

  private void handleClearKey(boolean keyExpired) {
    Log.d(TAG, "handleClearKey() keyExpired: " + keyExpired);

    cancelTimeout();
    if (canLock(this)) {
      broadcastLock(this, keyExpired);
    }
  }

  private static void broadcastLock(Context context, boolean keyExpired) {
    if (activeService != null) {
      activeService.inactivityHandler.removeCallbacks(activeService.inactivityExpiration);
    }
    org.thoughtcrime.securesms.conversation.transcription.TranscriptionSessions.cancelAll();
    BackupOffers.whileLockingApp(() -> KeyCachingService.locking = true);
    lockGeneration.incrementAndGet();
    if (CollieFlags.INSTANCE.getAndroidAuto()) {
      org.thoughtcrime.securesms.notifications.connected.NotificationActionGuard.onLock();
    }
    if (CollieFlags.INSTANCE.getIsolatedImageThumbnails()) {
      IsolatedThumbnailDecoder.onVaultLocked();
    }

    Log.i(TAG, "Broadcasting " + CLEAR_KEY_EVENT);

    Intent intent = new Intent(CLEAR_KEY_EVENT);
    intent.putExtra(EXTRA_KEY_EXPIRED, keyExpired);
    intent.setPackage(context.getPackageName());
    context.sendBroadcast(intent, KEY_PERMISSION);
  }

  private static boolean canLock(Context context) {
    if ((ApplicationMigrations.isUpdate(context) && ApplicationMigrations.isUiBlockingMigrationRunning()) ||
        (EventBus.getDefault().getStickyEvent(TransferStatus.class) != null)) {
      Log.w(TAG, "Cannot lock during app migration or device transfer.");
      return false;
    }
    return true;
  }

  private void handleLocaleChanged() {
    foregroundService();
  }

  private boolean isScreenOffLockEnabled() {
    return !isLocked() &&
           PlainTextKeyValueStore.getPassphraseLockEnabled() &&
           SignalStore.molly().getPassphraseLockTrigger().isTimeoutEnabled();
  }

  private boolean isDeviceInteractive() {
    return !screenOff &&
           ServiceUtil.getPowerManager(this).isInteractive() &&
           !ServiceUtil.getKeyguardManager(this).isKeyguardLocked();
  }

  private void refreshInactivityTimeout() {
    inactivityTimeoutMillis = !isLocked() && PlainTextKeyValueStore.getPassphraseLockEnabled() &&
                              SignalStore.molly().getAppInactivityLockEnabled()
                              ? TimeUnit.SECONDS.toMillis(SignalStore.molly().getAppInactivityLockTimeout())
                              : 0;
    restartInactivityTimeout();
  }

  private void restartInactivityTimeout() {
    inactivityHandler.removeCallbacks(inactivityExpiration);
    if (inactivityTimeoutMillis > 0 && isDeviceInteractive()) {
      lastAppInteraction = SystemClock.uptimeMillis();
      inactivityHandler.postAtTime(inactivityExpiration, deadline(lastAppInteraction, inactivityTimeoutMillis));
    }
  }

  private void onInactivityExpired() {
    if (!isDeviceInteractive() || isLocked() || !PlainTextKeyValueStore.getPassphraseLockEnabled() ||
        !SignalStore.molly().getAppInactivityLockEnabled()) {
      return;
    }

    long now = SystemClock.uptimeMillis();
    if (isActiveUserCall()) {
      lastAppInteraction = now;
      inactivityHandler.postDelayed(inactivityExpiration, Math.min(inactivityTimeoutMillis, INACTIVITY_RETRY_MS));
      return;
    }

    long expiresAt = deadline(lastAppInteraction, inactivityTimeoutMillis);
    if (now < expiresAt) {
      inactivityHandler.postAtTime(inactivityExpiration, expiresAt);
    } else if (canLock(this)) {
      cancelTimeout();
      broadcastLock(this, true);
    } else {
      inactivityHandler.postDelayed(inactivityExpiration, INACTIVITY_RETRY_MS);
    }
  }

  private static boolean isActiveUserCall() {
    WebRtcViewModel call = EventBus.getDefault().getStickyEvent(WebRtcViewModel.class);
    if (call == null) {
      return false;
    }
    WebRtcViewModel.State state = call.getState();
    return state == WebRtcViewModel.State.CALL_OUTGOING ||
           state == WebRtcViewModel.State.CALL_RINGING ||
           state == WebRtcViewModel.State.CALL_CONNECTED ||
           state == WebRtcViewModel.State.CALL_RECONNECTING;
  }

  private static long deadline(long now, long delay) {
    return Math.min(Long.MAX_VALUE - now, delay) + now;
  }

  private void startTimeoutIfAppropriate() {
    if (isScreenOffLockEnabled()) {
      long lockTimeoutSeconds = SignalStore.molly().getPassphraseLockTimeout();
      if (lockTimeoutSeconds > 0) {
        scheduleTimeout(lockTimeoutSeconds);
      } else {
        handleClearKey(true);
      }
    } else {
      cancelTimeout();
    }
  }

  private synchronized void scheduleTimeout(long timeoutSeconds) {
    if (pendingAlarm) {
      Log.i(TAG, "Timeout already scheduled");
      return;
    }

    long at = deadline(SystemClock.elapsedRealtime(), TimeUnit.SECONDS.toMillis(timeoutSeconds));

    AlarmManager alarmManager = ServiceUtil.getAlarmManager(this);
    alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, buildExpirationIntent(this));

    pendingAlarm = true;
    Log.i(TAG, "Scheduled timeout in " + timeoutSeconds + " seconds");
  }

  private synchronized void cancelTimeout() {
    if (pendingAlarm) {
      Log.i(TAG, "Timeout canceled");
    }
    pendingAlarm = false;

    cancelScheduledTimeout(this);
  }

  private static void cancelScheduledTimeout(Context context) {
    AlarmManager alarmManager = ServiceUtil.getAlarmManager(context);
    alarmManager.cancel(buildExpirationIntent(context));
  }

  private void foregroundService() {
    if (!PlainTextKeyValueStore.getPassphraseLockEnabled()) {
      stopForeground(true);
      return;
    }

    Log.i(TAG, "foregrounding KCS");
    NotificationChannels.getInstance();
    NotificationCompat.Builder builder = new NotificationCompat.Builder(this, NotificationChannels.LOCKED_STATUS);

    Context localizedContext = createConfigurationContext(AppLocale.createOverrideConfiguration());
    builder.setContentTitle(localizedContext.getString(R.string.KeyCachingService_passphrase_cached));
    builder.setContentText(localizedContext.getString(R.string.KeyCachingService_signal_passphrase_cached));
    builder.setSmallIcon(R.drawable.ic_notification_unlocked);
    builder.setColor(DynamicTheme.resolveColor(this, com.google.android.material.R.attr.colorTertiary));
    builder.setWhen(0);
    builder.setPriority(NotificationCompat.PRIORITY_LOW);
    builder.setCategory(NotificationCompat.CATEGORY_STATUS);
    builder.setOngoing(true);

    builder.addAction(org.signal.core.ui.R.drawable.symbol_lock_24, localizedContext.getString(R.string.KeyCachingService_lock), buildLockIntent());
    builder.setContentIntent(buildLaunchIntent());

    stopForeground(true);

    try {
      startForeground(NotificationIds.KEY_CACHING_SERVICE, builder.build());
      if (foregroundPromotionFailed && ServiceUtil.getPowerManager(this).isInteractive() &&
          !ServiceUtil.getKeyguardManager(this).isKeyguardLocked()) {
        cancelTimeout();
      }
      foregroundPromotionFailed = false;
    } catch (Exception e) {
      if (Build.VERSION.SDK_INT >= 31 && e instanceof ForegroundServiceStartNotAllowedException) {
        Log.w(TAG, "Not allowed to start foreground service.", e);
        // The service may be destroyed before the next screen-off event.
        foregroundPromotionFailed = true;
        startTimeoutIfAppropriate();
      } else {
        throw e;
      }
    }
  }

  private PendingIntent buildLockIntent() {
    Intent intent = new Intent(this, KeyCachingService.class);
    intent.setAction(CLEAR_KEY_ACTION);
    return PendingIntent.getService(getApplicationContext(), 0, intent, getPendingIntentFlags());
  }

  private PendingIntent buildLaunchIntent() {
    // TODO [greyson] Navigation
    return PendingIntent.getActivity(getApplicationContext(), 0, MainActivity.clearTop(this), getPendingIntentFlags());
  }

  private static PendingIntent buildExpirationIntent(Context context) {
    Intent intent = new Intent(context, KeyCachingService.class);
    intent.setAction(PASSPHRASE_EXPIRED_EVENT);
    return PendingIntent.getService(context.getApplicationContext(), 0, intent, getPendingIntentFlags());
  }

  private static int getPendingIntentFlags() {
    return PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
  }

  @Override
  public IBinder onBind(Intent arg0) {
    return binder;
  }

  public class KeySetBinder extends Binder {
    public KeyCachingService getService() {
      return KeyCachingService.this;
    }
  }

  private void registerScreenReceiver() {
    IntentFilter filter = new IntentFilter();
    filter.addAction(Intent.ACTION_SCREEN_OFF);
    filter.addAction(Intent.ACTION_SCREEN_ON);
    filter.addAction(Intent.ACTION_USER_PRESENT);

    registerReceiver(screenReceiver, filter);
  }

  private void unregisterScreenReceiver() {
    unregisterReceiver(screenReceiver);
  }

  private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
    public void onReceive(Context context, Intent intent) {
      String action = intent.getAction();
      Log.d(TAG, "onReceive, " + action);
      if (action == null) return;

      switch (action) {
        case Intent.ACTION_SCREEN_OFF:
          screenOff = true;
          inactivityHandler.removeCallbacks(inactivityExpiration);
          startTimeoutIfAppropriate();
          break;
        case Intent.ACTION_SCREEN_ON:
          screenOff = false;
          restartInactivityTimeout();
          if (!foregroundPromotionFailed && !ServiceUtil.getKeyguardManager(context).isKeyguardLocked()) {
            cancelTimeout();
          }
          break;
        case Intent.ACTION_USER_PRESENT:
          restartInactivityTimeout();
          if (!foregroundPromotionFailed) {
            cancelTimeout();
          }
          break;
      }
    }
  };
}
