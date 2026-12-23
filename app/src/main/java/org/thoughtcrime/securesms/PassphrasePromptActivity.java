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
package org.thoughtcrime.securesms;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.AsyncTask;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.text.style.TypefaceSpan;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.inputmethod.InputMethodManager;

import com.google.android.material.textfield.TextInputLayout;

import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.view.WindowInsetsCompat;

import org.signal.core.util.ServiceUtil;
import org.signal.core.util.ThreadUtil;
import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.biometric.BiometricDialogFragment;
import org.thoughtcrime.securesms.crypto.InvalidPassphraseException;
import org.thoughtcrime.securesms.crypto.UnrecoverableKeyException;
import org.thoughtcrime.securesms.crypto.DeviceLockedException;
import org.thoughtcrime.securesms.crypto.PassphraseAttempt;
import org.thoughtcrime.securesms.crypto.MasterSecret;
import org.thoughtcrime.securesms.crypto.MasterSecretUtil;
import org.thoughtcrime.securesms.crypto.PassphrasePersistenceUncertainException;
import org.thoughtcrime.securesms.crypto.PassphraseStorageException;
import org.signal.storage.keyvalue.PlainTextKeyValueStore;
import org.thoughtcrime.securesms.logsubmit.SubmitDebugLogActivity;
import org.thoughtcrime.securesms.util.CommunicationActions;
import org.thoughtcrime.securesms.util.DynamicTheme;
import org.thoughtcrime.securesms.util.SupportEmailUtil;
import org.thoughtcrime.securesms.util.SystemWindowInsetsSetter;
import org.thoughtcrime.securesms.util.text.AfterTextChanged;
import org.thoughtcrime.securesms.util.views.CircularProgressMaterialButton;

import java.util.Arrays;
import java.util.concurrent.CancellationException;

import static com.google.android.material.textfield.TextInputLayout.END_ICON_NONE;
import static com.google.android.material.textfield.TextInputLayout.END_ICON_PASSWORD_TOGGLE;

/**
 * Activity that prompts for a user's passphrase.
 *
 * @author Moxie Marlinspike
 */
public class PassphrasePromptActivity extends PassphraseActivity {

  private static final String TAG                    = PassphrasePromptActivity.class.getSimpleName();
  private static final String STATE_RECOVERY_MESSAGE = "passphrase_recovery_message";

  private View                           passphraseAuthContainer;
  private View                           headerText;
  private TextInputLayout                passphraseLayout;
  private EditText                       passphraseInput;
  private CircularProgressMaterialButton okButton;
  private View                           successView;
  private View                           passphraseRecoveryContainer;
  private TextView                       passphraseRecoveryMessage;
  private View                           passphraseRecoveryRetryButton;
  private View                           passphraseRecoveryDebugLogButton;
  private View                           passphraseRecoveryContactSupportButton;
  private View                           promptActionBarContainer;
  private int                            promptContentBaseTopMargin;
  private SetMasterSecretTask            activeUnlockTask;
  private boolean                        screenLockConfirmed;

  private final DynamicTheme dynamicTheme = new DynamicTheme();

  @Override
  public void onCreate(Bundle savedInstanceState) {
    Log.i(TAG, "onCreate()");
    dynamicTheme.onCreate(this);
    super.onCreate(savedInstanceState);

    requireSupportActionBar().setTitle("");

    setContentView(R.layout.prompt_passphrase_activity);

    // BaseActivity makes the window edge-to-edge, so adjustResize no longer shrinks it and the unlock button and
    // passphrase field would sit under the keyboard. The action bar clearance below handles the top edge; padding
    // that edge as well would double-count the status bar when the content is already below the action bar.
    SystemWindowInsetsSetter.attach(findViewById(R.id.password_auth_root), this,
                                    WindowInsetsCompat.Type.navigationBars() | WindowInsetsCompat.Type.ime());

    initializeResources();

    if (savedInstanceState != null) {
      String savedRecoveryMessage = savedInstanceState.getString(STATE_RECOVERY_MESSAGE);
      if (savedRecoveryMessage != null && !savedRecoveryMessage.isEmpty()) {
        passphraseRecoveryContainer.setVisibility(View.VISIBLE);
        passphraseRecoveryMessage.setText(savedRecoveryMessage);
      }
    }

    setExcludeFromRecents(true);
  }

