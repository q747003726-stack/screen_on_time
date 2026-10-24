package cn.local.screentime;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reads screen-on activity from the system and folds it into our own unbounded
 * history.
 *
 * Why events rather than INTERVAL_DAILY buckets: the system's daily buckets are
 * NOT aligned to calendar days - on this device they roll over around 23:0x, so
 * "today's bucket" does not exist until late evening and most of today's usage
 * sits in the previous bucket. Summing buckets therefore reports 0 for today and
 * disagrees with apps that compute per calendar day. queryEvents() lets us use
 * exact local-midnight boundaries instead.
 *
 * Screen-on is the time the display is interactive, which is the metric a
 * "screen time" app should show; per-app time is foreground time from
 * ACTIVITY_RESUMED/PAUSED pairs.
 */
public class UsageRepo {

    /** How far back we bother scanning events. */
    private static final int SCAN_DAYS = 10;

    /**
     * Version of the per-app pairing algorithm that produced a stored day.
     *
     * Bump this whenever pairing changes in a way that makes older rows wrong. Days
     * stored under a lower version are treated as unarchived and recomputed once.
     *   1 - foreground spans are intersected with the lit-screen spans, and a span is
     *       closed when another package comes to the front (previously an unpaired
     *       resume ran to the end of the window, so one app could claim hours it never
     *       spent on screen, and per-app totals could exceed the day's screen-on).
     */
    private static final int PAIR_VERSION = 1;

    private final Context ctx;
    private final Db db;

    public UsageRepo(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.db = new Db(this.ctx);
    }

