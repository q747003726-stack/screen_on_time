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

    /**
     * Version of the hourly bucketing that produced a day's hour rows.
     *
     * Bump when the bucketing rules change so that older days, whose rows were made
     * by the previous rules, are recomputed once instead of staying inconsistent with
     * the daily totals.
     *   1 - intervals are split at local hour boundaries; per-app time is clipped to
     *       the lit-screen spans and then bucketed.
     */
    private static final int HOUR_VERSION = 1;

    /**
     * Upper bound on distinct packages stored per hour. Real hours rarely contain
     * more; anything beyond it is folded into {@link #PKG_OTHER} so the hour's app
     * total still reconciles with its screen-on time instead of silently shrinking.
     */
    private static final int APPS_PER_HOUR = 30;

    /** Pseudo package holding the tail of an unusually busy hour. */
    public static final String PKG_OTHER = "__other__";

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
        return aggregateDay(collectIntervals(from, to));
    }

    /** The same scan, bucketed into the 24 local hours of the window's day. */
    public HourScan scanHours(long from, long to) {
        return aggregateHours(collectIntervals(from, to));
    }

    // ------------------------------------------------------------ interval scan

    /** Raw intervals recovered from one queryEvents() call. */
    public static class IntervalScan {
        public final List<long[]> lit = new ArrayList<>();        // [on, off)
        public final List<long[]> unlocked = new ArrayList<>();   // [hidden, shown)
        public final List<AppSpan> spans = new ArrayList<>();     // foreground spans
        public int unlockCount;
        public boolean hasEvents;
        public long from;
        public long to;
    }

    /** One stretch of time during which a package was in the foreground. */
    public static class AppSpan {
        public final String pkg;
        public final long start;
        public final long end;

        AppSpan(String pkg, long start, long end) {
            this.pkg = pkg;
            this.start = start;
            this.end = end;
        }
    }

    /** Per-hour breakdown of one day. */
    public static class HourScan {
        public final long[] screenOnMs = new long[24];
        public final long[] unlockedMs = new long[24];
        public final int[] unlockCount = new int[24];
        /** hour -> pkg -> {ms, first, last} */
        public final Map<Integer, Map<String, long[]>> apps = new HashMap<>();
        public boolean hasEvents;

        public Map<String, long[]> appsAt(int hour) {
            Map<String, long[]> m = apps.get(hour);
            return m == null ? new HashMap<String, long[]>() : m;
        }

        public long screenOnAt(int hour) {
            return screenOnMs[hour];
        }
    }

    /**
     * The single place that turns usage events into intervals.
     *
     * Everything else - the day totals, the 24-hour buckets, the live app list - is
     * derived from this one result, so
     *
     *     sum(hours) == day total
     *
     * holds by construction rather than because two implementations happen to agree.
     * An earlier bug came from exactly that: a second copy of this pairing drifted
     * and per-app time ended up larger than the day's screen-on time.
     */
    private IntervalScan collectIntervals(long from, long to) {
        IntervalScan out = new IntervalScan();
        out.from = from;
        out.to = to;
        UsageStatsManager m = usm();
        if (m == null) return out;

        UsageEvents ev = m.queryEvents(from, to);
        if (ev == null) return out;

        UsageEvents.Event e = new UsageEvents.Event();
        long onAt = -1;          // screen interactive start
        long unlockedAt = -1;    // keyguard hidden start
        boolean sawOff = false;
        List<long[]> lit = out.lit;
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
                    if (ts > unlockedAt) out.unlocked.add(new long[]{unlockedAt, ts});
                    unlockedAt = -1;
                }
            } else if (type == resumeType()) {
                String pkg = e.getPackageName();
                if (pkg == null) continue;
                // Single-window rule: when a different package reaches the front, any
                // package still marked resumed is no longer visible - it was paused,
                // finished or killed without an event we can see. Close those spans
                // here instead of letting them run to the end of the window.
                for (String other : new ArrayList<>(opStart.keySet())) {
                    if (other.equals(pkg)) continue;
                    Long st = opStart.remove(other);
                    refs.remove(other);
                    if (st != null && ts > st) out.spans.add(new AppSpan(other, st, ts));
                }
                Integer r = refs.get(pkg);
                int n = (r == null ? 0 : r) + 1;
                refs.put(pkg, n);
                if (n == 1) opStart.put(pkg, ts);
            } else if (type == pauseType()) {
                String pkg = e.getPackageName();
                if (pkg == null) continue;
                Integer r = refs.get(pkg);
                if (r == null || r <= 0) continue;
                int n = r - 1;
                if (n == 0) {
                    refs.remove(pkg);
                    Long st = opStart.remove(pkg);
                    if (st != null && ts > st) out.spans.add(new AppSpan(pkg, st, ts));
                } else {
                    refs.put(pkg, n);
                }
            }
        }

        // Close the trailing spans.
        if (onAt >= 0) {
            if (to > onAt) lit.add(new long[]{onAt, to});
            onAt = -1;
        }
        if (unlockedAt >= 0) {
            if (to > unlockedAt) out.unlocked.add(new long[]{unlockedAt, to});
            unlockedAt = -1;
        }

        long end = Math.min(to, now());
        for (Map.Entry<String, Long> en : opStart.entrySet()) {
            long st = en.getValue();
            if (end > st) out.spans.add(new AppSpan(en.getKey(), st, end));
        }
        return out;
    }

    // ------------------------------------------------------------- aggregation

    /** Whole-window totals, derived from the interval scan. */
    private DayScan aggregateDay(IntervalScan iv) {
        DayScan out = new DayScan();
        out.dayStart = iv.from;
        out.dayEnd = iv.to;
        out.hasEvents = iv.hasEvents;
        out.unlockCount = iv.unlockCount;
        for (long[] l : iv.lit) out.screenOnMs += Math.max(0, l[1] - l[0]);
        for (long[] u : iv.unlocked) out.unlockedMs += Math.max(0, u[1] - u[0]);
        for (AppSpan sp : iv.spans) {
            long ms = litMs(sp.start, sp.end, iv.lit, -1);
            long[] cur = out.apps.get(sp.pkg);
            if (cur == null) cur = new long[]{0, sp.start, sp.end};
            cur[0] += ms;
            if (cur[1] == 0 || sp.start < cur[1]) cur[1] = sp.start;
            if (sp.end > cur[2]) cur[2] = sp.end;
            out.apps.put(sp.pkg, cur);
        }
        return out;
    }

    /** The same intervals, bucketed into the 24 local hours of the window's day. */
    private HourScan aggregateHours(IntervalScan iv) {
        HourScan out = new HourScan();
        out.hasEvents = iv.hasEvents;
        for (long[] l : iv.lit) spread(out.screenOnMs, l[0], l[1]);
        for (long[] u : iv.unlocked) {
            spread(out.unlockedMs, u[0], u[1]);
            out.unlockCount[hourOf(u[0])]++;
        }
        for (AppSpan sp : iv.spans) {
            // Only the lit part counts; the remainder happened with the panel off.
            for (long[] l : iv.lit) {
                long a = Math.max(sp.start, l[0]);
                long b = Math.min(sp.end, l[1]);
                if (b > a) spreadApp(out, sp.pkg, a, b);
            }
        }
        return out;
    }

    /** Add [start, end) to a 24-slot array, splitting at every local hour boundary. */
    private static void spread(long[] out, long start, long end) {
        long t = start;
        while (t < end) {
            long segEnd = Math.min(end, nextHourBoundary(t));
            if (segEnd > t) out[hourOf(t)] += segEnd - t;
            t = segEnd;
        }
    }

    /** The same split, accumulating per package instead of into a plain array. */
    private static void spreadApp(HourScan out, String pkg, long start, long end) {
        long t = start;
        while (t < end) {
            long segEnd = Math.min(end, nextHourBoundary(t));
            if (segEnd > t) {
                int h = hourOf(t);
                Map<String, long[]> m = out.apps.get(h);
                if (m == null) {
                    m = new HashMap<>();
                    out.apps.put(h, m);
                }
                long[] cur = m.get(pkg);
                if (cur == null) cur = new long[]{0, t, segEnd};
                cur[0] += segEnd - t;
                if (cur[1] == 0 || t < cur[1]) cur[1] = t;
                if (segEnd > cur[2]) cur[2] = segEnd;
                m.put(pkg, cur);
            }
            t = segEnd;
        }
    }

    /**
     * Start of the next local hour after ts.
     *
     * Computed through Calendar because an hour is not always 3600 s (DST
     * transitions), so ts + 3_600_000 can skip or repeat a bucket.
     */
    private static long nextHourBoundary(long ts) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ts);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        c.add(Calendar.HOUR_OF_DAY, 1);
        long v = c.getTimeInMillis();
        return v > ts ? v : ts + 1;   // never stall on a degenerate clock change
    }

    /** Local hour (0..23) of a timestamp. */
    public static int hourOf(long ts) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ts);
        return c.get(Calendar.HOUR_OF_DAY);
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

            IntervalScan iv = collectIntervals(from, to);
            if (!iv.hasEvents) {
                // Nothing recoverable for this day. Mark the hourly side done so it is
                // not retried on every refresh, and leave existing rows untouched.
                if (!isToday) markHourDone(d);
                continue;
            }
            DayScan sc = aggregateDay(iv);
            HourScan hs = aggregateHours(iv);
            long hoursSum = 0;
            for (int h = 0; h < 24; h++) hoursSum += hs.screenOnMs[h];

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

                // Hourly rows, from the same interval scan, so the 24 buckets always
                // add up to the daily total written below.
                w.delete("hour_stat", "day=?", new String[]{d});
                w.delete("app_hour", "day=?", new String[]{d});
                for (int h = 0; h < 24; h++) {
                    ContentValues hv = new ContentValues();
                    hv.put("day", d);
                    hv.put("hour", h);
                    hv.put("screen_on_ms", hs.screenOnMs[h]);
                    hv.put("unlocked_ms", hs.unlockedMs[h]);
                    hv.put("unlock_count", hs.unlockCount[h]);
                    w.insertWithOnConflict("hour_stat", null, hv, SQLiteDatabase.CONFLICT_REPLACE);
                }
                for (Map.Entry<Integer, Map<String, long[]>> he : hs.apps.entrySet()) {
                    int h = he.getKey();
                    List<Map.Entry<String, long[]>> rows =
                            new ArrayList<>(he.getValue().entrySet());
                    Collections.sort(rows, new Comparator<Map.Entry<String, long[]>>() {
                        @Override public int compare(Map.Entry<String, long[]> a,
                                                     Map.Entry<String, long[]> b) {
                            return Long.compare(b.getValue()[0], a.getValue()[0]);
                        }
                    });
                    long tailMs = 0, tailFirst = 0, tailLast = 0;
                    int kept = 0;
                    for (Map.Entry<String, long[]> row : rows) {
                        long[] v = row.getValue();
                        if (v[0] <= 0) continue;
                        if (kept >= APPS_PER_HOUR) {
                            tailMs += v[0];
                            if (tailFirst == 0 || v[1] < tailFirst) tailFirst = v[1];
                            if (v[2] > tailLast) tailLast = v[2];
                            continue;
                        }
                        ContentValues av = new ContentValues();
                        av.put("day", d);
                        av.put("hour", h);
                        av.put("pkg", row.getKey());
                        av.put("total_ms", v[0]);
                        av.put("first_ts", v[1]);
                        av.put("last_ts", v[2]);
                        w.insertWithOnConflict("app_hour", null, av, SQLiteDatabase.CONFLICT_REPLACE);
                        kept++;
                    }
                    if (tailMs > 0) {
                        // Fold the overflow into one row rather than dropping it, so the
                        // hour's app total still reconciles with its screen-on time.
                        ContentValues av = new ContentValues();
                        av.put("day", d);
                        av.put("hour", h);
                        av.put("pkg", PKG_OTHER);
                        av.put("total_ms", tailMs);
                        av.put("first_ts", tailFirst);
                        av.put("last_ts", tailLast);
                        w.insertWithOnConflict("app_hour", null, av, SQLiteDatabase.CONFLICT_REPLACE);
                    }
                }
                ContentValues cv = new ContentValues();
                cv.put("day", d);
                cv.put("total_ms", sc.screenOnMs);
                cv.put("unlocked_ms", sc.unlockedMs);
                cv.put("unlock_count", sc.unlockCount);
                cv.put("app_count", sc.apps.size());
                cv.put("created_at", nowMs);
                cv.put("pair_ver", PAIR_VERSION);
                cv.put("hour_ver", HOUR_VERSION);
                w.insertWithOnConflict("day_total", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                w.setTransactionSuccessful();
                android.util.Log.i("ScreenTime", "day " + d
                        + " screenOn=" + sc.screenOnMs / 60000 + "min"
                        + " unlocked=" + sc.unlockedMs / 60000 + "min"
                        + " unlocks=" + sc.unlockCount
                        + " apps=" + sc.apps.size()
                        + " appSum=" + total / 60000 + "min"
                        + " hoursSum=" + hoursSum / 60000 + "min"
                        + (hoursSum != sc.screenOnMs ? "  (HOUR SUM MISMATCH)" : "")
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
                "SELECT 1 FROM day_total WHERE day=? AND created_at>=? AND pair_ver>=?"
                        + " AND hour_ver>=?",
                new String[]{day, String.valueOf(endOfDay), String.valueOf(PAIR_VERSION),
                        String.valueOf(HOUR_VERSION)});
        boolean b = c.moveToFirst();
        c.close();
        return b;
    }

    /**
     * Remember that this day cannot get hourly rows (its events are gone), so the
     * hourly side stops being retried. Only the version column is touched; totals
     * stay exactly as they were.
     */
    private void markHourDone(String day) {
        try {
            db.getWritableDatabase().execSQL(
                    "UPDATE day_total SET hour_ver=? WHERE day=? AND hour_ver<?",
                    new Object[]{Integer.valueOf(HOUR_VERSION), day,
                            Integer.valueOf(HOUR_VERSION)});
        } catch (Throwable ignore) {
        }
    }

    /** Stored screen-on total for a day, or -1 when the day has no row yet. */
    private long storedTotal(String day) {
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT total_ms FROM day_total WHERE day=?", new String[]{day});
        long v = c.moveToFirst() ? c.getLong(0) : -1;
        c.close();
        return v;
    }

    // ------------------------------------------------------------ hourly reads

    /**
     * Hourly breakdown for a day.
     *
     * Today is computed live from raw events so the current hour keeps growing; every
     * other day is read back from what refresh() archived. The result is empty
     * (hasEvents false, buckets zero) when the day has no hourly data, which is the
     * normal case for days older than this feature.
     */
    public HourScan hourScan(String day) {
        if (day != null && day.equals(today())) {
            long from = midnight(day);
            long to = Math.min(nextMidnight(day), now());
            HourScan live = scanHours(from, to);
            if (live.hasEvents) return live;
        }
        return storedHours(day);
    }

    /** True when hourly rows exist for the day (live for today, archived otherwise). */
    public boolean hasHourData(String day) {
        if (day != null && day.equals(today())) return true;
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT 1 FROM hour_stat WHERE day=? LIMIT 1", new String[]{day});
        boolean b = c.moveToFirst();
        c.close();
        return b;
    }

    /** Read the archived hourly tables back into a HourScan. */
    private HourScan storedHours(String day) {
        HourScan out = new HourScan();
        Cursor c = db.getReadableDatabase().rawQuery(
                "SELECT hour, screen_on_ms, unlocked_ms, unlock_count FROM hour_stat"
                        + " WHERE day=?", new String[]{day});
        while (c.moveToNext()) {
            int h = c.getInt(0);
            if (h < 0 || h > 23) continue;
            out.screenOnMs[h] = c.getLong(1);
            out.unlockedMs[h] = c.getLong(2);
            out.unlockCount[h] = c.getInt(3);
            out.hasEvents = true;
        }
        c.close();

        Cursor a = db.getReadableDatabase().rawQuery(
                "SELECT hour, pkg, total_ms, first_ts, last_ts FROM app_hour"
                        + " WHERE day=? ORDER BY hour ASC, total_ms DESC", new String[]{day});
        while (a.moveToNext()) {
            int h = a.getInt(0);
            if (h < 0 || h > 23) continue;
            Map<String, long[]> m = out.apps.get(h);
            if (m == null) {
                m = new LinkedHashMap<>();
                out.apps.put(h, m);
            }
            m.put(a.getString(1), new long[]{a.getLong(2), a.getLong(3), a.getLong(4)});
        }
        a.close();
        return out;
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
