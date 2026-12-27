package org.thoughtcrime.securesms.backup;

import android.annotation.SuppressLint;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import kotlin.Pair;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.sqlite.db.SupportSQLiteDatabase;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.signal.core.database.SqlUtil;
import org.signal.core.models.recipients.RecipientId;
import org.signal.core.util.Util;
import org.signal.core.util.crypto.AttachmentSecret;
import org.signal.core.util.crypto.ModernEncryptingPartOutputStream;
import org.signal.core.util.eventbus.EventBus;
import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.BuildConfig;
import org.signal.storage.keyvalue.KeyValueDataSet;
import org.signal.storage.keyvalue.KeyValueDatabase;
import org.signal.storage.keyvalue.KeyValuePersistentStorage;
import org.thoughtcrime.securesms.backup.proto.Attachment;
import org.thoughtcrime.securesms.backup.proto.Avatar;
import org.thoughtcrime.securesms.backup.proto.BackupFrame;
import org.thoughtcrime.securesms.backup.proto.DatabaseVersion;
import org.thoughtcrime.securesms.backup.proto.KeyValue;
import org.thoughtcrime.securesms.backup.proto.SharedPreference;
import org.thoughtcrime.securesms.backup.proto.SqlStatement;
import org.thoughtcrime.securesms.backup.proto.Sticker;
import org.thoughtcrime.securesms.crypto.EncryptedPreferences;
import org.thoughtcrime.securesms.database.AttachmentTable;
import org.thoughtcrime.securesms.database.CallTable;
import org.thoughtcrime.securesms.database.EmojiSearchTable;
import org.thoughtcrime.securesms.database.KyberPreKeyTable;
import org.thoughtcrime.securesms.database.LastResortKeyTupleTable;
import org.thoughtcrime.securesms.database.MessageTable;
import org.thoughtcrime.securesms.database.OneTimePreKeyTable;
import org.thoughtcrime.securesms.database.SearchTable;
import org.thoughtcrime.securesms.database.SignedPreKeyTable;
import org.thoughtcrime.securesms.database.StickerTables;
import org.thoughtcrime.securesms.database.helpers.CollieDatabaseMigrations;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.signal.storage.keyvalue.PlainTextKeyValueStore;
import org.signal.storage.protos.SignalStoreList;
import org.thoughtcrime.securesms.keyvalue.MollyValues;
import org.thoughtcrime.securesms.keyvalue.SettingsValues;
import org.thoughtcrime.securesms.keyvalue.SignalStore;
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues;
import org.thoughtcrime.securesms.profiles.AvatarHelper;
import org.thoughtcrime.securesms.util.BackupUtil;
import org.thoughtcrime.securesms.util.SecurePreferenceManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import kotlin.collections.SetsKt;

public class FullBackupImporter extends FullBackupBase {

  @SuppressWarnings("unused")
  private static final String TAG = Log.tag(FullBackupImporter.class);

  private static final Set<String> KEY_TABLES = SetsKt.setOf(KyberPreKeyTable.TABLE_NAME, LastResortKeyTupleTable.TABLE_NAME, OneTimePreKeyTable.TABLE_NAME, SignedPreKeyTable.TABLE_NAME);

  private static final Pattern COLLIE_SCHEMA_META_STATEMENT_PATTERN =
      Pattern.compile("^\\s*(?:create\\s+table(?:\\s+if\\s+not\\s+exists)?|insert(?:\\s+or\\s+\\w+)?\\s+into)\\s+[\"`]?" + Pattern.quote(CollieDatabaseMigrations.META_TABLE_NAME) + "(?:[\"`]|\\s|\\(|$)", Pattern.CASE_INSENSITIVE);

  public static boolean validatePassphrase(@NonNull Context context,
                                           @NonNull Uri uri,
                                           @NonNull String passphrase)
      throws IOException
  {

    try (InputStream is = getInputStream(context, uri)) {
      BackupRecordInputStream inputStream = new BackupRecordInputStream(is, passphrase);
      return inputStream.validateFrame();
    } catch (InvalidAlgorithmParameterException e) {
      Log.w(TAG, "Invalid algorithm parameter exception in backup passphrase validation.", e);
      return false;
    } catch (InvalidKeyException e) {
      Log.w(TAG, "Invalid key exception in backup passphrase validation.", e);
      return false;
    }
  }

