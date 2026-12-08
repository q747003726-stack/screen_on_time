package cn.local.screentime;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Detail for one calendar day.
 *
 * Two states, driven by the hour chart:
 *   nothing selected -> the whole day's app ranking (same content as before)
 *   an hour selected  -> that hour's screen-on figures and app usage
 *
 * Tapping the highlighted bar again, or any blank area, clears the selection.
 */
public class DayDetailActivity extends Activity {

    public static final String EXTRA_DAY = "day";

    private UsageRepo repo;
    private Labels labels;
    private String day;

    private HourChartView chart;
    private TextView totalView;
    private TextView subtitle;
    private TextView hint;
    private LinearLayout content;

    private UsageRepo.HourScan hours;
    private List<UsageRepo.AppUse> dayApps = new ArrayList<>();
    private int selectedHour = -1;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        day = getIntent() != null ? getIntent().getStringExtra(EXTRA_DAY) : null;
        if (day == null) day = UsageRepo.today();

        repo = new UsageRepo(this);
        labels = new Labels(this);

        setContentView(buildUi());
        load();
    }

    // ------------------------------------------------------------------- UI

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#FAFAFA"));
        int pad = dp(16);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(pad, pad, pad, dp(4));

        Button back = new Button(this);
        back.setText("‹");
        back.setTextSize(22);
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        bar.addView(back);

        LinearLayout headCol = new LinearLayout(this);
        headCol.setOrientation(LinearLayout.VERTICAL);
        headCol.setPadding(dp(8), 0, 0, 0);

        TextView h = new TextView(this);
        h.setText(Fmt.dayLabel(day));
        h.setTextSize(18);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setTextColor(Color.parseColor("#202124"));
        headCol.addView(h);

        // The headline figure gets its own, clearly larger line: it is the number
        // people open this screen for.
        totalView = new TextView(this);
        totalView.setText("读取中…");
        totalView.setTextSize(24);
        totalView.setTypeface(Typeface.DEFAULT_BOLD);
        totalView.setTextColor(Color.parseColor("#202124"));
        totalView.setPadding(0, dp(2), 0, 0);
        headCol.addView(totalView);

        subtitle = new TextView(this);
        subtitle.setText("");
        subtitle.setTextSize(14);
        subtitle.setTextColor(Color.parseColor("#5F6368"));
        subtitle.setPadding(0, dp(3), 0, 0);
        headCol.addView(subtitle);

        bar.addView(headCol, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);

        ScrollView sc = new ScrollView(this);
        sc.setBackgroundColor(Color.parseColor("#FAFAFA"));
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(pad, 0, pad, pad);

        chart = new HourChartView(this);
        chart.setListener(new HourChartView.Listener() {
            @Override public void onHourClick(int hour) {
                selectedHour = hour;
                chart.setSelected(hour);
                render();
            }
            @Override public void onBlankClick() {
                selectedHour = -1;
                chart.clearSelection();
                render();
            }
        });
        page.addView(chart, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(130)));

        hint = new TextView(this);
        hint.setTextSize(12);
        hint.setTextColor(Color.parseColor("#9AA0A6"));
        hint.setPadding(0, dp(6), 0, dp(8));
        page.addView(hint);

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        // An empty tap anywhere in the lower area clears the hour selection, which is
        // the "click blank space to go back" gesture.
        content.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (selectedHour >= 0) {
                    selectedHour = -1;
                    chart.clearSelection();
                    render();
                }
            }
        });
        page.addView(content);

        sc.addView(page);
        root.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Keep content clear of the status bar / camera cut-out.
        Insets.apply(this, root);
        return root;
    }

    // ----------------------------------------------------------------- data

    private void load() {
        new Thread(new Runnable() {
            @Override public void run() {
                final UsageRepo.HourScan hs = repo.hourScan(day);
                final List<UsageRepo.AppUse> apps = day.equals(UsageRepo.today())
                        ? repo.liveApps(day) : repo.appsOf(day);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        hours = hs;
                        dayApps = apps != null ? apps : new ArrayList<UsageRepo.AppUse>();
                        chart.setData(hs.screenOnMs);
                        render();
                    }
                });
            }
        }).start();
    }

    // --------------------------------------------------------------- render

    private void render() {
        long total = 0, unlocked = 0;
        int unlocks = 0;
        if (hours != null) {
            for (int i = 0; i < 24; i++) {
                total += hours.screenOnMs[i];
                unlocked += hours.unlockedMs[i];
                unlocks += hours.unlockCount[i];
            }
        }
        if (total <= 0) total = repo.totalOf(day);

        totalView.setText("亮屏 " + Fmt.dur(total));
        subtitle.setText("解锁后 " + Fmt.dur(unlocked) + " · 解锁 " + unlocks + " 次");

        content.removeAllViews();
        if (selectedHour < 0) {
            hint.setText(hours != null && hours.hasEvents
                    ? "点击柱子查看该小时的明细"
                    : "");
            renderDay();
        } else {
            hint.setText("点击空白处，或再次点击该柱子，返回全天");
            renderHour(selectedHour);
        }
    }

    /** Whole-day app ranking, the default state. */
    private void renderDay() {
        if (hours != null && !hours.hasEvents) {
            TextView t = new TextView(this);
            t.setText("该日期没有分时段数据（系统只保留最近约 2 天的逐条事件）。");
            t.setTextSize(12);
            t.setTextColor(Color.parseColor("#8A8A8A"));
            t.setPadding(0, dp(4), 0, dp(10));
            content.addView(t);
        }

        content.addView(sectionTitle("全天应用"));

        if (dayApps.isEmpty()) {
            content.addView(note("这一天没有应用使用记录。"));
            return;
        }
        long sum = 0;
        for (UsageRepo.AppUse a : dayApps) sum += a.ms;

        for (UsageRepo.AppUse a : dayApps) {
            content.addView(appRow(a.pkg, a.ms, a.firstTs, a.lastTs, sum, true));
        }
    }

    /** One hour's figures plus the apps used during it. */
    private void renderHour(int hour) {
        long screenOn = hours != null ? hours.screenOnMs[hour] : 0;
        long unlocked = hours != null ? hours.unlockedMs[hour] : 0;
        int unlocks = hours != null ? hours.unlockCount[hour] : 0;

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, dp(2), 0, dp(6));

        TextView t = new TextView(this);
        t.setText(String.format(java.util.Locale.US, "%02d:00 – %02d:00", hour, (hour + 1) % 24));
        t.setTextSize(18);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(Color.parseColor("#202124"));
        head.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView allDay = new TextView(this);
        allDay.setText("返回全天 ›");
        allDay.setTextSize(13);
        allDay.setTextColor(Color.parseColor("#1A73E8"));
        allDay.setPadding(dp(8), dp(6), 0, dp(6));
        allDay.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                selectedHour = -1;
                chart.clearSelection();
                render();
            }
        });
        head.addView(allDay);
        content.addView(head);

        TextView stats = new TextView(this);
        stats.setText("亮屏 " + Fmt.dur(screenOn) + "\n解锁后 " + Fmt.dur(unlocked)
                + " · 解锁 " + unlocks + " 次");
        stats.setTextSize(15);
        stats.setTextColor(Color.parseColor("#3C4043"));
        stats.setLineSpacing(dp(3), 1f);
        stats.setPadding(0, 0, 0, dp(8));
        content.addView(stats);

        if (screenOn <= 0) {
            content.addView(note("这一小时屏幕未点亮。"));
            return;
        }

        Map<String, long[]> apps = hours != null ? hours.appsAt(hour)
                : new java.util.HashMap<String, long[]>();
        List<Map.Entry<String, long[]>> rows = new ArrayList<>(apps.entrySet());
        Collections.sort(rows, new Comparator<Map.Entry<String, long[]>>() {
            @Override public int compare(Map.Entry<String, long[]> a,
                                         Map.Entry<String, long[]> b) {
                return Long.compare(b.getValue()[0], a.getValue()[0]);
            }
        });

        long appSum = 0;
        for (Map.Entry<String, long[]> e : rows) {
            long ms = e.getValue()[0];
            if (ms <= 0) continue;
            appSum += ms;
            content.addView(appRow(e.getKey(), ms, e.getValue()[1], e.getValue()[2],
                    screenOn, true));
        }

        // Everything the screen was on without a foreground app: lock screen, launcher,
        // the notification shade. Shown explicitly so the column adds up.
        long residual = screenOn - appSum;
        if (residual > 0) {
            content.addView(appRow(null, residual, 0, 0, screenOn, false));
        }
    }

    // ---------------------------------------------------------------- pieces

    private TextView sectionTitle(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(14);
        t.setTextColor(Color.parseColor("#5F6368"));
        t.setPadding(0, dp(10), 0, dp(4));
        return t;
    }

    private TextView note(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(14);
        t.setTextColor(Color.parseColor("#5F6368"));
        t.setPadding(0, dp(6), 0, dp(10));
        return t;
    }

    /**
     * One app row. `pkg` null means the "no app in the foreground" residual row, and
     * {@link UsageRepo#PKG_OTHER} is the bucket holding an unusually busy hour's tail.
     */
    private View appRow(String pkg, long ms, long first, long last, long base, boolean showRange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        String name;
        Drawable icon = null;
        if (pkg == null) {
            name = "锁屏 / 桌面";
        } else if (UsageRepo.PKG_OTHER.equals(pkg)) {
            name = "其他应用";
        } else {
            name = labels.name(pkg);
            icon = labels.icon(pkg);
        }

        if (icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            int s = dp(34);
            row.addView(iv, new LinearLayout.LayoutParams(s, s));
        } else {
            View spacer = new View(this);
            int s = dp(34);
            row.addView(spacer, new LinearLayout.LayoutParams(s, s));
        }

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(10), 0, dp(8), 0);

        TextView nm = new TextView(this);
        nm.setText(name);
        nm.setTextSize(16);
        nm.setTextColor(pkg == null
                ? Color.parseColor("#8A8A8A") : Color.parseColor("#202124"));
        nm.setMaxLines(1);
        col.addView(nm);

        int pct = base > 0 ? (int) Math.round(100.0 * ms / base) : 0;
        TextView pm = new TextView(this);
        pm.setText(showRange && first > 0 && last > 0
                ? pct + "%  ·  " + Fmt.hhmm(first) + "–" + Fmt.hhmm(last)
                : pct + "%");
        pm.setTextSize(12);
        pm.setTextColor(Color.parseColor("#8A8A8A"));
        pm.setPadding(0, dp(1), 0, 0);
        col.addView(pm);

        row.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tv = new TextView(this);
        tv.setText(Fmt.dur(ms));
        tv.setTextSize(17);
        tv.setTextColor(Color.parseColor("#202124"));
        row.addView(tv);

        return row;
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
