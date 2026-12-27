package org.thoughtcrime.securesms.logsubmit;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.webkit.WebView;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.appcompat.app.AlertDialog;
import androidx.core.app.ActivityCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.lifecycle.ViewModelProvider;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.signal.core.ui.util.ThemeUtil;
import org.signal.core.util.ServiceUtil;
import org.signal.core.util.ThreadUtil;
import org.signal.core.util.concurrent.SignalExecutors;
import org.signal.debuglogsviewer.DebugLogsViewer;
import org.thoughtcrime.securesms.BaseActivity;
import org.thoughtcrime.securesms.R;
import org.thoughtcrime.securesms.components.ConversationSearchBottomBar;
import org.thoughtcrime.securesms.components.ProgressCard;
import org.thoughtcrime.securesms.components.SearchView;
import org.thoughtcrime.securesms.flags.CollieFlags;
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadReceipt;
import org.thoughtcrime.securesms.logsubmit.howl.HowlUploadUi;
import org.thoughtcrime.securesms.service.KeyCachingService;
import org.thoughtcrime.securesms.util.DynamicTheme;
import org.thoughtcrime.securesms.util.FileProviderUtil;

import java.util.ArrayList;
import java.util.List;

import io.reactivex.rxjava3.disposables.CompositeDisposable;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.schedulers.Schedulers;

@SuppressLint("BaseActivitySubclass")
public class SubmitDebugLogActivity extends BaseActivity {

  private static final int    CODE_SAVE                = 24601;
  private static final long   COPY_FEEDBACK_DURATION_MS = 2_500L;
  private static final String STATE_PENDING_FILENAME   = "state.pending_save_filename";

  public static final String ARG_VIEW_ONLY = "args.view_only";

  private WebView                 logWebView;
  private SubmitDebugLogViewModel viewModel;

  private View                        infoBanner;
  private View                        infoDivider;
  private MaterialButton              supportLinkButton;
  private MaterialButton              howlUploadButton;
  private View                        errorBanner;
  private TextView                    errorText;
  private MaterialButton              errorDismissButton;
  private View                        savedCard;
  private TextView                    savedSubtitle;
  private MaterialButton              savedShareButton;
  private MaterialButton              savedOpenButton;
  private MaterialButton              savedCopyButton;
  private MaterialButton              savedSupportLinkButton;
  private View                        howlReceiptCard;
  private TextView                    howlReceiptId;
  private TextView                    howlReceiptSubtitle;
  private MaterialButton              howlCopyIdButton;
  private MaterialButton              howlCopyDetailsButton;
  private View                        actionBar;
  private MaterialButton              saveButton;
  private MaterialButton              shareButton;
  private ConversationSearchBottomBar searchNav;
  private View                        scrollToBottomButton;
  private View                        scrollToTopButton;
  private ProgressCard                progressCard;

  private MenuItem searchMenuItem;
  private MenuItem supportMenuItem;
  private MenuItem uploadHowlMenuItem;

  private ImageButton filterButton;
  private ImageButton caseSensitiveButton;
  private TextView    searchPosition;
  private ImageButton searchUpButton;
  private ImageButton searchDownButton;

  private TextView uncaughtButton;
  private TextView verboseButton;
  private TextView debugButton;
  private TextView infoButton;
  private TextView warningButton;
  private TextView errorButton;

  private boolean isCaseSensitive;
  private boolean isFiltered;
  private boolean isUncaught;
  private boolean isVerbose;
  private boolean isDebug;
  private boolean isInfo;
  private boolean isWarning;
  private boolean isError;
  private boolean isViewOnly;

  private @Nullable AlertDialog activeHowlDialog;
  private @Nullable String      pendingSaveFileName;
  private @Nullable Runnable copyResetRunnable;
  private @Nullable Runnable howlCopyIdResetRunnable;
  private @Nullable Runnable howlCopyDetailsResetRunnable;
  private boolean            attemptedFreshShareFallback;