  public static void importFile(@NonNull Context context,
                                @NonNull AttachmentSecret attachmentSecret,
                                @NonNull SQLiteDatabase db,
                                @NonNull Uri uri,
                                @NonNull String passphrase,
                                boolean excludeKeyTables)
      throws IOException
  {
    try (InputStream is = getInputStream(context, uri)) {
      importFile(context, attachmentSecret, db, is, passphrase, excludeKeyTables);
    }
  }

  public static void importFile(@NonNull Context context,
                                @NonNull AttachmentSecret attachmentSecret,
                                @NonNull SQLiteDatabase db,
                                @NonNull InputStream is,
                                @NonNull String passphrase,
                                boolean excludeKeyTables)
      throws IOException
  {
    int count = 0;

    // The restore writes key-values directly through KeyValueDatabase, so finish any queued SignalStore writes first.
    SignalStore.blockUntilAllWritesFinished();

    KeyValueDatabase keyValueStorage = KeyValueDatabase.getInstance(AppDependencies.getApplication());
    SQLiteDatabase keyValueDatabase = keyValueStorage.getSqlCipherDatabase();

    final int targetDbVersion = db.getVersion();
    Integer importedHeaderVersion = null;
    boolean sawCollieSchemaMeta = false;
    boolean rejectedForDowngrade = false;

    db.setForeignKeyConstraintsEnabled(false);
    db.beginTransaction();
    boolean keyValueTransactionStarted = false;
    try {
      BackupRecordInputStream inputStream = new BackupRecordInputStream(is, passphrase);

      // Recipient IDs will be replaced. Persist the conservative reset while holding their
      // writer, before opening the key-value transaction that would block policy persistence.
      // A later import rollback must never restore grants for these obsolete identities.
      org.thoughtcrime.securesms.calls.permissions.CallPermissions.onRestore();
      keyValueDatabase.beginTransaction();
      keyValueTransactionStarted = true;

      dropAllTables(db, excludeKeyTables);

      // Older backups have no custom retention value to replace an existing one.
      keyValueStorage.writeDataSet(new KeyValueDataSet(), Collections.singletonList(SettingsValues.KEEP_MESSAGES_CUSTOM_DAYS));

      BackupFrame frame;

      while ((frame = inputStream.readFrame()).end != Boolean.TRUE) {
        if (count % 100 == 0) EventBus.getDefault().post(new BackupEvent(BackupEvent.Type.PROGRESS, count, 0));
        count++;

        if      (frame.version != null)    importedHeaderVersion = processVersion(targetDbVersion, frame.version);
        else if (frame.statement != null) {
          if (isCollieSchemaMetaStatement(frame.statement)) {
            sawCollieSchemaMeta = true;
          }
          processStatement(db, frame.statement, excludeKeyTables);
        }
        else if (frame.preference != null) processPreference(context, frame.preference);
        else if (frame.attachment != null) processAttachment(context, attachmentSecret, db, frame.attachment, inputStream);
        else if (frame.sticker != null)    processSticker(context, attachmentSecret, db, frame.sticker, inputStream);
        else if (frame.avatar != null)     processAvatar(context, db, frame.avatar, inputStream);
        else if (frame.keyValue != null)   processKeyValue(frame.keyValue);
        else                            count--;
      }

      finalizeImportedVersion(db, targetDbVersion, importedHeaderVersion, sawCollieSchemaMeta);
      clearImportedMessageProvenance(db);
      deleteOrphanedCalls(db);
      db.setTransactionSuccessful();
      keyValueDatabase.setTransactionSuccessful();
    } catch (DatabaseDowngradeException e) {
      rejectedForDowngrade = true;
      throw e;
    } finally {
      if (!rejectedForDowngrade) {
        List<SqlUtil.ForeignKeyViolation> violations = SqlUtil.getForeignKeyViolations(db)
            .stream()
            .filter(it -> !it.getTable().startsWith("msl_"))
            .collect(Collectors.toList());

        if (violations.size() > 0) {
          Log.w(TAG, "Foreign key constraints failed!\n" + Util.join(violations, "\n"));
          //noinspection ThrowFromFinallyBlock
          throw new ForeignKeyViolationException(violations);
        }
      }

      db.endTransaction();
      if (keyValueTransactionStarted) keyValueDatabase.endTransaction();
      db.setForeignKeyConstraintsEnabled(true);
    }

    EventBus.getDefault().post(new BackupEvent(BackupEvent.Type.FINISHED, count, 0));
  }

