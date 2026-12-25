package features.privacy;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

/* JADX INFO: loaded from: classes5.dex */
public class SecurePasswordStorage {
    private static final String DB_COL_KEY = "k";
    private static final String DB_COL_VALUE = "v";
    private static final String DB_NAME = "app_conf";
    private static final String DB_TABLE = "sys_data";
    public static final String KEY_APPLY_BOOKMARKS = "privacy_lock_apply_bookmarks";
    public static final String KEY_APPLY_COMPREHENSIVE = "privacy_lock_apply_comprehensive";
    public static final String KEY_APPLY_HISTORY = "privacy_lock_apply_history";
    public static final String KEY_APPLY_OFFLINE = "privacy_lock_apply_offline";
    public static final String KEY_APPLY_STARTUP = "privacy_lock_apply_startup";
    public static final String KEY_CONTINUOUS_FAILURE_COUNT = "privacy_lock_continuous_failure_count";
    public static final String KEY_ENABLE = "privacy_lock_enable";
    public static final String KEY_LAST_FAILURE_TIME = "privacy_lock_last_failure_time";
    public static final String KEY_LOCKOUT_END_TIME = "privacy_lock_lockout_end_time";
    public static final String KEY_PASSWORD_SET = "privacy_lock_password_set";
    public static final String KEY_PASSWORD_TYPE = "privacy_lock_password_type";
    public static final String KEY_PATTERN_PASSWORD = "privacy_lock_pattern_password";
    public static final String KEY_PIN_PASSWORD = "privacy_lock_pin_password";
    private static final String PREF_MODULE = "BetterVia";
    private static final String PREF_VIA_SETTINGS = "settings";
    private final Context context;
    private final DbHelper dbHelper;
    private boolean inconsistent = false;

    public SecurePasswordStorage(Context context) {
        this.context = context;
        this.dbHelper = new DbHelper(context);
    }

    /* JADX WARN: Can't fix incorrect switch cases order, some code will duplicate */
    /* JADX WARN: Code duplicated, block: B:47:0x0097  */
    /* JADX WARN: Failed to restore switch over string. Please report as a decompilation issue */
    private static String storageKey(String key) {
        byte b;
        if (key == null) {
            return null;
        }
        switch (key.hashCode()) {
            case -2072251217:
                if (!key.equals(KEY_APPLY_STARTUP)) {
                    b = -1;
                } else {
                    b = 12;
                }
                break;
            case -1723678699:
                if (!key.equals(KEY_APPLY_OFFLINE)) {
                    b = -1;
                } else {
                    b = 11;
                }
                break;
            case -1595097509:
                if (!key.equals(KEY_PASSWORD_SET)) {
                    b = -1;
                } else {
                    b = 10;
                }
                break;
            case -1185507346:
                if (!key.equals(KEY_LAST_FAILURE_TIME)) {
                    b = -1;
                } else {
                    b = 9;
                }
                break;
            case -26985722:
                if (!key.equals(KEY_APPLY_COMPREHENSIVE)) {
                    b = -1;
                } else {
                    b = 8;
                }
                break;
            case 751867590:
                if (!key.equals(KEY_APPLY_HISTORY)) {
                    b = -1;
                } else {
                    b = 7;
                }
                break;
            case 874385314:
                if (!key.equals(KEY_PIN_PASSWORD)) {
                    b = -1;
                } else {
                    b = 6;
                }
                break;
            case 1045483850:
                if (!key.equals(KEY_LOCKOUT_END_TIME)) {
                    b = -1;
                } else {
                    b = 5;
                }
                break;
            case 1155141383:
                if (!key.equals(KEY_CONTINUOUS_FAILURE_COUNT)) {
                    b = -1;
                } else {
                    b = 4;
                }
                break;
            case 1301933999:
                if (!key.equals(KEY_APPLY_BOOKMARKS)) {
                    b = -1;
                } else {
                    b = 3;
                }
                break;
            case 1497811335:
                if (!key.equals(KEY_PATTERN_PASSWORD)) {
                    b = -1;
                } else {
                    b = 2;
                }
                break;
            case 1612299488:
                if (!key.equals(KEY_ENABLE)) {
                    b = -1;
                } else {
                    b = 1;
                }
                break;
            case 2091633761:
                if (!key.equals(KEY_PASSWORD_TYPE)) {
                    b = -1;
                } else {
                    b = 0;
                }
                break;
            default:
                b = -1;
                break;
        }
        switch (b) {
            case 0:
                return "sys_typ_3m4n";
            case 1:
                return "sys_flg_1a2b";
            case 2:
                return "enc_pat_8z1e";
            case 3:
                return "sys_bkm_7g8h";
            case 4:
                return "cnt_err_3m4c";
            case 5:
                return "ts_lock_5n6d";
            case 6:
                return "enc_pin_9w2f";
            case 7:
                return "sys_his_5e6f";
            case 8:
                return "sys_cmp_1k2l";
            case 9:
                return "ts_ev_2k8b";
            case 10:
                return "sys_conf_7x9a";
            case 11:
                return "sys_off_9i0j";
            case 12:
                return "sys_app_3c4d";
            default:
                return key;
        }
    }

