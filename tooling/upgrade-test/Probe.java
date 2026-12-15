package im.collie.upgradeprobe;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Runs inside the release app, through its own passphrase screens and database. "seed" sets a passphrase on a fresh
 * install and stores messages. "verify" unlocks the updated app and checks that everything is still there.
 *
 * Reflection keeps this independent of the app's source, because it runs against the published APK and the new one.
 */
public final class Probe extends Instrumentation {

  private static final String PASSPHRASE = "correct horse upgrade staple 47";
  private static final int    MESSAGES   = 200;
  private static final String E164       = "+15555550147";

  private Bundle args;

  @Override
  public void onCreate(Bundle arguments) {
    super.onCreate(arguments);
    args = arguments;
    start();
  }

  @Override
  public void onStart() {
    Bundle result = new Bundle();
    try {
      Context context = getTargetContext();
      context.startActivity(context.getPackageManager().getLaunchIntentForPackage(context.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));

      if ("seed".equals(args.getString("mode"))) {
        seed(result);
      } else {
        verify(result);
      }
      result.putString("result", "PASS");
      finish(Activity.RESULT_OK, result);
    } catch (Throwable t) {
      result.putString("result", "FAIL " + android.util.Log.getStackTraceString(t).replace('\n', '|'));
      finish(Activity.RESULT_CANCELED, result);
    }
  }

  private void seed(Bundle result) throws Exception {
    click(waitForView("yes_button"));
    type("new_passphrase_input", PASSPHRASE);
    type("repeat_passphrase_input", PASSPHRASE);
    click(waitFor("the OK button", () -> findView(android.R.id.button1)));
    Object db = waitForDatabase();

    Object recipients = database("recipients");
    Object id         = recipients.getClass().getMethod("getOrInsertFromE164", String.class).invoke(recipients, E164);
    long   recipient  = (long) id.getClass().getMethod("toLong").invoke(id);
    Object threads    = database("threads");
    long   thread     = (long) threads.getClass().getMethod("getOrCreateThreadIdFor", id.getClass(), boolean.class, int.class).invoke(threads, id, false, 2);

    Method exec = db.getClass().getMethod("execSQL", String.class, Object[].class);
    for (int i = 0; i < MESSAGES; i++) {
      long sent = 1_700_000_000_000L + i;
      exec.invoke(db, "INSERT INTO message (date_sent, date_received, thread_id, from_recipient_id, to_recipient_id, type, read, body) VALUES (?, ?, ?, ?, ?, 20, 1, ?)",
                  new Object[] { sent, sent, thread, recipient, recipient, body(i) });
    }
    check("stored messages", MESSAGES, number(db, "SELECT count(*) FROM message WHERE body LIKE 'upgrade test %'"));
    describe(db, result);
  }

  private void verify(Bundle result) throws Exception {
    type("passphrase_input", PASSPHRASE + " wrong");
    click(waitForView("ok_button"));
    // The app clears the field once it has rejected the passphrase.
    waitFor("the app to reject a wrong passphrase", () -> isEmpty("passphrase_input") ? true : null);
    if (databaseInstance() != null) throw new AssertionError("A wrong passphrase unlocked the app");

    type("passphrase_input", PASSPHRASE);
    click(waitForView("ok_button"));
    Object db = waitForDatabase();

    check("messages", MESSAGES, number(db, "SELECT count(*) FROM message WHERE body LIKE 'upgrade test %'"));
    try (Cursor cursor = query(db, "SELECT m.body, m.date_sent FROM message m JOIN recipient r ON r._id = m.from_recipient_id JOIN thread t ON t._id = m.thread_id WHERE r.e164 = '" + E164 + "' ORDER BY m.date_sent")) {
      for (int i = 0; i < MESSAGES; i++) {
        if (!cursor.moveToNext() || !body(i).equals(cursor.getString(0)) || cursor.getLong(1) != 1_700_000_000_000L + i) {
          throw new AssertionError("Message " + i + " is missing or changed");
        }
      }
    }
    try (Cursor cursor = query(db, "SELECT rowid FROM message_fts WHERE message_fts MATCH 'upgrade'")) {
      check("messages found by search", MESSAGES, cursor.getCount());
    }
    check("integrity_check", "ok", text(db, "PRAGMA integrity_check"));
    try (Cursor cursor = query(db, "PRAGMA foreign_key_check")) {
      check("broken references", 0, cursor.getCount());
    }
    db.getClass().getMethod("execSQL", String.class).invoke(db, "UPDATE message SET read = 0 WHERE body = '" + body(0) + "'");
    describe(db, result);
  }