  @VisibleForTesting
  static void clearImportedMessageProvenance(@NonNull SupportSQLiteDatabase db) {
    ContentValues values = new ContentValues();
    List<String> predicates = new ArrayList<>();

    if (SqlUtil.columnExists(db, MessageTable.TABLE_NAME, MessageTable.SOURCE_KIND)) {
      values.put(MessageTable.SOURCE_KIND, 0);
      predicates.add(MessageTable.SOURCE_KIND + " IS NOT 0");
    }
    if (SqlUtil.columnExists(db, MessageTable.TABLE_NAME, MessageTable.SOURCE_DEVICE_ID)) {
      values.putNull(MessageTable.SOURCE_DEVICE_ID);
      predicates.add(MessageTable.SOURCE_DEVICE_ID + " IS NOT NULL");
    }
    if (SqlUtil.columnExists(db, MessageTable.TABLE_NAME, MessageTable.LOCAL_EXPIRES_IN)) {
      values.put(MessageTable.LOCAL_EXPIRES_IN, 0);
      predicates.add(MessageTable.LOCAL_EXPIRES_IN + " IS NOT 0");
    }
    if (SqlUtil.columnExists(db, MessageTable.TABLE_NAME, MessageTable.LOCAL_EXPIRE_STARTED)) {
      values.put(MessageTable.LOCAL_EXPIRE_STARTED, 0);
      predicates.add(MessageTable.LOCAL_EXPIRE_STARTED + " IS NOT 0");
    }
    if (values.size() > 0) {
      db.update(MessageTable.TABLE_NAME, SQLiteDatabase.CONFLICT_NONE, values, String.join(" OR ", predicates), null);
    }
  }

  /**
   * Old backups could contain unproperly expired calls so we clear them out now
   */
  private static void deleteOrphanedCalls(@NonNull SQLiteDatabase db) {
    if (!SqlUtil.tableExists(db, CallTable.TABLE_NAME) || !SqlUtil.tableExists(db, MessageTable.TABLE_NAME)) {
      return;
    }

    int deleted = db.delete(CallTable.TABLE_NAME,
                            CallTable.MESSAGE_ID + " NOT NULL AND " + CallTable.MESSAGE_ID + " NOT IN (SELECT " + MessageTable.ID + " FROM " + MessageTable.TABLE_NAME + ")",
                            null);

    if (deleted > 0) {
      Log.w(TAG, "Deleted " + deleted + " calls that referenced a message missing from the backup.");
    }
  }

  private static @NonNull InputStream getInputStream(@NonNull Context context, @NonNull Uri uri) throws IOException{
    if (BackupUtil.isUserSelectionRequired(context) || uri.getScheme().equals("content")) {
      return Objects.requireNonNull(context.getContentResolver().openInputStream(uri));
    } else {
      return new FileInputStream(new File(Objects.requireNonNull(uri.getPath())));
    }
  }

  private static int processVersion(int targetDbVersion, DatabaseVersion version) throws IOException {
    if (version.version == null || version.version < 0) {
      throw new DatabaseDowngradeException(targetDbVersion, -1);
    }

    if (version.version > targetDbVersion && !CollieDatabaseMigrations.isLegacyBetaDatabaseVersion(version.version)) {
      throw new DatabaseDowngradeException(targetDbVersion, version.version);
    }

    return version.version;
  }

  private static void finalizeImportedVersion(@NonNull SQLiteDatabase db,
                                              int targetDbVersion,
                                              @Nullable Integer importedHeaderVersion,
                                              boolean sawCollieSchemaMeta)
      throws DatabaseDowngradeException
  {
    if (importedHeaderVersion == null) {
      return;
    }

    db.setVersion(importedHeaderVersion);

    // Finish the repair inside the restore's transaction, so a later start can't run it again on a partly upgraded database.
    boolean recovered = !sawCollieSchemaMeta &&
                        CollieDatabaseMigrations.recoverLegacyBetaDatabase(AppDependencies.getApplication(), new org.thoughtcrime.securesms.database.SQLiteDatabase(db));

    if (!recovered && importedHeaderVersion > targetDbVersion) {
      throw new DatabaseDowngradeException(targetDbVersion, importedHeaderVersion);
    }
  }

  private static boolean isCollieSchemaMetaStatement(@NonNull SqlStatement statement) {
    return statement.statement != null && COLLIE_SCHEMA_META_STATEMENT_PATTERN.matcher(statement.statement).find();
  }

