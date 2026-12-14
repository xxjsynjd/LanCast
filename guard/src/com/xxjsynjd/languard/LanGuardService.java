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

/**
 * 无界面守护：常驻前台，监听 UDP 15997。
 * 插件（Windows/Termux OBS）发 GUARD?|<port> 过来 → 回 GUARD_NEED → 拉起 AuthActivity；
 * AuthActivity 验证锁屏密码并确认后回 GUARD_OK|IP 或 GUARD_DENY。
 */
public class LanGuardService extends Service {

    static final String TAG = "LanGuard";
    static final int PORT = 15997;
    volatile boolean run = true;
    DatagramSocket ds;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(1, buildNotification());
        new Thread(new Runnable() {
            public void run() { udpLoop(); }
        }, "gu").start();
        Log.i(TAG, "service started");
        return START_STICKY;
    }

    Notification buildNotification() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("lg", "LanGuard 守护",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("锁屏验证与连接授权");
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(ch);
            return new Notification.Builder(this, "lg")
                    .setContentTitle("LanCast 守护运行中")
                    .setContentText("收到连接请求时会弹锁屏验证")
                    .setSmallIcon(android.R.drawable.ic_lock_lock)
                    .setOngoing(true)
                    .build();
        }
        Notification.Builder b = new Notification.Builder(this);
        b.setContentTitle("LanCast 守护运行中");
        b.setContentText("收到连接请求时会弹锁屏验证");
        b.setSmallIcon(android.R.drawable.ic_lock_lock);
        b.setOngoing(true);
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
