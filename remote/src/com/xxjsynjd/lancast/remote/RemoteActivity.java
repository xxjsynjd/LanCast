package com.xxjsynjd.lancast.remote;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/** 遥控面板：圆盘方向键 + 确定、菜单/输入源、亮度/对比度/音量。 */
public class RemoteActivity extends Activity implements Dpad.OnKey {

    String ip = "127.0.0.1";
    String name = "大屏";
    int port = 15996;
    DatagramSocket sock;
    TextView status;
    TextView srcBtn;
    boolean auto = true;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ip = getIntent().getStringExtra("ip");
        name = getIntent().getStringExtra("name");
        if (ip == null) ip = "127.0.0.1";
        if (name == null) name = "大屏";

        try { sock = new DatagramSocket(); } catch (Exception ignored) {}

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0F0F12);
        int pad = dp(14);
        root.setPadding(pad, dp(8), pad, pad);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        Button back = new Button(this);
        back.setText("←");
        back.setAllCaps(false);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        top.addView(back, new LinearLayout.LayoutParams(dp(54), dp(42)));

        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(dp(10), 0, 0, 0);
        TextView t1 = new TextView(this);
        t1.setText(name);
        t1.setTextColor(Color.WHITE);
        t1.setTextSize(16);
        names.addView(t1);
        TextView t2 = new TextView(this);
        t2.setText(ip + " · 遥控 " + port);
        t2.setTextColor(0xFF8A8A95);
        t2.setTextSize(11);
        names.addView(t2);
        top.addView(names, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        // 圆盘
        Dpad dpad = new Dpad(this, this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, 0, 1f);
        dlp.setMargins(0, dp(8), 0, dp(8));
        root.addView(dpad, dlp);

        // 菜单 / 输入源 / 返回
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button menu = btn("菜单", new View.OnClickListener() {
            public void onClick(View v) { send("MENU"); }
        });
        srcBtn = btn("输入源：自动", new View.OnClickListener() {
            public void onClick(View v) {
                auto = !auto;
                srcBtn.setText("输入源：" + (auto ? "自动" : "手动"));
                send(auto ? "INPUT:AUTO" : "INPUT:MANUAL");
            }
        });
        Button bback = btn("返回键", new View.OnClickListener() {
            public void onClick(View v) { send("BACK"); }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        blp.setMargins(dp(3), 0, dp(3), 0);
        row.addView(menu, blp);
        row.addView(srcBtn, new LinearLayout.LayoutParams(0, dp(44), 1.4f));
        row.addView(bback, blp);
        root.addView(row, new LinearLayout.LayoutParams(-1, -2));

        // 三条加减键：全部 ±10 步进，真实值由大屏底部提示条显示
        root.addView(stepper("亮度", "BR"));
        root.addView(stepper("对比度", "CT"));
        root.addView(stepper("音量", "VOL"));

        status = new TextView(this);
        status.setText("已连接遥控通道，方向键直接打向大屏 OSD");
        status.setTextColor(0xFF6E6E79);
        status.setTextSize(11);
        status.setPadding(0, dp(8), 0, 0);
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
    }

    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    LinearLayout stepper(String label, final String base) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(0, dp(5), 0, dp(5));

        Button minus = stepBtn("−", new View.OnClickListener() {
            public void onClick(View v) { send(base + "-"); }
        });
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(0xFFCFCFD6);
        l.setTextSize(15);
        l.setGravity(Gravity.CENTER);
        Button plus = stepBtn("+", new View.OnClickListener() {
            public void onClick(View v) { send(base + "+"); }
        });

        box.addView(minus, new LinearLayout.LayoutParams(dp(76), dp(52)));
        box.addView(l, new LinearLayout.LayoutParams(0, -2, 1f));
        box.addView(plus, new LinearLayout.LayoutParams(dp(76), dp(52)));
        return box;
    }

    Button stepBtn(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(22);
        b.setOnClickListener(l);
        return b;
    }

    Button btn(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setOnClickListener(l);
        return b;
    }

    void send(String cmd) {
        if (sock == null) return;
        try {
            byte[] d = cmd.getBytes();
            sock.send(new DatagramPacket(d, d.length, InetAddress.getByName(ip), port));
            if (status != null) status.setText("已发送：" + cmd);
        } catch (Exception e) {
            if (status != null) status.setText("发送失败：" + e);
        }
    }

    @Override
    public void onKey(String k) { send(k); }

    @Override
    protected void onDestroy() {
        try { if (sock != null) sock.close(); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