  @VisibleForTesting
  static void processStatement(@NonNull SupportSQLiteDatabase db, SqlStatement statement, boolean excludeKeyTables) {
    if (statement.statement == null) {
      Log.w(TAG, "Null statement!");
      return;
    }

    boolean isForMmsFtsSecretTable    = statement.statement.contains(SearchTable.FTS_TABLE_NAME + "_");
    boolean isForEmojiSecretTable     = statement.statement.contains(EmojiSearchTable.TABLE_NAME + "_");
    boolean isForSqliteSecretTable    = statement.statement.toLowerCase(Locale.ROOT).startsWith("create table sqlite_");
    boolean isForRemoteMegaphoneTable = statement.statement.toLowerCase(Locale.ROOT).startsWith("insert into remote_megaphone");
    boolean isForCollieMetadataTable  = isCollieSchemaMetaStatement(statement);
    boolean isForExcludedKeyTable     = excludeKeyTables && KEY_TABLES.stream().anyMatch(table -> statement.statement.toLowerCase(Locale.ROOT).contains(table));

    if (isForMmsFtsSecretTable || isForEmojiSecretTable || isForSqliteSecretTable || isForRemoteMegaphoneTable || isForCollieMetadataTable || isForExcludedKeyTable) {
      Log.i(TAG, "Ignoring import for statement: " + statement.statement);
      return;
    }

    List<Object> parameters = new LinkedList<>();

    for (SqlStatement.SqlParameter parameter : statement.parameters) {
      if      (parameter.stringParamter != null)   parameters.add(parameter.stringParamter);
      else if (parameter.doubleParameter != null)  parameters.add(parameter.doubleParameter);
      else if (parameter.integerParameter != null) parameters.add(parameter.integerParameter);
      else if (parameter.blobParameter != null)    parameters.add(parameter.blobParameter.toByteArray());
      else if (parameter.nullparameter != null)    parameters.add(null);
    }

    if (parameters.size() > 0) db.execSQL(statement.statement, parameters.toArray());
    else                       db.execSQL(statement.statement);
  }

  private static void processAttachment(@NonNull Context context, @NonNull AttachmentSecret attachmentSecret, @NonNull SQLiteDatabase db, @NonNull Attachment attachment, BackupRecordInputStream inputStream)
      throws IOException
  {
    File                       dataFile      = AttachmentTable.newDataFile(context);
    Pair<byte[], OutputStream> output        = ModernEncryptingPartOutputStream.createFor(attachmentSecret, dataFile, false);
    boolean                    isLegacyTable = SqlUtil.tableExists(db, "part");

    String dataFileColumnName   = isLegacyTable ? "_data" : AttachmentTable.DATA_FILE;
    String dataRandomColumnName = isLegacyTable ? "data_random" : AttachmentTable.DATA_RANDOM;
    String idColumnName         = isLegacyTable ? "_id" : AttachmentTable.ID;
    String tableName            = isLegacyTable ? "part" : AttachmentTable.TABLE_NAME;

    ContentValues contentValues = new ContentValues();

    try {
      inputStream.readAttachmentTo(output.getSecond(), attachment.length);

      contentValues.put(dataFileColumnName, dataFile.getAbsolutePath());
      contentValues.put(dataRandomColumnName, output.getFirst());
    } catch (BackupRecordInputStream.BadMacException e) {
      Log.w(TAG, "Bad MAC for attachment " + attachment.attachmentId + "! Can't restore it.", e);
      dataFile.delete();
      contentValues.put(dataFileColumnName, (String) null);
      contentValues.put(dataRandomColumnName, (String) null);
    }

    db.update(tableName,
              contentValues,
              idColumnName + " = ?",
              SqlUtil.buildArgs(attachment.rowId));
  }

  private static void processSticker(@NonNull Context context, @NonNull AttachmentSecret attachmentSecret, @NonNull SQLiteDatabase db, @NonNull Sticker sticker, BackupRecordInputStream inputStream)
      throws IOException
  {
    File stickerDirectory = context.getDir(StickerTables.DIRECTORY, Context.MODE_PRIVATE);
    File dataFile         = File.createTempFile("sticker", ".mms", stickerDirectory);

    Pair<byte[], OutputStream> output = ModernEncryptingPartOutputStream.createFor(attachmentSecret, dataFile, false);

    inputStream.readAttachmentTo(output.getSecond(), sticker.length);

    ContentValues contentValues = new ContentValues();
    contentValues.put(StickerTables.Sticker.FILE_PATH, dataFile.getAbsolutePath());
    contentValues.put(StickerTables.Sticker.FILE_LENGTH, sticker.length);
    contentValues.put(StickerTables.Sticker.FILE_RANDOM, output.getFirst());

    db.update(StickerTables.Sticker.TABLE_NAME, contentValues,
              StickerTables.Sticker.ID + " = ?",
              new String[] {String.valueOf(sticker.rowId)});
  }

