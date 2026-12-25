package com.xxjsynjd.lancast.remote;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 遥控器第一步：找到局域网里可被遥控的大屏（接收端 UDP 15996 应答 REMOTE?）。 */
public class MainActivity extends Activity {

    static final int PORT = 15996;
    LinearLayout list;
    TextView status;
    Button scan;
    Map<String, String> found = new LinkedHashMap<String, String>(); // ip -> name

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        /* 首次启动先过隐私政策：同意前留空页、不搜设备、不发任何请求 */
        if (!Privacy.agreed(this)) {
            TextView blank = new TextView(this);
            blank.setBackgroundColor(0xFF0F0F12);
            setContentView(blank);
            Privacy.gate(this);
            return;
        }
        getWindow().setStatusBarColor(0xFF0F0F12);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0F0F12);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("LanCast 遥控器");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        root.addView(title, lp(-1, -2));

        TextView sub = new TextView(this);
        sub.setText("选择要遥控的视频输出设备");
        sub.setTextColor(0xFF9A9AA5);
        sub.setTextSize(13);
        sub.setPadding(0, dp(6), 0, dp(14));
        root.addView(sub, lp(-1, -2));

        scan = new Button(this);
        scan.setText("搜索设备");
        scan.setAllCaps(false);
        scan.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startScan(); }
        });
        root.addView(scan, lp(-1, dp(46)));

        status = new TextView(this);
        status.setText("");
        status.setTextColor(0xFF9A9AA5);
        status.setTextSize(12);
        status.setPadding(0, dp(10), 0, dp(6));
        root.addView(status, lp(-1, -2));

        ScrollView sc = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        sc.addView(list, lp(-1, -2));
        root.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
        setTitle("LanCast 遥控器");
        startScan();
    }

    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    LinearLayout.LayoutParams lp(int w, int h) { return new LinearLayout.LayoutParams(w, h); }

    void startScan() {
        if (!found.isEmpty()) { found.clear(); render(); }
        status.setText("正在搜索 …");
        new Thread(new Runnable() {
            public void run() {
                DatagramSocket s = null;
                try {
                    s = new DatagramSocket();
                    s.setBroadcast(true);
                    s.setSoTimeout(600);
                    byte[] q = "REMOTE?".getBytes();
                    for (InetAddress a : bcasts()) {
                        try { s.send(new DatagramPacket(q, q.length, a, PORT)); } catch (Exception ignored) {}
                    }
                    long t0 = System.currentTimeMillis();
                    byte[] buf = new byte[256];
                    while (System.currentTimeMillis() - t0 < 3000) {
                        try {
                            DatagramPacket p = new DatagramPacket(buf, buf.length);
                            s.receive(p);
                            String r = new String(p.getData(), 0, p.getLength()).trim();
                            if (!r.startsWith("REMOTE_OK|")) continue;
                            String[] f = r.split("\\|");
                            String name = f.length > 1 ? f[1] : "未命名";
                            String ip = f.length > 2 ? f[2] : p.getAddress().getHostAddress();
                            synchronized (found) { found.put(ip, name); }
                        } catch (Exception ignored) {}
                    }
                } catch (Exception e) {
                    final String m = e.toString();
                    runOnUiThread(new Runnable() { public void run() { status.setText("搜索失败：" + m); } });
                    return;
                } finally {
                    if (s != null) s.close();
                }
                runOnUiThread(new Runnable() {
                    public void run() {
                        render();
                        status.setText(found.isEmpty() ? "没找到设备（大屏上确认接收端已启动、同一局域网）"
                                : ("找到 " + found.size() + " 台"));
                    }
                });
            }
        }, "scan").start();
    }

    List<InetAddress> bcasts() {
        List<InetAddress> out = new ArrayList<InetAddress>();
        try { out.add(InetAddress.getByName("255.255.255.255")); } catch (Exception ignored) {}
        try {
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all.hasMoreElements()) {
                NetworkInterface ni = all.nextElement();
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    byte[] raw = a.getAddress();
                    raw[0] = (byte) 255; // 粗算 /24 广播，够用
                    raw[1] = (byte) 255;
                    raw[2] = (byte) 255;
                    try { out.add(InetAddress.getByAddress(raw)); } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    void render() {
        list.removeAllViews();
        synchronized (found) {
            for (final Map.Entry<String, String> e : found.entrySet()) {
                TextView t = new TextView(this);
                t.setText(e.getValue() + "\n" + e.getKey());
                t.setTextColor(Color.WHITE);
                t.setTextSize(16);
                t.setBackgroundColor(0xFF1B1B20);
                t.setPadding(dp(16), dp(14), dp(16), dp(14));
                t.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        Intent i = new Intent(MainActivity.this, RemoteActivity.class);
                        i.putExtra("name", e.getValue());
                        i.putExtra("ip", e.getKey());
                        startActivity(i);
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.setMargins(0, 0, 0, dp(10));
                list.addView(t, lp);
            }
        }
        if (found.isEmpty()) {
            TextView t = new TextView(this);
            t.setText("（列表空）");
            t.setTextColor(0xFF6A6A75);
            t.setTextSize(13);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(30), 0, 0);
            list.addView(t);
        }
    }
}
