/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Range;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;

public class StreamService extends Service {

    private static final String TAG = "EzCam";
    private static final String CHANNEL_ID = "lhxcam";

    public static volatile boolean running = false;
    public static volatile String url = "";
    public static volatile String pushState = "";
    public static volatile int clients = 0;
    public static volatile int curW = 1280;
    public static volatile int curH = 720;
    public static volatile int curFps = 30;
    public static volatile int curBitrate = 0;
    public static volatile String curPushUrl = "";
    public static volatile long startedAt = 0;
    public static volatile boolean autoFocus = false;
    public static volatile int curKbps = 0;
    /** 推流网络速率（字节/秒），供 OSD 显示 */
    public static volatile long curBps = 0;
    /** 音频（麦克风）状态 */
    public static volatile boolean micOn = true;
    public static volatile int micGain = 100;
    public static volatile boolean audioRunning = false;
    public static volatile String audioInfo = "";
    /** 音轨格式：pcma=G.711A 8k（浏览器可听）/ aac=AAC 44.1k（音质好） */
    public static volatile String audioCodec = "pcma";
    private static volatile long framesTotal = 0;

    public static long framesSent() { return framesTotal; }

    public static long uptimeSec() {
        long s = startedAt;
        return s == 0 ? 0 : (System.currentTimeMillis() - s) / 1000L;
    }

    private int port = 8554;
    private int width = 1280;
    private int height = 720;
    private int fps = 30;
    private int bitrate = 2500000;
    private String pushUrl = "";

    private RtspServer server;
    private RtspPushClient pushClient;
    private AudioCapture audio;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private MediaCodec codec;
    private Surface inputSurface;
    private GlOsd osd;
    public static volatile int batteryPct = -1;
    public static volatile boolean batteryCharging = false;
    private BroadcastReceiver battReceiver;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private Thread drainThread;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean stopping = false;
    private String cameraId;
    /** 前置/后置传感器方向差，叠加到用户旋转角 */
    private int facingRotationOffset = 0;
    private Range<Integer> fpsRange;
    private CaptureRequest.Builder reqBuilder;
    private Surface camSurface;

