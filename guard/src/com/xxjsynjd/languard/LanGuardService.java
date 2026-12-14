package com.xxjsynjd.languard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 无界面守护：常驻前台，监听 UDP 15997。
 * 插件（Windows/Termux OBS）发 GUARD?|<port> 过来 → 回 GUARD_NEED → 拉起 AuthActivity；
 * AuthActivity 验证锁屏密码并确认后回 GUARD_OK|IP 或 GUARD_DENY。
 */
public class LanGuardService extends Service {

    static final String TAG = "LanGuard";
    static final int PORT = 15997;
    static final int PEER_PORT = 15996;
    volatile boolean run = true;
    static volatile int connCount = 0;
    static volatile String connIps = "";
    final Map<String, Integer> peers = new ConcurrentHashMap<>();
    DatagramSocket ds;

    static Notification build(android.content.Context c, int n, String ips) {
        String title = (n <= 0) ? "LanCast 守护 · 等待连接"
                                : ("LanCast 守护 · " + n + " 个设备已连接");
        String text = (n <= 0) ? "收到连接请求时会弹锁屏验证"
                               : ((ips == null || ips.isEmpty()) ? "正在投屏" : ips + " 正在投屏");
        android.content.Intent open = c.getPackageManager()
                .getLaunchIntentForPackage("com.xxjsynjd.lancast");
        android.app.PendingIntent pi = null;
        if (open != null) {
            open.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            pi = android.app.PendingIntent.getActivity(c, 0, open,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | (Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0));
        }
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel("lg", "LanGuard 守护",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("锁屏验证与连接授权");
            nm.createNotificationChannel(ch);
            b = new Notification.Builder(c, "lg");
        } else {
            b = new Notification.Builder(c);
        }
        b.setContentTitle(title);
        b.setContentText(text);
        b.setSmallIcon(R.mipmap.ic_launcher);
        b.setOngoing(true);
        if (pi != null) b.setContentIntent(pi);
        if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_SERVICE);
        return b.build();
    }

    static void refresh(android.content.Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            nm.notify(1, build(c, connCount, connIps));
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(1, buildNotification(0));
        new Thread(new Runnable() {
            public void run() { udpLoop(); }
        }, "gu").start();
        new Thread(new Runnable() {
            public void run() { peerLoop(); }
        }, "peers").start();
        Log.i(TAG, "service started");
        return START_STICKY;
    }

    /** 接收端把「本机有几个客户端连着」报上来：PEERS|IP|N */
    android.app.PendingIntent openApp() {
        Intent i = new Intent();
        i.setClassName("com.xxjsynjd.lancast", "com.xxjsynjd.lancast.MainActivity");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int fl = (Build.VERSION.SDK_INT >= 23) ? android.app.PendingIntent.FLAG_IMMUTABLE : 0;
        return android.app.PendingIntent.getActivity(this, 0, i, fl);
    }

    void peerLoop() {
        try {
            DatagramSocket ds = new DatagramSocket(PEER_PORT);
            ds.setReuseAddress(true);
            byte[] buf = new byte[128];
            while (run) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try { ds.receive(p); } catch (Exception e) { continue; }
                String q = new String(p.getData(), 0, p.getLength()).trim();
                if (!q.startsWith("PEERS|")) continue;
                String[] f = q.split("\\|");
                if (f.length < 3) continue;
                int n = 0;
                try { n = Integer.parseInt(f[2]); } catch (Exception ignored) {}
                peers.put(f[1], n);
                updateNotification();
            }
        } catch (Exception e) {
            Log.e(TAG, "peer: " + e);
        }
    }

    int totalPeers() {
        int t = 0;
        for (Integer v : peers.values()) if (v != null) t += v;
        return t;
    }

    void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(1, buildNotification(totalPeers()));
        } catch (Exception ignored) {}
    }

    Notification buildNotification(int n) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("lg", "LanGuard 守护",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("锁屏验证与连接授权");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(ch);
            return new Notification.Builder(this, "lg")
                    .setContentTitle("LanCast 守护运行中")
                    .setContentText(n > 0 ? ("已连接 " + n + " 台设备") : "暂无设备连接，收到请求会弹锁屏验证")
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setOngoing(true)
                    .setContentIntent(openApp())
                    .build();
        }
        Notification.Builder b = new Notification.Builder(this);
        b.setContentTitle("LanCast 守护运行中");
        b.setContentText(n > 0 ? ("已连接 " + n + " 台设备") : "暂无设备连接，收到请求会弹锁屏验证");
        b.setSmallIcon(R.mipmap.ic_launcher);
        b.setOngoing(true);
        b.setContentIntent(openApp());
        return b.build();
    }

    void udpLoop() {
        try {
            ds = new DatagramSocket(PORT);
            ds.setReuseAddress(true);
            byte[] buf = new byte[256];
            while (run) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try { ds.receive(p); } catch (Exception e) { continue; }
                String q = new String(p.getData(), 0, p.getLength()).trim();

                /* 接收端上报当前连接数：COUNT|n */
                if (q.startsWith("COUNT|")) {
                    try {
                        int n = Integer.parseInt(q.substring(6).trim());
                        getSharedPreferences("languard", MODE_PRIVATE).edit()
                                .putInt("count", n)
                                .putString("lastIp", p.getAddress().getHostAddress())
                                .apply();
                        LanGuardTile.pokeStatic(this);
                        Log.i(TAG, "count=" + n);
                    } catch (Exception ignored) {}
                    continue;
                }

                if (!q.startsWith("GUARD?")) continue;
                String ip = p.getAddress().getHostAddress();
                int port = p.getPort();
                Log.i(TAG, "GUARD request from " + ip + ":" + port);
                // 先回一句"要验证"
                try {
                    byte[] r = "GUARD_NEED".getBytes();
                    ds.send(new DatagramPacket(r, r.length, java.net.InetAddress.getByName(ip), port));
                } catch (Exception ignored) {}
                // 拉起验证界面（靠 SYSTEM_ALERT_WINDOW 权限或前台服务 + 全屏意图）
                Intent i = new Intent(this, AuthActivity.class);
                i.putExtra("ip", ip);
                i.putExtra("port", port);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
                try { startActivity(i); } catch (Exception e) {
                    Log.e(TAG, "startActivity: " + e);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "udp: " + e);
        }
    }

    @Override
    public void onDestroy() {
        run = false;
        try { if (ds != null) ds.close(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
