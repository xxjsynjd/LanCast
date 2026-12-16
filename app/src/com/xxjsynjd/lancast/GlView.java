package com.xxjsynjd.lancast;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * 把 SurfaceTexture 的 OES 纹理画满屏，shader 里做亮度/对比度/饱和度。
 * MediaCodec 的输出 Surface 由这里提供（getInputSurface），所以画面不再直上 SurfaceView，
 * 而是过一遍 GL，遥控器才调得动亮度对比度。
 */
public class GlView extends GLSurfaceView implements GLSurfaceView.Renderer,
        SurfaceTexture.OnFrameAvailableListener {

    public interface Listener {
        void onVideoSurface(Surface s);
    }

    private static final String TAG = "LanCastGL";

    private static final String VS =
            "attribute vec4 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "uniform mat4 uMtx;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "  vTex = (uMtx * vec4(aTex, 0.0, 1.0)).xy;\n" +
            "}\n";

    private static final String FS =
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform float uBright;\n" +
            "uniform float uCont;\n" +
            "uniform float uSat;\n" +
            "void main() {\n" +
            "  vec3 c = texture2D(uTex, vTex).rgb;\n" +
            "  c = (c - 0.5) * uCont + 0.5;\n" +
            "  c = c * uBright;\n" +
            "  float g = dot(c, vec3(0.299, 0.587, 0.114));\n" +
            "  c = mix(vec3(g), c, uSat);\n" +
            "  gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);\n" +
            "}\n";

    private Listener listener;
    private SurfaceTexture st;
    private Surface surf;
    private int texId = 0, prog = 0;
    private int aPos = -1, aTex = -1, uTex = -1, uMtx = -1, uBright = -1, uCont = -1, uSat = -1;
    private FloatBuffer vb, tb;
    private final float[] mtx = new float[16];
    private volatile boolean frameAvail;
    private volatile float bright = 1f, contrast = 1f, sat = 1f;

    public GlView(Context c) {
        super(c);
        setEGLContextClientVersion(2);
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
        Matrix.setIdentityM(mtx, 0);
    }

    public void setListener(Listener l) { listener = l; }

    public void setBrightness(float f) { bright = f; requestRender(); }
    public void setContrast(float f) { contrast = f; requestRender(); }
    public void setSaturation(float f) { sat = f; requestRender(); }

    private static FloatBuffer fb(float[] a) {
        FloatBuffer b = ByteBuffer.allocateDirect(a.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(a).position(0);
        return b;
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "shader: " + GLES20.glGetShaderInfoLog(s));
        }
        return s;
    }

    @Override
    public void onSurfaceCreated(GL10 unused, EGLConfig cfg) {
        GLES20.glClearColor(0f, 0f, 0f, 1f);

        prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, shader(GLES20.GL_VERTEX_SHADER, VS));
        GLES20.glAttachShader(prog, shader(GLES20.GL_FRAGMENT_SHADER, FS));
        GLES20.glLinkProgram(prog);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) Log.e(TAG, "link: " + GLES20.glGetProgramInfoLog(prog));

        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        aTex = GLES20.glGetAttribLocation(prog, "aTex");
        uMtx = GLES20.glGetUniformLocation(prog, "uMtx");
        uTex = GLES20.glGetUniformLocation(prog, "uTex");
        uBright = GLES20.glGetUniformLocation(prog, "uBright");
        uCont = GLES20.glGetUniformLocation(prog, "uCont");
        uSat = GLES20.glGetUniformLocation(prog, "uSat");

        vb = fb(new float[]{
                -1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f
        });
        tb = fb(new float[]{
                0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f
        });

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        st = new SurfaceTexture(texId);
        st.setOnFrameAvailableListener(this);
        surf = new Surface(st);
        Log.i(TAG, "video surface ready");

        final Listener l = listener;
        if (l != null) {
            post(new Runnable() {
                public void run() { l.onVideoSurface(surf); }
            });
        }
    }

    @Override
    public void onSurfaceChanged(GL10 unused, int w, int h) {
        GLES20.glViewport(0, 0, w, h);
    }

    @Override
    public void onDrawFrame(GL10 unused) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if (st == null) return;
        if (frameAvail) {
            try { st.updateTexImage(); } catch (Exception e) { return; }
            st.getTransformMatrix(mtx);
            frameAvail = false;
        }
        GLES20.glUseProgram(prog);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniform1i(uTex, 0);
        GLES20.glUniformMatrix4fv(uMtx, 1, false, mtx, 0);
        GLES20.glUniform1f(uBright, bright);
        GLES20.glUniform1f(uCont, contrast);
        GLES20.glUniform1f(uSat, sat);

        vb.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vb);
        GLES20.glEnableVertexAttribArray(aPos);
        tb.position(0);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, tb);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
    }

    @Override
    public void onFrameAvailable(SurfaceTexture sf) {
        frameAvail = true;
        requestRender();
    }


    /** 解码器输出的 SurfaceTexture buffer 尺寸：不对齐会让 configure 直接抛无消息的 IllegalArgumentException */
    public void setVideoSize(final int w, final int h) {
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        queueEvent(new Runnable() {
            public void run() {
                try {
                    if (st != null) {
                        st.setDefaultBufferSize(w, h);
                        Log.i(TAG, "surface buffer " + w + "x" + h);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "setDefaultBufferSize: " + t);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
    }

    public void releaseGl() {
        try { if (surf != null) surf.release(); } catch (Exception ignored) {}
        try { if (st != null) st.release(); } catch (Exception ignored) {}
        surf = null;
        st = null;
    }
}
