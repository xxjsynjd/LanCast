package com.xxjsynjd.languard;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/**
 * 锁屏密码验证 + 权限确认。从守护服务的 UDP 请求拉起，验证通过后回 GUARD_OK。
 * 透明、无标题、不在最近任务里留痕。
 */
public class AuthActivity extends Activity {

    String peerIp;
    int peerPort;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        peerIp = getIntent().getStringExtra("ip");
        peerPort = getIntent().getIntExtra("port", 0);

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        if (km != null && km.isDeviceSecure()) {
            Intent i = km.createConfirmDeviceCredentialIntent("LanCast 守护",
                    "验证本机锁屏密码后，才允许 " + peerIp + " 连接");
            if (i != null) {
                startActivityForResult(i, 1);
                return;
            }
        }
        confirm(); // 本机没设锁屏，直接进确认
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res == RESULT_OK) confirm();
        else deny();
    }

    void confirm() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 40, 48, 24);
        TextView t = new TextView(this);
        t.setText("允许这台设备连接 LanCast 吗？\n\n" + peerIp);
        t.setTextSize(16);
        t.setTextColor(Color.WHITE);
        box.addView(t);

        new AlertDialog.Builder(this)
                .setTitle("权限验证")
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("允许", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { allow(); }
                })
                .setNegativeButton("拒绝", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { deny(); }
                })
                .show();
    }

    void allow() {
        SharedPreferences sp = getSharedPreferences("languard", MODE_PRIVATE);
        String old = sp.getString("allowed", "");
        if (!old.contains(peerIp))
            sp.edit().putString("allowed", old.isEmpty() ? peerIp : old + "," + peerIp).putLong("last", System.currentTimeMillis()).apply();
        reply("GUARD_OK|" + peerIp);
        finish();
    }

    void deny() {
        reply("GUARD_DENY");
        finish();
    }

    void reply(String s) {
        if (peerPort <= 0) return;
        try {
            DatagramSocket ds = new DatagramSocket();
            byte[] r = s.getBytes();
            ds.send(new DatagramPacket(r, r.length, InetAddress.getByName(peerIp), peerPort));
            ds.close();
        } catch (Exception ignored) {}
    }
}
