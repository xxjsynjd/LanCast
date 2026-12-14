package com.xxjsynjd.lancast.remote;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * 圆盘式方向键：四个方向扇区 + 中间圆形确定键。
 * 按下即发指令，抬起复位；中心按下高亮。
 */
public class Dpad extends View {

    public interface OnKey {
        void onKey(String k);
    }

    private OnKey cb;
    private Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int pressed = -1;   // 0上 1右 2下 3左 4中间
    private float cx, cy, r;

    public Dpad(android.content.Context c, OnKey k) {
        super(c);
        cb = k;
    }

    float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    @Override
    protected void onDraw(Canvas c) {
        cx = getWidth() / 2f;
        cy = getHeight() / 2f;
        r = Math.min(cx, cy) - dp(4);

        // 底盘
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF1E1E22);
        c.drawCircle(cx, cy, r, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(1.5f));
        p.setColor(0xFF3A3A42);
        c.drawCircle(cx, cy, r, p);

        // 四个扇区
        for (int i = 0; i < 4; i++) {
            boolean on = pressed == i;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(on ? dp(2.5f) : dp(1f));
            p.setColor(on ? 0xFF4DB6AC : 0xFF2C2C33);
            float start = -135 + i * 90;
            RectF oval = new RectF(cx - r + dp(10), cy - r + dp(10), cx + r - dp(10), cy + r - dp(10));
            c.drawArc(oval, start, 90, false, p);
        }

        // 箭头
        for (int i = 0; i < 4; i++) {
            boolean on = pressed == i;
            p.setStyle(Paint.Style.FILL);
            p.setColor(on ? 0xFFB2DFDB : 0xFFCFCFD6);
            drawArrow(c, i, r * 0.62f);
        }

        // 中心确定键
        float cr = r * 0.28f;
        p.setStyle(Paint.Style.FILL);
        p.setColor(pressed == 4 ? 0xFF4DB6AC : 0xFF2A2A31);
        c.drawCircle(cx, cy, cr, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(1.2f));
        p.setColor(pressed == 4 ? 0xFFFFFFFF : 0xFF45454E);
        c.drawCircle(cx, cy, cr, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFFFFFFFF);
        p.setTextSize(dp(16));
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText("确定", cx, cy + dp(6), p);
    }

    void drawArrow(Canvas c, int i, float d) {
        float sx = cx, sy = cy;
        float half = dp(11), len = dp(16);
        Path path = new Path();
        if (i == 0) {           // 上
            sy = cy - d;
            path.moveTo(sx, sy - len);
            path.lineTo(sx - half, sy + half * 0.6f);
            path.lineTo(sx + half, sy + half * 0.6f);
        } else if (i == 2) {    // 下
            sy = cy + d;
            path.moveTo(sx, sy + len);
            path.lineTo(sx - half, sy - half * 0.6f);
            path.lineTo(sx + half, sy - half * 0.6f);
        } else if (i == 3) {    // 左
            sx = cx - d;
            path.moveTo(sx - len, sy);
            path.lineTo(sx + half * 0.6f, sy - half);
            path.lineTo(sx + half * 0.6f, sy + half);
        } else {                // 右
            sx = cx + d;
            path.moveTo(sx + len, sy);
            path.lineTo(sx - half * 0.6f, sy - half);
            path.lineTo(sx - half * 0.6f, sy + half);
        }
        path.close();
        c.drawPath(path, p);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE: {
                int z = zone(e.getX(), e.getY());
                if (z != pressed) { pressed = z; invalidate(); }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                int z = zone(e.getX(), e.getY());
                pressed = -1;
                invalidate();
                if (z >= 0 && cb != null) {
                    if (z == 0) cb.onKey("UP");
                    else if (z == 1) cb.onKey("RIGHT");
                    else if (z == 2) cb.onKey("DOWN");
                    else if (z == 3) cb.onKey("LEFT");
                    else cb.onKey("OK");
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                pressed = -1;
                invalidate();
                return true;
        }
        return true;
    }

    int zone(float x, float y) {
        float dx = x - cx, dy = y - cy;
        float d = (float) Math.hypot(dx, dy);
        if (d > r) return -1;
        if (d <= r * 0.30f) return 4;
        if (Math.abs(dy) > Math.abs(dx)) return dy < 0 ? 0 : 2;
        return dx > 0 ? 1 : 3;
    }
}
