package com.xxjsynjd.lancast;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.content.SharedPreferences;
import android.content.Intent;
import android.view.Gravity;
import java.net.DatagramSocket;
import java.net.DatagramPacket;

/**
 * LanCast 安卓接收端：只收不发。
 * 监听 TCP 15999，按 32 字节头 + 裸 H.264 Annex-B 收帧，MediaCodec 硬解直上 Surface。
 * 头格式与 lan-cast.c 的 lc_hdr 一致（小端）。
 */
public class MainActivity extends Activity implements GlView.Listener, Osd.Host {

    static final String TAG = "LanCast";
    static final int PORT = 15999;
    static final int DISC_PORT = 15998;
    int port = PORT;
    ServerSocket server;
    SharedPreferences sp;
    static final int HDR = 32;
    static final int MAGIC = 0x5453434C; // "LCST"

    GlView surfaceView;
    TextView overlay;
    Osd osd;
    Banner banner;
    int hudW, hudH; boolean hudOnce;
    RemoteCtl remote;
    TextView inputMask;
    FrameLayout root;
    Surface surface;
    volatile boolean running = true;
    Thread acceptThread;
    Thread readThread;
    volatile Socket client;
    Decoder decoder;
    AudioPlayer audio;
    PowerManager.WakeLock wake;
    Handler ui = new Handler(Looper.getMainLooper());
    long statT0, statBytes, statFrames;
    // 诊断：断开时把收到的 TS 包、解析到的 PMT 编码信息一并显示，便于判断是「没数据」还是「数据不认识」
    long diagTsPkts;
    String diagCodec = "";
    volatile String lastErr;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        /* 首次启动先过隐私政策：同意前留空页、不联网、不启动任何服务 */
        if (!Privacy.agreed(this)) {
            TextView blank = new TextView(this);
            blank.setBackgroundColor(0xFF101010);
            setContentView(blank);
            Privacy.gate(this);
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (getActionBar() != null) getActionBar().hide();

        sp = getSharedPreferences("lancast", MODE_PRIVATE);
        port = sp.getInt("port", PORT);

        root = new FrameLayout(this);
        surfaceView = new GlView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay = new TextView(this);
        overlay.setTextColor(Color.WHITE);
        overlay.setTextSize(14);
        overlay.setShadowLayer(3, 1, 1, Color.BLACK);
        overlay.setPadding(24, 24, 24, 24);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        banner = new Banner(this);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int bm = (int) (12 * getResources().getDisplayMetrics().density);
        blp.leftMargin = bm; blp.topMargin = bm;
        root.addView(banner, blp);
        frameView = new FrameView(this);
        frameView.setFx(brightness() / 100f, contrast() / 100f);
        startRenderLoop();   // 固定节奏上屏：解码快慢不再直接反映成画面抖动
        root.addView(frameView, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        surfaceView.setVisibility(View.GONE);
        setContentView(root);

        surfaceView.setListener(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE, "LanCast:screen");
        wake.setReferenceCounted(false);
        wake.acquire();

        osd = new Osd(this, this);
        root.addView(osd, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        inputMask = new TextView(this);
        inputMask.setText("输入源：手动\n已停止显示网络画面");
        inputMask.setTextColor(Color.WHITE);
        inputMask.setTextSize(20);
        inputMask.setGravity(Gravity.CENTER);
        inputMask.setBackgroundColor(0xFF101010);
        inputMask.setVisibility(View.GONE);
        root.addView(inputMask, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        addGear();
        applySettings();
        setOverlay("LanCast 接收端\n等待连接 · 端口 " + port + "\n本机 " + localIp());
        startAccept();
        startDiscover();
        remote = new RemoteCtl(this);
        remote.start();
        glApply();
        setAutoInput(sp.getBoolean("autoInput", true));
        try {
            Intent gi = new Intent();
            gi.setClassName("com.xxjsynjd.languard", "com.xxjsynjd.languard.LanGuardService");
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(gi); else startService(gi);
        } catch (Exception ignored) {}
    }

    String localIp() {
        try {
            java.net.NetworkInterface ni = java.net.NetworkInterface.getByInetAddress(
                    InetAddress.getByName("127.0.0.1"));
            java.util.Enumeration<java.net.NetworkInterface> all =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (all.hasMoreElements()) {
                java.net.NetworkInterface n = all.nextElement();
                java.util.Enumeration<InetAddress> as = n.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress())
                        return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return "?";
    }

    void setOverlay(final String s) {
        hideHud();
        ui.post(new Runnable() { public void run() { overlay.setText(s); } });
    }

    /**
     * 左上角输入源信息框：HDMI 图标 + 设备名 / 分辨率 / 画面时钟（竖排）。
     * 学电视切源的行为：只在连上或分辨率变化时弹一次，几秒后自己淡出；
     * 设置里打开 Debug 调试字幕后改成常驻，并追加一行统计。
     */
    void showHud(final int w, final int hh, final String detail) {
        ui.post(new Runnable() {
            public void run() {
                if (!sp.getBoolean("status", true)) {
                    banner.setVisibility(View.GONE);
                    overlay.setText("");
                    return;
                }
                boolean persist = sp.getBoolean("debugosd", false);
                boolean changed = (hudW != w || hudH != hh || !hudOnce);
                banner.setInfo(sp.getString("name", Build.MODEL), w, hh, persist ? detail : null);
                if (changed || persist) banner.popup(persist);
                hudW = w; hudH = hh; hudOnce = true;
                overlay.setText("");
            }
        });
    }

    void hideHud() {
        ui.post(new Runnable() {
            public void run() {
                if (banner != null) banner.setVisibility(View.GONE);
                hudOnce = false;
            }
        });
    }

    /** 把连接数报给无图标的 LanGuard，让它更新通知栏/磁贴 */
    void notifyGuard(int n, String ip) {
        try {
            Intent i = new Intent("com.xxjsynjd.languard.CONN");
            i.setPackage("com.xxjsynjd.languard");
            i.putExtra("count", n);
            i.putExtra("ip", ip);
            sendBroadcast(i);
        } catch (Exception ignored) {}
    }

    // ---------------------------------------------------------- 设置/发现

    void addGear() {
        TextView g = new TextView(this);
        g.setText("⚙");
        g.setTextSize(22);
        g.setTextColor(Color.WHITE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.setMargins(0, 18, 18, 0);
        g.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        root.addView(g, lp);
    }

    void applySettings() {
        int p = sp.getInt("port", PORT);
        boolean changed = p != port;
        port = p;
        boolean fit = sp.getBoolean("fitorient", false);
        int rot = fit ? (getWindowManager().getDefaultDisplay().getRotation() * 90) % 360
                      : sp.getInt("rot", 0);
        surfaceView.setRotation((float) rot);
        if (sp.getBoolean("immersive", false)) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
        overlay.setVisibility(sp.getBoolean("status", true) ? View.VISIBLE : View.GONE);
        int vol = sp.getInt("vol", 100);
        if (audio != null && audio.track != null) audio.track.setVolume(vol / 100f);
        if (changed && server != null) restartListen();
    }

    void restartListen() {
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        server = null;
        startAccept();
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (sp != null && sp.getBoolean("pip", false)) {
            try {
                if (Build.VERSION.SDK_INT >= 26 && getPackageManager()
                        .hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                    enterPictureInPictureMode();
                }
            } catch (Exception ignored) {}
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (sp != null) applySettings();
    }

    /** 画面模式：0=拉伸 1=保持比例 2=原始像素 */
    void applyScale(final int w, final int h) {
        final int mode = sp.getInt("mode", 0);
        ui.post(new Runnable() {
            public void run() {
                if (!(surfaceView.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
                int cw = root.getWidth(), ch = root.getHeight();
                float sc = Math.max(50, Math.min(200, sp.getInt("scale", 100))) / 100f;
                if (mode == 0 || cw == 0 || ch == 0 || w == 0 || h == 0) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                    lp.gravity = Gravity.TOP | Gravity.START;
                } else if (mode == 1) {
                    float k = Math.min(cw / (float) w, ch / (float) h) * sc;
                    lp.width = (int) (w * k);
                    lp.height = (int) (h * k);
                    lp.gravity = Gravity.CENTER;
                } else {
                    lp.width = (int) (w * sc);
                    lp.height = (int) (h * sc);
                    lp.gravity = Gravity.CENTER;
                }
                surfaceView.setLayoutParams(lp);
            }
        });
    }

    /** UDP 15998：应答插件广播 LANCAST?，让插件下拉里能看到这台 */
    void startDiscover() {
        new Thread(new Runnable() {
            public void run() {
                try {
                    DatagramSocket ds = new DatagramSocket(DISC_PORT);
                    ds.setSoTimeout(2000);
                    byte[] b = new byte[128];
                    while (running) {
                        DatagramPacket p = new DatagramPacket(b, b.length);
                        try { ds.receive(p); } catch (Exception e) { continue; }
                        String q = new String(p.getData(), 0, p.getLength()).trim();
                        if (!q.startsWith("LANCAST")) continue;
                        if (!sp.getBoolean("visible", true)) continue;
                        String name = sp.getString("name", Build.MODEL);
                        String reply = "LANCAST_OK|" + name + "|" + localIp() + "|" + port;
                        byte[] r = reply.getBytes();
                        try {
                            ds.send(new DatagramPacket(r, r.length, p.getAddress(), p.getPort()));
                        } catch (Exception ignored) {}
                    }
                    ds.close();
                } catch (Exception e) {
                    Log.e(TAG, "discover: " + e);
                }
            }
        }, "discover").start();
    }

    // ---------------------------------------------------------- 监听

    void startAccept() {
        acceptThread = new Thread(new Runnable() {
            public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket(port);
                    ss.setReuseAddress(true);
                    server = ss;
                    Log.i(TAG, "listen " + port);
                    while (running) {
                        Socket s = ss.accept();
                        s.setTcpNoDelay(true);
                        s.setReceiveBufferSize(4 * 1024 * 1024);
                        Socket old = client;
                        client = s;
                        if (old != null) { try { old.close(); } catch (Exception ignored) {} }
                        Log.i(TAG, "client " + s.getInetAddress());
                        notifyGuard(1, s.getInetAddress().getHostAddress());
                        startRead(s);
                    }
                } catch (Exception e) {
                    Log.e(TAG, "accept: " + e);
                } finally {
                    if (ss != null) try { ss.close(); } catch (Exception ignored) {}
                }
            }
        }, "accept");
        acceptThread.start();
    }

    void startRead(final Socket s) {
        final String peerIp = (s.getInetAddress() == null ? "?" : s.getInetAddress().getHostAddress());
        // 一连上就先给个反馈：以前只在断开时写 overlay，看着就像「画面卡住不动」
        setOverlay("LanCast 接收端\n已连接 " + peerIp + "，等待数据…");
        if (readThread != null) {
            try { readThread.interrupt(); } catch (Exception ignored) {}
        }
        readThread = new Thread(new Runnable() {
            public void run() {
                diagTsPkts = 0; diagCodec = ""; statBytes = 0; statFrames = 0;
                try {
                    java.io.PushbackInputStream pin =
                            new java.io.PushbackInputStream(s.getInputStream(), 4);
                    byte[] head = new byte[4];
                    int got = 0;
                    while (got < 4) {
                        int r = pin.read(head, got, 4 - got);
                        if (r < 0) { Log.w(TAG, "连上即断开"); return; }
                        got += r;
                    }
                    pin.unread(head, 0, 4);
                    if ((head[0] & 0xff) == 0x47) {
                        Log.i(TAG, "识别为 MPEG-TS 流（OBS / ffmpeg 原生输出）");
                        new TsDemux(s, pin).run();
                    } else {
                        Log.i(TAG, "识别为 LanCast 私有帧格式");
                        lcstLoop(s, pin);
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "read end: " + e);
                    lastErr = e.getClass().getSimpleName() + ": " + e.getMessage();
                } finally {
                    try { s.close(); } catch (Exception ignored) {}
                    if (client == s) {
                        client = null;
                        hideHud();
                        notifyGuard(0, "");
                        setOverlay("LanCast 接收端\n连接已断开，等待重连 · 端口 " + port
                                + "\n断开原因 " + (lastErr == null ? "对端关闭" : lastErr)
                                + "\n本机 " + localIp()
                                + "\n已收 " + statFrames + " 帧 / " + (statBytes / 1024) + " KB"
                                + " · TS包 " + diagTsPkts
                                + (diagCodec.length() > 0 ? " · " + diagCodec : " · 未解析到 PMT"));
                    }
                }
            }
        }, "read");
        readThread.start();

        // 看门狗：连接在、但对端一个字节不发时（OBS 暂停渲染 / 插件空转），
        // 3 秒后直接把原因写到屏幕上，不再让界面停在旧的「连接已断开」字样。
        new Thread(new Runnable() {
            public void run() {
                long last = -1;
                int idle = 0;
                while (running && client == s) {
                    try { Thread.sleep(1000); } catch (Exception e) { return; }
                    long now = statBytes + diagTsPkts;
                    if (now == last) {
                        idle++;
                    } else {
                        if (idle > 0) setOverlay("");
                        idle = 0;
                        last = now;
                    }
                    if (idle == 3)
                        setOverlay("LanCast 接收端\n已连接 " + peerIp + "，但对端 3 秒没发数据"
                                + "\n已收 " + statFrames + " 帧 / " + (statBytes / 1024) + " KB"
                                + " · TS包 " + diagTsPkts
                                + (diagCodec.length() > 0 ? " · " + diagCodec : ""));
                }
            }
        }, "watch").start();
    }

    /** 老通路：LanCast 私有 32 字节头 + Annex-B */
    int rxV, rxA, rxAsc;

    void lcstLoop(Socket s, java.io.InputStream raw) {
        DataInputStream in = new DataInputStream(raw);
        byte[] hdr = new byte[HDR];
        byte[] buf = new byte[4 * 1024 * 1024];
        statT0 = System.currentTimeMillis();
        statBytes = 0; statFrames = 0;
        try {
            while (running && client == s) {
                        in.readFully(hdr, 0, HDR);
                        ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN); // 小端解析
                        int magic = hb.getInt();
                        if (magic != MAGIC) { lastErr = "坏 magic 0x" + Integer.toHexString(magic); Log.e(TAG, lastErr); break; }
                        int ver = hb.get() & 0xff;
                        int type = hb.get() & 0xff;
                        int flags = hb.get() & 0xff;
                        hb.get(); // rsv
                        int fid = hb.getInt();
                        int size = hb.getInt();
                        int w = hb.getShort() & 0xffff;
                        int h = hb.getShort() & 0xffff;
                        int fps = hb.get() & 0xff;
                        hb.get(); // rsv2
                        long pts = hb.getLong();
                        hb.getShort(); // rsv3
                        if (size <= 0 || size > buf.length) { lastErr = "坏帧长 " + size; Log.e(TAG, lastErr); break; }
                        in.readFully(buf, 0, size);

                        try {
                            if (type == 3) rxA++;
                            if (type == 4) rxAsc++;
                            if (type == 1) rxV++;
                            if (type == 2) { // SPS/PPS
                                decoder = new Decoder(w, h);
                                decoder.setCsd(copyOf(buf, size));
                                Log.i(TAG, "csd " + size + "B " + w + "x" + h);
                                continue;
                            }
                            if (type == 4) { // 音频配置 ASC
                                if (audio == null) audio = new AudioPlayer();
                                audio.setAsc(copyOf(buf, size));
                                Log.i(TAG, "asc " + size + "B");
                                continue;
                            }
                            if (type == 3) { // AAC 帧
                                if (audio == null) audio = new AudioPlayer();
                                audio.push(copyOf(buf, size));
                                continue;
                            }
                            if (type != 1) continue;

                            if (decoder == null || decoder.w != w || decoder.h != h) {
                                decoder = new Decoder(w, h);
                            }
                            byte[] csd = findCsd(buf, size);
                            if (csd != null && decoder.csd == null) decoder.setCsd(csd);
                            decoder.push(buf, size, pts / 1000L, (flags & 1) != 0);
                        } catch (Throwable te) {
                            // 单帧/单包失败不许拖垮整条流
                            lastErr = te.getClass().getSimpleName() + ": " + te.getMessage();
                            Log.w(TAG, "帧处理异常(已跳过): " + te);
                            continue;
                        }

                        applyScale(w, h);
                        statBytes += size; statFrames++;
                        long now = System.currentTimeMillis();
                        if (now - statT0 > 500) {
                            double sec = (now - statT0) / 1000.0;
                            final double mbps = (statBytes * 8.0 / 1e6) / sec;
                            final double f = statFrames / sec;
                            String detail = String.format(Locale.US,
                                    "%.0f fps · %.1f Mbps · 队列 %d · %s · 音频 %d帧 rms%d 轨%s · 包 v%d a%d asc%d%s",
                                    f, mbps, decoder.queued, decoder.codecName(),
                                    audio == null ? 0 : audio.aFrames,
                                    audio == null ? 0 : audio.aRms,
                                    audio == null ? "无" : (audio.track == null ? "未建" : String.valueOf(audio.track.getPlayState())),
                                    rxV, rxA, rxAsc,
                                    (audio == null || audio.audioErr == null) ? "" : (" · 错误 " + audio.audioErr));
                            showHud(w, h, detail);
                            statT0 = now; statBytes = 0; statFrames = 0;
                        }
                    }
        } catch (Exception e) {
            lastErr = e.getClass().getSimpleName() + ": " + e.getMessage();
            Log.w(TAG, "私有帧通路结束: " + e);
        }
    }

    // ---------------------------------------------------------- MPEG-TS 收流

    /**
     * 接 OBS / ffmpeg 的原生输出（MPEG-TS over TCP，188 字节包）。
     * PAT/PMT 找 PID → PES 里抽 H.264 Annex-B 喂 MediaCodec，AAC 按 ADTS 逐帧喂播放器。
     */
    class TsDemux {
        static final int TS_PKT = 188;
        Socket sock;
        java.io.InputStream in;
        final byte[] pkt = new byte[TS_PKT];
        int pmtPid = -1, vPid = -1, aPid = -1;
        final byte[] pes = new byte[TS_PKT * 1024];
        int pesLen = 0, pesPid = -1;
        int vW = 0, vH = 0;
        Decoder demuxDec;
        boolean haveKey;
        int skipped;
        long frames = 0;
        byte[] lastCsd;

        TsDemux(Socket s, java.io.InputStream src) {
            sock = s;
            in = src;
            statT0 = System.currentTimeMillis();
            statBytes = 0;
            statFrames = 0;
        }

        void run() {
            try {
                while (running && client == sock) {
                    if (!readPacket()) break;
                    diagTsPkts++;
                    handle();
                }
            } catch (Throwable e) {
                Log.w(TAG, "ts 结束: " + e);
            }
        }

        boolean readPacket() throws java.io.IOException {
            int got = 0;
            while (got < TS_PKT) {
                int r = in.read(pkt, got, TS_PKT - got);
                if (r < 0) return false;
                got += r;
            }
            if (pkt[0] == 0x47) return true;
            Log.w(TAG, "丢同步，重新找同步字节");
            int b;
            while ((b = in.read()) >= 0) {
                if (b == 0x47) {
                    pkt[0] = 0x47;
                    got = 1;
                    while (got < TS_PKT) {
                        int r = in.read(pkt, got, TS_PKT - got);
                        if (r < 0) return false;
                        got += r;
                    }
                    return true;
                }
            }
            return false;
        }

        void handle() {
            int pusi = (pkt[1] >> 6) & 1;
            int pid = ((pkt[1] & 0x1f) << 8) | pkt[2];
            int afc = (pkt[3] >> 4) & 3;
            if (afc == 0 || afc == 2) return;
            int off = 4;
            if (afc == 3) off = 5 + (pkt[4] & 0xff);
            if (off >= TS_PKT) return;

            if (pid == 0) { parsePat(off, pusi); return; }
            if (pid == pmtPid) { parsePmt(off, pusi); return; }
            if (pid != vPid && pid != aPid) return;

            if (pusi != 0) {
                flushPes();
                pesPid = pid;
                pesLen = 0;
                int hl = pesHeaderLen(off);
                if (hl < 0) { pesPid = -1; return; }
                off += hl;
            } else if (pesPid != pid) {
                return;
            }
            int n = TS_PKT - off;
            if (pesLen + n <= pes.length) {
                System.arraycopy(pkt, off, pes, pesLen, n);
                pesLen += n;
            }
        }

        int pesHeaderLen(int off) {
            if (off + 9 > TS_PKT) return -1;
            if (pkt[off] != 0 || pkt[off + 1] != 0 || pkt[off + 2] != 1) return -1;
            int flags = pkt[off + 7] & 0xff;
            int hl = 9;
            if ((flags & 0x80) != 0) hl += 5;
            if ((flags & 0x40) != 0) hl += 5;
            if (off + hl > TS_PKT) return -1;
            return hl;
        }

        void parsePat(int off, int pusi) {
            if (pusi == 0) return;
            int p = off + 1 + (pkt[off] & 0xff);
            if (p + 12 > TS_PKT || pkt[p] != 0x00) return;
            int end = p + 3 + (((pkt[p + 1] & 0x0f) << 8) | pkt[p + 2]) - 4;
            if (end > TS_PKT) end = TS_PKT;
            for (int i = p + 8; i + 4 <= end; i += 4) {
                int prog = ((pkt[i] & 0xff) << 8) | (pkt[i + 1] & 0xff);
                if (prog == 0) continue;
                pmtPid = ((pkt[i + 2] & 0x1f) << 8) | (pkt[i + 3] & 0xff);
                Log.i(TAG, "PAT → PMT pid " + pmtPid);
                return;
            }
        }

        void parsePmt(int off, int pusi) {
            if (pusi == 0) return;
            int p = off + 1 + (pkt[off] & 0xff);
            if (p + 12 > TS_PKT || pkt[p] != 0x02) return;
            int end = p + 3 + (((pkt[p + 1] & 0x0f) << 8) | pkt[p + 2]) - 4;
            if (end > TS_PKT) end = TS_PKT;
            int piLen = ((pkt[p + 10] & 0x0f) << 8) | (pkt[p + 11] & 0xff);
            int i = p + 12 + piLen;
            while (i + 5 <= end) {
                int type = pkt[i] & 0xff;
                int ep = ((pkt[i + 1] & 0x1f) << 8) | (pkt[i + 2] & 0xff);
                int esLen = ((pkt[i + 3] & 0x0f) << 8) | (pkt[i + 4] & 0xff);
                if (type == 0x1b && vPid < 0) {
                    vPid = ep;
                    Log.i(TAG, "视频 PID " + ep + " (H.264)");
                } else if ((type == 0x0f || type == 0x11) && aPid < 0) {
                    aPid = ep;
                    Log.i(TAG, "音频 PID " + ep + " (AAC)");
                }
                i += 5 + esLen;
            }
            if (vPid > 0 || aPid > 0)
                diagCodec = "视频 " + (vPid > 0 ? "H.264@" + vPid : "无")
                        + " 音频 " + (aPid > 0 ? "AAC@" + aPid : "无");
        }

        void flushPes() {
            if (pesPid >= 0 && pesLen > 0) {
                if (pesPid == vPid) onVideo(pes, pesLen);
                else if (pesPid == aPid) onAudio(pes, pesLen);
            }
            pesLen = 0;
        }

        void onVideo(byte[] d, int len) {
            byte[] csd = findCsd(d, len);
            if (csd != null) lastCsd = csd;
            if (vW == 0) {
                int[] wh = spsSize(d, len);
                if (wh != null) {
                    vW = wh[0];
                    vH = wh[1];
                    Log.i(TAG, "SPS 尺寸 " + vW + "x" + vH);
                }
            }
            if (vW <= 0 || vW > 4096 || vH > 4096) return;
            boolean key = isKey(d, len);
            if (!haveKey) {
                // 半路接入的流从 P 帧开始解，参考帧缺失 → 出来就是黑块/残影。
                // 必须等到第一个 IDR 才真正开始解，否则只会闪。
                if (!key) {
                    skipped++;
                    if (skipped > 90) {      // 兜底：3 秒还没 IDR 就别再等了
                        haveKey = true;
                        Log.w(TAG, "3 秒无关键帧，强行开始解码");
                    } else return;
                }
                haveKey = true;
                if (demuxDec != null) { demuxDec.release(); demuxDec = null; }
                Log.i(TAG, "等到关键帧，开始解码（跳过早前 " + skipped + " 帧）");
            }
            if (demuxDec == null) {
                demuxDec = new Decoder(vW, vH);
                if (lastCsd != null) demuxDec.setCsd(lastCsd);
            }
            demuxDec.push(d, len, frames * 33L, key);	// 毫秒
            frames++;
            applyScale(vW, vH);
            statBytes += len;
            statFrames++;
            stats(demuxDec, vW, vH);
        }

        void stats(Decoder dc, int w, int h) {
            long now = System.currentTimeMillis();
            if (now - statT0 < 500) return;
            double sec = (now - statT0) / 1000.0;
            final double mbps = (statBytes * 8.0 / 1e6) / sec;
            final double f = statFrames / sec;
            final String cn = (dc != null) ? dc.codecName() : "?";
            final int q = (dc != null) ? dc.queued : 0;
            final String ip = sock.getInetAddress().getHostAddress();
            final int fw = w, fh = h;
            String note = String.format(Locale.US, "\n解码 %d  上屏 %d  黑帧 %d  间隔 %dms  等IDR %d",
                    fFrames, fDraws, fBlacks, fGap, skipped);
            if (audio != null && audio.audioErr != null)
                note = note + "\n音频: " + audio.audioErr;
            fFrames = 0; fDraws = 0; fBlacks = 0; fGap = 0;
            if (dc != null && dc.codec == null)
                note = "\n解码未建: " + (dc.err != null ? dc.err
                        : ("csd=" + (dc.csd == null ? 0 : dc.csd.length) + "B"));
            showHud(fw, fh, String.format(Locale.US,
                    "%.0f fps · %.1f Mbps · 队列 %d · %s%s", f, mbps, q, cn,
                    note.replace("\n", " · ")));
            statT0 = now;
            statBytes = 0;
            statFrames = 0;
        }

        void onAudio(byte[] d, int len) {
            int i = 0;
            while (i + 7 <= len) {
                if ((d[i] & 0xff) != 0xff || (d[i + 1] & 0xf0) != 0xf0) { i++; continue; }
                int fl = ((d[i + 3] & 0x03) << 11) | ((d[i + 4] & 0xff) << 3)
                        | ((d[i + 5] & 0xe0) >> 5);
                if (fl < 7 || i + fl > len) break;
                if (audio == null) audio = new AudioPlayer();
                if (audio.q.size() > 24) { i += fl; continue; }
                audio.push(java.util.Arrays.copyOfRange(d, i, i + fl));
                i += fl;
            }
        }

        /** 扫完整个 PES 里的所有 NAL：IDR 帧前面通常跟着 SPS/PPS/SEI，
         *  只看第一个 NAL 会永远判成非关键帧（那就是"一直连不上/一直等"的原因） */
        boolean isKey(byte[] d, int len) {
            for (int i = 0; i + 4 < len; i++) {
                if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                    if ((d[i + 3] & 0x1f) == 5) return true;
                    i += 3;
                }
            }
            return false;
        }

        /** 从 SPS 里算真实宽高（含裁剪，按 chroma 与 frame_mbs_only 还原） */
        int[] spsSize(byte[] d, int len) {
            int start = -1, end = len;
            for (int i = 0; i + 4 < len; i++) {
                if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1 && (d[i + 3] & 0x1f) == 7) {
                    start = i + 4;
                    for (int k = start; k + 3 < len; k++) {
                        if (d[k] == 0 && d[k + 1] == 0 && d[k + 2] == 1) { end = k; break; }
                        if (d[k] == 0 && d[k + 1] == 0 && d[k + 2] == 0 && k + 3 < len
                                && d[k + 3] == 1) { end = k; break; }
                    }
                    break;
                }
            }
            if (start < 0 || end <= start) return null;

            byte[] r = new byte[end - start];
            int n = 0, zeros = 0;
            for (int k = start; k < end; k++) {
                byte b = d[k];
                if (zeros >= 2 && b == 3) { zeros = 0; continue; }
                r[n++] = b;
                zeros = (b == 0) ? zeros + 1 : 0;
            }
            if (n < 8) return null;
            Bits br = new Bits(r);
            int prof = br.bits(8);
            br.bits(8);
            br.bits(8);
            br.ue();
            int chroma = 1;
            if (prof == 100 || prof == 110 || prof == 122 || prof == 244 || prof == 44
                    || prof == 83 || prof == 86 || prof == 118 || prof == 128 || prof == 138
                    || prof == 139 || prof == 134 || prof == 135) {
                chroma = br.ue();
                if (chroma == 3) br.bits(1);
                br.ue();
                br.ue();
                br.bits(1);
                if (br.bits(1) == 1) {
                    int cnt = (chroma != 3) ? 8 : 12;
                    for (int k = 0; k < cnt; k++) {
                        if (br.bits(1) == 1) {
                            int size = (k < 6) ? 16 : 64;
                            int last = 8, next = 8;
                            for (int j = 0; j < size; j++) {
                                if (next != 0) next = (last + br.se() + 256) % 256;
                                last = (next == 0) ? last : next;
                            }
                        }
                    }
                }
            }
            br.ue();
            int poc = br.ue();
            if (poc == 0) {
                br.ue();
            } else if (poc == 1) {
                br.bits(1);
                br.se();
                br.se();
                int c = br.ue();
                for (int k = 0; k < c && k < 256; k++) br.se();
            }
            br.ue();
            br.bits(1);
            int wmb = br.ue() + 1;
            int hmu = br.ue() + 1;
            int fmof = br.bits(1);
            int height = hmu * 16 * (2 - fmof);
            if (fmof == 0) br.bits(1);   // mb_adaptive_frame_field_flag
            br.bits(1);                  // direct_8x8_inference_flag
            int cl = 0, cr = 0, ct = 0, cb = 0;
            if (br.bits(1) == 1) {
                cl = br.ue(); cr = br.ue(); ct = br.ue(); cb = br.ue();
            }
            int subW = (chroma == 1 || chroma == 2) ? 2 : 1;
            int subH = (chroma == 1) ? 2 : 1;
            int width = wmb * 16 - (cl + cr) * subW;
            height -= (ct + cb) * subH * (2 - fmof);
            if (width < 16 || height < 16 || width > 4096 || height > 4096) {
                Log.w(TAG, "SPS 尺寸不合理 " + width + "x" + height);
                return null;
            }
            return new int[]{width, height};
        }
    }

    /** 最小 Exp-Golomb 读取器（SPS 解析用） */
    static class Bits {
        final byte[] d;
        int pos;
        Bits(byte[] a) { d = a; }
        int bit() {
            if ((pos >> 3) >= d.length) return 0;
            int v = (d[pos >> 3] >> (7 - (pos & 7))) & 1;
            pos++;
            return v;
        }
        int bits(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) v = (v << 1) | bit();
            return v;
        }
        int ue() {
            int z = 0;
            while (z < 31 && bit() == 0) z++;
            if (z == 0) return 0;
            int v = 0;
            for (int i = 0; i < z; i++) v = (v << 1) | bit();
            return (1 << z) - 1 + v;
        }
        int se() {
            int v = ue();
            return ((v & 1) == 0) ? -(v >> 1) : ((v + 1) >> 1);
        }
    }

    static byte[] copyOf(byte[] src, int n) {
        byte[] d = new byte[n];
        System.arraycopy(src, 0, d, 0, n);
        return d;
    }

    /** 从 Annex-B 码流里抓 SPS(7)+PPS(8) 拼成 csd-0 */
    static byte[] findCsd(byte[] buf, int len) {
        int s1 = -1, s2 = -1;
        for (int i = 0; i + 4 < len; i++) {
            boolean sc = (buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 1)
                    || (i + 5 < len && buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 0 && buf[i + 3] == 1);
            if (!sc) continue;
            int p = (buf[i + 2] == 1) ? i + 3 : i + 4;
            if (p >= len) break;
            int t = buf[p] & 0x1f;
            if (t == 7 && s1 < 0) s1 = i;
            else if (t == 8 && s1 >= 0) { s2 = i; break; }
        }
        if (s1 < 0 || s2 < 0) return null;
        if (s1 > 0 && buf[s1 - 1] == 0) s1--; // 补齐成 4 字节起始码 00 00 00 01
        // 从 SPS 起始码一路取到 PPS 之后的下一个 NAL 起始码，csd-0 必须是 SPS+PPS
        int s3 = len;
        for (int i = s2 + 5; i + 3 < len; i++) {
            boolean sc = (buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 1)
                    || (buf[i] == 0 && buf[i + 1] == 0 && buf[i + 2] == 0 && buf[i + 3] == 1);
            if (!sc) continue;
            int q = (buf[i + 2] == 1) ? i + 3 : i + 4;
            int nt = (q < len) ? (buf[q] & 0x1f) : 0;
            if (nt >= 1 && nt <= 12) { s3 = i; break; }
        }
        int n = s3 - s1;
        byte[] d = new byte[n];
        System.arraycopy(buf, s1, d, 0, n);
        return d;
    }

    // ---------------------------------------------------------- 位图上屏

    byte[] pxY, pxU, pxV;
    int[][] argbs;              // 采集线程轮转，3 份
    int argbIdx;
    volatile int fFrames, fDraws, fBlacks, fGap;
    volatile long fLastMs;
    final java.util.concurrent.atomic.AtomicBoolean posting =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    FrameView frameView;

    /** Image(YUV420) -> ARGB -> (UI 线程)Bitmap -> FrameView。
     *  采集线程只算像素；setPixels 与 draw 全部放 UI 线程，用 3 张位图轮转，彻底断掉跨线程写同一张图 */
    void onFrame(Image img) {
        int w = img.getWidth(), h = img.getHeight();
        if (w <= 0 || h <= 0) return;
        Image.Plane[] ps = img.getPlanes();
        if (ps == null || ps.length < 3) return;

        ByteBuffer yb = ps[0].getBuffer(), ub = ps[1].getBuffer(), vb = ps[2].getBuffer();
        int ys = ps[0].getRowStride(), yp = ps[0].getPixelStride();
        int us = ps[1].getRowStride(), up = ps[1].getPixelStride();
        int vs = ps[2].getRowStride(), vp = ps[2].getPixelStride();

        int yLen = ys * h + 32;
        int uLen = us * ((h + 1) / 2) + 32;
        if (pxY == null || pxY.length < yLen) {
            pxY = new byte[yLen];
            pxU = new byte[uLen];
            pxV = new byte[uLen];
        }
        yb.get(pxY, 0, Math.min(pxY.length, yb.remaining()));
        ub.get(pxU, 0, Math.min(pxU.length, ub.remaining()));
        vb.get(pxV, 0, Math.min(pxV.length, vb.remaining()));

        if (argbs == null || argbs[0].length < w * h) {
            argbs = new int[3][];
            for (int k = 0; k < 3; k++) argbs[k] = new int[w * h];
            argbIdx = 0;
        }
        int[] a = argbs[argbIdx];
        argbIdx = (argbIdx + 1) % 3;

        long sumY = 0;
        int q = 0;
        for (int j = 0; j < h; j++) {
            int yr = j * ys, ur = (j >> 1) * us, vr = (j >> 1) * vs;
            for (int i = 0; i < w; i++) {
                int yv = (pxY[yr + i * yp] & 0xff) - 16;
                if (yv < 0) yv = 0;
                sumY += yv;
                int uu = (pxU[ur + (i >> 1) * up] & 0xff) - 128;
                int vv = (pxV[vr + (i >> 1) * vp] & 0xff) - 128;
                int r = (yv * 298 + vv * 409 + 128) >> 8;
                int g = (yv * 298 - uu * 100 - vv * 208 + 128) >> 8;
                int b = (yv * 298 + uu * 516 + 128) >> 8;
                if (r < 0) r = 0; else if (r > 255) r = 255;
                if (g < 0) g = 0; else if (g > 255) g = 255;
                if (b < 0) b = 0; else if (b > 255) b = 255;
                a[q++] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }

        long now = System.currentTimeMillis();
        if (fLastMs != 0) fGap = (int) (now - fLastMs);
        fLastMs = now;
        fFrames++;
        if (sumY / (w * (long) h) < 20) fBlacks++;   // 整帧亮度极低 = 黑帧

        if (frameView == null) return;
        // 不再「解码出来就立刻丢给 UI」：写进双缓冲，由固定节奏的渲染线程取最新一帧上屏。
        // 这样帧到达抖动（发送端编码忽快忽慢）不会直接变成肉眼可见的卡顿。
        int wr = 1 - dispWr;
        if (dispBufs[wr] == null || dispBufs[wr].length != w * h)
            dispBufs[wr] = new int[w * h];
        System.arraycopy(a, 0, dispBufs[wr], 0, w * h);
        dispWr = wr;
        dispW = w;
        dispH = h;
        dispReady = true;
    }

    // ---------------------------------------------------------- 上屏

    int[][] dispBufs = new int[3][];
    volatile int dispWr, dispW, dispH;
    volatile boolean dispReady;
    Thread dispThread;

    void startRenderLoop() {
        if (dispThread != null) return;
        dispThread = new Thread(new Runnable() {
            public void run() {
                while (running) {
                    try { Thread.sleep(16); } catch (Exception e) { return; }
                    if (!dispReady || frameView == null) continue;
                    final int[] buf = dispBufs[dispWr];
                    final int bw = dispW, bh = dispH;
                    if (buf == null) continue;
                    if (!posting.compareAndSet(false, true)) continue;
                    dispReady = false;
                    frameView.post(new Runnable() {
                        public void run() {
                            try { frameView.commit(buf, bw, bh); }
                            catch (Throwable e) { android.util.Log.e(TAG, "commit: " + e); }
                            finally { posting.set(false); }
                        }
                    });
                }
            }
        }, "disp");
        dispThread.start();
    }

    class FrameView extends View {
        Bitmap[] bufs = new Bitmap[3];
        int bi;
        Bitmap bmp;
        final RectF dst = new RectF();
        /** 亮度/对比度真的作用在画面上：Canvas 层用 ColorMatrix，GPU 混合，不改像素数组 */
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        final android.graphics.ColorMatrix cm = new android.graphics.ColorMatrix();
        float fxB = 1f, fxC = 1f;
        FrameView(Context c) { super(c); setBackgroundColor(0xFF000000); }

        void setFx(float b, float ct) {
            fxB = b; fxC = ct;
            float s = b * ct;
            float off = 127.5f * b * (1f - ct);
            cm.set(new float[]{
                    s, 0, 0, 0, off,
                    0, s, 0, 0, off,
                    0, 0, s, 0, off,
                    0, 0, 0, 1, 0});
            paint.setColorFilter(new android.graphics.ColorMatrixColorFilter(cm));
            invalidate();
        }

        /** 只在 UI 线程调用：写这张、显那张，写和画永远不撞同一块内存 */
        void commit(int[] argb, int w, int h) {
            Bitmap t = bufs[bi];
            if (t == null || t.getWidth() != w || t.getHeight() != h) {
                t = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bufs[bi] = t;
            }
            t.setPixels(argb, 0, w, 0, 0, w, h);
            bi = (bi + 1) % 3;
            bmp = t;
            invalidate();
        }

        protected void onDraw(Canvas c) {
            if (bmp == null) return;
            fDraws++;
            float k = Math.min(getWidth() / (float) bmp.getWidth(),
                               getHeight() / (float) bmp.getHeight());
            float dw = bmp.getWidth() * k, dh = bmp.getHeight() * k;
            float dx = (getWidth() - dw) / 2f, dy = (getHeight() - dh) / 2f;
            dst.set(dx, dy, dx + dw, dy + dh);
            c.drawBitmap(bmp, null, dst, paint);
        }
    }

    // ---------------------------------------------------------- 解码

    class Decoder {
        MediaCodec codec;
        int w, h;
        byte[] csd;
        volatile byte[] pendingCsd;
        long nextTry;
        long ptsUs;
        volatile int queued;
        String name = "?";
        volatile String err;

        Decoder(int w, int h) { this.w = w; this.h = h; }

        void setCsd(byte[] c) {
            csd = c;
            configureIfReady();
        }

        /** 这台机的解码器只要给 Surface 就抛无消息 IAE，所以干脆不用 Surface：
         *  configure 传 null，解码结果从 getOutputImage 拿，自己转 ARGB 上屏。 */
        synchronized void configureIfReady() {
            if (System.currentTimeMillis() < nextTry) return;
            if (codec != null) return;
            if (csd == null) { err = "csd 为空"; return; }
            StringBuilder why = new StringBuilder();
            try {
                MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
                f.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
                codec = MediaCodec.createDecoderByType("video/avc");
                codec.configure(f, null, null, 0);
                codec.start();
                pendingCsd = null;
                name = codec.getName();
                err = null;
                Log.i(TAG, "decoder(BB,csd-0) " + name + " " + w + "x" + h);
                return;
            } catch (Throwable e) {
                why.append("BB+csd-0:").append(e.getClass().getSimpleName());
                try { if (codec != null) codec.release(); } catch (Throwable ignored) {}
                codec = null;
            }
            try {
                MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
                codec = MediaCodec.createDecoderByType("video/avc");
                codec.configure(f, null, null, 0);
                codec.start();
                pendingCsd = csd;
                name = codec.getName();
                err = null;
                Log.i(TAG, "decoder(BB,注入csd) " + name + " " + w + "x" + h);
                return;
            } catch (Throwable e) {
                why.append("  BB+注入:").append(e.getClass().getSimpleName());
                try { if (codec != null) codec.release(); } catch (Throwable ignored) {}
                codec = null;
            }
            err = why.toString().trim();
            nextTry = System.currentTimeMillis() + 3000;
            Log.e(TAG, "解码器建不起来: " + err);
        }

        String codecName() { return (codec != null) ? name : "?"; }

        synchronized void push(byte[] data, int len, long pts, boolean key) {
            if (codec == null) {
                if (csd == null && key) {
                    byte[] c = findCsd(data, len);
                    if (c != null) { csd = c; configureIfReady(); }
                }
                if (codec == null) return;
            }
            try {
                drain();
                if (pendingCsd != null) {
                    int ci = codec.dequeueInputBuffer(1500);
                    if (ci >= 0) {
                        ByteBuffer cb = codec.getInputBuffer(ci);
                        if (cb != null) {
                            cb.clear();
                            cb.put(pendingCsd, 0, pendingCsd.length);
                            codec.queueInputBuffer(ci, 0, pendingCsd.length, 0,
                                    MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                            pendingCsd = null;
                        }
                    }
                }
                int idx = codec.dequeueInputBuffer(0);
                if (idx >= 0) {
                    ByteBuffer in = codec.getInputBuffer(idx);
                    if (in != null && len <= in.capacity()) {
                        in.clear();
                        in.put(data, 0, len);
                        ptsUs += 1; // 忽略墙钟抖动，按序解码
                        codec.queueInputBuffer(idx, 0, len, pts * 1000L, 0);	// pts 是毫秒，MediaCodec 收微秒
                        queued++;
                    } else {
                        codec.queueInputBuffer(idx, 0, 0, pts, 0);
                    }
                }
                // idx<0 表示输入队列满：直接丢这一帧，绝不憋队列
            } catch (Throwable e) {
                Log.e(TAG, "push: " + e);
            }
        }

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long vBaseWall = -1, vBasePts = -1, lastDrawAt = 0;
        int vDropped;

        void drain() {
            while (true) {
                int oi = codec.dequeueOutputBuffer(info, 0);
                if (oi >= 0) {
                    if (info.size != 0) {
                        Image img = null;
                        try {
                            img = codec.getOutputImage(oi);
                            if (img != null) onFrame(img);
                        } catch (Throwable e) {
                            Log.e(TAG, "out image: " + e);
                        } finally {
                            try { if (img != null) img.close(); } catch (Throwable ignored) {}
                        }
                    }
                    codec.releaseOutputBuffer(oi, false);
                    if (queued > 0) queued--;
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i(TAG, "out fmt " + codec.getOutputFormat());
                } else {
                    break;
                }
            }
        }

        void release() {
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Throwable ignored) {}
            codec = null;
        }
    }

    // ---------------------------------------------------------- 音频

    /** AAC 解码 + AudioTrack 播放，独立线程，不拖慢读循环 */
    class AudioPlayer {
        MediaCodec codec;
        AudioTrack track;
        byte[] asc;
        boolean rawMode;
        int sr = 48000, ch = 2;
        final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<>(200);
        Thread th;
        volatile boolean run = true;
        volatile long frames;
        boolean delayDone;
        boolean primed;
        long primedBytes;
        volatile long aFrames, aBytes;
        volatile int aRms;
        volatile String audioErr;

        AudioPlayer() {
            th = new Thread(new Runnable() {
                public void run() { loop(); }
            }, "audio");
            th.start();
        }

        void setAsc(byte[] a) {
            asc = a;
            rawMode = true;
            parseAsc(a);
            configure();
        }

        /** 没有 ASC 时按 AAC-LC 自造 2 字节 AudioSpecificConfig */
        byte[] buildAsc(int rate, int chans) {
            int[] idx = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
                    16000, 12000, 11025, 8000, 7350};
            int sf = 3;
            for (int i = 0; i < idx.length; i++) if (idx[i] == rate) { sf = i; break; }
            int c = Math.max(1, Math.min(6, chans));
            int b0 = (2 << 3) | ((sf >> 1) & 0x07);
            int b1 = ((sf & 1) << 7) | ((c & 0x0f) << 3);
            return new byte[]{(byte) b0, (byte) b1};
        }

        void parseAsc(byte[] a) {
            if (a == null || a.length < 2) return;
            int sf = ((a[0] & 0x07) << 1) | ((a[1] >> 7) & 1);
            int cfg = (a[1] >> 3) & 0x0F;
            sr = freq(sf);
            ch = (cfg >= 1 && cfg <= 6) ? cfg : 2;
            // 有 HE-AAC 时栈上会翻倍，这里保持标称值
        }

        int freq(int idx) {
            int[] t = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
                    16000, 12000, 11025, 8000, 7350};
            return (idx >= 0 && idx < t.length) ? t[idx] : 48000;
        }

        /** 从 ADTS 头取采样率/声道（没有 ASC 的兜底） */
        void parseAdts(byte[] f) {
            if (f == null || f.length < 4) return;
            if ((f[0] & 0xFF) != 0xFF || (f[1] & 0xF0) != 0xF0) return;
            int sf = ((f[2] >> 2) & 0x0F);
            int cfg = ((f[2] & 0x01) << 2) | ((f[3] >> 6) & 0x03);
            sr = freq(sf);
            ch = (cfg >= 1 && cfg <= 6) ? cfg : 2;
        }

        synchronized void configure() {
            if (codec != null) return;
            try {
                MediaFormat fmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sr, ch);
                byte[] use = asc;
                if (use == null) use = buildAsc(sr, ch);
                rawMode = true;
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(use));
                if (Build.VERSION.SDK_INT >= 23) {
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                }
                codec = MediaCodec.createDecoderByType("audio/mp4a-latm");
                codec.configure(fmt, null, null, 0);
                codec.start();

                int min = AudioTrack.getMinBufferSize(sr,
                        ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT);
                // 缓冲别贪大：512KB≈2.7 秒，声音会明显落后画面。这里压到 ~100ms 量级，
                // 依靠 write 阻塞做流控，延迟小、也不会囤出「声音追不上」。
                int buf = Math.max(min * 2, 32 * 1024);
                if (buf > 128 * 1024) buf = 128 * 1024;
                track = new AudioTrack(AudioManager.STREAM_MUSIC, sr,
                        ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT, buf, AudioTrack.MODE_STREAM);
                primed = false; primedBytes = 0;
                try { track.play(); } catch (Throwable ignored) {}
                primed = true;
                Log.i(TAG, "audio " + sr + "Hz " + ch + "ch raw=" + rawMode);
            } catch (Throwable e) {
                Log.e(TAG, "audio cfg: " + e);
                audioErr = e.getClass().getSimpleName() + ": " + e.getMessage();
                try { if (codec != null) codec.release(); } catch (Exception ignored) {}
                codec = null;
                try { if (track != null) track.release(); } catch (Exception ignored) {}
                track = null;
            }
        }

        void push(byte[] f) {
            if (!q.offer(f)) { q.poll(); q.offer(f); }
        }

        void loop() {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            byte[] pending = null;
            while (run) {
                byte[] f = pending;
                pending = null;
                if (f == null) {
                    try { f = q.poll(10, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
                }
                if (f == null) {
                    if (codec != null) drain(bi);
                    continue;
                }
                if (codec == null) {
                    if (!rawMode) parseAdts(f);   // ADTS 兜底
                    configure();
                    if (codec == null) continue;
                }
                try {
                    pending = f;
                    int idx = codec.dequeueInputBuffer(20 * 1000);
                    if (idx >= 0) {
                        ByteBuffer in = codec.getInputBuffer(idx);
                        if (in != null && f.length <= in.capacity()) {
                            in.clear();
                            in.put(f, 0, f.length);
                            codec.queueInputBuffer(idx, 0, f.length, frames * 1000L, 0);
                            frames++;
                            pending = null;
                        } else {
                            codec.queueInputBuffer(idx, 0, 0, frames * 1000L, 0);
                        }
                    }
                    drain(bi);
                } catch (Exception e) {
                    Log.e(TAG, "audio push: " + e);
                    pending = null;
                }
            }
        }

        void drain(MediaCodec.BufferInfo bi) {
            try {
                while (true) {
                    int oi = codec.dequeueOutputBuffer(bi, 0);
                    if (oi >= 0) {
                        ByteBuffer out = codec.getOutputBuffer(oi);
                        if (out != null && bi.size > 0) {
                            byte[] pcm = new byte[bi.size];
                            out.position(bi.offset);
                            out.get(pcm, 0, bi.size);
                            if (track != null) {
                                int wrote = pcm.length;
                                if (!delayDone) {
                                    delayDone = true;
                                    int dms = (sp != null) ? sp.getInt("adelay", 0) : 0;
                                    int bpm = sr * ch * 2 / 1000;
                                    if (bpm > 0 && dms > 0) {
                                        int sk = Math.min(pcm.length, dms * bpm);
                                        track.write(pcm, sk, pcm.length - sk);
                                    } else if (bpm > 0 && dms < 0) {
                                        byte[] silence = new byte[(-dms) * bpm];
                                        track.write(silence, 0, silence.length);
                                        track.write(pcm, 0, pcm.length);
                                    } else {
                                        track.write(pcm, 0, pcm.length);
                                    }
                                } else {
                                    track.write(pcm, 0, pcm.length);
                                }
                                primedBytes += wrote;
                                aFrames++;
                                aBytes += wrote;
                                int sum = 0, cnt = 0;
                                for (int i = 0; i + 1 < pcm.length; i += 8) {
                                    short v = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
                                    sum += (int) v * v; cnt++;
                                }
                                if (cnt > 0) aRms = (int) Math.sqrt((double) sum / cnt);
                                if (!primed && primedBytes >= (long) sr * ch * 2 / 8) {
                                    primed = true;
                                    try { track.play(); } catch (Throwable ignored) {}
                                }
                            }
                        }
                        codec.releaseOutputBuffer(oi, false);
                    } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Log.i(TAG, "audio out fmt " + codec.getOutputFormat());
                    } else {
                        break;
                    }
                }
            } catch (Exception ignored) {}
        }

        void release() {
            run = false;
            try { if (th != null) th.interrupt(); } catch (Exception ignored) {}
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
            try { if (track != null) { track.stop(); track.release(); } } catch (Exception ignored) {}
        }
    }

    // ---------------------------------------------------------- Surface

    /** GL 层建好自己的 SurfaceTexture 后，把解码输出 Surface 交过来 */
    @Override
    public void onVideoSurface(Surface s) {
        surface = s;
        Log.i(TAG, "decoder surface <- GL");
        ui.post(new Runnable() {
            public void run() {
                if (decoder != null) {
                    byte[] c = decoder.csd;
                    int w = decoder.w, h = decoder.h;
                    decoder.release();
                    decoder = new Decoder(w, h);
                    if (c != null) decoder.setCsd(c);
                }
                setOverlay("LanCast 接收端\nGL 就绪 · 端口 " + port + "\n本机 " + localIp());
            }
        });
    }

    // ---------------------------------------------------------- OSD / 遥控

    void glApply() {
        float b = brightness() / 100f, ct = contrast() / 100f;
        if (frameView != null) frameView.setFx(b, ct);   // 真正上屏的是 FrameView
        if (surfaceView != null) {                       // GlView 那条路不参与上屏，顺手同步
            surfaceView.setBrightness(b);
            surfaceView.setContrast(ct);
        }
    }

    /** sp 在 onCreate 后段才赋值（FrameView 先建），这里必须兜住 null，否则启动即 NPE 闪退 */
    public int brightness() { return sp == null ? 100 : sp.getInt("bright", 100); }
    public int contrast() { return sp == null ? 100 : sp.getInt("contrast", 100); }
    public int volume() { return sp == null ? 100 : sp.getInt("vol", 100); }
    public boolean autoInput() { return sp == null || sp.getBoolean("autoInput", true); }

    public void setBrightness(int v) {
        sp.edit().putInt("bright", v).apply();
        glApply();
        if (osd != null) {
            osd.invalidate();
            if (!osd.isOpen()) osd.flash("亮度  " + v + "%");
        }
    }

    public void setContrast(int v) {
        sp.edit().putInt("contrast", v).apply();
        glApply();
        if (osd != null) {
            osd.invalidate();
            if (!osd.isOpen()) osd.flash("对比度  " + v + "%");
        }
    }

    public void setVolume(int v) {
        sp.edit().putInt("vol", v).apply();
        if (audio != null && audio.track != null) audio.track.setVolume(v / 100f);
        if (osd != null) {
            osd.invalidate();
            if (!osd.isOpen()) osd.flash("音量  " + v + "%");
        }
    }

    public void setAutoInput(boolean a) {
        sp.edit().putBoolean("autoInput", a).apply();
        if (inputMask != null) inputMask.setVisibility(a ? View.GONE : View.VISIBLE);
        if (osd != null) {
            osd.invalidate();
            if (!osd.isOpen()) osd.flash("输入源  " + (a ? "自动" : "手动"));
        }
    }

    public String infoText() {
        String res = (decoder != null) ? (decoder.w + "×" + decoder.h) : "无信号";
        return "本机 " + localIp() + ":" + port + "\n接收端口 " + port + " · 遥控 15996\n画面 " + res
                + "\n版本 " + RemoteCtl.VER + " · 支持 MPEG-TS";
    }

    /** 遥控器握手回执：设备名 / IP / 视频端口 / 版本 / 当前亮度 / 对比度 / 音量 / 输入源 */
    String remoteInfo() {
        String name = sp.getString("name", Build.MODEL);
        return "REMOTE_OK|" + name + "|" + localIp() + "|" + port + "|" + RemoteCtl.VER
                + "|" + brightness() + "|" + contrast() + "|" + volume()
                + "|" + (autoInput() ? "AUTO" : "MANUAL");
    }

    /** 遥控指令入口；返回 true 表示认这条指令 */
    public boolean onRemote(String cmd) {
        if (cmd == null) return false;
        try {
            if (cmd.equals("BR+")) { setBrightness(Osd.clamp(brightness() + 10, 0, 200)); return true; }
            if (cmd.equals("BR-")) { setBrightness(Osd.clamp(brightness() - 10, 0, 200)); return true; }
            if (cmd.startsWith("BR=")) { setBrightness(Osd.clamp(Integer.parseInt(cmd.substring(3)), 0, 200)); return true; }
            if (cmd.equals("CT+")) { setContrast(Osd.clamp(contrast() + 10, 0, 200)); return true; }
            if (cmd.equals("CT-")) { setContrast(Osd.clamp(contrast() - 10, 0, 200)); return true; }
            if (cmd.startsWith("CT=")) { setContrast(Osd.clamp(Integer.parseInt(cmd.substring(3)), 0, 200)); return true; }
            if (cmd.equals("VOL+")) { setVolume(Osd.clamp(volume() + 10, 0, 100)); return true; }
            if (cmd.equals("VOL-")) { setVolume(Osd.clamp(volume() - 10, 0, 100)); return true; }
            if (cmd.startsWith("VOL=")) { setVolume(Osd.clamp(Integer.parseInt(cmd.substring(4)), 0, 100)); return true; }
            if (cmd.equals("INPUT:AUTO")) { setAutoInput(true); return true; }
            if (cmd.equals("INPUT:MANUAL")) { setAutoInput(false); return true; }
            if (cmd.equals("MENU") || cmd.equals("UP") || cmd.equals("DOWN")
                    || cmd.equals("LEFT") || cmd.equals("RIGHT") || cmd.equals("OK")
                    || cmd.equals("BACK")) {
                final String c = cmd;
                ui.post(new Runnable() { public void run() { if (osd != null) osd.action(c); } });
                return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "onRemote: " + e);
        }
        return false;
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent e) {
        if (osd == null) return super.onKeyDown(keyCode, e);   /* 隐私弹窗阶段还没建 OSD */
        String a = null;
        if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP) a = "UP";
        else if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) a = "DOWN";
        else if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT) a = "LEFT";
        else if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT) a = "RIGHT";
        else if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == android.view.KeyEvent.KEYCODE_ENTER) a = "OK";
        else if (keyCode == android.view.KeyEvent.KEYCODE_MENU) a = "MENU";
        else if (keyCode == android.view.KeyEvent.KEYCODE_BACK) a = "BACK";
        if (a != null && osd != null) {
            if ("BACK".equals(a) && !osd.isOpen()) return super.onKeyDown(keyCode, e);
            osd.action(a);
            return true;
        }
        return super.onKeyDown(keyCode, e);
    }

    @Override
    protected void onDestroy() {
        running = false;
        try { if (remote != null) remote.stop(); } catch (Exception ignored) {}
        try { if (client != null) client.close(); } catch (Exception ignored) {}
        try { if (decoder != null) decoder.release(); } catch (Exception ignored) {}
        try { if (audio != null) audio.release(); } catch (Exception ignored) {}
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }
}