  @Override
  protected void onSaveInstanceState(@NonNull Bundle outState) {
    super.onSaveInstanceState(outState);
    if (passphraseRecoveryContainer != null && passphraseRecoveryContainer.getVisibility() == View.VISIBLE) {
      CharSequence message = passphraseRecoveryMessage.getText();
      if (message != null && message.length() > 0) {
        outState.putString(STATE_RECOVERY_MESSAGE, message.toString());
      }
    }
  }

  @Override
  public void onResume() {
    super.onResume();
    dynamicTheme.onResume(this);
    setInputEnabled(true);

    // Manually lock the screen since the app lifecycle observer is not running yet
    ScreenLockController.setLockScreenAtStart(ScreenLockController.getAutoLock());

    schedulePromptActionBarClearance();
  }

  @Override
  public void onConfigurationChanged(@NonNull Configuration newConfig) {
    super.onConfigurationChanged(newConfig);
    schedulePromptActionBarClearance();
  }

  @Override
  protected void onPause() {
    super.onPause();
  }

  @Override
  public boolean useScreenLock() {
    return false;
  }

  @Override
  public void onStop() {
    super.onStop();
    passphraseInput.setText("");
  }

  @Override
  protected void onDestroy() {
    SetMasterSecretTask task = activeUnlockTask;
    activeUnlockTask = null;
    if (task != null) {
      task.cancelAttempt();
      task.destroyPendingMasterSecret();
    }
    super.onDestroy();
  }

  @Override
  public boolean onCreateOptionsMenu(Menu menu) {
    MenuInflater inflater = this.getMenuInflater();
    menu.clear();

    inflater.inflate(R.menu.passphrase_prompt, menu);

    super.onCreateOptionsMenu(menu);
    return true;
  }

  @Override
  public boolean onOptionsItemSelected(MenuItem item) {
    super.onOptionsItemSelected(item);
    if (item.getItemId() == R.id.menu_submit_debug_logs) {
      handleLogSubmit();
      return true;
    } else if (item.getItemId() == R.id.menu_contact_support) {
      sendEmailToSupport();
      return true;
    }

    return false;
  }

  private void handleLogSubmit() {
    startActivity(new Intent(this, SubmitDebugLogActivity.class));
  }

  private void unlock() {
    passphraseLayout.setError(null);
    char[] passphrase = getEnteredPassphrase(passphraseInput);
    if (passphrase.length > 0) {
      screenLockConfirmed = false;
      clearRecoveryState();
      setInputEnabled(false);
      if (ScreenLockController.getLockScreenAtStart()) {
        BiometricDialogFragment.authenticate(
            this, new BiometricDialogFragment.Listener() {
              @Override
              public boolean onSuccess() {
                setInputEnabled(false);
                ScreenLockController.setLockScreenAtStart(false);
                handlePassphrase(passphrase);
                return true;
              }

              @Override
              public boolean onCancel(boolean fromUser) {
                setInputEnabled(true);
                return fromUser;
              }

              @Override
              public boolean onError(@NonNull CharSequence errString) {
                setInputEnabled(true);
                Toast.makeText(PassphrasePromptActivity.this, errString, Toast.LENGTH_LONG).show();
                return true;
              }

              @Override
              public boolean onNotEnrolled(@NonNull CharSequence errString) {
                Toast.makeText(PassphrasePromptActivity.this, errString, Toast.LENGTH_LONG).show();
                PlainTextKeyValueStore.setBiometricScreenLockEnabled(false);
                ScreenLockController.enableAutoLock(false);
                handlePassphrase(passphrase);
                return true;
              }
            }
        );
      } else {
        handlePassphrase(passphrase);
      }
    } else {
      enableInputAndShowKeyboard();
    }
  }