    private UsageStatsManager usm() {
        return (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
    }

    public boolean hasPermission() {
        UsageStatsManager m = usm();
        if (m == null) return false;
        UsageEvents ev = m.queryEvents(System.currentTimeMillis() - 3600_000L,
                System.currentTimeMillis());
        return ev != null && ev.hasNextEvent();
    }

    // ------------------------------------------------------------- date helpers

    public static String dayKey(long ts) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new java.util.Date(ts));
    }

    public static long dayStartMs(String day) {
        try {
            return new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(day).getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    public static String shiftDay(String day, int delta) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(dayStartMs(day));
        c.add(Calendar.DAY_OF_YEAR, delta);
        return dayKey(c.getTimeInMillis());
    }

    public static String today() {
        return dayKey(System.currentTimeMillis());
    }

    /** Local midnight of a day, computed via Calendar (DST-safe). */
    private static long midnight(String day) {
        Calendar c = Calendar.getInstance();
        try {
            String[] p = day.split("-");
            c.set(Integer.parseInt(p[0]), Integer.parseInt(p[1]) - 1, Integer.parseInt(p[2]),
                    0, 0, 0);
            c.set(Calendar.MILLISECOND, 0);
            return c.getTimeInMillis();
        } catch (Exception e) {
            return 0;
        }
    }

    private static long nextMidnight(String day) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(midnight(day));
        c.add(Calendar.DAY_OF_YEAR, 1);
        return c.getTimeInMillis();
    }

    public static long now() {
        return System.currentTimeMillis();
    }

    // ------------------------------------------------------------- event reading

    /** Result of scanning one calendar day's events. */
    public static class DayScan {
        public long screenOnMs;      // display interactive (lock screen counts)
        public long unlockedMs;      // keyguard dismissed (lock screen excluded)
        public int unlockCount;
        public long dayStart;
        public long dayEnd;
        public boolean hasEvents;
        public final Map<String, long[]> apps = new LinkedHashMap<>();  // pkg -> {fgMs, first, last}
    }

    /**
     * Scan [from,to) and compute both screen metrics plus per-app foreground time.
     *
     * Per-app uses reference counting because several activities of the same
     * package can be resumed/paused in interleaved order.
     *
     * The two screen metrics:
     *   screenOnMs - SCREEN_INTERACTIVE / SCREEN_NON_INTERACTIVE pairs. The panel
     *                is lit, so time spent on the lock screen is included.
     *   unlockedMs - KEYGUARD_HIDDEN / KEYGUARD_SHOWN pairs. Starts when the user
     *                actually gets past the lock screen.
     * Keeping both means the UI can show whichever matches the reference app.
     */
    public DayScan scanDay(long from, long to) {
        DayScan out = new DayScan();
        out.dayStart = from;
        out.dayEnd = to;
        UsageStatsManager m = usm();
        if (m == null) return out;

        UsageEvents ev = m.queryEvents(from, to);
        if (ev == null) return out;

        UsageEvents.Event e = new UsageEvents.Event();
        long onAt = -1;          // screen interactive start
        long unlockedAt = -1;    // keyguard hidden start
        boolean sawOff = false;
        // Disjoint [on, off) spans during which the panel was lit. Per-app foreground
        // time is intersected with these, which is what keeps one app from reporting
        // more time than the screen was ever on.
        List<long[]> lit = new ArrayList<>();
        Map<String, Integer> refs = new HashMap<>();
        Map<String, Long> opStart = new HashMap<>();

        while (ev.hasNextEvent()) {
            ev.getNextEvent(e);
            int type = e.getEventType();
            long ts = e.getTimeStamp();
            if (ts <= 0) continue;
            out.hasEvents = true;

            if (type == UsageEvents.Event.SCREEN_INTERACTIVE) {
                if (onAt < 0) onAt = ts;
            } else if (type == UsageEvents.Event.SCREEN_NON_INTERACTIVE) {
                // A screen-off with no screen-on before it means the panel was already
                // lit when the window opened, so the lit span starts at `from`. Without
                // this the first session of the day is silently dropped.
                long start = onAt >= 0 ? onAt : (!sawOff ? from : -1);
                if (start >= 0 && ts > start) lit.add(new long[]{start, ts});
                onAt = -1;
                sawOff = true;
            } else if (type == UsageEvents.Event.KEYGUARD_HIDDEN) {
                if (unlockedAt < 0) {
                    unlockedAt = ts;
                    out.unlockCount++;
                }
            } else if (type == UsageEvents.Event.KEYGUARD_SHOWN) {
                if (unlockedAt >= 0) {
                    out.unlockedMs += Math.max(0, ts - unlockedAt);
                    unlockedAt = -1;
                }
            } else if (type == resumeType()) {
                String pkg = e.getPackageName();
                if (pkg == null) continue;
                // Single-window rule: when a different package reaches the front, any
                // package still marked resumed is no longer visible - it was paused,
                // finished or killed without an event we can see. Close those spans
                // here. Previously they ran to the end of the day, which is what made
                // a killed app look like it had been used for hours afterwards.
                for (String other : new ArrayList<>(opStart.keySet())) {
                    if (other.equals(pkg)) continue;
                    Long st = opStart.remove(other);
                    refs.remove(other);
                    if (st == null) continue;
                    addForeground(out, other, st, ts, litMs(st, ts, lit, onAt));
                }
                Integer r = refs.get(pkg);
                int n = (r == null ? 0 : r) + 1;
                refs.put(pkg, n);
                if (n == 1) opStart.put(pkg, ts);
                long[] cur = out.apps.get(pkg);
                if (cur == null) out.apps.put(pkg, new long[]{0, ts, ts});
                else {
                    if (cur[1] == 0 || ts < cur[1]) cur[1] = ts;
                    if (ts > cur[2]) cur[2] = ts;
                }
            } else if (type == pauseType()) {
                String pkg = e.getPackageName();
                if (pkg == null) continue;
                Integer r = refs.get(pkg);
                if (r == null || r <= 0) continue;
                int n = r - 1;
                if (n == 0) {
                    refs.remove(pkg);
                    Long st = opStart.remove(pkg);
                    if (st != null) {
                        addForeground(out, pkg, st, ts, litMs(st, ts, lit, onAt));
                    }
                } else {
                    refs.put(pkg, n);
                }
            }
        }

        // Close the trailing lit span, then total it up.
        if (onAt >= 0) {
            if (to > onAt) lit.add(new long[]{onAt, to});
            onAt = -1;
        }
        for (long[] iv : lit) out.screenOnMs += Math.max(0, iv[1] - iv[0]);
        if (unlockedAt >= 0) out.unlockedMs += Math.max(0, to - unlockedAt);

        long end = Math.min(to, now());
        for (Map.Entry<String, Long> en : opStart.entrySet()) {
            long st = en.getValue();
            if (end <= st) continue;
            addForeground(out, en.getKey(), st, end, litMs(st, end, lit, -1));
        }
        return out;
    }

    /** Fold one foreground span into the per-package totals. */
    private static void addForeground(DayScan out, String pkg, long st, long en, long ms) {
        long[] cur = out.apps.get(pkg);
        if (cur == null) cur = new long[]{0, st, en};
        cur[0] += Math.max(0, ms);
        if (cur[1] == 0 || st < cur[1]) cur[1] = st;
        if (en > cur[2]) cur[2] = en;
        out.apps.put(pkg, cur);
    }

    /**
     * Portion of [st, en) during which the panel was lit.
     * `openOn` is the start of a lit span that has not closed yet, or -1.
     */
    private static long litMs(long st, long en, List<long[]> lit, long openOn) {
        if (en <= st) return 0;
        long sum = 0;
        for (long[] iv : lit) {
            long a = Math.max(st, iv[0]);
            long b = Math.min(en, iv[1]);
            if (b > a) sum += b - a;
        }
        if (openOn >= 0) {
            long a = Math.max(st, openOn);
            if (en > a) sum += en - a;
        }
        return sum;
    }

    /** ACTVITY_RESUMED on API 29+, MOVE_TO_FOREGROUND before that. */
    private static int resumeType() {
        return android.os.Build.VERSION.SDK_INT >= 29
                ? UsageEvents.Event.ACTIVITY_RESUMED
                : UsageEvents.Event.MOVE_TO_FOREGROUND;
    }

    private static int pauseType() {
        return android.os.Build.VERSION.SDK_INT >= 29
                ? UsageEvents.Event.ACTIVITY_PAUSED
                : UsageEvents.Event.MOVE_TO_BACKGROUND;
    }

    // ------------------------------------------------------------------ refresh

    /** Fold every day we can still see into our own database. Never prunes. */
    public int refresh() {
        int written = 0;
        String day = today();
        SQLiteDatabase w = db.getWritableDatabase();
        long nowMs = now();

        for (int i = SCAN_DAYS - 1; i >= 0; i--) {
            String d = shiftDay(day, -i);
            long from = midnight(d);
            long to = Math.min(nextMidnight(d), nowMs);
            if (from <= 0 || to <= from) continue;

            // Past days that are already archived do not change, so skip the
            // rescan. Only today keeps being recomputed as the day progresses.
            boolean isToday = (i == 0);
            if (!isToday && alreadyArchived(d)) continue;

            DayScan sc = scanDay(from, to);
            if (!sc.hasEvents) continue;

            if (!isToday) {
                // Never shrink a stored day. A day that is still inside the
                // event-retention window is rescanned to its true value; once the
                // system has aged its raw events out the rescan comes back truncated,
                // and that truncated figure must not replace the fuller one.
                long prev = storedTotal(d);
                if (prev >= 0 && sc.screenOnMs < prev) {
                    android.util.Log.i("ScreenTime", "day " + d + ": keeping stored "
                            + prev / 60000 + "min (rescan saw only "
                            + sc.screenOnMs / 60000 + "min)");
                    continue;
                }
            }
            written++;

            w.beginTransaction();
            try {
                // Replace this day's rows wholesale. Updating them one by one would
                // leave behind entries for packages the rescan no longer reports, and
                // those are exactly the inflated leftovers of the old pairing bug.
                w.delete("app_usage", "day=?", new String[]{d});
                long total = 0;
                for (Map.Entry<String, long[]> en : sc.apps.entrySet()) {
                    long[] v = en.getValue();
                    if (v[0] <= 0) continue;
                    total += v[0];
                    ContentValues cv = new ContentValues();
                    cv.put("day", d);
                    cv.put("pkg", en.getKey());
                    cv.put("total_ms", v[0]);
                    cv.put("first_ts", v[1]);
                    cv.put("last_ts", v[2]);
                    w.insertWithOnConflict("app_usage", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                }
                ContentValues cv = new ContentValues();
                cv.put("day", d);
                cv.put("total_ms", sc.screenOnMs);
                cv.put("unlocked_ms", sc.unlockedMs);
                cv.put("unlock_count", sc.unlockCount);
                cv.put("app_count", sc.apps.size());
                cv.put("created_at", nowMs);
                cv.put("pair_ver", PAIR_VERSION);
                w.insertWithOnConflict("day_total", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                w.setTransactionSuccessful();
                android.util.Log.i("ScreenTime", "day " + d
                        + " screenOn=" + sc.screenOnMs / 60000 + "min"
                        + " unlocked=" + sc.unlockedMs / 60000 + "min"
                        + " unlocks=" + sc.unlockCount
                        + " apps=" + sc.apps.size()
                        + " appSum=" + total / 60000 + "min"
                        + (total > sc.screenOnMs ? "  (app sum exceeds screen-on)" : ""));
            } finally {
                w.endTransaction();
            }
        }
        android.util.Log.i("ScreenTime", "refresh wrote " + written + " days; today screenOn="
                + totalOf(today()) / 60000 + "min unlocked=" + unlockedOf(today()) / 60000 + "min");
        return written;
    }

    // ------------------------------------------------------------ stored queries

    /**
     * True when this past day is fully archived and will not change any more.
     *
     * The row must have been written AFTER the day ended. That condition is what
     * makes this correct: the same table also receives a row for the current day on
     * every refresh (see refresh(), i == 0, where `to` is clamped to "now"), so a
     * row merely existing proves nothing. Requiring `created_at >= nextMidnight(day)`
     * distinguishes a real end-of-day archive from a partial snapshot taken while
     * the day was still running.
     *
     * Before this check, the first partial snapshot of a day froze that day forever:
     * opening the app at, say, 20:00 wrote the day's total up to 20:00, and every
     * later refresh skipped the day as "already archived". The result was that a day
     * which really had nine hours of screen-on could be permanently stored as two.
     */
    private boolean alreadyArchived(String day) {
        long endOfDay = nextMidnight(day);
        if (endOfDay <= 0) return false;
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT 1 FROM day_total WHERE day=? AND created_at>=? AND pair_ver>=?",
                new String[]{day, String.valueOf(endOfDay), String.valueOf(PAIR_VERSION)});
        boolean b = c.moveToFirst();
        c.close();
        return b;
    }

    /** Stored screen-on total for a day, or -1 when the day has no row yet. */
    private long storedTotal(String day) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT total_ms FROM day_total WHERE day=?", new String[]{day});
        long v = c.moveToFirst() ? c.getLong(0) : -1;
        c.close();
        return v;
    }

    public Map<String, Long> totals(int limitDays) {
        Map<String, Long> out = new LinkedHashMap<>();
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT day,total_ms FROM day_total ORDER BY day DESC LIMIT ?",
                new String[]{String.valueOf(limitDays)});
        while (c.moveToNext()) out.put(c.getString(0), c.getLong(1));
        c.close();
        return out;
    }

    public long totalOf(String day) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT total_ms FROM day_total WHERE day=?", new String[]{day});
        long v = c.moveToFirst() ? c.getLong(0) : 0;
        c.close();
        return v;
    }

    public long unlockedOf(String day) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT unlocked_ms FROM day_total WHERE day=?", new String[]{day});
        long v = c.moveToFirst() ? c.getLong(0) : 0;
        c.close();
        return v;
    }

    public int unlockCountOf(String day) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT unlock_count FROM day_total WHERE day=?", new String[]{day});
        int v = c.moveToFirst() ? c.getInt(0) : 0;
        c.close();
        return v;
    }

    /** Live scan of today, so the header is current before a refresh commits. */
    public DayScan liveToday() {
        String d = today();
        long from = midnight(d);
        long to = Math.min(nextMidnight(d), now());
        return scanDay(from, to);
    }

    public boolean hasDay(String day) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT 1 FROM day_total WHERE day=? AND app_count>0", new String[]{day});
        boolean b = c.moveToFirst();
        c.close();
        return b;
    }

    public List<AppUse> appsOf(String day) {
        List<AppUse> out = new ArrayList<>();
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT pkg,total_ms,first_ts,last_ts FROM app_usage WHERE day=? ORDER BY total_ms DESC",
                new String[]{day});
        while (c.moveToNext()) {
            out.add(new AppUse(c.getString(0), c.getLong(1), c.getLong(2), c.getLong(3)));
        }
        c.close();
        return out;
    }

    /**
     * Live read for today, so the numbers are fresh even before a refresh lands.
     *
     * Uses scanDay rather than a separate pairing routine: there used to be a second
     * copy of the resume/pause logic here, and it drifted from the fixed one - it kept
     * the "unpaired resume runs to the end of the window" behaviour that made per-app
     * time exceed the screen-on total. One implementation, one set of rules.
     */
    public List<AppUse> liveApps(String day) {
        long from = midnight(day);
        long to = Math.min(nextMidnight(day), now());
        DayScan sc = scanDay(from, to);
        List<AppUse> out = new ArrayList<>();
        for (Map.Entry<String, long[]> en : sc.apps.entrySet()) {
            long[] v = en.getValue();
            if (v[0] <= 0) continue;
            out.add(new AppUse(en.getKey(), v[0], v[1], v[2]));
        }
        Collections.sort(out, new Comparator<AppUse>() {
            @Override public int compare(AppUse a, AppUse b) { return Long.compare(b.ms, a.ms); }
        });
        return out;
    }

    public static class AppUse {
        public final String pkg;
        public final long ms;
        public final long firstTs;
        public final long lastTs;

        public AppUse(String pkg, long ms, long firstTs, long lastTs) {
            this.pkg = pkg;
            this.ms = ms;
            this.firstTs = firstTs;
            this.lastTs = lastTs;
        }
    }
}