  private static void processAvatar(@NonNull Context context, @NonNull SQLiteDatabase db, @NonNull Avatar avatar, @NonNull BackupRecordInputStream inputStream) throws IOException {
    if (avatar.recipientId != null) {
      RecipientId recipientId = RecipientId.from(avatar.recipientId);
      inputStream.readAttachmentTo(AvatarHelper.getOutputStream(context, recipientId, false), avatar.length);
    } else {
      if (avatar.name != null && SqlUtil.tableExists(db, "recipient_preferences")) {
        Log.w(TAG, "Avatar is missing a recipientId. Clearing signal_profile_avatar (legacy) so it can be fetched later.");
        db.execSQL("UPDATE recipient_preferences SET signal_profile_avatar = NULL WHERE recipient_ids = ?", new String[] { avatar.name });
      } else if (avatar.name != null && SqlUtil.tableExists(db, "recipient")) {
        Log.w(TAG, "Avatar is missing a recipientId. Clearing signal_profile_avatar so it can be fetched later.");
        db.execSQL("UPDATE recipient SET signal_profile_avatar = NULL WHERE phone = ?", new String[] { avatar.name });
      } else {
        Log.w(TAG, "Avatar is missing a recipientId. Skipping avatar restore.");
      }

      inputStream.readAttachmentTo(new ByteArrayOutputStream(), avatar.length);
    }
  }

  private static void processKeyValue(KeyValue keyValue) {
    processKeyValue(keyValue, KeyValueDatabase.getInstance(AppDependencies.getApplication()));
  }

  @VisibleForTesting
  static void processKeyValue(KeyValue keyValue, KeyValuePersistentStorage storage) {
    KeyValueDataSet dataSet = new KeyValueDataSet();

    if (keyValue.key == null) {
      Log.w(TAG, "Null preference key!");
      return;
    }

    if (keyValue.key.startsWith(org.thoughtcrime.securesms.keyvalue.CallPermissionValues.KEY_PREFIX)) {
      Log.i(TAG, "Skipping installation-local call permissions");
      return;
    }

    // This marker is local recovery state, not backup data. In particular, an imported false value
    // must not make a partially restored account appear complete after a process restart.
    if (UnifiedPushValues.UNIFIEDPUSH_ACCOUNT_TRANSITION_PENDING.equals(keyValue.key)) {
      Log.i(TAG, "Skipping restore of the local UnifiedPush transition marker");
      return;
    }

    if (keyValue.blobValue != null) {
      dataSet.putBlob(keyValue.key, keyValue.blobValue.toByteArray());
    } else if (keyValue.booleanValue != null) {
      dataSet.putBoolean(keyValue.key, keyValue.booleanValue);
    } else if (keyValue.floatValue != null) {
      dataSet.putFloat(keyValue.key, keyValue.floatValue);
    } else if (keyValue.integerValue != null) {
      dataSet.putInteger(keyValue.key, keyValue.integerValue);
    } else if (keyValue.longValue != null) {
      dataSet.putLong(keyValue.key, keyValue.longValue);
    } else if (keyValue.stringValue != null) {
      dataSet.putString(keyValue.key, keyValue.stringValue);
    } else {
      Log.i(TAG, "Unknown KeyValue backup value, skipping");
      return;
    }

    storage.writeDataSet(dataSet, Collections.emptyList());
  }

  private static final List<String> defaultSharedPreferencesFileNames = Arrays.asList(
      BuildConfig.SIGNAL_PACKAGE_NAME + "_preferences",
      BuildConfig.APPLICATION_ID + "_preferences",
      SecurePreferenceManager.getSecurePreferencesName()
  );

  // Molly and Molly-FOSS share im.molly.app. Keep these exact identities rather than accepting
  // arbitrary package prefixes; an alias must not let a backup replace local credentials or keys.
  private static final Set<String> historicalSharedPreferencesFileNames = new HashSet<>(Arrays.asList(
      "im.molly.app",
      "im.molly.app_preferences",
      "im.molly.app.staging",
      "im.molly.app.staging_preferences",
      "im.collie.app",
      "im.collie.app_preferences",
      "im.collie.app.staging",
      "im.collie.app.staging_preferences"
  ));

