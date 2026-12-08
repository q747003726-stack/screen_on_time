package cn.local.screentime;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

/**
 * Local history store.
 *
 * The system only keeps a short rolling window of raw usage events (about two days
 * on this device), so the app copies what it can still see into its own database on
 * every refresh. Nothing is pruned here: the history grows without limit, which is
 * the point of not using the original app.
 *
 * Two screen metrics are kept side by side because the two plausible readings of
 * "screen time" differ by whether the lock screen counts:
 *   screen_on_ms  - the display was interactive (includes the lock screen)
 *   unlocked_ms   - after the keyguard was dismissed (excludes the lock screen)
 *   unlock_count  - how many times the device was unlocked
 *
 * Hourly tables mirror the daily ones so the same information survives past the
 * two-day event window. Raw events are the only source for a per-hour breakdown, so
 * without archiving them a day's hours would be unrecoverable shortly after it ends.
 *
 * day_total.pair_ver records which per-app pairing algorithm produced a day's rows;
 * day_total.hour_ver records whether its hourly rows exist. Bumping either constant
 * in UsageRepo makes older days look unarchived so they are recomputed once.
 */
public class Db extends SQLiteOpenHelper {

    public static final String NAME = "screentime.db";

    /**
     * 5 - the charger-tracking feature existed; it has since been removed, which
     *     needed no schema change.
     * 6 - day_total.pair_ver.
     * 7 - hourly tables (hour_stat, app_hour) and day_total.hour_ver.
     */
    public static final int VERSION = 7;

    public Db(Context ctx) {
        super(ctx, NAME, null, VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE day_total ("
                + "day TEXT PRIMARY KEY,"
                + "total_ms INTEGER NOT NULL,"          // screen-on
                + "unlocked_ms INTEGER NOT NULL DEFAULT 0,"
                + "unlock_count INTEGER NOT NULL DEFAULT 0,"
                + "app_count INTEGER NOT NULL,"
                + "created_at INTEGER NOT NULL,"
                + "pair_ver INTEGER NOT NULL DEFAULT 0,"
                + "hour_ver INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE app_usage ("
                + "day TEXT NOT NULL,"
                + "pkg TEXT NOT NULL,"
                + "total_ms INTEGER NOT NULL,"
                + "first_ts INTEGER NOT NULL,"
                + "last_ts INTEGER NOT NULL,"
                + "PRIMARY KEY (day, pkg))");
        db.execSQL("CREATE INDEX idx_app_usage_day ON app_usage(day)");
        createHourTables(db);
    }

    private static void createHourTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS hour_stat ("
                + "day TEXT NOT NULL,"
                + "hour INTEGER NOT NULL,"              // 0..23 local
                + "screen_on_ms INTEGER NOT NULL,"
                + "unlocked_ms INTEGER NOT NULL DEFAULT 0,"
                + "unlock_count INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY (day, hour))");
        db.execSQL("CREATE TABLE IF NOT EXISTS app_hour ("
                + "day TEXT NOT NULL,"
                + "hour INTEGER NOT NULL,"
                + "pkg TEXT NOT NULL,"
                + "total_ms INTEGER NOT NULL,"
                + "first_ts INTEGER NOT NULL,"
                + "last_ts INTEGER NOT NULL,"
                + "PRIMARY KEY (day, hour, pkg))");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_app_hour ON app_hour(day, hour)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        // History is valuable - migrate additively, never drop.
        if (oldV < 2) {
            try { db.execSQL("ALTER TABLE day_total ADD COLUMN unlocked_ms INTEGER NOT NULL DEFAULT 0"); } catch (Throwable ignore) {}
            try { db.execSQL("ALTER TABLE day_total ADD COLUMN unlock_count INTEGER NOT NULL DEFAULT 0"); } catch (Throwable ignore) {}
        }
        if (oldV < 6) {
            // Default 0 marks every existing day as produced by the old pairing, so it
            // is rescanned once and, where the raw events are still there, corrected.
            try { db.execSQL("ALTER TABLE day_total ADD COLUMN pair_ver INTEGER NOT NULL DEFAULT 0"); } catch (Throwable ignore) {}
        }
        if (oldV < 7) {
            // Default 0 makes every existing day look like it still lacks hourly rows,
            // so the next refresh fills them in for any day whose events survive.
            try { db.execSQL("ALTER TABLE day_total ADD COLUMN hour_ver INTEGER NOT NULL DEFAULT 0"); } catch (Throwable ignore) {}
            createHourTables(db);
        }
        // Databases created by builds 3-5 may carry empty charge_event / charge_error
        // tables from the removed feature. They are harmless and left alone rather
        // than dropped, so no historical row is ever destroyed.
    }
}
