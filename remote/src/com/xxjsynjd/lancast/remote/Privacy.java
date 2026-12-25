package com.xxjsynjd.lancast.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 首次启动的隐私政策闸门。
 * 未同意时界面留空、不联网、不启动任何服务；同意后写入偏好并重建界面。
 * 万一本类自身出错，退回系统原生 AlertDialog，保证「能弹出、能点同意」。
 */
public final class Privacy {

    private static final String SP = "lancast.privacy";
    private static final String KEY = "agreed_ver";
    private static final int VER = 1;

    private Privacy() {}

    public static boolean agreed(Context c) {
        return c.getSharedPreferences(SP, Context.MODE_PRIVATE).getInt(KEY, 0) >= VER;
    }

    private static void markAgreed(Context c) {
        c.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putInt(KEY, VER).apply();
    }

    public static void gate(final Activity act) {
        try {
            show(act);
        } catch (Throwable t) {
            fallback(act);
        }
    }

    private static final String BODY =
            "LanCast 是纯局域网工具：用手机遥控同一 Wi-Fi 下的 LanCast 接收端，"
          + "全程在同一 Wi-Fi 内点对点传输，不经过任何服务器，不上传、不在云端留存。\n\n"
          + "本应用没有账号体系，没有广告、统计、崩溃上报等第三方 SDK。\n\n"
          + "申请以下权限，且只在对应功能被使用时才生效：\n"
          + "· 网络访问（INTERNET）—— 在同一局域网内发现接收端并发送遥控指令\n"
          + "· 查看网络状态（ACCESS_NETWORK_STATE）—— 判断是否在同一局域网，连不上时给出提示\n"
          + "· 读取 Wi-Fi 状态（ACCESS_WIFI_STATE）—— 在局域网内发现可被遥控的接收端\n\n"
          + "在您同意之前，本应用不发起任何网络连接、不启动任何后台服务、不读写任何文件。";

    private static void show(final Activity act) {
        float dp = act.getResources().getDisplayMetrics().density;

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * dp);
        box.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(act);
        title.setText("隐私政策");
        title.setTextSize(20);
        title.setTextColor(0xFFFFFFFF);
        box.addView(title);

        TextView body = new TextView(act);
        body.setText(BODY);
        body.setTextSize(13);
        body.setTextColor(0xFFC8C8CE);
        body.setPadding(0, (int) (10 * dp), 0, (int) (8 * dp));
        body.setLineSpacing(4 * dp, 1f);
        box.addView(body);

        TextView more = new TextView(act);
        more.setText("查看完整《LanCast 隐私政策》");
        more.setTextSize(13);
        more.setTextColor(0xFF7FA6FF);
        more.setPadding(0, (int) (4 * dp), 0, (int) (12 * dp));
        more.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { showFullText(act); }
        });
        box.addView(more);

        ScrollView scroll = new ScrollView(act) {
            @Override protected void onMeasure(int w, int h) {
                int max = (int) (act.getResources().getDisplayMetrics().heightPixels * 0.62f);
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
            }
        };
        scroll.setBackgroundColor(0xFF15161C);
        scroll.addView(box, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(act)
                .setView(scroll)
                .setCancelable(false)
                .setPositiveButton("同意并继续", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        markAgreed(act);
                        act.recreate();
                    }
                })
                .setNegativeButton("不同意并退出", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        act.finishAffinity();
                    }
                })
                .show();
    }

    /** 离线看完整条款：直接加载包内 assets/privacy.html */
    public static void showFullText(final Activity act) {
        WebView wv = new WebView(act);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(false);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        wv.setBackgroundColor(Color.WHITE);
        wv.loadUrl("file:///android_asset/privacy.html");

        new AlertDialog.Builder(act)
                .setView(wv)
                .setPositiveButton("关闭", null)
                .show();
    }

    private static void fallback(final Activity act) {
        new AlertDialog.Builder(act)
                .setTitle("隐私政策")
                .setMessage("LanCast 是纯局域网工具，画面与声音只在同一 Wi-Fi 内点对点传输，"
                        + "不上传、不经服务器。本应用无账号、无广告与统计 SDK。\n\n"
                        + "同意前不联网、不启动服务。")
                .setCancelable(false)
                .setPositiveButton("同意并继续", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        markAgreed(act);
                        act.recreate();
                    }
                })
                .setNegativeButton("不同意并退出", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        act.finishAffinity();
                    }
                })
                .show();
    }
}
