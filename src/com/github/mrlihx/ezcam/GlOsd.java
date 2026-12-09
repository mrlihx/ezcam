/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 相机帧 → GL 渲染 → 编码器输入面，渲染时在画面里叠加"年月日时分秒 + 电量"。
 */
public class GlOsd {

    private static final String TAG = "EzCam";
    private static final boolean DEBUG_BOX = false;
    private static final float[] FULL_POS = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
    private static final boolean USE_ST_MATRIX = false;
    private static final float[] FULL_TEX = {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};

    private static final String VS_OES =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;\n" +
            "  gl_Position = aPos;\n" +
            "}\n";

    private static final String FS_OES =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex);\n" +
            "}\n";

    private static final String VS_OSD =
            "attribute vec4 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  vTex = aTex;\n" +
            "  gl_Position = aPos;\n" +
            "}\n";

    private static final String FS_OSD =
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sTex;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex);\n" +
            "}\n";

    private final int width;
    private final int height;
    private int glW, glH;   // EGL 目标面真实像素（编码器可能按 16 对齐到 1088）

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private EGLConfig eglConfig;

    private int texOes = 0;
    private int osdTex = 0;
    private int progOes = 0;
    private int progOsd = 0;
    private int aPosOes, aTexOes, uMatrix;
    private int aPosOsd, aTexOsd, uOsdTex;

    private SurfaceTexture surfaceTexture;
    private Surface cameraSurface;
    private final float[] texMatrix = new float[16];
    /** 有效旋转角（0/90/180/270），由相机传感器方向与输出方向动态推导 */
    private volatile int rotationDeg = 0;
    private volatile boolean mirrorH = false;

    private HandlerThread glThread;
    private Handler glHandler;
    private volatile boolean running = false;

    private FloatBuffer quadPos;
    private FloatBuffer quadTex;
    private final FloatBuffer osdPos = floatBuffer(8);
    private final FloatBuffer osdTexBuf = floatBuffer(8);

    private final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String lastText = "";
    private int osdBmpW = 0, osdBmpH = 0;

    private volatile int batteryPct = -1;
    private volatile boolean charging = false;
    private long frames = 0;
    private long lastPtsNs = 0;

    public GlOsd(int width, int height) {
        this.width = width;
        this.height = height;
        quadPos = floatBuffer(FULL_POS.length);
        quadPos.put(FULL_POS).position(0);
        quadTex = floatBuffer(FULL_TEX.length);
        quadTex.put(FULL_TEX).position(0);
        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(44f);
        textPaint.setTypeface(android.graphics.Typeface.MONOSPACE);
        textPaint.setFakeBoldText(true);
        bgPaint.setColor(Color.argb(150, 0, 0, 0));
    }

    private static FloatBuffer floatBuffer(int n) {
        ByteBuffer bb = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder());
        return bb.asFloatBuffer();
    }

    public void setBattery(int pct, boolean charging) {
        this.batteryPct = pct;
        this.charging = charging;
    }

    public long frames() { return frames; }

    /** 相机要往这里送帧 */
    public Surface cameraSurface() { return cameraSurface; }

    /** 编码器的输入面作为 GL 渲染目标 */
    public void start(Surface encoderInput) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1);

        int[] attrib = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
        };
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] num = new int[1];
        EGL14.eglChooseConfig(eglDisplay, attrib, 0, cfgs, 0, 1, num, 0);
        eglConfig = cfgs[0];
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, encoderInput,
                new int[]{EGL14.EGL_NONE}, 0);
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "EGL 窗口面创建失败");
            return;
        }
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);

        int[] q = new int[1];
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, q, 0);
        glW = q[0];
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, q, 0);
        glH = q[0];
        if (glW <= 0 || glH <= 0) { glW = width; glH = height; }
        Log.i(TAG, "渲染面 " + glW + "x" + glH + "，视频 " + width + "x" + height);

        progOes = buildProgram(VS_OES, FS_OES);
        progOsd = buildProgram(VS_OSD, FS_OSD);
        aPosOes = GLES20.glGetAttribLocation(progOes, "aPos");
        aTexOes = GLES20.glGetAttribLocation(progOes, "aTex");
        uMatrix = GLES20.glGetUniformLocation(progOes, "uTexMatrix");
        aPosOsd = GLES20.glGetAttribLocation(progOsd, "aPos");
        aTexOsd = GLES20.glGetAttribLocation(progOsd, "aTex");
        uOsdTex = GLES20.glGetUniformLocation(progOsd, "sTex");

        int[] tex = new int[2];
        GLES20.glGenTextures(2, tex, 0);
        texOes = tex[0];
        osdTex = tex[1];

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, osdTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        surfaceTexture = new SurfaceTexture(texOes);
        surfaceTexture.setDefaultBufferSize(width, height);
        cameraSurface = new Surface(surfaceTexture);

        // context 交给 GL 线程
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);

        running = true;
        glThread = new HandlerThread("gl");
        glThread.start();
        glHandler = new Handler(glThread.getLooper());
        glHandler.post(new Runnable() {
            @Override public void run() {
                if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                    Log.e(TAG, "GL 线程 makeCurrent 失败");
                    return;
                }
                GLES20.glViewport(0, 0, glW, glH);
                surfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                    @Override public void onFrameAvailable(SurfaceTexture st) { render(); }
                }, glHandler);
                Log.i(TAG, "OSD 渲染就绪 " + width + "x" + height);
            }
        });
    }

    private void render() {
        if (!running) return;
        try {
            surfaceTexture.updateTexImage();
            surfaceTexture.getTransformMatrix(texMatrix);
            if (frames == 1) {
                Log.i(TAG, "texMatrix=" + java.util.Arrays.toString(texMatrix)
                        + " gl=" + glW + "x" + glH + " video=" + width + "x" + height);
            }
            long tsNs = surfaceTexture.getTimestamp();
            // 相机重连后时间戳会回退，必须强行单调递增，否则编码器会出现画面撕裂/扭曲
            if (tsNs <= 0 || (lastPtsNs > 0 && tsNs <= lastPtsNs)) {
                tsNs = lastPtsNs + 33333333L;
            }
            lastPtsNs = tsNs;

            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0f, 0f, 0f, 1f);

            if (USE_ST_MATRIX) {
                float[] ident = {1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f};
                GLES20.glViewport(0, 0, glW, glH);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                // 左半：单位矩阵（不做纹理变换）
                GLES20.glViewport(0, 0, glW / 2, glH);
                fillQuadHalf(glW / 2);
                drawCam(ident);
                // 右半：相机给的 texMatrix
                GLES20.glViewport(glW / 2, 0, glW / 2, glH);
                drawCam(texMatrix);
                GLES20.glViewport(0, 0, glW, glH);
            } else {
                GLES20.glViewport(0, 0, glW, glH);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                fillQuad();
                drawCam(uvMatrix());
            }

            drawOsd();

            // 几何自检：在编码坐标系里画 200x200 像素的方块，用于验证输出是否等比
            if (DEBUG_BOX) {
                GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
                GLES20.glScissor(100, 100, 200, 200);
                GLES20.glClearColor(1f, 0f, 0f, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
                GLES20.glClearColor(0f, 0f, 0f, 1f);
            }

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, tsNs);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
            frames++;
        } catch (Exception e) {
            Log.e(TAG, "渲染异常", e);
        }
    }


    /** 按当前旋转角动态生成纹理坐标变换矩阵（不写死任何方向） */
    private float[] uvMatrix() {
        int r = ((rotationDeg % 360) + 360) % 360;
        float[] m = new float[16];
        m[0] = 1f; m[5] = 1f; m[10] = 1f; m[15] = 1f;
        switch (r) {
            case 90:  m[0]=0f; m[1]=-1f; m[4]=1f; m[5]=0f; m[13]=1f; break;            // u'=v, v'=1-u
            case 180: m[0]=-1f; m[5]=-1f; m[12]=1f; m[13]=1f; break;                    // u'=1-u, v'=1-v
            case 270: m[0]=0f; m[1]=1f; m[4]=-1f; m[5]=0f; m[12]=1f; break;            // u'=1-v, v'=u
            default: break;
        }
        if (mirrorH) { m[0]=-m[0]; m[4]=-m[4]; m[12]=1f-m[12]; }
        return m;
    }

    public void setOrientation(int deg, boolean mirror) {
        this.rotationDeg = deg;
        this.mirrorH = mirror;
        Log.i(TAG, "画面方向 旋转 " + deg + "° 镜像 " + mirror);
    }

    /** 旋转后内容的长宽比（90/270 时宽高互换） */
    private float contentAspect() {
        int r = ((rotationDeg % 360) + 360) % 360;
        return (r == 90 || r == 270) ? (height / (float) width) : (width / (float) height);
    }

    private void drawCam(float[] m) {
        GLES20.glUseProgram(progOes);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes);
        GLES20.glUniformMatrix4fv(uMatrix, 1, false, m, 0);
        GLES20.glEnableVertexAttribArray(aPosOes);
        GLES20.glVertexAttribPointer(aPosOes, 2, GLES20.GL_FLOAT, false, 0, quadPos);
        GLES20.glEnableVertexAttribArray(aTexOes);
        GLES20.glVertexAttribPointer(aTexOes, 2, GLES20.GL_FLOAT, false, 0, quadTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPosOes);
        GLES20.glDisableVertexAttribArray(aTexOes);
    }

    /** 半屏渲染时的等比铺放 */
    private void fillQuadHalf(int halfW) {
        float w = 1f, h = 1f;
        if (halfW > 0 && glH > 0 && width > 0 && height > 0) {
            float va = width / (float) height;
            float sa = halfW / (float) glH;
            if (sa > va) w = va / sa; else h = sa / va;
        }
        quadPos.clear();
        quadPos.put(-w).put(-h).put(w).put(-h).put(-w).put(h).put(w).put(h).position(0);
    }

    /** 按视频比例铺满渲染面，比例不一致时居中留边，绝不拉伸画面 */
    private void fillQuad() {
        float w = 1f, h = 1f;
        if (glW > 0 && glH > 0 && width > 0 && height > 0) {
            float va = contentAspect();
            float sa = glW / (float) glH;
            if (sa > va) w = va / sa; else h = sa / va;
        }
        quadPos.clear();
        quadPos.put(-w).put(-h).put(w).put(-h).put(-w).put(h).put(w).put(h).position(0);
    }

    private void drawOsd() {
        String sig = signature();
        if (!sig.equals(lastText)) {
            lastText = sig;
            uploadOsd();
        }
        if (osdBmpW == 0) return;

        // 左上角，小字、无底色
        float drawH = height * 0.044f;
        float drawW = drawH * osdBmpW / (float) osdBmpH;
        float margin = height * 0.022f;
        float left = margin;
        float top = margin;
        float x0 = left / width * 2f - 1f;
        float x1 = (left + drawW) / width * 2f - 1f;
        float y0 = 1f - (top + drawH) / height * 2f;
        float y1 = 1f - top / height * 2f;

        osdPos.clear();
        osdPos.put(x0).put(y0).put(x1).put(y0).put(x0).put(y1).put(x1).put(y1).position(0);
        osdTexBuf.clear();
        osdTexBuf.put(0f).put(1f).put(1f).put(1f).put(0f).put(0f).put(1f).put(0f).position(0);

        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glUseProgram(progOsd);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, osdTex);
        GLES20.glUniform1i(uOsdTex, 0);
        GLES20.glEnableVertexAttribArray(aPosOsd);
        GLES20.glVertexAttribPointer(aPosOsd, 2, GLES20.GL_FLOAT, false, 0, osdPos);
        GLES20.glEnableVertexAttribArray(aTexOsd);
        GLES20.glVertexAttribPointer(aTexOsd, 2, GLES20.GL_FLOAT, false, 0, osdTexBuf);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPosOsd);
        GLES20.glDisableVertexAttribArray(aTexOsd);
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    private String signature() {
        return fmt.format(new Date()) + "|" + batteryPct + "|" + charging + "|" + StreamService.curBps;
    }

    private void uploadOsd() {
        String time = fmt.format(new Date());
        String pct = batteryPct >= 0 ? (batteryPct + "%") : "--%";
        long bps = StreamService.curBps;
        String rate;
        if (bps >= 1024L * 1024L) {
            rate = String.format(Locale.US, "%.1fM/s", bps / (1024f * 1024f));
        } else if (bps >= 1024L) {
            rate = Math.round(bps / 1024f) + "K/s";
        } else {
            rate = bps + "B/s";
        }

        float ts = height * 0.034f;
        textPaint.setTextSize(ts);
        textPaint.setTypeface(android.graphics.Typeface.MONOSPACE);
        textPaint.setColor(Color.argb(210, 255, 255, 255));
        textPaint.setShadowLayer(Math.max(2f, ts * 0.10f), 0f, Math.max(1f, ts * 0.05f), Color.argb(110, 0, 0, 0));

        float gap = ts * 0.55f;
        float wTime = textPaint.measureText(time);
        float wPct = textPaint.measureText(pct);
        float wRate = textPaint.measureText(rate);
        float iconW = charging ? ts * 0.50f : 0f;
        float iconGap = charging ? ts * 0.20f : 0f;
        float pad = ts * 0.12f;

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float textH = fm.descent - fm.ascent;
        int bw = (int) Math.ceil(wTime + gap + iconW + iconGap + wPct + gap + wRate + pad * 2);
        int bh = (int) Math.ceil(textH + pad * 2);

        Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float baseline = pad - fm.ascent;
        float x = pad;
        c.drawText(time, x, baseline, textPaint);
        x += wTime + gap;
        if (charging) {
            drawBolt(c, x, pad + textH * 0.08f, iconW, textH * 0.84f);
            x += iconW + iconGap;
        }
        c.drawText(pct, x, baseline, textPaint);
        x += wPct + gap;
        textPaint.setColor(Color.argb(160, 255, 255, 255));
        c.drawText(rate, x, baseline, textPaint);
        textPaint.setColor(Color.argb(210, 255, 255, 255));

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, osdTex);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
        osdBmpW = bw;
        osdBmpH = bh;
    }

    /** 手绘闪电，避免 emoji 字体缺失显示成方块 */
    private void drawBolt(Canvas c, float x, float y, float w, float h) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.argb(220, 255, 226, 120));
        p.setShadowLayer(Math.max(2f, h * 0.07f), 0f, Math.max(1f, h * 0.03f), Color.argb(100, 0, 0, 0));
        android.graphics.Path path = new android.graphics.Path();
        path.moveTo(x + w * 0.60f, y);
        path.lineTo(x + w * 0.08f, y + h * 0.58f);
        path.lineTo(x + w * 0.44f, y + h * 0.58f);
        path.lineTo(x + w * 0.30f, y + h);
        path.lineTo(x + w * 0.94f, y + h * 0.40f);
        path.lineTo(x + w * 0.56f, y + h * 0.40f);
        path.close();
        c.drawPath(path, p);
    }

    private static int buildProgram(String vs, String fs) {
        int v = loadShader(GLES20.GL_VERTEX_SHADER, vs);
        int f = loadShader(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        return p;
    }

    private static int loadShader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }

    public void stop() {
        running = false;
        try {
            if (surfaceTexture != null) surfaceTexture.setOnFrameAvailableListener(null);
        } catch (Exception ignored) { }
        try {
            if (cameraSurface != null) cameraSurface.release();
        } catch (Exception ignored) { }
        try {
            if (surfaceTexture != null) surfaceTexture.release();
        } catch (Exception ignored) { }
        try {
            if (glThread != null) glThread.quitSafely();
        } catch (Exception ignored) { }
        try {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglSurface != null) EGL14.eglDestroySurface(eglDisplay, eglSurface);
            if (eglContext != null) EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglTerminate(eglDisplay);
        } catch (Exception ignored) { }
        cameraSurface = null;
        surfaceTexture = null;
    }
}