    @Override
    public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null) {
            port = intent.getIntExtra("port", 8554);
            width = intent.getIntExtra("width", 1280);
            height = intent.getIntExtra("height", 720);
            fps = intent.getIntExtra("fps", 30);
            bitrate = intent.getIntExtra("bitrate", 2500000);
            pushUrl = intent.getStringExtra("pushUrl");
            if (pushUrl == null) pushUrl = "";
            pushUrl = pushUrl.trim();
            Log.i(TAG, "收到参数 " + width + "x" + height + "@" + fps + " 码率 " + bitrate);
        }
        startForeground(1, buildNotification("正在启动…"));
        acquireLock();
        registerScreenOnReceiver();
        startEverything();
        return START_STICKY;
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("Ez Cam 推流")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setOngoing(true);
        return b.build();
    }

    private BroadcastReceiver screenOnReceiver;

    /** 亮屏即把界面拉到前台（无密码锁屏会被直接顶掉） */
    private void registerScreenOnReceiver() {
        try {
            if (screenOnReceiver != null) return;
            screenOnReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    if (it == null) return;
                    String a = it.getAction();
                    if (Intent.ACTION_SCREEN_ON.equals(a) || Intent.ACTION_USER_PRESENT.equals(a)) {
                        if (!getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("autoWake", true)) return;
                        try {
                            Intent i = new Intent(StreamService.this, MainActivity.class);
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            i.putExtra("wake", true);
                            startActivity(i);
                            Log.i(TAG, "亮屏拉起界面");
                        } catch (Exception ignored) { }
                    }
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(screenOnReceiver, f);
        } catch (Exception ignored) { }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "推流服务", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private void acquireLock() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EzCam::stream");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
    }

    private void startEverything() {
        stopping = false;
        running = true;
        curW = width;
        curH = height;
        curFps = fps;
        curBitrate = bitrate;
        curPushUrl = pushUrl;
        framesTotal = 0;
        startedAt = System.currentTimeMillis();
        try {
            server = new RtspServer(port, new RtspServer.Logger() {
                @Override public void log(String msg) { Log.i(TAG, msg); }
            });
            server.setSize(width, height);
            server.start();
            url = server.localUrl(server.getIpAddress());
        } catch (Exception e) {
            Log.e(TAG, "RTSP 启动失败", e);
            url = "端口 " + port + " 启动失败: " + e.getMessage();
            running = false;
            return;
        }

        if (pushUrl.length() > 0) {
            pushClient = new RtspPushClient(pushUrl, new RtspPushClient.Logger() {
                @Override public void log(String msg) { Log.i(TAG, msg); }
            });
            pushClient.start();
            pushState = "连接中 " + pushUrl;
        } else {
            pushState = "";
        }

        cameraThread = new HandlerThread("cam");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());

        startRateMeter();

        try {
            normalizeSizeForCamera();
            startEncoder();
            startOsd();
            startAudio();
            registerBattery();
            openCamera();
        } catch (Exception e) {
            Log.e(TAG, "启动失败", e);
            pushState = "启动失败: " + e.getMessage();
        }

        notifyText(url);
    }

    /** 启动麦克风采集 + AAC 编码，音轨同时供本地 RTSP 与远端推送 */
    private void startAudio() {
        android.content.SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
        micOn = sp.getBoolean("mic", true);
        micGain = sp.getInt("micGain", 100);
        audioCodec = "pcma";   // 音轨固定 G.711A 8kHz（WebRTC/HLS/RTSP 全兼容）
        boolean pcma = !"aac".equals(audioCodec);
        if (server != null) server.setAudioPcma(pcma);
        if (pushClient != null) pushClient.setAudioPcma(pcma);
        audio = new AudioCapture(pcma);
        audio.setGain(micGain);
        audio.setMuted(!micOn);
        audio.start(new AudioCapture.Sink() {
            @Override public void onAudio(byte[] data, long ptsUs) {
                audioRunning = true;
                audioInfo = pcma ? "G.711A 8kHz mono 64kbps"
                        : ("AAC 44.1kHz mono " + (AudioCapture.AAC_BITRATE / 1000) + "kbps");
                try { if (server != null) server.onAudio(data, ptsUs); } catch (Throwable ignored) { }
                try { if (pushClient != null) pushClient.onAudio(data, ptsUs); } catch (Throwable ignored) { }
            }
        });
        Log.i(TAG, "音频采集启动 mic=" + micOn + " gain=" + micGain);
    }

    /** 网页/App 开麦关麦，热生效不重启推流 */
    public static boolean setMicLive(boolean on) {
        micOn = on;
        StreamService svc = INSTANCE;
        if (svc != null && svc.audio != null) svc.audio.setMuted(!on);
        return svc != null && svc.audio != null;
    }

    /** 麦克风增益 0-300%，热生效 */
    public static boolean setGainLive(int pct) {
        micGain = pct < 0 ? 0 : (pct > 300 ? 300 : pct);
        StreamService svc = INSTANCE;
        if (svc != null && svc.audio != null) svc.audio.setGain(micGain);
        return svc != null && svc.audio != null;
    }

    private void startEncoder() throws Exception {
        MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", width, height);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        if (Build.VERSION.SDK_INT >= 23) {
            fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            int level = MediaCodecInfo.CodecProfileLevel.AVCLevel31;
            long px = (long) width * height;
            if (px > 1280L * 720L) level = MediaCodecInfo.CodecProfileLevel.AVCLevel4;
            if (px > 1920L * 1080L) level = MediaCodecInfo.CodecProfileLevel.AVCLevel42;
            fmt.setInteger(MediaFormat.KEY_LEVEL, level);
        }
        codec = MediaCodec.createEncoderByType("video/avc");
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inputSurface = codec.createInputSurface();
        codec.start();

        drainThread = new Thread(new Runnable() {
            @Override public void run() { drainLoop(); }
        }, "drain");
        drainThread.setDaemon(true);
        drainThread.start();
    }

    private void startOsd() {
        osd = new GlOsd(width, height);
        osd.setOrientation((getSharedPreferences("cfg", MODE_PRIVATE).getInt("rot", 0) + facingRotationOffset) % 360,
                getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("mirror", false));
        osd.start(inputSurface);
        osd.setBattery(batteryPct, batteryCharging);
        Log.i(TAG, "OSD 已启用（画面内叠时间与电量）");
    }

    private void registerBattery() {
        IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        battReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                int level = i.getIntExtra("level", -1);
                int scale = i.getIntExtra("scale", 100);
                int status = i.getIntExtra("status", 0);
                int pct = (level >= 0 && scale > 0) ? (level * 100 / scale) : -1;
                boolean chg = status == 2 || status == 5;
                batteryPct = pct;
                batteryCharging = chg;
                if (osd != null) osd.setBattery(pct, chg);
            }
        };
        registerReceiver(battReceiver, f);
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!stopping) {
            try {
                int idx = codec.dequeueOutputBuffer(info, 10000);
                if (idx >= 0) {
                    ByteBuffer bb = codec.getOutputBuffer(idx);
                    if (bb != null && info.size > 0) {
                        byte[] data = new byte[info.size];
                        bb.position(info.offset);
                        bb.get(data, 0, info.size);
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        framesTotal++;
                        server.onFrame(data, info.presentationTimeUs, key);
                        clients = server.playingClients();
                        captureParamSets(data);
                        try { WebServer.onH264(data, info.presentationTimeUs, key); } catch (Throwable ignored) { }
                        if (pushClient != null) {
                            pushClient.onFrame(data, info.presentationTimeUs, key);
                            if (pushClient.isConnected()) {
                                pushState = "已推送到 " + pushUrl;
                            } else {
                                pushState = "断线，自动重连中… " + shortErr(pushClient.lastError());
                            }
                        }
                    }
                    codec.releaseOutputBuffer(idx, false);
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    Log.i(TAG, "编码输出格式 " + of);
                    adoptCsd(of);
                }
            } catch (IllegalStateException e) {
                if (!stopping) Log.e(TAG, "编码器异常，重启", e);
                break;
            }
        }
    }

    /** 每秒统计一次推流实际码率（kbps），供画面内 OSD 显示 */
    private void startRateMeter() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                long last = 0, ts = System.currentTimeMillis();
                while (running) {
                    try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                    long now = System.currentTimeMillis();
                    long cur = pushClient != null ? pushClient.txBytes : 0;
                    long dt = now - ts;
                    if (dt <= 0) dt = 1000;
                    long delta = Math.max(0, cur - last);
                    curBps = delta * 1000 / Math.max(1, dt);
                    curKbps = (int) (curBps * 8 / 1024);
                    last = cur;
                    ts = now;
                }
            }
        }, "rate");
        t.setDaemon(true);
        t.start();
    }

    /** 按 prefs 的 front 选择前置/后置，找不到就退回可用摄像头 */
    private String pickCameraId(CameraManager cm, boolean front) throws Exception {
        int want = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        String any = null;
        for (String id : cm.getCameraIdList()) {
            if (any == null) any = id;
            Integer facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == want) return id;
        }
        return any;
    }

    /** 前置与后置传感器方向不同，算出需要额外旋转的角度（后置为基准） */
    private int computeRotationOffset(CameraManager cm, boolean front) {
        try {
            int back = -1, fr = -1;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer f = ch.get(CameraCharacteristics.LENS_FACING);
                Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                if (f == null || so == null) continue;
                if (f == CameraCharacteristics.LENS_FACING_BACK && back < 0) back = so;
                if (f == CameraCharacteristics.LENS_FACING_FRONT && fr < 0) fr = so;
            }
            Log.i(TAG, "传感器方向 后置=" + back + " 前置=" + fr);
            // 后置在 rot=0 即为正立，说明 HAL 已按后置方向对齐；前置用自己的传感器方向即可正立
            if (front && fr >= 0) return (fr % 360 + 360) % 360;
        } catch (Throwable e) {
            Log.w(TAG, "读取传感器方向失败 " + e);
        }
        return 0;
    }

    /** 前置摄像头可能不支持所选尺寸：自动换成最接近的支持尺寸并写回配置 */
    private void normalizeSizeForCamera() {
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            boolean front = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("front", false);
            String id = pickCameraId(cm, front);
            if (id == null) return;
            cameraId = id;
            facingRotationOffset = computeRotationOffset(cm, front);
            android.hardware.camera2.params.StreamConfigurationMap map = cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) return;
            android.util.Size[] ss = map.getOutputSizes(android.graphics.SurfaceTexture.class);
            if (ss == null || ss.length == 0) return;
            for (android.util.Size z : ss) if (z.getWidth() == width && z.getHeight() == height) return;
            android.util.Size best = null;
            for (android.util.Size z : ss) {
                long px = (long) z.getWidth() * z.getHeight();
                if (px > (long) width * height) continue;
                if (best == null || px > (long) best.getWidth() * best.getHeight()) best = z;
            }
            if (best == null) for (android.util.Size z : ss)
                if (best == null || (long) z.getWidth() * z.getHeight() < (long) best.getWidth() * best.getHeight()) best = z;
            if (best != null) {
                Log.w(TAG, "尺寸 " + width + "x" + height + " 不支持（摄像头 " + id + "），改用 "
                        + best.getWidth() + "x" + best.getHeight());
                width = best.getWidth();
                height = best.getHeight();
                getSharedPreferences("cfg", MODE_PRIVATE).edit().putInt("w", width).putInt("h", height).apply();
            }
        } catch (Throwable e) {
            Log.w(TAG, "尺寸兼容检查失败 " + e);
        }
    }

    private void openCamera() {
        CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        try {
            boolean front = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("front", false);
            cameraId = pickCameraId(cm, front);
            Log.i(TAG, "使用摄像头 " + cameraId + (front ? "（前置）" : "（后置）"));
            if (cameraId == null) { Log.e(TAG, "没有可用摄像头"); return; }
            fpsRange = pickFpsRange(cm.getCameraCharacteristics(cameraId), fps);
            Log.i(TAG, "目标帧率范围 " + fpsRange);
            try {
                android.hardware.camera2.params.StreamConfigurationMap map = cm.getCameraCharacteristics(cameraId)
                        .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map != null) {
                    android.util.Size[] st = map.getOutputSizes(android.graphics.SurfaceTexture.class);
                    StringBuilder sb = new StringBuilder();
                    boolean match = false;
                    for (android.util.Size z : st) {
                        sb.append(z.getWidth()).append('x').append(z.getHeight()).append(' ');
                        if (z.getWidth() == width && z.getHeight() == height) match = true;
                    }
                    Log.i(TAG, "SurfaceTexture 支持尺寸: " + sb + " 当前匹配=" + match);
                }
            } catch (Exception ignored) { }
            cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice dev) {
                    camera = dev;
                    try { startSession(dev); } catch (Exception e) { Log.e(TAG, "建会话失败", e); }
                }
                @Override public void onDisconnected(CameraDevice dev) {
                    dev.close();
                    camera = null;
                    scheduleRestart();
                }
                @Override public void onError(CameraDevice dev, int error) {
                    dev.close();
                    camera = null;
                    Log.e(TAG, "摄像头错误 " + error);
                    scheduleRestart();
                }
            }, cameraHandler);
        } catch (Exception e) {
            Log.e(TAG, "打开摄像头失败", e);
            scheduleRestart();
        }
    }

    /** 从设备支持的 AE 帧率区间里挑一个贴近目标 fps 的固定区间，避免相机自己降到 15fps */
    private Range<Integer> pickFpsRange(CameraCharacteristics ch, int target) {
        try {
            Range<Integer>[] ranges =
                    ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges == null || ranges.length == 0) return null;
            Range<Integer> best = null;
            for (Range<Integer> r : ranges) {
                if (r.getUpper() == target && r.getLower() == target) return r;
            }
            for (Range<Integer> r : ranges) {
                if (r.getUpper() == target) {
                    if (best == null || r.getLower() > best.getLower()) best = r;
                }
            }
            if (best != null) return best;
            for (Range<Integer> r : ranges) {
                if (best == null || Math.abs(r.getUpper() - target) < Math.abs(best.getUpper() - target)) best = r;
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    private void startSession(CameraDevice dev) throws CameraAccessException {
        reqBuilder = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        camSurface = (osd != null && osd.cameraSurface() != null) ? osd.cameraSurface() : inputSurface;
        reqBuilder.addTarget(camSurface);
        reqBuilder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        reqBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        applyFocus(reqBuilder);
        if (fpsRange != null) {
            try { reqBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange); } catch (Exception ignored) { }
        }
        if (Build.VERSION.SDK_INT >= 21) {
            reqBuilder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }
        try { reqBuilder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF); } catch (Exception ignored) { }
        final CaptureRequest request = reqBuilder.build();
        final Surface camSurface2 = camSurface;
        dev.createCaptureSession(Arrays.<Surface>asList(camSurface2), new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession s) {
                session = s;
                try {
                    s.setRepeatingRequest(request, null, cameraHandler);
                    Log.i(TAG, "推流中 " + url);
                } catch (Exception e) {
                    Log.e(TAG, "setRepeatingRequest 失败", e);
                }
            }
            @Override public void onConfigureFailed(CameraCaptureSession s) {
                Log.e(TAG, "会话配置失败");
                scheduleRestart();
            }
        }, cameraHandler);
    }

    private void applyFocus(CaptureRequest.Builder b) {
        autoFocus = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("af", true);
        if (autoFocus) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f);
        }
        Log.i(TAG, autoFocus ? "对焦模式 连续自动" : "对焦模式 锁定（无限远）");
    }

    private static volatile StreamService INSTANCE;

    /** 运行中热切换对焦：只重下请求，不重启服务与相机 */
    public static boolean applyFocusLive() {
        StreamService svc = INSTANCE;
        if (svc == null || !running || svc.session == null || svc.reqBuilder == null) return false;
        svc.cameraHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    svc.applyFocus(svc.reqBuilder);
                    svc.session.setRepeatingRequest(svc.reqBuilder.build(), null, svc.cameraHandler);
                    Log.i(TAG, "对焦参数已热更新");
                } catch (Exception e) {
                    Log.e(TAG, "对焦热更新失败", e);
                }
            }
        });
        return true;
    }

    /** 运行中热切换画面方向：只改 GL 纹理矩阵，不重启任何东西 */
    public static boolean applyOrientationLive(int deg, boolean mirror) {
        StreamService svc = INSTANCE;
        if (svc == null || svc.osd == null) return false;
        svc.osd.setOrientation((deg + svc.facingRotationOffset) % 360, mirror);
        return true;
    }

    private void scheduleRestart() {
        if (stopping) return;
        cameraHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (stopping) return;
                Log.w(TAG, "重启采集管线");
                releaseSession();
                try { openCamera(); } catch (Exception e) { scheduleRestart(); }
            }
        }, 2000);
    }

    /** 编码器 format 里的 csd-0/csd-1 就是 SPS/PPS，作为兜底来源 */
    private void adoptCsd(MediaFormat of) {
        try {
            if (of.containsKey("csd-0") && of.containsKey("csd-1")) {
                ByteBuffer b0 = of.getByteBuffer("csd-0");
                ByteBuffer b1 = of.getByteBuffer("csd-1");
                if (b0 != null && b1 != null) {
                    byte[] s = new byte[b0.remaining()];
                    b0.get(s);
                    byte[] p = new byte[b1.remaining()];
                    b1.get(p);
                    s = stripStartCode(s);
                    p = stripStartCode(p);
                    if (s.length > 4 && p.length > 2) {
                        sps = s;
                        pps = p;
                        if (pushClient != null) pushClient.setParameterSets(sps, pps);
                        if (server != null) server.setParameterSets(sps, pps);
                        Log.i(TAG, "从 csd 取得参数集 SPS " + s.length + "B PPS " + p.length + "B");
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "csd 解析失败", e);
        }
    }

    private static byte[] stripStartCode(byte[] d) {
        if (d.length > 4 && d[0] == 0 && d[1] == 0 && d[2] == 0 && d[3] == 1) {
            byte[] r = new byte[d.length - 4];
            System.arraycopy(d, 4, r, 0, r.length);
            return r;
        }
        if (d.length > 3 && d[0] == 0 && d[1] == 0 && d[2] == 1) {
            byte[] r = new byte[d.length - 3];
            System.arraycopy(d, 3, r, 0, r.length);
            return r;
        }
        return d;
    }

    /** 从关键帧里抽出 SPS/PPS 交给推送端（ANNOUNCE 的 SDP 需要） */
    private byte[] sps, pps;

    /** 供 WebSocket 预览把 SPS/PPS 拼到每个关键帧前，保证浏览器解码器能初始化 */
    public static byte[][] paramSets() {
        StreamService svc = INSTANCE;
        if (svc == null || svc.sps == null || svc.pps == null) return null;
        return new byte[][]{svc.sps, svc.pps};
    }
    /** 把底层异常翻成一句人话，避免状态栏塞进一长串英文 */
    private static String shortErr(String e) {
        if (e == null || e.trim().isEmpty()) return "";
        String u = e.toUpperCase(java.util.Locale.US);
        if (u.contains("EHOSTUNREACH") || u.contains("ENETUNREACH") || u.contains("NOROUTE")) return "(网络不可达)";
        if (u.contains("ETIMEDOUT") || u.contains("TIMED OUT") || u.contains("TIMEOUT")) return "(连接超时)";
        if (u.contains("ECONNRESET") || u.contains("EPIPE") || u.contains("BROKEN PIPE")) return "(连接被重置)";
        if (u.contains("ECONNREFUSED")) return "(对端拒绝)";
        String t = e.trim();
        return t.length() > 26 ? "(" + t.substring(0, 26) + "…)" : "(" + t + ")";
    }

    private void captureParamSets(byte[] data) {
        int i = 0, len = data.length;
        while (i + 4 < len) {
            int sc = -1, scLen = 0;
            for (int k = i; k + 2 < len; k++) {
                if (data[k] == 0 && data[k + 1] == 0 && data[k + 2] == 1) { sc = k; scLen = 3; break; }
            }
            if (sc < 0) break;
            int begin = sc + scLen;
            int next = len;
            for (int k = begin; k + 2 < len; k++) {
                if (data[k] == 0 && data[k + 1] == 0 && data[k + 2] == 1) { next = k; break; }
            }
            int end = next;
            while (end > begin && data[end - 1] == 0) end--;
            if (end > begin) {
                int type = data[begin] & 0x1F;
                if (type == 7 || type == 8) {
                    byte[] nal = new byte[end - begin];
                    System.arraycopy(data, begin, nal, 0, nal.length);
                    if (type == 7) sps = nal; else pps = nal;
                    if (sps != null && pps != null) {
                        if (pushClient != null) pushClient.setParameterSets(sps, pps);
                        if (server != null) server.setParameterSets(sps, pps);
                    }
                }
            }
            i = next;
            if (next >= len) break;
        }
    }

    private void releaseSession() {
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        session = null;
        try { if (camera != null) camera.close(); } catch (Exception ignored) { }
        camera = null;
    }

    private void notifyText(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(1, buildNotification(text));
    }

    @Override
    public void onDestroy() {
        stopping = true;
        running = false;
        startedAt = 0;
        releaseSession();
        if (battReceiver != null) { try { unregisterReceiver(battReceiver); } catch (Exception ignored) { } battReceiver = null; }
        if (osd != null) { osd.stop(); osd = null; }
        if (audio != null) { audio.stop(); audio = null; }
        audioRunning = false;
        try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) { }
        try { if (inputSurface != null) inputSurface.release(); } catch (Exception ignored) { }
        if (server != null) server.stop();
        if (pushClient != null) pushClient.stop();
        if (cameraThread != null) cameraThread.quitSafely();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}