package com.xxjsynjd.lancast;

import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;

/**
 * 手机遥控器通道：UDP 15996。
 *   REMOTE?                → REMOTE_OK|<设备名>|<本机IP>|<视频端口>|<版本>
 *   MENU / UP / DOWN / LEFT / RIGHT / OK / BACK
 *   BR+ / BR- / BR=0..200
 *   CT+ / CT- / CT=0..200
 *   VOL+ / VOL- / VOL=0..100
 *   INPUT:AUTO / INPUT:MANUAL
 * 每条控制指令回 ACK|<cmd> 或 NAK|<cmd>。
 */
public class RemoteCtl implements Runnable {

    public static final int PORT = 15996;
    static final String VER = "1.1.0";

    MainActivity act;
    DatagramSocket ds;
    Thread th;
    volatile boolean run = true;

    public RemoteCtl(MainActivity a) { act = a; }

    public void start() {
        th = new Thread(this, "remote-ctl");
        th.start();
    }

    public void stop() {
        run = false;
        try { if (ds != null) ds.close(); } catch (Exception ignored) {}
    }

    void reply(DatagramPacket from, String s) {
        try {
            byte[] r = s.getBytes();
            ds.send(new DatagramPacket(r, r.length, from.getAddress(), from.getPort()));
        } catch (Exception ignored) {}
    }

    public void run() {
        try {
            ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            ds.bind(new InetSocketAddress(PORT));
            ds.setSoTimeout(1500);
            byte[] b = new byte[256];
            while (run) {
                DatagramPacket p = new DatagramPacket(b, b.length);
                try { ds.receive(p); } catch (Exception e) { continue; }
                String cmd = new String(p.getData(), 0, p.getLength()).trim();
                if (cmd.isEmpty()) continue;
                Log.i("LanCast", "remote <- " + p.getAddress().getHostAddress() + " " + cmd);

                if (cmd.startsWith("REMOTE?")) {
                    reply(p, act.remoteInfo());
                    continue;
                }
                boolean ok = act.onRemote(cmd);
                reply(p, (ok ? "ACK|" : "NAK|") + cmd);
            }
        } catch (Exception e) {
            Log.e("LanCast", "remote: " + e);
        } finally {
            try { if (ds != null) ds.close(); } catch (Exception ignored) {}
        }
    }
}
