package org.thoughtcrime.securesms.gcm;

import android.content.Context;
import android.text.TextUtils;

import androidx.annotation.WorkerThread;

import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.FirebaseApp;
import com.google.firebase.installations.FirebaseInstallations;
import com.google.firebase.installations.FirebaseInstallationsException;
import com.google.firebase.messaging.FirebaseMessaging;

import org.signal.core.util.logging.Log;

import java.io.File;
import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;

public final class FcmUtil {

  private static final String TAG = Log.tag(FcmUtil.class);

  public static boolean isSupported() { return true; }

  public static void deleteInstallationForPrivacySettings() throws InterruptedException, ExecutionException {
    Tasks.await(FirebaseInstallations.getInstance().delete());
  }

  /**
   * Retrieves the current FCM token. If one isn't available, it'll be generated.
   */
  @WorkerThread
  public static Optional<String> getToken(Context context) {
    if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS) {
      return getTokenWithoutAvailCheck(context);
    }
    return Optional.empty();
  }

  @WorkerThread
  public static synchronized Optional<String> getTokenWithoutAvailCheck(Context context) {
    String token = null;

    FirebaseApp.initializeApp(context);

    try {
      FirebaseMessaging messaging = FirebaseMessaging.getInstance();
      File pending = pendingTokenDeletion(context);
      if (pending.exists()) {
        Tasks.await(messaging.deleteToken());
        if (!pending.delete()) {
          Log.w(TAG, "Unable to finish pending FCM token cleanup.");
          return Optional.empty();
        }
      }
      token = Tasks.await(messaging.getToken());
    } catch (InterruptedException e) {
      Log.w(TAG, "Was interrupted while waiting for the token.");
    } catch (ExecutionException | CancellationException e) {
      Log.w(TAG, "Failed to prepare the FCM token.", e.getCause());
    }

    return Optional.ofNullable(TextUtils.isEmpty(token) ? null : token);
  }

  private static File pendingTokenDeletion(Context context) {
    return new File(context.getNoBackupFilesDir(), "fcm-token-deletion-pending");
  }

  @WorkerThread
  public static synchronized void deleteFirebaseInstallationId(Context context) throws IOException {
    FirebaseApp firebaseApp = FirebaseApp.initializeApp(context);

    if (firebaseApp != null) {
      // Messaging caches its token separately from Installations. Retire it while its FID
      // still exists. If offline, keep the privacy cleanup and retry before any future token read.
      try {
        File pending = pendingTokenDeletion(context);
        if (!pending.exists()) {
          try {
            Tasks.await(FirebaseMessaging.getInstance().deleteToken());
          } catch (InterruptedException | ExecutionException | CancellationException e) {
            Log.w(TAG, "Deferring FCM token deletion until FCM is used again.");
            pending.createNewFile();
          }
        }
      } finally {
        deleteInstallation(firebaseApp);
      }
    }
  }

  private static void deleteInstallation(FirebaseApp firebaseApp) throws IOException {
    try {
      Tasks.await(FirebaseInstallations.getInstance(firebaseApp).delete());
    } catch (InterruptedException e) {
      Log.w(TAG, "FID deletion interrupted");
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      Log.w(TAG, "Failed to delete FID", cause);
      if (cause instanceof FirebaseInstallationsException) {
        throw new IOException(cause);
      }
    }
  }
}
