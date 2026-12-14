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

/**
 * LanCast 安卓接收端：只收不发。
 * 监听 TCP 15999，按 32 字节头 + 裸 H.264 Annex-B 收帧，MediaCodec 硬解直上 Surface。
 * 头格式与 lan-cast.c 的 lc_hdr 一致（小端）。
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback {

    static final String TAG = "LanCast";
    static final int PORT = 15999;
    static final int HDR = 32;
    static final int MAGIC = 0x5453434C; // "LCST"

    SurfaceView surfaceView;
    TextView overlay;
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
        surfaceView = new SurfaceView(this);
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

        surfaceView.getHolder().addCallback(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE, "LanCast:screen");
        wake.setReferenceCounted(false);
        wake.acquire();

        setOverlay("LanCast 接收端\n等待连接 · 端口 " + PORT + "\n本机 " + localIp());
        startAccept();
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

    // ---------------------------------------------------------- 监听

    void startAccept() {
        acceptThread = new Thread(new Runnable() {
            public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket(PORT);
                    ss.setReuseAddress(true);
                    Log.i(TAG, "listen " + PORT);
                    while (running) {
                        Socket s = ss.accept();
                        s.setTcpNoDelay(true);
                        s.setReceiveBufferSize(4 * 1024 * 1024);
                        Socket old = client;
                        client = s;
                        if (old != null) { try { old.close(); } catch (Exception ignored) {} }
                        Log.i(TAG, "client " + s.getInetAddress());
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
            if (codec != null || csd == null || surface == null) return;
            try {
                MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                codec = MediaCodec.createDecoderByType("video/avc");
                codec.configure(fmt, surface, null, 0);
                codec.start();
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
                            if (track != null) track.write(pcm, 0, pcm.length);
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

    @Override
    public void surfaceCreated(SurfaceHolder h) {
        surface = h.getSurface();
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
        surface = h.getSurface();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        surface = null;
    }

    @Override
    protected void onDestroy() {
        running = false;
        try { if (client != null) client.close(); } catch (Exception ignored) {}
        try { if (decoder != null) decoder.release(); } catch (Exception ignored) {}
        try { if (audio != null) audio.release(); } catch (Exception ignored) {}
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }
}