  private static String body(int i) {
    return "upgrade test " + i + " ünïcødé 🐕";
  }

  private static void describe(Object db, Bundle result) throws Exception {
    result.putString("signal_version", text(db, "PRAGMA user_version"));
    boolean meta = number(db, "SELECT count(*) FROM sqlite_master WHERE name = 'collie_schema_meta'") > 0;
    result.putString("collie_schema", meta ? text(db, "SELECT CAST(schema_version AS TEXT) FROM collie_schema_meta") : "none");
    result.putString("messages", text(db, "SELECT count(*) FROM message"));
  }

  private static void check(String what, Object expected, Object actual) {
    if (!String.valueOf(expected).equals(String.valueOf(actual))) throw new AssertionError(what + ": expected " + expected + ", got " + actual);
  }

  private static Cursor query(Object db, String sql) throws Exception {
    return (Cursor) db.getClass().getMethod("rawQuery", String.class, String[].class).invoke(db, sql, null);
  }

  private static String text(Object db, String sql) throws Exception {
    try (Cursor cursor = query(db, sql)) {
      return cursor.moveToFirst() ? cursor.getString(0) : null;
    }
  }

  private static long number(Object db, String sql) throws Exception {
    return Long.parseLong(text(db, sql));
  }

  private Object database(String getter) throws Exception {
    return signalDatabase().getMethod(getter).invoke(null);
  }

  private Class<?> signalDatabase() throws Exception {
    return getTargetContext().getClassLoader().loadClass("org.thoughtcrime.securesms.database.SignalDatabase");
  }

  private Object databaseInstance() {
    try {
      return database("getInstance");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private Object waitForDatabase() throws Exception {
    waitFor("the app to unlock", this::databaseInstance);
    // The main thread opens the database first and then starts everything else, so wait until it is done.
    runOnMainSync(() -> {});
    return database("getRawDatabase");
  }

  private void type(String id, String value) {
    View view = waitForView(id);
    runOnMainSync(() -> ((TextView) view).setText(value));
  }

  private void click(View view) {
    runOnMainSync(() -> {
      if (!performClick(view)) throw new AssertionError("Nothing to click in " + view);
    });
  }

  /** Some buttons are a wrapper around the view that listens for clicks. */
  private static boolean performClick(View view) {
    if (view.hasOnClickListeners()) return view.performClick();
    if (view instanceof ViewGroup) {
      for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
        if (performClick(((ViewGroup) view).getChildAt(i))) return true;
      }
    }
    return false;
  }

  private boolean isEmpty(String id) {
    View view = waitForView(id);
    return ((TextView) view).getText().length() == 0;
  }

  private View waitForView(String id) {
    return waitFor("view " + id, () -> findView(getTargetContext().getResources().getIdentifier(id, "id", getTargetContext().getPackageName())));
  }

  private View findView(int id) {
    if (id == 0) return null;
    List<View> found = new ArrayList<>();
    runOnMainSync(() -> {
      for (View root : WindowInspector.getGlobalWindowViews()) {
        View view = root.findViewById(id);
        if (view != null && view.isShown() && view.isEnabled()) found.add(view);
      }
    });
    return found.isEmpty() ? null : found.get(found.size() - 1);
  }

  private static <T> T waitFor(String what, Supplier<T> supplier) {
    long end = SystemClock.uptimeMillis() + 120_000;
    while (SystemClock.uptimeMillis() < end) {
      T value = supplier.get();
      if (value != null) return value;
      SystemClock.sleep(250);
    }
    throw new AssertionError("Timed out waiting for " + what);
  }
}