  private static final Map<String, String> LEGACY_BOOLEAN_MIRROR_KEYS = Map.ofEntries(
      Map.entry(PlainTextKeyValueStore.SYSTEM_EMOJI_PREFERRED, SettingsValues.PREFER_SYSTEM_EMOJI),
      Map.entry("pref_screen_security", SettingsValues.SCREEN_SECURITY_ENABLED),
      Map.entry("pref_incognito_keyboard", SettingsValues.INCOGNITO_KEYBOARD_ENABLED),
      Map.entry("pref_read_receipts", SettingsValues.READ_RECEIPTS_ENABLED),
      Map.entry("pref_typing_indicators", SettingsValues.TYPING_INDICATORS_ENABLED),
      Map.entry("pref_show_unidentifed_delivery_indicators", SettingsValues.SHOW_UNIDENTIFIED_DELIVERY_INDICATORS),
      Map.entry("pref_universal_unidentified_access", SettingsValues.UNIVERSAL_UNIDENTIFIED_ACCESS),
      Map.entry("pref_turn_only", SettingsValues.ALWAYS_RELAY_CALLS),
      Map.entry(MollyValues.LOG_ENABLED, MollyValues.LOG_ENABLED),
      Map.entry(MollyValues.UPDATE_APK_ENABLED, MollyValues.UPDATE_APK_ENABLED),
      Map.entry(MollyValues.UPDATE_APK_INCLUDE_BETA, MollyValues.UPDATE_APK_INCLUDE_BETA),
      Map.entry(MollyValues.BLOCK_UNKNOWN, MollyValues.BLOCK_UNKNOWN)
  );

  private static final Map<String, String> LEGACY_STRING_MIRROR_KEYS = Map.of(
      PlainTextKeyValueStore.THEME, SettingsValues.THEME,
      "pref_notification_privacy", SettingsValues.MESSAGE_NOTIFICATION_PRIVACY
  );

  // MOLLY: pref_passphrase_lock_timeout is deliberately not mirrored: every legacy V1 backup carries 0 for it, because
  // the old exporter read a long-stored value with getInt.

  @SuppressLint("ApplySharedPref")
  @VisibleForTesting
  static void processPreference(@NonNull Context context, SharedPreference preference) {
    processPreference(context, preference, KeyValueDatabase.getInstance(AppDependencies.getApplication()));
  }

  @SuppressLint("ApplySharedPref")
  @VisibleForTesting
  static void processPreference(@NonNull Context context,
                                SharedPreference preference,
                                KeyValuePersistentStorage storage)
  {
    SharedPreferences preferences;

    if (preference.file_ == null || preference.key == null) {
      Log.w(TAG, "Skipping preference without a file or key");
      return;
    }

    // Identity keys were moved from shared prefs into SignalStore. Need to handle importing backups made before the migration.
    if ("SecureSMS-Preferences".equals(preference.file_)) {
      if ("pref_identity_public_v3".equals(preference.key) && preference.value_ != null) {
        SignalStore.account().restoreLegacyIdentityPublicKeyFromBackup(preference.value_);
      } else if ("pref_identity_private_v3".equals(preference.key) && preference.value_ != null) {
        SignalStore.account().restoreLegacyIdentityPrivateKeyFromBackup(preference.value_);
      }

      return;
    }

    boolean isDefaultFile = defaultSharedPreferencesFileNames.contains(preference.file_);
    boolean isHistoricalFile = historicalSharedPreferencesFileNames.contains(preference.file_);

    // Restore imports content into the already-open local database, never its encryption key.
    if ((isDefaultFile || isHistoricalFile) && PlainTextKeyValueStore.isDatabaseSecretKey(preference.key)) {
      Log.w(TAG, "Skipping database secret in backup preferences");
      return;
    }

    if (isHistoricalFile && !isDefaultFile && !isRestorableMollyPreference(preference)) {
      Log.i(TAG, "Skipping unsupported historical preference");
      return;
    }

    if (isDefaultFile || isHistoricalFile) {
      preferences = SecurePreferenceManager.getSecurePreferences(context);
    } else {
      preferences = EncryptedPreferences.create(context, preference.file_);
    }

    if (preference.value_ != null) {
      preferences.edit().putString(preference.key, preference.value_).commit();
    } else if (preference.booleanValue != null) {
      preferences.edit().putBoolean(preference.key, preference.booleanValue).commit();
    } else if (preference.isStringSetValue == Boolean.TRUE) {
      preferences.edit().putStringSet(preference.key, new HashSet<>(preference.stringSetValue)).commit();
    } else if (preference.longValue != null) {
      preferences.edit().putLong(preference.key, preference.longValue).commit();
    } else if (preference.integerValue != null) {
      if (MollyValues.PASSPHRASE_LOCK_TIMEOUT.equals(preference.key)) {
        // Older Molly backups represented this long preference as a uint32.
        preferences.edit().putLong(preference.key, Integer.toUnsignedLong(preference.integerValue)).commit();
      } else {
        preferences.edit().putInt(preference.key, preference.integerValue).commit();
      }
    }

    if (isDefaultFile) {
      KeyValueDataSet legacySetting = SignalStore.settings().legacySharedPreferenceToKeyValue(preference);
      if (legacySetting != null) {
        storage.writeDataSet(legacySetting, Collections.emptyList());
      }
    }

    KeyValueDataSet mirror = getLegacyPreferenceMirror(preference);
    if (mirror != null) {
      storage.writeDataSet(mirror, Collections.emptyList());
    }
  }