  private final Handler             mainHandler  = new Handler(Looper.getMainLooper());
  private final DynamicTheme        dynamicTheme = new DynamicTheme();
  private final CompositeDisposable disposables  = new CompositeDisposable();

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    dynamicTheme.onCreate(this);
    super.onCreate(savedInstanceState);
    setContentView(R.layout.submit_debug_log_activity);
    getSupportActionBar().setDisplayHomeAsUpEnabled(true);
    getSupportActionBar().setTitle(org.signal.appsettings.R.string.HelpSettingsFragment__debug_log);

    if (savedInstanceState != null) {
      pendingSaveFileName = savedInstanceState.getString(STATE_PENDING_FILENAME);
    }

    SignalExecutors.BOUNDED.execute(() -> CollieDebugLogSupport.pruneStaleShareFiles(getApplicationContext()));

    // Insets are re-dispatched by appcompat's ActionBarOverlayLayout with the action bar height folded into the top inset.
    ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content), (v, insets) -> {
      Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
      v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
      return WindowInsetsCompat.CONSUMED;
    });

    this.viewModel = new ViewModelProvider(this, new SubmitDebugLogViewModel.Factory()).get(SubmitDebugLogViewModel.class);
    getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
      @Override
      public void handleOnBackPressed() {
        final Intent nextIntent = getIntent().getParcelableExtra("next_intent");
        if (nextIntent != null) {
          startActivity(nextIntent);
        }
        finish();
      }
    });

    initView();
    initViewModel();
  }

  @Override
  protected void onSaveInstanceState(@NonNull Bundle outState) {
    super.onSaveInstanceState(outState);
    if (pendingSaveFileName != null) {
      outState.putString(STATE_PENDING_FILENAME, pendingSaveFileName);
    }
  }

  @Override
  protected void onResume() {
    super.onResume();
    dynamicTheme.onResume(this);
  }

  @Override
  public boolean useScreenLock() {
    return false;
  }

  @Override
  public boolean onCreateOptionsMenu(Menu menu) {
    getMenuInflater().inflate(R.menu.submit_debug_log_normal, menu);

    this.searchMenuItem     = menu.findItem(R.id.menu_search);
    this.supportMenuItem    = menu.findItem(R.id.menu_open_support);
    this.uploadHowlMenuItem = menu.findItem(R.id.menu_upload_howl);

    this.searchNav           = findViewById(R.id.debug_log_search_nav);
    this.filterButton        = findViewById(R.id.debug_log_filter);
    this.caseSensitiveButton = findViewById(R.id.case_sensitive_button);
    this.searchPosition      = findViewById(R.id.debug_log_search_position);
    this.searchUpButton      = findViewById(R.id.debug_log_search_up);
    this.searchDownButton    = findViewById(R.id.debug_log_search_down);

    this.uncaughtButton = findViewById(R.id.debug_log_signalUncaughtException);
    this.verboseButton  = findViewById(R.id.debug_log_verbose);
    this.debugButton    = findViewById(R.id.debug_log_debug);
    this.infoButton     = findViewById(R.id.debug_log_info);
    this.warningButton  = findViewById(R.id.debug_log_warning);
    this.errorButton    = findViewById(R.id.debug_log_error);

    searchUpButton.setOnClickListener(v -> {
      DebugLogsViewer.onSearchUp(logWebView);
      DebugLogsViewer.getSearchPosition(logWebView, position -> searchPosition.setText(position));
    });

    searchDownButton.setOnClickListener(v -> {
      DebugLogsViewer.onSearchDown(logWebView);
      DebugLogsViewer.getSearchPosition(logWebView, position -> searchPosition.setText(position));
    });

    caseSensitiveButton.setOnClickListener(v -> {
      DebugLogsViewer.onToggleCaseSensitive(logWebView);
      DebugLogsViewer.getSearchPosition(logWebView, position -> searchPosition.setText(position));
      isCaseSensitive = !isCaseSensitive;

      int backgroundColor = isCaseSensitive ? R.drawable.circle_tint_darker : R.drawable.circle_touch_highlight_background;
      caseSensitiveButton.setBackground(getResources().getDrawable(backgroundColor));
    });

    filterButton.setOnClickListener(v -> {
      isFiltered = !isFiltered;
      if (isFiltered) {
        DebugLogsViewer.onFilter(logWebView);
        searchPosition.setVisibility(View.GONE);
        searchUpButton.setVisibility(View.GONE);
        searchDownButton.setVisibility(View.GONE);
        filterButton.setBackground(getResources().getDrawable(R.drawable.circle_tint_darker));
      } else {
        DebugLogsViewer.onFilterClose(logWebView);
        searchPosition.setVisibility(View.VISIBLE);
        searchUpButton.setVisibility(View.VISIBLE);
        searchDownButton.setVisibility(View.VISIBLE);
        DebugLogsViewer.getSearchPosition(logWebView, position -> searchPosition.setText(position));
        DebugLogsViewer.scrollToTop(logWebView);
        filterButton.setBackground(getResources().getDrawable(R.drawable.circle_touch_highlight_background));
      }
    });

    SearchView searchView = (SearchView) searchMenuItem.getActionView();
    SearchView.OnQueryTextListener queryListener = new SearchView.OnQueryTextListener() {
      @Override
      public boolean onQueryTextSubmit(String query) {
        return true;
      }

      @Override
      public boolean onQueryTextChange(String query) {
        DebugLogsViewer.onSearchInput(logWebView, query);
        if (isFiltered) {
          DebugLogsViewer.onFilter(logWebView);
        } else {
          DebugLogsViewer.onSearch(logWebView);
          DebugLogsViewer.getSearchPosition(logWebView, position -> searchPosition.setText(position));
        }
        return true;
      }
    };

    searchMenuItem.setOnActionExpandListener(new MenuItem.OnActionExpandListener() {
      @Override
      public boolean onMenuItemActionExpand(MenuItem item) {
        searchNav.setVisibility(View.VISIBLE);
        actionBar.setVisibility(View.GONE);
        searchView.setOnQueryTextListener(queryListener);
        return true;
      }

      @Override
      public boolean onMenuItemActionCollapse(MenuItem item) {
        onFilterLevelClose();
        searchNav.setVisibility(View.GONE);
        actionBar.setVisibility(View.VISIBLE);
        DebugLogsViewer.onSearchClose(logWebView);
        DebugLogsViewer.onFilterClose(logWebView);
        DebugLogsViewer.getSearchPosition(logWebView, position -> searchPosition.setText(position));
        searchView.setOnQueryTextListener(null);
        return true;
      }
    });

    verboseButton.setOnClickListener(v -> {
      isVerbose = !isVerbose;
      onFilterLevel(v, isVerbose);
    });

    debugButton.setOnClickListener(v -> {
      isDebug = !isDebug;
      onFilterLevel(v, isDebug);
    });

    infoButton.setOnClickListener(v -> {
      isInfo = !isInfo;
      onFilterLevel(v, isInfo);
    });

    warningButton.setOnClickListener(v -> {
      isWarning = !isWarning;
      onFilterLevel(v, isWarning);
    });

    errorButton.setOnClickListener(v -> {
      isError = !isError;
      onFilterLevel(v, isError);
    });

    uncaughtButton.setOnClickListener(v -> {
      isUncaught = !isUncaught;
      onFilterLevel(v, isUncaught);
    });

    if (viewModel.getMode().getValue() != null) {
      presentMode(viewModel.getMode().getValue());
    }

    return true;
  }

  private void onFilterLevel(View view, boolean isChecked) {
    view.setBackgroundTintList(ColorStateList.valueOf(ThemeUtil.getThemedColor(this, (isChecked) ? R.color.transparent_black_25 : R.attr.signal_background_secondary)));

    List<String> selectedLevels = new ArrayList<>();

    if (isVerbose) selectedLevels.add("\" V \"");
    if (isDebug) selectedLevels.add("\" D \"");
    if (isInfo) selectedLevels.add("\" I \"");
    if (isWarning) selectedLevels.add("\" W \"");
    if (isError) selectedLevels.add("\" E \"");
    if (isUncaught) selectedLevels.add("\" SignalUncaughtException:\"");

    DebugLogsViewer.onFilterLevel(logWebView, "[" + String.join(",", selectedLevels) + "]");
    DebugLogsViewer.getSearchPosition(logWebView, position -> searchPosition.setText(position));
  }

  private void onFilterLevelClose() {
    isVerbose  = false;
    isDebug    = false;
    isInfo     = false;
    isWarning  = false;
    isError    = false;
    isUncaught = false;

    int backgroundColor = ThemeUtil.getThemedColor(this, R.attr.signal_text_secondary);

    verboseButton.setBackgroundTintList(ColorStateList.valueOf(backgroundColor));
    debugButton.setBackgroundTintList(ColorStateList.valueOf(backgroundColor));
    infoButton.setBackgroundTintList(ColorStateList.valueOf(backgroundColor));
    warningButton.setBackgroundTintList(ColorStateList.valueOf(backgroundColor));
    errorButton.setBackgroundTintList(ColorStateList.valueOf(backgroundColor));
    uncaughtButton.setBackgroundTintList(ColorStateList.valueOf(backgroundColor));

    DebugLogsViewer.onFilterLevel(logWebView, "[]");
  }

  @Override
  public boolean onOptionsItemSelected(MenuItem item) {
    super.onOptionsItemSelected(item);

    if (item.getItemId() == android.R.id.home) {
      getOnBackPressedDispatcher().onBackPressed();
      return true;
    } else if (item.getItemId() == R.id.menu_open_support) {
      onOpenSupportClicked();
      return true;
    } else if (item.getItemId() == R.id.menu_upload_howl) {
      onHowlUploadClicked();
      return true;
    }

    return false;
  }

  private void onSaveClicked() {
    viewModel.clearError();
    pendingSaveFileName = CollieDebugLogSupport.createDefaultLogFilename();

    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
    intent.addCategory(Intent.CATEGORY_OPENABLE);
    intent.setType("text/plain");
    intent.putExtra(Intent.EXTRA_TITLE, pendingSaveFileName);

    try {
      startActivityForResult(intent, CODE_SAVE);
    } catch (ActivityNotFoundException e) {
      viewModel.onInlineError(R.string.CollieDebugLog__error_save);
    }
  }

  private void onOpenSupportClicked() {
    viewModel.clearError();
    if (!CollieDebugLogSupport.openCollieSupport(this)) {
      viewModel.onInlineError(R.string.CollieDebugLog__error_no_browser);
    }
  }

  private void onHowlUploadClicked() {
    if (!isHowlUploadAvailable() || isFinishing() || isDestroyed()) {
      return;
    }
    if (activeHowlDialog != null && activeHowlDialog.isShowing()) {
      return;
    }
    viewModel.clearError();
    AlertDialog dialog = HowlUploadUi.showUploadDialog(this, viewModel.getLastHowlConfig(), config -> {
      viewModel.onHowlUploadRequested(config);
      return kotlin.Unit.INSTANCE;
    });
    if (dialog != null) {
      activeHowlDialog = dialog;
      dialog.setOnDismissListener(d -> {
        if (activeHowlDialog == dialog) {
          activeHowlDialog = null;
        }
      });
    }
  }

  private boolean isHowlUploadAvailable() {
    return CollieFlags.INSTANCE.getHowlEncryptedDebugLogs() && !isViewOnly && !KeyCachingService.isLocked();
  }

  private void onShareSavedLog(@NonNull SavedDebugLog savedLog) {
    viewModel.clearError();
    try {
      startActivity(CollieDebugLogSupport.createShareLogIntent(this, savedLog.uri, savedLog.displayName));
      attemptedFreshShareFallback = false;
    } catch (ActivityNotFoundException e) {
      attemptedFreshShareFallback = false;
      viewModel.onInlineError(R.string.CollieDebugLog__error_share);
    } catch (SecurityException | IllegalArgumentException e) {
      if (!attemptedFreshShareFallback && !FileProviderUtil.isAuthority(savedLog.uri)) {
        attemptedFreshShareFallback = true;
        viewModel.onShareFreshExportClicked();
      } else {
        attemptedFreshShareFallback = false;
        viewModel.onInlineError(R.string.CollieDebugLog__error_share);
      }
    }
  }

  private void onOpenSavedLog(@NonNull SavedDebugLog savedLog) {
    viewModel.clearError();
    try {
      startActivity(CollieDebugLogSupport.createOpenLogIntent(savedLog.uri));
    } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException e) {
      viewModel.onInlineError(R.string.CollieDebugLog__error_no_text_viewer);
    }
  }

  private void onCopySavedName(@NonNull SavedDebugLog savedLog) {
    viewModel.clearError();
    ClipData clipData = ClipData.newPlainText(
        getString(R.string.CollieDebugLog__clipboard_label),
        savedLog.locationLabel
    );
    ServiceUtil.getClipboardManager(this).setPrimaryClip(clipData);

    cancelCopyResetRunnable();
    savedCopyButton.setText(R.string.CollieDebugLog__copied);
    savedCopyButton.setIconResource(org.signal.core.ui.R.drawable.symbol_check_24);

    copyResetRunnable = () -> {
      savedCopyButton.setText(R.string.CollieDebugLog__copy_name);
      savedCopyButton.setIconResource(org.signal.core.ui.R.drawable.symbol_copy_android_24);
      copyResetRunnable = null;
    };
    mainHandler.postDelayed(copyResetRunnable, COPY_FEEDBACK_DURATION_MS);
  }

  private void cancelCopyResetRunnable() {
    if (copyResetRunnable != null) {
      mainHandler.removeCallbacks(copyResetRunnable);
      copyResetRunnable = null;
    }
    if (howlCopyIdResetRunnable != null) {
      mainHandler.removeCallbacks(howlCopyIdResetRunnable);
      howlCopyIdResetRunnable = null;
    }
    if (howlCopyDetailsResetRunnable != null) {
      mainHandler.removeCallbacks(howlCopyDetailsResetRunnable);
      howlCopyDetailsResetRunnable = null;
    }
  }

  private void onCopyHowlReceiptId(@NonNull HowlUploadReceipt receipt) {
    viewModel.clearError();
    ClipData clipData = ClipData.newPlainText(
        getString(R.string.CollieHowlDebugLog__clipboard_id_label),
        receipt.id
    );
    ServiceUtil.getClipboardManager(this).setPrimaryClip(clipData);

    if (howlCopyIdResetRunnable != null) {
      mainHandler.removeCallbacks(howlCopyIdResetRunnable);
    }
    howlCopyIdButton.setText(R.string.CollieDebugLog__copied);
    howlCopyIdButton.setIconResource(org.signal.core.ui.R.drawable.symbol_check_24);

    howlCopyIdResetRunnable = () -> {
      howlCopyIdButton.setText(R.string.CollieHowlDebugLog__copy_id);
      howlCopyIdButton.setIconResource(org.signal.core.ui.R.drawable.symbol_copy_android_24);
      howlCopyIdResetRunnable = null;
    };
    mainHandler.postDelayed(howlCopyIdResetRunnable, COPY_FEEDBACK_DURATION_MS);
  }

  private void onCopyHowlReceiptDetails(@NonNull HowlUploadReceipt receipt) {
    viewModel.clearError();
    ClipData clipData = ClipData.newPlainText(
        getString(R.string.CollieHowlDebugLog__clipboard_details_label),
        HowlUploadUi.formatReceiptForClipboard(receipt)
    );
    ServiceUtil.getClipboardManager(this).setPrimaryClip(clipData);

    if (howlCopyDetailsResetRunnable != null) {
      mainHandler.removeCallbacks(howlCopyDetailsResetRunnable);
    }
    howlCopyDetailsButton.setText(R.string.CollieDebugLog__copied);
    howlCopyDetailsButton.setIconResource(org.signal.core.ui.R.drawable.symbol_check_24);

    howlCopyDetailsResetRunnable = () -> {
      howlCopyDetailsButton.setText(R.string.CollieHowlDebugLog__copy_receipt);
      howlCopyDetailsButton.setIconResource(org.signal.core.ui.R.drawable.symbol_copy_android_24);
      howlCopyDetailsResetRunnable = null;
    };
    mainHandler.postDelayed(howlCopyDetailsResetRunnable, COPY_FEEDBACK_DURATION_MS);
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
    super.onActivityResult(requestCode, resultCode, data);

    if (requestCode == CODE_SAVE && resultCode == Activity.RESULT_OK) {
      Uri    uri          = data != null ? data.getData() : null;
      String fallbackName = pendingSaveFileName != null ? pendingSaveFileName : CollieDebugLogSupport.createDefaultLogFilename();
      viewModel.onDiskSaveLocationReady(uri, fallbackName);
    }
  }

  @VisibleForTesting
  void onDiskSaveLocationReady(@Nullable Uri uri) {
    viewModel.onDiskSaveLocationReady(uri);
  }

  private void initView() {
    this.logWebView             = findViewById(R.id.debug_log_lines);
    this.infoBanner             = findViewById(R.id.debug_log_info_banner);
    this.infoDivider            = findViewById(R.id.debug_log_info_divider);
    this.supportLinkButton      = findViewById(R.id.debug_log_support_link);
    this.howlUploadButton       = findViewById(R.id.debug_log_howl_upload_button);
    this.errorBanner            = findViewById(R.id.debug_log_error_banner);
    this.errorText              = findViewById(R.id.debug_log_error_text);
    this.errorDismissButton     = findViewById(R.id.debug_log_error_dismiss);
    this.savedCard              = findViewById(R.id.debug_log_saved_card);
    this.savedSubtitle          = findViewById(R.id.debug_log_saved_subtitle);
    this.savedShareButton       = findViewById(R.id.debug_log_saved_share_button);
    this.savedOpenButton        = findViewById(R.id.debug_log_saved_open_button);
    this.savedCopyButton        = findViewById(R.id.debug_log_saved_copy_button);
    this.savedSupportLinkButton = findViewById(R.id.debug_log_saved_support_link);
    this.howlReceiptCard        = findViewById(R.id.debug_log_howl_receipt_card);
    this.howlReceiptId          = findViewById(R.id.debug_log_howl_receipt_id);
    this.howlReceiptSubtitle    = findViewById(R.id.debug_log_howl_receipt_subtitle);
    this.howlCopyIdButton       = findViewById(R.id.debug_log_howl_copy_id_button);
    this.howlCopyDetailsButton  = findViewById(R.id.debug_log_howl_copy_details_button);
    this.actionBar              = findViewById(R.id.debug_log_action_bar);
    this.saveButton             = findViewById(R.id.debug_log_save_button);
    this.shareButton            = findViewById(R.id.debug_log_share_button);
    this.scrollToBottomButton   = findViewById(R.id.debug_log_scroll_to_bottom);
    this.scrollToTopButton      = findViewById(R.id.debug_log_scroll_to_top);
    this.progressCard           = findViewById(R.id.debug_log_progress_card);

    DebugLogsViewer.initWebView(logWebView, this, () -> {
      logWebView.animate().alpha(1f).setDuration(250).start();
      subscribeToLogLines();
    });

    isViewOnly = getIntent().getBooleanExtra(ARG_VIEW_ONLY, false);
    if (isViewOnly) {
      saveButton.setText(R.string.SubmitDebugLogActivity_close);
      saveButton.setIcon(null);
      saveButton.setOnClickListener(v -> ActivityCompat.finishAfterTransition(this));
      shareButton.setVisibility(View.GONE);
    } else {
      saveButton.setText(R.string.CollieDebugLog__save_button);
      saveButton.setOnClickListener(v -> onSaveClicked());
      shareButton.setVisibility(View.VISIBLE);
      shareButton.setOnClickListener(v -> {
        attemptedFreshShareFallback = false;
        viewModel.onShareClicked();
      });
    }

    supportLinkButton.setOnClickListener(v -> onOpenSupportClicked());
    savedSupportLinkButton.setOnClickListener(v -> onOpenSupportClicked());
    if (isHowlUploadAvailable()) {
      howlUploadButton.setVisibility(View.VISIBLE);
      howlUploadButton.setOnClickListener(v -> onHowlUploadClicked());
    } else {
      howlUploadButton.setVisibility(View.GONE);
    }
    errorDismissButton.setOnClickListener(v -> viewModel.clearError());

    scrollToTopButton.setOnClickListener(v -> DebugLogsViewer.scrollToTop(logWebView));
    scrollToBottomButton.setOnClickListener(v -> DebugLogsViewer.scrollToBottom(logWebView));

    this.progressCard.setVisibility(View.VISIBLE);
  }

  private void initViewModel() {
    viewModel.getMode().observe(this, this::presentMode);
    viewModel.getSavedLog().observe(this, this::presentSavedLog);
    viewModel.getHowlReceipt().observe(this, this::presentHowlReceipt);
    viewModel.getErrorMessageRes().observe(this, this::presentError);
    viewModel.getShareLogEvent().observe(this, this::onShareSavedLog);
    viewModel.getSlowPrefixWarning().observe(this, this::presentSlowPrefixWarning);
  }

  private void presentSlowPrefixWarning(@NonNull Long durationMillis) {
    int durationSeconds = (int) Math.round(durationMillis / 1000.0);
    new MaterialAlertDialogBuilder(this)
        .setTitle(R.string.SubmitDebugLogActivity_slow_log_title)
        .setMessage(getString(R.string.SubmitDebugLogActivity_slow_log_message, durationSeconds))
        .setPositiveButton(android.R.string.ok, null)
        .show();
  }

  private void subscribeToLogLines() {
    Disposable disposable = viewModel.getLogLinesObservable()
                                     .observeOn(Schedulers.io())
                                     .subscribe(this::appendLines, throwable -> {
                                       ThreadUtil.runOnMain(() -> {
                                         this.progressCard.setVisibility(View.GONE);
                                       });
                                     });
    disposables.add(disposable);
  }

  private void appendLines(@NonNull List<String> lines) {
    ThreadUtil.runOnMain(() -> {
      infoBanner.setVisibility(View.VISIBLE);
      infoDivider.setVisibility(View.VISIBLE);
      if (searchNav == null || searchNav.getVisibility() != View.VISIBLE) {
        actionBar.setVisibility(View.VISIBLE);
      }
    });

    StringBuilder lineBuilder = new StringBuilder();

    for (String line : lines) {
      lineBuilder.append(line).append("\n");
    }

    DebugLogsViewer.appendLines(logWebView, lineBuilder.toString());
  }

  private void presentMode(@NonNull SubmitDebugLogViewModel.Mode mode) {
    switch (mode) {
      case LOADING:
        if (searchNav != null) searchNav.setVisibility(View.GONE);
        if (supportMenuItem != null) supportMenuItem.setVisible(false);
        if (searchMenuItem != null) searchMenuItem.setVisible(false);
        if (uploadHowlMenuItem != null) uploadHowlMenuItem.setVisible(false);
        progressCard.setVisibility(View.VISIBLE);
        saveButton.setEnabled(false);
        shareButton.setEnabled(false);
        howlUploadButton.setEnabled(false);
        logWebView.setAlpha(0.25f);
        break;
      case NORMAL:
        boolean howlAvailable = isHowlUploadAvailable();
        if (supportMenuItem != null) supportMenuItem.setVisible(true);
        if (searchMenuItem != null) searchMenuItem.setVisible(true);
        if (uploadHowlMenuItem != null) uploadHowlMenuItem.setVisible(howlAvailable);
        progressCard.setVisibility(View.GONE);
        saveButton.setEnabled(true);
        shareButton.setEnabled(true);
        howlUploadButton.setVisibility(howlAvailable ? View.VISIBLE : View.GONE);
        howlUploadButton.setEnabled(howlAvailable);
        logWebView.setAlpha(1f);
        break;
      case EXPORTING:
        if (supportMenuItem != null) supportMenuItem.setVisible(false);
        if (searchMenuItem != null) searchMenuItem.setVisible(false);
        if (uploadHowlMenuItem != null) uploadHowlMenuItem.setVisible(false);
        progressCard.setVisibility(View.VISIBLE);
        saveButton.setEnabled(false);
        shareButton.setEnabled(false);
        howlUploadButton.setEnabled(false);
        logWebView.setAlpha(1f);
        break;
    }
  }

  private void presentSavedLog(@Nullable SavedDebugLog savedLog) {
    if (savedLog == null) {
      savedCard.setVisibility(View.GONE);
      supportLinkButton.setVisibility(View.VISIBLE);
      return;
    }

    String formattedSize = Formatter.formatShortFileSize(this, savedLog.sizeBytes);
    savedSubtitle.setText(getString(R.string.CollieDebugLog__saved_subtitle, savedLog.displayName, formattedSize));
    savedShareButton.setOnClickListener(v -> {
      attemptedFreshShareFallback = false;
      onShareSavedLog(savedLog);
    });
    savedOpenButton.setOnClickListener(v -> onOpenSavedLog(savedLog));
    savedCopyButton.setOnClickListener(v -> onCopySavedName(savedLog));
    supportLinkButton.setVisibility(View.GONE);
    savedCard.setVisibility(View.VISIBLE);
  }

  private void presentHowlReceipt(@Nullable HowlUploadReceipt receipt) {
    if (receipt == null || !CollieFlags.INSTANCE.getHowlEncryptedDebugLogs()) {
      howlReceiptCard.setVisibility(View.GONE);
      return;
    }

    String formattedExpiry = HowlUploadUi.formatExpiryLocal(receipt.expiresAtSeconds);
    String formattedSize   = Formatter.formatShortFileSize(this, receipt.ciphertextBytes);
    howlReceiptId.setText(receipt.id);
    howlReceiptSubtitle.setText(getString(R.string.CollieHowlDebugLog__receipt_subtitle, formattedExpiry, formattedSize));
    howlCopyIdButton.setOnClickListener(v -> onCopyHowlReceiptId(receipt));
    howlCopyDetailsButton.setOnClickListener(v -> onCopyHowlReceiptDetails(receipt));
    howlReceiptCard.setVisibility(View.VISIBLE);
  }

  private void presentError(@Nullable Integer errorRes) {
    if (errorRes == null) {
      errorBanner.setVisibility(View.GONE);
      return;
    }

    errorText.setText(errorRes);
    errorBanner.setVisibility(View.VISIBLE);
  }

  @Override
  protected void onDestroy() {
    if (activeHowlDialog != null) {
      activeHowlDialog.setOnDismissListener(null);
      if (activeHowlDialog.isShowing()) {
        activeHowlDialog.dismiss();
      }
      activeHowlDialog = null;
    }
    cancelCopyResetRunnable();
    disposables.dispose();
    super.onDestroy();
  }
}
