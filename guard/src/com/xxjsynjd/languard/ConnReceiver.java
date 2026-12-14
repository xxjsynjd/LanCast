package com.xxjsynjd.languard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 接收端连上/断开时发广播过来，这里刷新通知栏的「已连接设备数」 */
public class ConnReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (i == null) return;
        LanGuardService.connCount = i.getIntExtra("count", 0);
        String ip = i.getStringExtra("ip");
        LanGuardService.connIps = ip;
        c.getSharedPreferences("languard", Context.MODE_PRIVATE).edit()
                .putInt("count", LanGuardService.connCount)
                .putString("lastIp", ip == null ? "" : ip).apply();
        LanGuardService.refresh(c);
        try {
            android.service.quicksettings.TileService.requestListeningState(c,
                    new android.content.ComponentName(c, LanGuardTile.class));
        } catch (Exception ignored) {}
    }
}
