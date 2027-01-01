package com.wifirecorder.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.util.List;
import java.util.Locale;

/** Dòng thời gian nhiều track: thước, sóng âm, con trỏ, đầu phát. */
public class TimelineView extends View {
    interface Listener {
        void onCursorChanged(long frame);

        void onTrackSelected(StudioTrack t);
    }

    private StudioProject project;
    private StudioEngine engine;
    private Listener listener;
    StudioTrack selected;
    long cursor;
    double spp = 512;        // số khung trên mỗi pixel
    double x0;               // khung ở mép trái vùng sóng âm
    float y0;                // cuộn dọc (px)

    private final float dp;
    private final float headerW, rulerH, trackH;
    private final Paint fill = new Paint();
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final GestureDetector gestures;
    private final ScaleGestureDetector scaler;

    public TimelineView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        dp = ctx.getResources().getDisplayMetrics().density;
        headerW = 92 * dp;
        rulerH = 26 * dp;
        trackH = 78 * dp;
        text.setTextSize(12 * dp);
        gestures = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                handleTap(e.getX(), e.getY());
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                zoomFit();
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                x0 = Math.max(0, x0 + dx * spp);
                float maxY = Math.max(0, rulerH + rows() * trackH - getHeight());
                y0 = Math.max(0, Math.min(maxY, y0 + dy));
                invalidate();
                return true;
            }
        });
        scaler = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                zoomAround(d.getScaleFactor(), d.getFocusX());
                return true;
            }
        });
    }

    void bind(StudioProject p, StudioEngine e, Listener l) {
        project = p;
        engine = e;
        listener = l;
        selected = null;
        cursor = 0;
        x0 = 0;
        y0 = 0;
        invalidate();
    }

    private int rows() {
        int n = project == null ? 0 : project.snapshot().size();
        return n + (engine != null && engine.isRecording() ? 1 : 0);
    }

    private float waveW() {
        return Math.max(1, getWidth() - headerW);
    }

    float xOf(long frame) {
        return headerW + (float) ((frame - x0) / spp);
    }

    long frameAt(float x) {
        return Math.max(0, Math.round(x0 + (x - headerW) * spp));
    }

    // ------------------------------------------------------------------ phóng to
    void zoomAround(float factor, float focusX) {
        double anchor = x0 + Math.max(0, focusX - headerW) * spp;
        spp = Math.max(8, Math.min(48000 * 20, spp / factor));
        x0 = Math.max(0, anchor - Math.max(0, focusX - headerW) * spp);
        invalidate();
    }

    void zoomFit() {
        if (project == null) return;
        long len = Math.max(project.length(), project.sampleRate * 10L);
        spp = Math.max(8, len / (waveW() * 0.95));
        x0 = 0;
        invalidate();
    }

    void ensureVisible(long frame) {
        float x = xOf(frame);
        if (x < headerW || x > getWidth() - 8 * dp) {
            x0 = Math.max(0, frame - waveW() * 0.1 * spp);
        }
    }

    // ------------------------------------------------------------------ chạm
    private void handleTap(float x, float y) {
        if (project == null || (engine != null && engine.isRecording())) return;
        if (y < rulerH) {
            setCursorInternal(frameAt(Math.max(headerW, x)));
            return;
        }
        int row = (int) ((y - rulerH + y0) / trackH);
        List<StudioTrack> ts = project.snapshot();
        StudioTrack t = row >= 0 && row < ts.size() ? ts.get(row) : null;
        if (t != selected) {
            selected = t;
            if (listener != null) listener.onTrackSelected(t);
        }
        if (x >= headerW) setCursorInternal(frameAt(x));
        invalidate();
    }

    private void setCursorInternal(long f) {
        cursor = f;
        if (listener != null) listener.onCursorChanged(f);
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        scaler.onTouchEvent(ev);
        if (!scaler.isInProgress()) gestures.onTouchEvent(ev);
        return true;
    }

    // ------------------------------------------------------------------ vẽ
    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        c.drawColor(Color.rgb(64, 66, 74));
        if (project == null) return;
        int rate = project.sampleRate;
        List<StudioTrack> ts = project.snapshot();
        boolean rec = engine != null && engine.isRecording();

        // ---- các track
        c.save();
        c.clipRect(0, rulerH, w, h);
        for (int i = 0; i < ts.size() + (rec ? 1 : 0); i++) {
            float top = rulerH + i * trackH - y0;
            if (top > h || top + trackH < rulerH) continue;
            if (i < ts.size()) drawTrack(c, ts.get(i), top, w);
            else drawRecording(c, top, w);
        }
        c.restore();

        // ---- thước thời gian
        fill.setColor(Color.rgb(232, 234, 238));
        c.drawRect(0, 0, w, rulerH, fill);
        text.setColor(Color.rgb(60, 60, 70));
        text.setTextSize(11 * dp);
        double pxPerSec = rate / spp;
        double[] steps = {0.01, 0.02, 0.05, 0.1, 0.2, 0.5, 1, 2, 5, 10, 15, 30, 60, 120, 300, 600};
        double major = 600;
        for (double s : steps) {
            if (s * pxPerSec >= 70 * dp) {
                major = s;
                break;
            }
        }
        double t0 = x0 / rate, t1 = (x0 + waveW() * spp) / rate;
        line.setColor(Color.rgb(90, 90, 100));
        line.setStrokeWidth(1);
        for (double t = Math.floor(t0 / major) * major; t <= t1; t += major) {
            float x = xOf(Math.round(t * rate));
            if (x < headerW) continue;
            c.drawLine(x, rulerH - 9 * dp, x, rulerH, line);
            String lbl = major >= 1 ? String.format(Locale.US, "%d:%02d", (int) t / 60, (int) t % 60)
                    : String.format(Locale.US, "%.2f", t);
            c.drawText(lbl, x + 3 * dp, 13 * dp, text);
        }
        fill.setColor(Color.rgb(210, 213, 220));
        c.drawRect(0, 0, headerW, rulerH, fill);
        text.setColor(Color.rgb(80, 80, 90));
        c.drawText(StudioMath.formatTime(length(), rate, false), 6 * dp, 17 * dp, text);

        // ---- con trỏ và đầu phát
        float cx = xOf(cursor);
        if (cx >= headerW) {
            line.setColor(Color.WHITE);
            line.setStrokeWidth(1.5f * dp);
            c.drawLine(cx, 0, cx, h, line);
        }
        long ph = engine == null ? -1 : engine.playPosition();
        if (ph >= 0) {
            float px = xOf(ph);
            if (px >= headerW) {
                line.setColor(Color.rgb(60, 220, 90));
                line.setStrokeWidth(2 * dp);
                c.drawLine(px, 0, px, h, line);
            }
        }
    }

    private long length() {
        long len = project.length();
        if (engine != null && engine.isRecording()) len = Math.max(len, engine.liveStart + engine.recordedFrames());
        return len;
    }

    private void drawHeader(Canvas c, float top, String name, String badges, boolean sel, int color) {
        fill.setColor(sel ? Color.rgb(196, 208, 240) : Color.rgb(226, 228, 233));
        c.drawRect(0, top, headerW, top + trackH, fill);
        fill.setColor(color);
        c.drawRect(0, top, 4 * dp, top + trackH, fill);
        text.setColor(Color.rgb(30, 30, 40));
        text.setTextSize(12 * dp);
        text.setFakeBoldText(true);
        CharSequence n = TextUtils.ellipsize(name, text, headerW - 12 * dp, TextUtils.TruncateAt.END);
        c.drawText(n, 0, n.length(), 8 * dp, top + 18 * dp, text);
        text.setFakeBoldText(false);
        text.setTextSize(10.5f * dp);
        text.setColor(Color.rgb(90, 90, 100));
        c.drawText(badges, 8 * dp, top + 36 * dp, text);
    }

    private void drawTrack(Canvas c, StudioTrack t, float top, int w) {
        int rate = project.sampleRate;
        boolean sel = t == selected;
        float bottom = top + trackH - 2 * dp;
        String badges = (t.channels == 2 ? "Stereo" : "Mono")
                + (t.mute ? " · Tắt" : "") + (t.solo ? " · Solo" : "");
        float x1 = Math.max(headerW, xOf(t.offset)), x2 = Math.min(w, xOf(t.end()));
        // nền làn
        fill.setColor(sel ? Color.rgb(84, 88, 102) : Color.rgb(74, 77, 88));
        c.drawRect(headerW, top, w, bottom, fill);
        if (x2 > x1) {
            fill.setColor(t.mute ? Color.rgb(150, 150, 155) : (sel ? Color.rgb(232, 238, 255) : Color.rgb(246, 247, 250)));
            c.drawRect(x1, top + 2 * dp, x2, bottom, fill);
            int wave = t.mute ? Color.rgb(110, 110, 115) : Color.rgb(50, 60, 200);
            line.setColor(wave);
            line.setStrokeWidth(1);
            float mid = (top + bottom) / 2, half = (bottom - top) / 2 - 4 * dp;
            for (float x = x1; x < x2; x += 1) {
                long f0 = Math.round(x0 + (x - headerW) * spp) - t.offset;
                float p = t.peakBetween(f0, f0 + (long) Math.ceil(spp));
                float hh = Math.max(0.5f, p * half);
                c.drawLine(x, mid - hh, x, mid + hh, line);
            }
        }
        drawHeader(c, top, t.name, badges, sel, t.solo ? Color.rgb(230, 170, 30) : Color.rgb(90, 110, 220));
        text.setTextSize(10 * dp);
        text.setColor(Color.rgb(110, 110, 120));
        if (t.gainDb != 0) c.drawText(String.format(Locale.US, "%+.1f dB", t.gainDb), 8 * dp, top + 52 * dp, text);
        if (t.recOffset != Long.MIN_VALUE && t.offset != t.recOffset) {
            c.drawText(String.format(Locale.US, "Đã dịch %+.0f ms", StudioMath.framesToMs(t.offset - t.recOffset, rate)),
                    8 * dp, top + 66 * dp, text);
        }
    }

    private void drawRecording(Canvas c, float top, int w) {
        float bottom = top + trackH - 2 * dp;
        fill.setColor(Color.rgb(90, 60, 64));
        c.drawRect(headerW, top, w, bottom, fill);
        long start = engine.liveStart;
        int count = engine.livePeakCount;
        byte[] peaks = engine.livePeaks;
        float x1 = Math.max(headerW, xOf(start));
        float x2 = Math.min(w, xOf(start + (long) count * StudioTrack.PEAK_BLOCK));
        fill.setColor(Color.rgb(255, 236, 236));
        if (x2 > x1) c.drawRect(x1, top + 2 * dp, x2, bottom, fill);
        line.setColor(Color.rgb(200, 30, 30));
        line.setStrokeWidth(1);
        float mid = (top + bottom) / 2, half = (bottom - top) / 2 - 4 * dp;
        for (float x = x1; x < x2; x += 1) {
            long f0 = Math.round(x0 + (x - headerW) * spp) - start;
            int b0 = (int) Math.max(0, f0 / StudioTrack.PEAK_BLOCK);
            int b1 = (int) Math.min(count, Math.max(b0 + 1, (f0 + (long) spp) / StudioTrack.PEAK_BLOCK));
            int mx = 0;
            for (int i = b0; i < b1 && i < peaks.length; i++) mx = Math.max(mx, peaks[i]);
            float hh = Math.max(0.5f, mx / 127f * half);
            c.drawLine(x, mid - hh, x, mid + hh, line);
        }
        drawHeader(c, top, "● Đang ghi", StudioMath.formatTime((long) count * StudioTrack.PEAK_BLOCK,
                project.sampleRate, false), false, Color.rgb(220, 40, 40));
    }
}