  private void onOkClicked(View view) {
    unlock();
  }

  private boolean onEditorActionTriggered(View view, int actionId, KeyEvent event) {
    if (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER) {
      unlock();
      return true;
    }
    return false;
  }

  private void handlePassphrase(char[] passphrase) {
    if (activeUnlockTask != null) {
      activeUnlockTask.cancelAttempt();
    }
    SetMasterSecretTask task = new SetMasterSecretTask(passphrase);
    activeUnlockTask = task;
    task.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
  }

  private char[] getEnteredPassphrase(final EditText editText) {
    int len = editText.length();

    char[] passphrase = new char[len];
    if (editText.getText() != null) {
      editText.getText().getChars(0, len, passphrase, 0);
    }
    return passphrase;
  }

  private void initializeResources() {
    passphraseAuthContainer                = findViewById(R.id.password_auth_container);
    headerText                             = findViewById(R.id.header_text);
    passphraseLayout                       = findViewById(R.id.passphrase_layout);
    passphraseInput                        = findViewById(R.id.passphrase_input);
    okButton                               = findViewById(R.id.ok_button);
    successView                            = findViewById(R.id.success);
    passphraseRecoveryContainer            = findViewById(R.id.passphrase_recovery_container);
    passphraseRecoveryMessage              = findViewById(R.id.passphrase_recovery_message);
    passphraseRecoveryRetryButton          = findViewById(R.id.passphrase_recovery_retry_button);
    passphraseRecoveryDebugLogButton       = findViewById(R.id.passphrase_recovery_debug_log_button);
    passphraseRecoveryContactSupportButton = findViewById(R.id.passphrase_recovery_contact_support_button);

    SpannableString hint = new SpannableString(getString(R.string.PassphrasePromptActivity_enter_passphrase));
    hint.setSpan(new RelativeSizeSpan(0.9f), 0, hint.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
    hint.setSpan(new TypefaceSpan("sans-serif-light"), 0, hint.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

    passphraseInput.setHint(hint);
    passphraseInput.setOnEditorActionListener(this::onEditorActionTriggered);
    passphraseInput.addTextChangedListener(new AfterTextChanged(editable -> passphraseLayout.setError(null)));

    okButton.setOnClickListener(this::onOkClicked);
    passphraseRecoveryRetryButton.setOnClickListener(v -> handleRecoveryRetry());
    passphraseRecoveryDebugLogButton.setOnClickListener(v -> handleLogSubmit());
    passphraseRecoveryContactSupportButton.setOnClickListener(v -> sendEmailToSupport());

    initializePromptActionBarClearance();
  }

  /**
   * BaseActivity draws edge-to-edge, which lets this content view sit underneath the action bar.
   * Keep the form below the action bar while preserving its original XML margin. The offset is
   * calculated from laid-out screen coordinates, so it adds only the overlap and repeated
   * lifecycle/configuration callbacks do not accumulate the margin.
   */
  private void initializePromptActionBarClearance() {
    promptActionBarContainer = findViewById(androidx.appcompat.R.id.action_bar_container);
    ViewGroup.LayoutParams layoutParams = passphraseAuthContainer.getLayoutParams();
    if (promptActionBarContainer == null || !(layoutParams instanceof ViewGroup.MarginLayoutParams)) {
      promptActionBarContainer = null;
    } else {
      promptContentBaseTopMargin = ((ViewGroup.MarginLayoutParams) layoutParams).topMargin;
    }
  }

  private void schedulePromptActionBarClearance() {
    if (promptActionBarContainer == null || !(passphraseAuthContainer.getParent() instanceof View)) {
      return;
    }

    View contentFrame = (View) passphraseAuthContainer.getParent();
    ViewTreeObserver observer = passphraseAuthContainer.getViewTreeObserver();
    if (!observer.isAlive()) {
      return;
    }

    observer.addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
      @Override
      public boolean onPreDraw() {
        if (observer.isAlive()) {
          observer.removeOnPreDrawListener(this);
        }

        int[] actionBarLocation = new int[2];
        int[] contentFrameLocation = new int[2];
        promptActionBarContainer.getLocationOnScreen(actionBarLocation);
        contentFrame.getLocationOnScreen(contentFrameLocation);

        int actionBarBottom = actionBarLocation[1] + promptActionBarContainer.getHeight();
        int contentTop = contentFrameLocation[1] + contentFrame.getPaddingTop();
        int actionBarOverlap = Math.max(0, actionBarBottom - contentTop);
        int requiredTopMargin = promptContentBaseTopMargin + actionBarOverlap;

        ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) passphraseAuthContainer.getLayoutParams();
        if (params.topMargin != requiredTopMargin) {
          params.topMargin = requiredTopMargin;
          passphraseAuthContainer.setLayoutParams(params);
          return false;
        }

        return true;
      }
    });
  }

  private void sendEmailToSupport() {
    String body = SupportEmailUtil.generateSupportEmailBody(this,
                                                            R.string.PassphrasePromptActivity_signal_android_lock_screen,
                                                            null,
                                                            null);
    CommunicationActions.openEmail(this,
                                   SupportEmailUtil.getSupportEmailAddress(this),
                                   getString(R.string.PassphrasePromptActivity_signal_android_lock_screen),
                                   body);
  }

  private void setInputEnabled(boolean enabled) {
    if (enabled) {
      okButton.setButtonClickable(true);
      okButton.cancelSpinning();
      passphraseInput.selectAll();
      passphraseInput.requestFocus();
    } else {
      okButton.setButtonClickable(false);
      okButton.setSpinning();
      passphraseInput.clearFocus();
    }
    passphraseLayout.setEnabled(enabled);
    passphraseLayout.setEndIconMode(enabled ? END_ICON_PASSWORD_TOGGLE : END_ICON_NONE);
    headerText.setEnabled(enabled);
    passphraseRecoveryRetryButton.setEnabled(enabled);
    passphraseRecoveryDebugLogButton.setEnabled(enabled);
    passphraseRecoveryContactSupportButton.setEnabled(enabled);
  }

  private void showProgress(float x) {
    double y = 1 + Math.pow(1 - x, 1.5) * -1;
    int progress = (int) (y * 100);
    okButton.setProgress(progress);
  }

  private void enableInputAndShowKeyboard() {
    setInputEnabled(true);

    if (passphraseInput.requestFocus()) {
      InputMethodManager imm = ServiceUtil.getInputMethodManager(this);
      imm.showSoftInput(passphraseInput, InputMethodManager.SHOW_IMPLICIT);
    }
  }

  private void clearRecoveryState() {
    passphraseRecoveryMessage.setText("");
    passphraseRecoveryContainer.setVisibility(View.GONE);
  }

  private void handleRecoveryRetry() {
    clearRecoveryState();
    passphraseLayout.setError(null);
    passphraseInput.setText("");
    enableInputAndShowKeyboard();
  }

  private void showRecoveryFailure(@NonNull String message) {
    showProgress(0f);
    setInputEnabled(true);
    passphraseLayout.setError(null);
    passphraseRecoveryContainer.setVisibility(View.VISIBLE);
    passphraseRecoveryMessage.setText(message);
    if (passphraseInput.getWindowToken() != null) {
      InputMethodManager imm = ServiceUtil.getInputMethodManager(this);
      imm.hideSoftInputFromWindow(passphraseInput.getWindowToken(), 0);
    }
    passphraseInput.clearFocus();
    passphraseRecoveryRetryButton.requestFocus();
  }

  private void showInvalidPassphraseAndEnableInput() {
    clearRecoveryState();
    // Editing the field removes the error, so clear it before showing the error.
    passphraseInput.setText("");
    enableInputAndShowKeyboard();
    passphraseLayout.setError(getString(R.string.PassphrasePromptActivity_invalid_passphrase_exclamation));
  }

  private void onSuccessfulPassphrase(SetMasterSecretTask task, MasterSecret masterSecret) {
    clearRecoveryState();
    task.setPendingMasterSecret(masterSecret);
    int shortAnimationDuration = getResources().getInteger(android.R.integer.config_shortAnimTime);

    successView.setAlpha(0f);
    successView.setVisibility(View.VISIBLE);
    successView.animate().alpha(1f).setDuration(shortAnimationDuration).setListener(null);

    okButton.animate().alpha(0f).setDuration(shortAnimationDuration).setListener(new AnimatorListenerAdapter() {
      @Override
      public void onAnimationEnd(Animator animation) {
        ThreadUtil.postToMain(() -> {
          if (!task.canPublishResult()) {
            task.destroyPendingMasterSecret();
            if (activeUnlockTask == task) {
              activeUnlockTask = null;
            }
            return;
          }
          task.clearPendingMasterSecret();
          activeUnlockTask = null;
          setMasterSecret(masterSecret);
          launchRoutedActivity();
        });
      }
    });

    setExcludeFromRecents(false);
  }

  @SuppressLint("StaticFieldLeak")
  private class SetMasterSecretTask extends AsyncTask<Void, Float, MasterSecret> {

    private final char[] passphrase;
    private final PassphraseAttempt attempt = new PassphraseAttempt();

    private CountDownTimer progressTimer;
    private Exception failure;
    private MasterSecret pendingMasterSecret;

    SetMasterSecretTask(char[] passphrase) {
      this.passphrase = passphrase;
    }

    @Override
    protected void onPreExecute() {
      initializeProgressTimer();
    }

    @Override
    protected MasterSecret doInBackground(Void... voids) {
      progressTimer.start();

      MasterSecret masterSecret = null;
      try {
        masterSecret = MasterSecretUtil.getMasterSecret(getApplicationContext(), passphrase, attempt);
      } catch (InvalidPassphraseException | UnrecoverableKeyException | DeviceLockedException |
               PassphrasePersistenceUncertainException | PassphraseStorageException e) {
        failure = e;
        Log.d(TAG, e);
      } catch (CancellationException e) {
        failure = e;
      } finally {
        Arrays.fill(passphrase, (char) 0);
        progressTimer.cancel();
      }

      return masterSecret;
    }

    @Override
    protected void onProgressUpdate(Float... values) {
      if (canPublishResult()) {
        showProgress(values[0]);
      }
    }

    @Override
    protected void onPostExecute(MasterSecret masterSecret) {
      if (!canPublishResult()) {
        if (masterSecret != null) {
          masterSecret.destroy();
        }
        if (activeUnlockTask == this) {
          activeUnlockTask = null;
        }
        return;
      }

      if (masterSecret != null) {
        onSuccessfulPassphrase(this, masterSecret);
      } else {
        activeUnlockTask = null;
        if (!(failure instanceof CancellationException)) {
          if (failure != null) {
            showPassphraseFailure(failure);
          } else {
            showProgress(0f);
            showInvalidPassphraseAndEnableInput();
          }
        }
      }
    }

    private boolean canPublishResult() {
      return activeUnlockTask == this && !attempt.isCancelled() && !isFinishing() && !isDestroyed();
    }

    private void cancelAttempt() {
      attempt.cancel();
    }

    private void setPendingMasterSecret(MasterSecret masterSecret) {
      pendingMasterSecret = masterSecret;
    }

    private void clearPendingMasterSecret() {
      pendingMasterSecret = null;
    }

    private void destroyPendingMasterSecret() {
      if (pendingMasterSecret != null) {
        pendingMasterSecret.destroy();
        pendingMasterSecret = null;
      }
    }

    private void initializeProgressTimer() {
      long countdown = MasterSecretUtil.getKdfElapsedTimeMillis(getApplicationContext()) + 250;

      progressTimer = new CountDownTimer(countdown, 100) {
        @Override
        public void onTick(long millisUntilFinished) {
          publishProgress(1 - (millisUntilFinished / (float) countdown));
        }

        @Override
        public void onFinish() {
          publishProgress(1f);
        }
      };
    }
  }

  private void showDeviceLockedAndEnableInput() {
    clearRecoveryState();
    passphraseInput.setText("");
    enableInputAndShowKeyboard();
    passphraseLayout.setError(getString(DeviceLockedException.getUserMessage(this)));
  }

  private void showKeyUnavailableAndEnableInput() {
    showRecoveryFailure(getString(R.string.PassphrasePromptActivity_key_unavailable));
  }

  /**
   * Keystore can stay locked after the lock screen is gone. Android unlocks it whenever the screen
   * lock PIN, pattern, or password is verified, so asking for it here repairs that. A fingerprint
   * would not, so it is not offered.
   */
  private boolean canUnlockKeystoreWithScreenLock() {
    return Build.VERSION.SDK_INT >= 35 &&
           !screenLockConfirmed &&
           !ServiceUtil.getKeyguardManager(this).isDeviceLocked() &&
           BiometricManager.from(this).canAuthenticate(BiometricManager.Authenticators.DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS;
  }

  private void confirmScreenLockAndRetry() {
    Log.i(TAG, "Keystore is locked while the device is unlocked. Asking for the screen lock.");

    BiometricPrompt.PromptInfo promptInfo = new BiometricPrompt.PromptInfo.Builder()
        .setTitle(getString(R.string.PassphrasePromptActivity_confirm_screen_lock))
        .setSubtitle(getString(R.string.PassphrasePromptActivity_confirm_screen_lock_explanation))
        .setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        .build();

    new BiometricPrompt(this, new BiometricPrompt.AuthenticationCallback() {
      @Override
      public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
        if (isFinishing() || isDestroyed()) {
          return;
        }
        // Ask only once per attempt, so a Keystore that stays locked cannot cause a loop.
        screenLockConfirmed = true;
        char[] passphrase = getEnteredPassphrase(passphraseInput);
        if (passphrase.length > 0) {
          setInputEnabled(false);
          handlePassphrase(passphrase);
        } else {
          enableInputAndShowKeyboard();
        }
      }

      @Override
      public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
        Log.w(TAG, "Screen lock was not confirmed: " + errorCode);
        if (!isFinishing() && !isDestroyed()) {
          showDeviceLockedAndEnableInput();
        }
      }
    }).authenticate(promptInfo);
  }

  void showPassphraseFailure(Exception failure) {
    if (failure instanceof DeviceLockedException && canUnlockKeystoreWithScreenLock()) {
      confirmScreenLockAndRetry();
    } else if (failure instanceof DeviceLockedException) {
      showDeviceLockedAndEnableInput();
    } else if (failure instanceof UnrecoverableKeyException) {
      showKeyUnavailableAndEnableInput();
    } else if (failure instanceof PassphrasePersistenceUncertainException) {
      showPersistenceUncertainAndEnableInput();
    } else if (failure instanceof PassphraseStorageException) {
      showPersistenceFailedAndEnableInput();
    } else {
      showProgress(0f);
      showInvalidPassphraseAndEnableInput();
    }
  }

  private void showPersistenceUncertainAndEnableInput() {
    showRecoveryFailure(getString(R.string.PassphrasePromptActivity_persistence_uncertain));
  }

  private void showPersistenceFailedAndEnableInput() {
    showRecoveryFailure(getString(R.string.PassphrasePromptActivity_persistence_failed));
  }
}