    private String readFromDb(String key) {
        try {
            SQLiteDatabase db = this.dbHelper.getReadableDatabase();
            String[] columns = {DB_COL_VALUE};
            String[] args = {storageKey(key)};
            Cursor cursor = db.query(DB_TABLE, columns, "k = ?", args, null, null, null);
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        return cursor.getString(0);
                    }
                    return null;
                } finally {
                    cursor.close();
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private void writeToDb(String key, String value) {
        try {
            SQLiteDatabase db = this.dbHelper.getWritableDatabase();
            ContentValues values = new ContentValues();
            values.put(DB_COL_KEY, storageKey(key));
            values.put(DB_COL_VALUE, value);
            db.replace(DB_TABLE, null, values);
        } catch (Exception e) {
        }
    }

    private void deleteFromDb(String key) {
        try {
            SQLiteDatabase db = this.dbHelper.getWritableDatabase();
            db.delete(DB_TABLE, "k = ?", new String[]{storageKey(key)});
        } catch (Exception e) {
        }
    }

    private String readFromPrefs(String prefName, String key) {
        try {
            SharedPreferences sp = this.context.getSharedPreferences(prefName, 0);
            return sp.getString(storageKey(key), null);
        } catch (Exception e) {
            return null;
        }
    }

    private void writeToPrefs(String prefName, String key, String value) {
        try {
            SharedPreferences sp = this.context.getSharedPreferences(prefName, 0);
            sp.edit().putString(storageKey(key), value).apply();
        } catch (Exception e) {
        }
    }

    private void removeFromPrefs(String prefName, String key) {
        try {
            SharedPreferences sp = this.context.getSharedPreferences(prefName, 0);
            sp.edit().remove(storageKey(key)).apply();
        } catch (Exception e) {
        }
    }

    public boolean verifyConsistency(String key) {
        String dbValue = readFromDb(key);
        String settingsValue = readFromPrefs(PREF_VIA_SETTINGS, key);
        String moduleValue = readFromPrefs("BetterVia", key);
        if (dbValue == null && settingsValue == null && moduleValue == null) {
            return true;
        }
        return dbValue != null && dbValue.equals(settingsValue) && dbValue.equals(moduleValue);
    }

    public void repairConsistency(String key) {
        String masterValue = readFromDb(key);
        if (masterValue == null) {
            masterValue = readFromPrefs(PREF_VIA_SETTINGS, key);
        }
        if (masterValue == null) {
            masterValue = readFromPrefs("BetterVia", key);
        }
        if (masterValue != null) {
            writeToDb(key, masterValue);
            writeToPrefs(PREF_VIA_SETTINGS, key, masterValue);
            writeToPrefs("BetterVia", key, masterValue);
        }
    }

    public String getSecureValue(String key) {
        boolean consistent;
        String dbValue = readFromDb(key);
        String settingsValue = readFromPrefs(PREF_VIA_SETTINGS, key);
        String moduleValue = readFromPrefs("BetterVia", key);
        if (dbValue == null && settingsValue == null && moduleValue == null) {
            consistent = true;
        } else if (dbValue != null && dbValue.equals(settingsValue) && dbValue.equals(moduleValue)) {
            consistent = true;
        } else {
            consistent = false;
        }
        this.inconsistent = !consistent;
        if (dbValue != null) {
            return dbValue;
        }
        return settingsValue != null ? settingsValue : moduleValue;
    }

    public void putSecureValue(String key, String value) {
        writeToDb(key, value);
        writeToPrefs(PREF_VIA_SETTINGS, key, value);
        writeToPrefs("BetterVia", key, value);
    }

    public void removeSecureValue(String key) {
        deleteFromDb(key);
        removeFromPrefs(PREF_VIA_SETTINGS, key);
        removeFromPrefs("BetterVia", key);
    }

    public boolean wasInconsistent() {
        return this.inconsistent;
    }

    public boolean getSecureBoolean(String key, boolean defaultValue) {
        String value = getSecureValue(key);
        return value == null ? defaultValue : Boolean.parseBoolean(value);
    }

    public void putSecureBoolean(String key, boolean value) {
        putSecureValue(key, String.valueOf(value));
    }

    public int getSecureInt(String key, int defaultValue) {
        String value = getSecureValue(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public void putSecureInt(String key, int value) {
        putSecureValue(key, String.valueOf(value));
    }

    public long getSecureLong(String key, long defaultValue) {
        String value = getSecureValue(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    public void putSecureLong(String key, long value) {
        putSecureValue(key, String.valueOf(value));
    }

    public void close() {
        if (this.dbHelper != null) {
            this.dbHelper.close();
        }
    }

    private static final class DbHelper extends SQLiteOpenHelper {
        DbHelper(Context context) {
            super(context, databasePath(context), (SQLiteDatabase.CursorFactory) null, 1);
        }

        private static String databasePath(Context context) {
            try {
                String packageName = context.getPackageName();
                return "/data/user/0/" + packageName + "/databases/" + SecurePasswordStorage.DB_NAME;
            } catch (Exception e) {
                return null;
            }
        }

        @Override // android.database.sqlite.SQLiteOpenHelper
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS sys_data (k TEXT PRIMARY KEY, v TEXT)");
        }

        @Override // android.database.sqlite.SQLiteOpenHelper
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            db.execSQL("DROP TABLE IF EXISTS sys_data");
            onCreate(db);
        }
    }
}
