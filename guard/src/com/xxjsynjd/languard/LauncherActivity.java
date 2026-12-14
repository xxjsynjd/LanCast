package com.xxjsynjd.languard;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;

/** 无界面入口：点图标即拉起守护服务，然后立刻退出，不留窗口 */
public class LauncherActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent i = new Intent(this, LanGuardService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        Toast.makeText(this, "LanCast 守护已启动", Toast.LENGTH_SHORT).show();
        finish();
    }
}