  /**
   * MOLLY: Convert only legacy records actually present in a recognized preference file. Post-restore code must never
   * re-read arbitrary local preferences and overwrite restored SignalStore values with them. The mapped set is
   * deliberately limited to the privacy, appearance, and Molly-owned keys. Other legacy preference records
   * intentionally stay preference-only, matching upstream's V1 restore scope.
   */
  @VisibleForTesting
  @Nullable
  static KeyValueDataSet getLegacyPreferenceMirror(@NonNull SharedPreference preference) {
    if (preference.key == null ||
        (!defaultSharedPreferencesFileNames.contains(preference.file_) && !historicalSharedPreferencesFileNames.contains(preference.file_)))
    {
      return null;
    }

    KeyValueDataSet dataSet = new KeyValueDataSet();

    String booleanKey = LEGACY_BOOLEAN_MIRROR_KEYS.get(preference.key);
    if (booleanKey != null) {
      if (preference.booleanValue == null) {
        return null;
      }
      dataSet.putBoolean(booleanKey, preference.booleanValue);
      return dataSet;
    }

    String stringKey = LEGACY_STRING_MIRROR_KEYS.get(preference.key);
    if (stringKey != null) {
      if (preference.value_ == null) {
        return null;
      }
      dataSet.putString(stringKey, preference.value_);
      return dataSet;
    }

    if (MollyValues.PASSPHRASE_LOCK_TRIGGER.equals(preference.key)) {
      if (preference.isStringSetValue != Boolean.TRUE) {
        return null;
      }
      byte[] triggers = new SignalStoreList.Builder()
          .contents(preference.stringSetValue)
          .build()
          .encode();
      dataSet.putBlob(MollyValues.PASSPHRASE_LOCK_TRIGGER, triggers);
      return dataSet;
    }

    if (MollyValues.PASSPHRASE_LOCK_TIMEOUT.equals(preference.key) && preference.longValue != null && preference.longValue >= 0) {
      // Collie exported this setting as a real int64 record. The uint32 records of old Molly exporters always carry 0
      // (see above), so only the int64 form is mirrored into MollyValues.
      dataSet.putLong(MollyValues.PASSPHRASE_LOCK_TIMEOUT, preference.longValue);
      return dataSet;
    }

    return null;
  }

  private static final List<String> RESTORABLE_MOLLY_BOOLEAN_PREFERENCES = Arrays.asList(
      MollyValues.LOG_ENABLED,
      MollyValues.UPDATE_APK_ENABLED,
      MollyValues.UPDATE_APK_INCLUDE_BETA,
      MollyValues.BLOCK_UNKNOWN,
      PlainTextKeyValueStore.BIOMETRIC_SCREEN_LOCK_ENABLED,
      PlainTextKeyValueStore.PASSPHRASE_LOCK_NOTIFICATIONS_ENABLED,
      PlainTextKeyValueStore.DYNAMIC_COLORS_ENABLED
  );

