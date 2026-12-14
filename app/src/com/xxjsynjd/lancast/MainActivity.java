package com.xxjsynjd.lancast;

import android.app.Activity;
import android.graphics.Color;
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

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (getActionBar() != null) getActionBar().hide();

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
        setContentView(root);

        surfaceView.setListener(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE, "LanCast:screen");
        wake.setReferenceCounted(false);
        wake.acquire();

        sp = getSharedPreferences("lancast", MODE_PRIVATE);
        port = sp.getInt("port", PORT);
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
        ui.post(new Runnable() { public void run() { overlay.setText(s); } });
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
        if (readThread != null) {
            try { readThread.interrupt(); } catch (Exception ignored) {}
        }
        readThread = new Thread(new Runnable() {
            public void run() {
                DataInputStream in;
                try { in = new DataInputStream(s.getInputStream()); } catch (Exception e) { return; }
                byte[] hdr = new byte[HDR];
                byte[] buf = new byte[4 * 1024 * 1024];
                statT0 = System.currentTimeMillis();
                statBytes = 0; statFrames = 0;
                try {
                    while (running && client == s) {
                        in.readFully(hdr, 0, HDR);
                        ByteBuffer hb = ByteBuffer.wrap(hdr); // 小端解析
                        int magic = hb.getInt();
                        if (magic != MAGIC) { Log.e(TAG, "bad magic " + Integer.toHexString(magic)); break; }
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
                        if (size <= 0 || size > buf.length) { Log.e(TAG, "bad size " + size); break; }
                        in.readFully(buf, 0, size);

                        if (type == 2) { // SPS/PPS
                            decoder = new Decoder(surface, w, h);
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
                            decoder = new Decoder(surface, w, h);
                        }
                        byte[] csd = findCsd(buf, size);
                        if (csd != null && decoder.csd == null) decoder.setCsd(csd);
                        decoder.push(buf, size, pts / 1000L, (flags & 1) != 0);

                        applyScale(w, h);
                        statBytes += size; statFrames++;
                        long now = System.currentTimeMillis();
                        if (now - statT0 > 500) {
                            double sec = (now - statT0) / 1000.0;
                            final double mbps = (statBytes * 8.0 / 1e6) / sec;
                            final double f = statFrames / sec;
                            setOverlay(String.format(Locale.US,
                                    "LanCast 接收端\n来自 %s\n%d×%d @%d  解码 %s\n%.0f fps  %.1f Mbps  队列 %d",
                                    s.getInetAddress().getHostAddress(), w, h, fps,
                                    decoder.codecName(), f, mbps, decoder.queued));
                            statT0 = now; statBytes = 0; statFrames = 0;
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "read end: " + e);
                } finally {
                    try { s.close(); } catch (Exception ignored) {}
                    if (client == s) {
                        client = null;
                        notifyGuard(0, "");
                        setOverlay("LanCast 接收端\n连接已断开，等待重连 · 端口 " + PORT + "\n本机 " + localIp());
                    }
                }
            }
        }, "read");
        readThread.start();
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
        int n = s2 - s1;
        byte[] d = new byte[n];
        System.arraycopy(buf, s1, d, 0, n);
        return d;
    }

    // ---------------------------------------------------------- 解码

    class Decoder {
        MediaCodec codec;
        Surface surface;
        Surface used;
        int w, h;
        byte[] csd;
        long ptsUs;
        volatile int queued;
        String name = "?";

        Decoder(Surface s, int w, int h) {
            this.surface = s; this.w = w; this.h = h;
        }

        void setCsd(byte[] c) {
            csd = c;
            configureIfReady();
        }

        synchronized void configureIfReady() {
            if (csd == null || surface == null) return;
            if (codec != null && used == surface) return;
            if (codec != null) { try { codec.stop(); codec.release(); } catch (Exception ignored) {} codec = null; }
            try {
                MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                codec = MediaCodec.createDecoderByType("video/avc");
                codec.configure(fmt, surface, null, 0);
                codec.start();
                used = surface;
                name = codec.getName();
                Log.i(TAG, "decoder " + name + " " + w + "x" + h);
            } catch (Exception e) {
                Log.e(TAG, "configure: " + e);
                try { if (codec != null) codec.release(); } catch (Exception ignored) {}
                codec = null;
            }
        }

        String codecName() { return name; }

        synchronized void push(byte[] data, int len, long pts, boolean key) {
            if (codec != null && used != surface) configureIfReady();
            if (codec == null) {
                if (csd == null && key) {
                    byte[] c = findCsd(data, len);
                    if (c != null) { csd = c; configureIfReady(); }
                }
                return;
            }
            try {
                // 先吐输出，避免输出缓冲堵住
                drain();

                int idx = codec.dequeueInputBuffer(0);
                if (idx >= 0) {
                    ByteBuffer in = codec.getInputBuffer(idx);
                    if (in != null && len <= in.capacity()) {
                        in.clear();
                        in.put(data, 0, len);
                        ptsUs += 1; // 忽略墙钟抖动，按序解码
                        codec.queueInputBuffer(idx, 0, len, pts, 0);
                        queued++;
                    } else {
                        codec.queueInputBuffer(idx, 0, 0, pts, 0);
                    }
                }
                // idx<0 表示输入队列满：直接丢这一帧，绝不憋队列
            } catch (Exception e) {
                Log.e(TAG, "push: " + e);
            }
        }

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        void drain() {
            while (true) {
                int oi = codec.dequeueOutputBuffer(info, 0);
                if (oi >= 0) {
                    codec.releaseOutputBuffer(oi, info.size != 0);
                    if (queued > 0) queued--;
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i(TAG, "out fmt " + codec.getOutputFormat());
                } else {
                    break;
                }
            }
        }

        void release() {
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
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
        final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<>(40);
        Thread th;
        volatile boolean run = true;
        volatile long frames;
        boolean delayDone;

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
                if (rawMode && asc != null) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(asc));
                if (Build.VERSION.SDK_INT >= 23) {
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                }
                codec = MediaCodec.createDecoderByType("audio/mp4a-latm");
                codec.configure(fmt, null, null, 0);
                codec.start();

                int min = AudioTrack.getMinBufferSize(sr,
                        ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT);
                int buf = Math.max(min * 4, 512 * 1024);
                track = new AudioTrack(AudioManager.STREAM_MUSIC, sr,
                        ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT, buf, AudioTrack.MODE_STREAM);
                track.play();
                Log.i(TAG, "audio " + sr + "Hz " + ch + "ch raw=" + rawMode);
            } catch (Exception e) {
                Log.e(TAG, "audio cfg: " + e);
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
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            while (run) {
                byte[] f = null;
                try { f = q.poll(20, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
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
                    int idx = codec.dequeueInputBuffer(5 * 1000);
                    if (idx >= 0) {
                        ByteBuffer in = codec.getInputBuffer(idx);
                        if (in != null && f.length <= in.capacity()) {
                            in.clear();
                            in.put(f, 0, f.length);
                            codec.queueInputBuffer(idx, 0, f.length, frames * 1000L, 0);
                            frames++;
                        } else {
                            codec.queueInputBuffer(idx, 0, 0, frames * 1000L, 0);
                        }
                    }
                    drain(bi);
                } catch (Exception e) {
                    Log.e(TAG, "audio push: " + e);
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
                    decoder = new Decoder(surface, w, h);
                    if (c != null) decoder.setCsd(c);
                }
                setOverlay("LanCast 接收端\nGL 就绪 · 端口 " + port + "\n本机 " + localIp());
            }
        });
    }

    // ---------------------------------------------------------- OSD / 遥控

    void glApply() {
        if (surfaceView == null) return;
        surfaceView.setBrightness(brightness() / 100f);
        surfaceView.setContrast(contrast() / 100f);
    }

    public int brightness() { return sp.getInt("bright", 100); }
    public int contrast() { return sp.getInt("contrast", 100); }
    public int volume() { return sp.getInt("vol", 100); }
    public boolean autoInput() { return sp.getBoolean("autoInput", true); }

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
                + "\n版本 1.1.0";
    }

    String remoteInfo() {
        String name = sp.getString("name", Build.MODEL);
        return "REMOTE_OK|" + name + "|" + localIp() + "|" + port + "|1.1.0";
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
