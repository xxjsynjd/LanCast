package com.xxjsynjd.lancast;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 仿投影仪 / 电视的输入源信息框，左上角弹出：
 *   [HDMI 图标]   设备名
 *                分辨率
 *                画面时钟
 *
 * 行为学的是电视/投影仪：出现几秒后自己淡出，不是常驻角标。
 * 调试字幕（设置里的 Debug OSD）打开时改成常驻，并且多一行统计。
 */
public class Banner extends View {

    static final int HOLD_MS = 4200;
    static final int FADE_MS = 380;

    final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint bd = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint name = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint res = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint clk = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint dbg = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Paint ic = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Path hdmi = new Path();
    final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    String dev = "";
    String size = "";
    String extra = null;

    final Handler h = new Handler(Looper.getMainLooper());
    final Runnable tick = new Runnable() {
        public void run() {
            if (getVisibility() == VISIBLE) {
                invalidate();
                h.postDelayed(this, 500);
            }
        }
    };
    final Runnable hideRun = new Runnable() {
        public void run() {
            animate().alpha(0f).setDuration(FADE_MS).withEndAction(new Runnable() {
                public void run() {
                    setVisibility(GONE);
                    h.removeCallbacks(tick);
                }
            }).start();
        }
    };

    public Banner(Context c) {
        super(c);
        bg.setColor(0xE60C0C0C);
        bg.setStyle(Paint.Style.FILL);
        bd.setColor(0x33FFFFFF);
        bd.setStyle(Paint.Style.STROKE);
        bd.setStrokeWidth(dp(1));

        name.setColor(Color.WHITE);
        name.setTextSize(dp(16));
        name.setFakeBoldText(true);

        res.setColor(0xFFE0E0E0);
        res.setTextSize(dp(13));

        clk.setColor(0xFFA8A8A8);
        clk.setTextSize(dp(13));
        clk.setTypeface(android.graphics.Typeface.MONOSPACE);

        dbg.setColor(0xFF9C9C9C);
        dbg.setTextSize(dp(11));

        ic.setColor(0xFFF0F0F0);
        ic.setStyle(Paint.Style.FILL);
        buildHdmi();
        setAlpha(1f);
        setVisibility(GONE);
    }

    float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    void buildHdmi() {
        hdmi.reset();
        hdmi.moveTo(0.00f, 0.00f);
        hdmi.lineTo(1.00f, 0.00f);
        hdmi.lineTo(1.00f, 0.26f);
        hdmi.lineTo(0.85f, 1.00f);
        hdmi.lineTo(0.15f, 1.00f);
        hdmi.lineTo(0.00f, 0.26f);
        hdmi.close();
    }

    public void setInfo(String device, int w, int hh, String extraLine) {
        dev = device == null ? "" : device;
        size = w + "×" + hh;
        extra = extraLine;
        requestLayout();
        invalidate();
    }

    /** 弹出（模拟电视切源信息条），persist=true 表示常驻不淡出（调试字幕模式） */
    public void popup(boolean persist) {
        h.removeCallbacks(hideRun);
        h.removeCallbacks(tick);
        setAlpha(1f);
        setVisibility(VISIBLE);
        h.post(tick);
        if (!persist) h.postDelayed(hideRun, HOLD_MS);
    }

    public boolean showing() { return getVisibility() == VISIBLE; }

    float iconW() { return dp(30); }
    float iconH() { return dp(21); }
    float pad() { return dp(12); }
    float gap() { return dp(12); }
    float lineGap() { return dp(2); }

    float textWidth() {
        float w = Math.max(name.measureText(dev), res.measureText(size));
        w = Math.max(w, clk.measureText("00:00:00"));
        if (extra != null) w = Math.max(w, dbg.measureText(extra));
        return w;
    }

    float stackHeight() {
        float hline = name.getTextSize() + lineGap() + res.getTextSize()
                + lineGap() + clk.getTextSize();
        if (extra != null) hline += lineGap() + dbg.getTextSize();
        return Math.max(hline, iconH());
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = (int) Math.ceil(pad() * 2 + iconW() + gap() + textWidth());
        int hh = (int) Math.ceil(pad() * 2 + stackHeight());
        setMeasuredDimension(w, hh);
    }

    @Override
    protected void onDraw(Canvas cv) {
        float p = pad();
        RectF r = new RectF(0, 0, getWidth(), getHeight());
        cv.drawRoundRect(r, dp(5), dp(5), bg);
        RectF rin = new RectF(r);
        rin.inset(dp(0.5f), dp(0.5f));
        cv.drawRoundRect(rin, dp(5), dp(5), bd);

        // 图标垂直居中
        float iw = iconW(), ih = iconH();
        float top = (getHeight() - ih) / 2f;
        int save = cv.save();
        cv.translate(p, top);
        cv.scale(iw, ih);
        cv.drawPath(hdmi, ic);
        cv.restoreToCount(save);

        // 右侧三行（竖排，像电视切源的输入信息）
        float x = p + iw + gap();
        float y = p + name.getTextSize();
        cv.drawText(dev, x, y, name);
        y += lineGap() + res.getTextSize();
        cv.drawText(size, x, y, res);
        y += lineGap() + clk.getTextSize();
        cv.drawText(fmt.format(new Date()), x, y, clk);
        if (extra != null) {
            y += lineGap() + dbg.getTextSize();
            cv.drawText(extra, x, y, dbg);
        }
    }
}
