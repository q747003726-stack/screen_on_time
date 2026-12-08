package cn.local.screentime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * 24 vertical bars, one per hour of a local day.
 *
 * Bar height uses an absolute scale where a full hour of screen-on fills the chart,
 * so two different days can be compared directly instead of each chart being
 * normalised to its own maximum.
 *
 * Tapping a column selects that hour; tapping the already-selected column clears the
 * selection, which is how the host screen returns to the whole-day view.
 */
public class HourChartView extends View {

    public interface Listener {
        void onHourClick(int hour);
        void onBlankClick();
    }

    private final long[] values = new long[24];
    private int selected = -1;
    private Listener listener;

    private final Paint pBar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBarSel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBarEmpty = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGrid = new Paint(Paint.ANTI_ALIAS_FLAG);

    public HourChartView(Context c) { super(c); init(); }
    public HourChartView(Context c, AttributeSet a) { super(c, a); init(); }

    private void init() {
        pBar.setColor(Color.parseColor("#7BAF8E"));
        pBarSel.setColor(Color.parseColor("#1A73E8"));
        pBarEmpty.setColor(Color.parseColor("#DADCE0"));
        pGrid.setColor(Color.parseColor("#E8EAED"));
        pGrid.setStrokeWidth(dp(1));
        pTxt.setTextAlign(Paint.Align.CENTER);
        pTxt.setTextSize(dp(9));
        pTxt.setColor(Color.parseColor("#5F6368"));
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    public void setListener(Listener l) { this.listener = l; }

    public void setSelected(int hour) { selected = hour; invalidate(); }

    public int getSelected() { return selected; }

    public void clearSelection() { selected = -1; invalidate(); }

    /** values[hour] = screen-on milliseconds during that hour. */
    public void setData(long[] src) {
        for (int i = 0; i < 24; i++) values[i] = (src != null && i < src.length) ? src[i] : 0;
        invalidate();
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int h = MeasureSpec.getSize(hSpec);
        if (h == 0) h = (int) dp(130);
        setMeasuredDimension(MeasureSpec.getSize(wSpec), h);
    }

    @Override
    protected void onDraw(Canvas cv) {
        int w = getWidth(), h = getHeight();
        float padBottom = dp(19), padTop = dp(10);
        float slot = w / 24f;
        float barW = Math.max(dp(3), slot * 0.66f);
        float base = h - padBottom;
        float usable = base - padTop;

        cv.drawLine(0, base, w, base, pGrid);

        for (int i = 0; i < 24; i++) {
            float cx = slot * i + slot / 2f;
            long v = values[i];
            float fraction = Math.min(1f, v / 3600000f);   // 60 minutes fills the chart
            float bh = usable * fraction;

            if (v <= 0 && i != selected) {
                // keep a faint hairline so an unused hour is still legible
                cv.drawRect(new RectF(cx - barW / 2f, base - dp(1.5f),
                        cx + barW / 2f, base), pBarEmpty);
                continue;
            }
            RectF r = new RectF(cx - barW / 2f, base - Math.max(bh, dp(1.5f)),
                    cx + barW / 2f, base);
            cv.drawRoundRect(r, dp(3), dp(3), i == selected ? pBarSel : pBar);
        }

        for (int i = 0; i < 24; i += 3) {
            float cx = slot * i + slot / 2f;
            cv.drawText(String.valueOf(i), cx, h - dp(4), pTxt);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() != MotionEvent.ACTION_UP || listener == null) return true;
        int slotIdx = (int) (e.getX() / (getWidth() / 24f));
        if (slotIdx < 0 || slotIdx > 23) {
            listener.onBlankClick();
        } else if (slotIdx == selected) {
            listener.onBlankClick();     // tapping the highlighted hour goes back
        } else {
            listener.onHourClick(slotIdx);
        }
        return true;
    }
}
