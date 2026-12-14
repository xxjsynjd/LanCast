package com.xxjsynjd.lancast;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * 接收端自带的 OSD 菜单：手机遥控器按「菜单」弹出，方向键在行间移动，左右调值，确定确认。
 * 纯自绘，不依赖任何 XML 资源。
 */
public class Osd extends View {

    public interface Host {
        int brightness(); void setBrightness(int v);
        int contrast(); void setContrast(int v);
        int volume(); void setVolume(int v);
        boolean autoInput(); void setAutoInput(boolean a);
        String infoText();
    }

    static final String[] ITEMS = {"亮度", "对比度", "音量", "输入源", "关于"};

    Host host;
    boolean open;
    int sel;
    String hint;
    long hintAt;
    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    public Osd(Context c, Host h) {
        super(c);
        host = h;
        p.setTypeface(null);
    }

    float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    public boolean isOpen() { return open; }

    /** 指令入口：UP/DOWN/LEFT/RIGHT/OK/MENU/BACK */
    public boolean action(String a) {
        if (a == null) return false;
        if (a.equals("MENU")) { open = !open; invalidate(); return true; }
        if (a.equals("BACK")) { open = false; invalidate(); return true; }
        if (!open) {
            showHint("菜单已关闭 · 按「菜单」打开");
            return false;
        }
        if (a.equals("UP")) { sel = Math.max(0, sel - 1); invalidate(); return true; }
        if (a.equals("DOWN")) { sel = Math.min(ITEMS.length - 1, sel + 1); invalidate(); return true; }
        if (a.equals("LEFT")) { step(-1); return true; }
        if (a.equals("RIGHT")) { step(+1); return true; }
        if (a.equals("OK")) {
            if (sel == 3) { host.setAutoInput(!host.autoInput()); invalidate(); }
            else step(+1);
            return true;
        }
        return false;
    }

    void step(int d) {
        if (host == null) return;
        if (sel == 0) host.setBrightness(clamp(host.brightness() + d * 10, 0, 200));
        else if (sel == 1) host.setContrast(clamp(host.contrast() + d * 10, 0, 200));
        else if (sel == 2) host.setVolume(clamp(host.volume() + d * 10, 0, 100));
        else if (sel == 3) host.setAutoInput(d > 0);
        invalidate();
    }

    static int clamp(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

    void showHint(String s) { flash(s); }

    /** 底部提示条：遥控器调亮度/对比度/音量时闪一下，2.2 秒后消失 */
    public void flash(String s) {
        hint = s;
        hintAt = System.currentTimeMillis();
        invalidate();
        postInvalidateDelayed(2300);
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (host == null) return;

        if (hint != null && System.currentTimeMillis() - hintAt < 2200) {
            drawHint(c, hint);
        }
        if (!open) return;

        int w = getWidth(), h = getHeight();
        float pw = Math.min(w * 0.58f, dp(380));
        float ph = dp(300);
        float left = w - pw - dp(20);
        float top = (h - ph) / 2f;
        RectF panel = new RectF(left, top, left + pw, top + ph);

        p.setStyle(Paint.Style.FILL);
        p.setColor(0xCC101010);
        c.drawRoundRect(panel, dp(12), dp(12), p);

        p.setColor(0xFFFFFFFF);
        p.setTextSize(dp(17));
        p.setStyle(Paint.Style.FILL);
        c.drawText("画面设置", left + dp(20), top + dp(32), p);

        float rowH = dp(46);
        float y0 = top + dp(56);

        for (int i = 0; i < ITEMS.length; i++) {
            float ry = y0 + i * rowH;
            boolean on = i == sel;
            if (on) {
                p.setColor(0x33FFFFFF);
                RectF r = new RectF(left + dp(8), ry - dp(2), left + pw - dp(8), ry + rowH - dp(6));
                c.drawRoundRect(r, dp(8), dp(8), p);
            }
            p.setColor(on ? 0xFFFFFFFF : 0xFFCCCCCC);
            p.setTextSize(dp(16));
            c.drawText(ITEMS[i], left + dp(22), ry + dp(26), p);

            String val;
            if (i == 0) val = host.brightness() + "%";
            else if (i == 1) val = host.contrast() + "%";
            else if (i == 2) val = host.volume() + "%";
            else if (i == 3) val = host.autoInput() ? "自动" : "手动";
            else val = "";
            if (!val.isEmpty()) {
                p.setTextAlign(Paint.Align.RIGHT);
                c.drawText(val, left + pw - dp(22), ry + dp(26), p);
                p.setTextAlign(Paint.Align.LEFT);
            }
        }

        // 值条
        int selVal = sel == 0 ? host.brightness() : sel == 1 ? host.contrast()
                : sel == 2 ? host.volume() : -1;
        if (selVal >= 0) {
            float bx = left + dp(22), bw = pw - dp(110), by = y0 + sel * rowH + dp(32);
            p.setColor(0x44FFFFFF);
            c.drawRoundRect(new RectF(bx, by, bx + bw, by + dp(6)), dp(3), dp(3), p);
            p.setColor(0xFF43A047);
            c.drawRoundRect(new RectF(bx, by, bx + bw * (selVal / (sel == 2 ? 100f : 200f)), by + dp(6)),
                    dp(3), dp(3), p);
        }

        if (sel == 4) {
            p.setColor(0xFFAAAAAA);
            p.setTextSize(dp(13));
            String[] lines = host.infoText().split("\n");
            float iy = y0 + 4 * rowH + dp(18);
            for (String l : lines) {
                c.drawText(l, left + dp(22), iy, p);
                iy += dp(20);
            }
        }

        p.setColor(0xFF888888);
        p.setTextSize(dp(12));
        c.drawText("菜单：开/关   方向：选择/调整   确定：确认", left + dp(20), top + ph - dp(14), p);
    }

    void drawHint(Canvas c, String s) {
        p.setTextSize(dp(19));
        p.setColor(0xFFFFFFFF);
        float tw = p.measureText(s);
        float w = tw + dp(56), h = dp(52);
        float left = (getWidth() - w) / 2f, top = getHeight() - dp(110);
        p.setColor(0xE6000000);
        c.drawRoundRect(new RectF(left, top, left + w, top + h), dp(12), dp(12), p);
        p.setColor(0xFF43A047);
        c.drawRoundRect(new RectF(left + dp(14), top + dp(38), left + dp(14) + (w - dp(28)) * 0.0f,
                top + dp(42)), dp(2), dp(2), p);
        p.setColor(0xFFFFFFFF);
        c.drawText(s, left + dp(28), top + dp(34), p);
    }
}
