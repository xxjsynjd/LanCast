package com.xxjsynjd.languard;

import android.content.ComponentName;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/** 快捷设置磁贴：显示当前推流连接数，可拖到「连接与共享」那一组下面 */
public class LanGuardTile extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        refresh();
    }

    @Override
    public void onClick() {
        super.onClick();
        refresh();
        Toast.makeText(this, "LanCast 守护运行中", Toast.LENGTH_SHORT).show();
    }

    void refresh() {
        Tile t = getQsTile();
        if (t == null) return;
        SharedPreferences sp = getSharedPreferences("languard", MODE_PRIVATE);
        int n = sp.getInt("count", 0);
        String ip = sp.getString("lastIp", "");
        t.setLabel("LanCast");
        if (Build.VERSION.SDK_INT >= 29) {
            t.setSubtitle(n > 0 ? (n + " 台已连接" + (ip.isEmpty() ? "" : " · " + ip)) : "等待连接");
        }
        t.setState(n > 0 ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher));
        if (Build.VERSION.SDK_INT >= 30) {
            try { t.getClass().getMethod("updateTile").invoke(t); } catch (Exception ignored) {}
        }
    }

    static void poke(TileService ctx) {}

    static void pokeStatic(android.content.Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 24)
                TileService.requestListeningState(c, new ComponentName(c, LanGuardTile.class));
        } catch (Exception ignored) {}
    }
}
