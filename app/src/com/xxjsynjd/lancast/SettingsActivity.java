package com.xxjsynjd.lancast;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 列表式偏好设置（Termux:X11 的那种风格：一行一项，点开即改） */
public class SettingsActivity extends Activity {

    LinearLayout box;
    SharedPreferences sp;

    static final int BG = Color.rgb(18, 18, 18);
    static final int TX = Color.rgb(238, 238, 238);
    static final int SUB = Color.rgb(150, 150, 150);
    static final int DIV = Color.rgb(48, 48, 48);

    static final String[] MODES = {"拉伸铺满", "保持比例（黑边）", "原始像素 1:1"};
    static final String[] ROTS = {"0°", "90°", "180°", "270°"};

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("lancast", MODE_PRIVATE);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        sv.addView(box);
        setContentView(sv);
        build();
    }

    void build() {
        box.removeAllViews();
        header("LanCast 接收端", "只接收，不发送 · 端口与画面参数");

        addRow("设备名", sp.getString("name", Build.MODEL), new View.OnClickListener() {
            public void onClick(View v) { input("设备名", "name", sp.getString("name", Build.MODEL), false); }
        });
        addRow("监听端口", String.valueOf(sp.getInt("port", 15999)), new View.OnClickListener() {
            public void onClick(View v) { input("监听端口", "port", String.valueOf(sp.getInt("port", 15999)), true); }
        });
        addRow("画面模式", MODES[sp.getInt("mode", 0)], new View.OnClickListener() {
            public void onClick(View v) { choose("画面模式", "mode", MODES, sp.getInt("mode", 0)); }
        });
        addRow("画面旋转", ROTS[sp.getInt("rot", 0)], new View.OnClickListener() {
            public void onClick(View v) { choose("画面旋转", "rot", ROTS, sp.getInt("rot", 0)); }
        });
        addRow("音量", sp.getInt("vol", 100) + " / 100", new View.OnClickListener() {
            public void onClick(View v) { input("音量 0-100", "vol", String.valueOf(sp.getInt("vol", 100)), true); }
        });
        addRow("音画延迟补偿", sp.getInt("adelay", 0) + " ms（正=压音频，负=补静音）", new View.OnClickListener() {
            public void onClick(View v) { input("补偿毫秒（-1000~1000）", "adelay", String.valueOf(sp.getInt("adelay", 0)), true); }
        });
        addRow("显示状态条", sp.getBoolean("status", true) ? "开" : "关", new View.OnClickListener() {
            public void onClick(View v) { toggle("status", sp.getBoolean("status", true)); }
        });
        addRow("Debug 调试字幕（收包/音频统计）", sp.getBoolean("debugosd", false) ? "开" : "关", new View.OnClickListener() {
            public void onClick(View v) { toggle("debugosd", sp.getBoolean("debugosd", false)); }
        });
        addRow("断线自动重连", sp.getBoolean("reconn", true) ? "开" : "关", new View.OnClickListener() {
            public void onClick(View v) { toggle("reconn", sp.getBoolean("reconn", true)); }
        });
        addRow("局域网可见（供插件扫描）", sp.getBoolean("visible", true) ? "开" : "关", new View.OnClickListener() {
            public void onClick(View v) { toggle("visible", sp.getBoolean("visible", true)); }
        });
        addRow("显示缩放（Termux:X11 的 scaled）", sp.getInt("scale", 100) + " %", new View.OnClickListener() {
            public void onClick(View v) { input("缩放百分比 50-200", "scale", String.valueOf(sp.getInt("scale", 100)), true); }
        });
        addRow("跟随屏幕方向自适应", sp.getBoolean("fitorient", false) ? "开（忽略旋转项）" : "关（用上面的旋转值）", new View.OnClickListener() {
            public void onClick(View v) { toggle("fitorient", sp.getBoolean("fitorient", false)); }
        });
        addRow("返回时进入画中画（PiP）", sp.getBoolean("pip", false) ? "开" : "关", new View.OnClickListener() {
            public void onClick(View v) { toggle("pip", sp.getBoolean("pip", false)); }
        });
        addRow("沉浸式全屏（隐藏状态栏/导航栏）", sp.getBoolean("immersive", false) ? "开" : "关", new View.OnClickListener() {
            public void onClick(View v) { toggle("immersive", sp.getBoolean("immersive", false)); }
        });
        addRow("启动守护程序（LanGuard 已无桌面图标）", "点一下把它拉到前台运行", new View.OnClickListener() {
            public void onClick(View v) {
                try {
                    android.content.Intent i = new android.content.Intent();
                    i.setClassName("com.xxjsynjd.languard", "com.xxjsynjd.languard.LanGuardService");
                    if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
                    android.widget.Toast.makeText(SettingsActivity.this, "守护已拉起", android.widget.Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    android.widget.Toast.makeText(SettingsActivity.this, "守护没装或拉不起来：" + e.getClass().getSimpleName(), android.widget.Toast.LENGTH_LONG).show();
                }
            }
        });
        addRow("检查更新", "当前版本 " + verName() + "（从 GitHub Releases 查）", new View.OnClickListener() {
            public void onClick(View v) { checkUpdate(); }
        });
        addRow("恢复默认", "全部参数回到出厂值", new View.OnClickListener() {
            public void onClick(View v) {
                sp.edit().clear().apply();
                build();
            }
        });
    }

    void header(String t, String s) {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.VERTICAL);
        h.setPadding(32, 40, 32, 24);
        TextView tt = new TextView(this);
        tt.setText(t);
        tt.setTextColor(TX);
        tt.setTextSize(24);
        h.addView(tt);
        TextView ss = new TextView(this);
        ss.setText(s);
        ss.setTextColor(SUB);
        ss.setTextSize(13);
        ss.setPadding(0, 8, 0, 0);
        h.addView(ss);
        box.addView(h);
    }

    void addRow(String title, String sub, View.OnClickListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(40, 24, 40, 24);
        row.setBackgroundColor(BG);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(TX);
        t.setTextSize(17);
        row.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(SUB);
        s.setTextSize(13);
        s.setPadding(0, 6, 0, 0);
        row.addView(s);
        row.setOnClickListener(l);
        box.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View d = new View(this);
        d.setBackgroundColor(DIV);
        box.addView(d, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
    }

    void input(final String title, final String key, String cur, boolean numeric) {
        final EditText et = new EditText(this);
        et.setText(cur);
        et.setTextColor(TX);
        et.setBackgroundColor(Color.rgb(38, 38, 38));
        et.setPadding(20, 14, 20, 14);
        if (numeric) et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(et)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String v = et.getText().toString().trim();
                        if (key.equals("name")) sp.edit().putString(key, v).apply();
                        else sp.edit().putInt(key, parseInt(v)).apply();
                        build();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    int parseInt(String s) {
        try { return Integer.parseInt(s.replace("ms", "").trim()); } catch (Exception e) { return 0; }
    }

    void choose(final String title, final String key, final String[] items, final int cur) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setSingleChoiceItems(items, cur, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        sp.edit().putInt(key, which).apply();
                        d.dismiss();
                        build();
                    }
                })
                .show();
    }

    String verName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { return "?"; }
    }

    void show(String t, String m) {
        new AlertDialog.Builder(this).setTitle(t).setMessage(m).setPositiveButton("好", null).show();
    }

    void checkUpdate() {
        final AlertDialog d = new AlertDialog.Builder(this).setTitle("检查更新")
                .setMessage("正在查询 GitHub Releases…").setCancelable(true).show();
        new Thread(new Runnable() {
            public void run() {
                String lt = null;
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                            new java.net.URL("https://api.github.com/repos/xxjsynjd/LanCast/releases/latest").openConnection();
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(8000);
                    c.setRequestProperty("User-Agent", "LanCast");
                    if (c.getResponseCode() == 200) {
                        java.io.BufferedReader br = new java.io.BufferedReader(
                                new java.io.InputStreamReader(c.getInputStream()));
                        StringBuilder sb = new StringBuilder();
                        String l;
                        while ((l = br.readLine()) != null) sb.append(l);
                        br.close();
                        java.util.regex.Matcher m = java.util.regex.Pattern
                                .compile("LanCast-Receiver-([0-9.]+)\\.apk").matcher(sb.toString());
                        if (m.find()) lt = m.group(1);
                    }
                } catch (Exception ignored) {}
                final String latest = lt;
                runOnUiThread(new Runnable() {
                    public void run() {
                        d.dismiss();
                        final String cur = verName();
                        if (latest == null) {
                            show("检查失败", "拿不到更新信息，检查网络后重试。");
                        } else if (compare(latest, cur) > 0) {
                            new AlertDialog.Builder(SettingsActivity.this)
                                    .setTitle("发现新版本 " + latest)
                                    .setMessage("当前 " + cur + "，远端 " + latest + "。")
                                    .setPositiveButton("去下载", new DialogInterface.OnClickListener() {
                                        public void onClick(DialogInterface dd, int w) {
                                            startActivity(new android.content.Intent(
                                                    android.content.Intent.ACTION_VIEW,
                                                    android.net.Uri.parse("https://github.com/xxjsynjd/LanCast/releases/latest")));
                                        }
                                    })
                                    .setNegativeButton("稍后", null)
                                    .show();
                        } else {
                            show("已是最新", "当前 " + cur + "，远端 " + latest + "。");
                        }
                    }
                });
            }
        }, "upd").start();
    }

    /** 数字版本比较：1.0.5 > 1.0.4 */
    int compare(String a, String b) {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = 0, q = 0;
            try { p = i < x.length ? Integer.parseInt(x[i]) : 0; } catch (Exception ignored) {}
            try { q = i < y.length ? Integer.parseInt(y[i]) : 0; } catch (Exception ignored) {}
            if (p != q) return p - q;
        }
        return 0;
    }

    void toggle(String key, boolean cur) {
        sp.edit().putBoolean(key, !cur).apply();
        build();
    }
}
