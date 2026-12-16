package com.xxjsynjd.lancast.remote;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 遥控面板（按键式，单向发信号，数值由大屏算完回传）：
 *   发：MENU / BACK / UP / DOWN / LEFT / RIGHT / OK / INPUT:AUTO|MANUAL
 *       BR+ BR- / CT+ CT- / VOL+ VOL-（只发「加一档」这个动作，具体加到多少由接收端决定并夹在合法范围内）
 *   收：ACK|cmd|值 —— 值就是接收端调完之后真实的亮度/对比度/音量/输入源
 *       NAK|cmd    —— 大屏不认这条
 *       REMOTE_OK|名|ip|视频端口|版本|亮度|对比度|音量|输入源 —— 握手
 * 所有 UDP 发送都走后台队列：Android 禁止主线程碰网络（上一版就是死在这条
 * NetworkOnMainThreadException 上，滑杆拖到底一个包都没发出去）。
 */
public class RemoteActivity extends Activity implements Dpad.OnKey {

    String ip = "127.0.0.1";
    String name = "大屏";
    String ver = "";
    int port = 15996;
    DatagramSocket sock;
    final LinkedBlockingQueue<String> out = new LinkedBlockingQueue<String>();

    TextView status, sub, srcBtn;
    TextView vBr, vCt, vVol;
    boolean auto = true;
    volatile boolean run = true;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ip = getIntent().getStringExtra("ip");
        name = getIntent().getStringExtra("name");
        if (ip == null) ip = "127.0.0.1";
        if (name == null) name = "大屏";

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0F0F12);
        root.setPadding(dp(14), dp(8), dp(14), dp(14));

        // 顶部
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
        TextView t = new TextView(this);
        t.setText(name);
        t.setTextColor(Color.WHITE);
        t.setTextSize(16);
        sub = new TextView(this);
        sub.setText(ip + " · 遥控 " + port);
        sub.setTextColor(0xFF8A8A95);
        sub.setTextSize(11);
        names.addView(t);
        names.addView(sub);
        top.addView(names, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sc = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        sc.addView(body, new LinearLayout.LayoutParams(-1, -2));
        root.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));

        Dpad dpad = new Dpad(this, this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, dp(268));
        dlp.setMargins(0, dp(8), 0, dp(8));
        body.addView(dpad, dlp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        rlp.setMargins(dp(3), 0, dp(3), 0);
        row.addView(btn("菜单", new View.OnClickListener() {
            public void onClick(View v) { send("MENU"); }
        }), rlp);
        row.addView(btn("返回键", new View.OnClickListener() {
            public void onClick(View v) { send("BACK"); }
        }), rlp);
        srcBtn = btn("输入源：自动", new View.OnClickListener() {
            public void onClick(View v) { send(auto ? "INPUT:MANUAL" : "INPUT:AUTO"); }
        });
        row.addView(srcBtn, rlp);
        body.addView(row, new LinearLayout.LayoutParams(-1, -2));

        // 三组按键：只发 ±一档，真实值由回执刷新
        vBr = keyRow(body, "亮度", "BR");
        vCt = keyRow(body, "对比度", "CT");
        vVol = keyRow(body, "音量", "VOL");

        status = new TextView(this);
        status.setText("正在握手 …");
        status.setTextColor(0xFF6E6E79);
        status.setTextSize(11);
        status.setPadding(0, dp(10), 0, 0);
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
        setTitle("LanCast 遥控器");

        new Thread(new Runnable() { public void run() { sendLoop(); } }, "rc-send").start();
        new Thread(new Runnable() { public void run() { recvLoop(); } }, "rc-recv").start();
        send("REMOTE?");
    }

    /** 一组「−  当前值  ＋」，返回中间那个数值 TextView */
    TextView keyRow(LinearLayout parent, String label, final String base) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, dp(12), 0, 0);

        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(0xFFCFCFD6);
        l.setTextSize(14);
        head.addView(l, new LinearLayout.LayoutParams(0, -2, 1f));

        Button minus = btn("−", new View.OnClickListener() {
            public void onClick(View v) { send(base + "-"); }
        });
        Button plus = btn("＋", new View.OnClickListener() {
            public void onClick(View v) { send(base + "+"); }
        });

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(64), dp(42));
        blp.setMargins(dp(4), 0, dp(4), 0);
        TextView val = new TextView(this);
        val.setText("--");
        val.setTextColor(Color.WHITE);
        val.setTextSize(15);
        val.setGravity(Gravity.CENTER);
        head.addView(minus, blp);
        head.addView(val, new LinearLayout.LayoutParams(dp(58), dp(42)));
        head.addView(plus, blp);
        parent.addView(head, new LinearLayout.LayoutParams(-1, -2));
        return val;
    }

    @Override
    protected void onDestroy() {
        run = false;
        try { if (sock != null) sock.close(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    Button btn(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setOnClickListener(l);
        return b;
    }

    void send(String cmd) { out.offer(cmd); }

    void sendLoop() {
        try { sock = new DatagramSocket(); } catch (Exception e) {
            ui("打不开本机 UDP：" + e);
            return;
        }
        while (run) {
            String c;
            try { c = out.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (Exception e) { continue; }
            if (c == null) continue;
            try {
                byte[] d = c.getBytes();
                sock.send(new DatagramPacket(d, d.length, InetAddress.getByName(ip), port));
            } catch (Exception e) {
                final String m = "发送失败：" + e;
                runOnUiThread(new Runnable() { public void run() { status.setText(m); } });
            }
        }
    }

    void recvLoop() {
        byte[] buf = new byte[512];
        while (run) {
            if (sock == null) { sleep(100); continue; }
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                sock.setSoTimeout(500);
                sock.receive(p);
            } catch (Exception e) {
                continue;
            }
            final String r = new String(p.getData(), 0, p.getLength()).trim();
            runOnUiThread(new Runnable() { public void run() { onReply(r); } });
        }
    }

    void sleep(int ms) {
        try { Thread.sleep(ms); } catch (Exception ignored) {}
    }

    void ui(final String s) {
        runOnUiThread(new Runnable() { public void run() { status.setText(s); } });
    }

    void onReply(String r) {
        if (status == null) return;
        if (r.startsWith("REMOTE_OK|")) {
            String[] f = r.split("\\|");
            if (f.length >= 5) ver = f[4];
            if (f.length > 5) vBr.setText(f[5].trim());
            if (f.length > 6) vCt.setText(f[6].trim());
            if (f.length > 7) vVol.setText(f[7].trim());
            if (f.length > 8) auto = "AUTO".equals(f[8].trim());
            srcBtn.setText("输入源：" + (auto ? "自动" : "手动"));
            sub.setText(ip + " · 遥控 " + port + (ver.isEmpty() ? "" : " · 版本 " + ver));
            status.setText("已连接 · 亮度 " + vBr.getText() + " / 对比度 " + vCt.getText()
                    + " / 音量 " + vVol.getText());
            return;
        }
        if (r.startsWith("ACK|")) {
            String[] f = r.split("\\|");
            String cmd = f.length > 1 ? f[1].trim() : "";
            String val = f.length > 2 ? f[2].trim() : "";
            applyValue(cmd, val);
            status.setText("✓ " + cmd + (val.isEmpty() ? "" : " → " + val));
            return;
        }
        if (r.startsWith("NAK|")) {
            status.setText("✗ 大屏不认这条：" + r.substring(4));
            return;
        }
        status.setText(r);
    }

    /** 回执里带的新值直接写进界面，不在手机上自己算 */
    void applyValue(String cmd, String val) {
        if (val.isEmpty()) return;
        if (cmd.startsWith("BR")) vBr.setText(val);
        else if (cmd.startsWith("CT")) vCt.setText(val);
        else if (cmd.startsWith("VOL")) vVol.setText(val);
        else if (cmd.startsWith("INPUT")) {
            auto = "AUTO".equals(val);
            srcBtn.setText("输入源：" + (auto ? "自动" : "手动"));
        }
    }

    @Override
    public void onKey(String k) { send(k); }
}