  /** Only portable settings exported by Molly may be remapped from another application's file. */
  @VisibleForTesting
  static boolean isRestorableMollyPreference(@NonNull SharedPreference preference) {
    int valueCount = (preference.value_ != null ? 1 : 0) +
                     (preference.booleanValue != null ? 1 : 0) +
                     (preference.integerValue != null ? 1 : 0) +
                     (preference.longValue != null ? 1 : 0) +
                     (preference.isStringSetValue == Boolean.TRUE ? 1 : 0);

    if (valueCount != 1 || (preference.isStringSetValue != Boolean.TRUE && !preference.stringSetValue.isEmpty())) {
      return false;
    }

    if (RESTORABLE_MOLLY_BOOLEAN_PREFERENCES.contains(preference.key)) {
      return preference.booleanValue != null;
    }

    if (MollyValues.PASSPHRASE_LOCK_TRIGGER.equals(preference.key)) {
      return preference.isStringSetValue == Boolean.TRUE;
    }

    if (MollyValues.PASSPHRASE_LOCK_TIMEOUT.equals(preference.key)) {
      // Historical Molly versions encoded the timeout as uint32; current versions use int64.
      return preference.integerValue != null || (preference.longValue != null && preference.longValue >= 0);
    }

    return false;
  }

  private static void dropAllTables(@NonNull SQLiteDatabase db, boolean excludeKeyTables) {
    for (String trigger : SqlUtil.getAllTriggers(db)) {
      Log.i(TAG, "Dropping trigger: " + trigger);
      db.execSQL("DROP TRIGGER IF EXISTS " + trigger);
    }

    for (String table : getTablesToDropInOrder(db)) {
      if (excludeKeyTables && KEY_TABLES.contains(table)) {
        Log.i(TAG, "Skipping table: " + table);
        continue;
      }

      Log.i(TAG, "Dropping table: " + table);
      db.execSQL("DROP TABLE IF EXISTS " + table);
    }
  }

  /**
   * Returns the list of tables we should drop, in the order they should be dropped in.
   * The order is chosen to ensure we won't violate any foreign key constraints when we import them.
   */
  private static List<String> getTablesToDropInOrder(@NonNull SQLiteDatabase input) {
    List<String> tables = SqlUtil.getAllTables(input)
                                 .stream()
                                 .filter(table -> !table.startsWith("sqlite_"))
                                 .sorted()
                                 .collect(Collectors.toList());


    Map<String, Set<String>> dependsOn = new LinkedHashMap<>();
    for (String table : tables) {
      Set<String> dependencies = SqlUtil.getForeignKeyDependencies(input, table);
      dependencies.remove(table);

      dependsOn.put(table, dependencies);
    }

    for (String table : tables) {
      Set<String> dependsOnTable = dependsOn.keySet().stream().filter(t -> dependsOn.get(t).contains(table)).collect(Collectors.toSet());
      Log.i(TAG, "Tables that depend on " + table + ": " + dependsOnTable);
    }

    return computeTableDropOrder(dependsOn);
  }

  @VisibleForTesting
  static List<String> computeTableDropOrder(@NonNull Map<String, Set<String>> dependsOn) {
    List<String> rootNodes = dependsOn.keySet()
                                      .stream()
                                      .filter(table -> {
                                        boolean nothingDependsOnIt = dependsOn.values().stream().noneMatch(it -> it.contains(table));
                                        return nothingDependsOnIt;
                                      })
                                      .sorted()
                                      .collect(Collectors.toList());

    LinkedHashSet<String> dropOrder = new LinkedHashSet<>();

    Queue<String> processOrder = new LinkedList<>(rootNodes);

    while (!processOrder.isEmpty()) {
      String head = processOrder.remove();

      dropOrder.remove(head);
      dropOrder.add(head);

      Set<String> dependencies = dependsOn.get(head);
      if (dependencies != null) {
        processOrder.addAll(dependencies);
      }
    }

    return new ArrayList<>(dropOrder);
  }

  public static class DatabaseDowngradeException extends IOException {
    DatabaseDowngradeException(int currentVersion, int backupVersion) {
      super("Tried to import a backup with version " + backupVersion + " into a database with version " + currentVersion);
    }
  }

  public static class ForeignKeyViolationException extends IOException {
    public ForeignKeyViolationException(List<SqlUtil.ForeignKeyViolation> violations) {
      super(buildMessage(violations));
    }

    private static String buildMessage(List<SqlUtil.ForeignKeyViolation> violations) {
      Set<String> unique = violations
          .stream()
          .map(it -> it.getTable() + " -> " + it.getColumn())
          .collect(Collectors.toSet());

      return Util.join(unique, ", ");
    }
  }
}
