/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ComponentName;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.SharedPreferences;
import android.app.admin.DevicePolicyManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 手机内置 Web 控制台（默认 8080，随 App 启动）。
 * GET /               控制台页面（WebRTC 低延迟预览 + HLS 兜底）
 * GET /api/status     状态 JSON（含电量/时间/屏幕状态）
 * GET /api/caps       相机能力
 * GET /api/toggle     开始/停止 切换（用已保存参数）
 * GET /api/save       保存参数并自动重启推流
 * GET /api/screen     ?on=0 熄屏 / ?on=1 亮屏 / ?grant=1 打开授权页
 */
public class WebServer {
    private static final String TAG = "EzCam";

    private static WebServer instance;

    private final Context ctx;
    private final int port;
    private ServerSocket serverSocket;
    private SSLContext ssl;
    /** 8443：HTTPS/WSS 端口，WebCodecs 需要安全上下文 */
    static final int SECURE_PORT = 8443;
    private volatile boolean running;


    private WebServer(Context ctx, int port) {
        this.ctx = ctx.getApplicationContext();
        this.port = port;
    }

    public static synchronized WebServer start(Context ctx, int port) {
        if (instance != null && instance.running) return instance;
        WebServer s = new WebServer(ctx, port);
        try {
            s.serverSocket = new ServerSocket();
            s.serverSocket.setReuseAddress(true);
            s.serverSocket.bind(new InetSocketAddress(port), 16);
            s.running = true;
            instance = s;
            Thread t = new Thread(new Runnable() {
                @Override public void run() { instance.acceptLoop(); }
            }, "web-accept");
            t.setDaemon(true);
            t.start();
            try {
                s.ssl = CertGen.build(s.ctx);
                final SSLServerSocket sec = (SSLServerSocket) s.ssl.getServerSocketFactory().createServerSocket();
                sec.setReuseAddress(true);
                sec.bind(new InetSocketAddress(SECURE_PORT), 16);
                Thread t2 = new Thread(new Runnable() {
                    @Override public void run() { s.acceptLoopSecure(sec); }
                }, "web-accept-tls");
                t2.setDaemon(true);
                t2.start();
                Log.i(TAG, "HTTPS 预览端口 " + SECURE_PORT + " 已启动");
            } catch (Throwable e) {
                Log.e(TAG, "HTTPS 端口启动失败 " + e);
            }
        } catch (IOException e) {
            instance = s;
        }
        return s;
    }

    public boolean isRunning() { return running; }

    public int port() { return port; }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = serverSocket.accept();
                s.setTcpNoDelay(true);
                Thread t = new Thread(new Runnable() {
                    @Override public void run() { handle(s, getInput(s)); }
                }, "web-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private static java.io.InputStream getInput(Socket s) {
        try { return s.getInputStream(); } catch (IOException e) { return null; }
    }

    private void acceptLoopSecure(ServerSocket ss) {
        while (running) {
            try {
                Socket c = ss.accept();
                final Socket socket = c;
                new Thread(new Runnable() {
                    @Override public void run() { handle(socket, getInput(socket)); }
                }, "web-tls-conn").start();
            } catch (Throwable e) {
                if (running) { try { Thread.sleep(300); } catch (InterruptedException ignored) { } }
            }
        }
    }

    private void handle(Socket socket, java.io.InputStream rawIn) {
        try {
            socket.setSoTimeout(6000);
            if (rawIn == null) { socket.close(); return; }
            BufferedReader in = new BufferedReader(new InputStreamReader(rawIn, "UTF-8"));
            String line = in.readLine();
            if (line == null) { socket.close(); return; }
            int contentLength = 0;
            Map<String, String> headers = new HashMap<String, String>();
            String h;
            while ((h = in.readLine()) != null && h.length() > 0) {
                int p = h.indexOf(':');
                if (p > 0) {
                    String k = h.substring(0, p).trim().toLowerCase(Locale.ROOT);
                    String v = h.substring(p + 1).trim();
                    headers.put(k, v);
                    if (k.equals("content-length")) {
                        try { contentLength = Integer.parseInt(v); } catch (Exception ignored) { }
                    }
                }
            }
            while (contentLength-- > 0) in.read();

            String[] parts = line.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String target = parts.length > 1 ? parts[1] : "/";
            String path = target, query = "";
            int q = target.indexOf('?');
            if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }
            Map<String, String> params = parseQuery(query);

            if (!method.equals("GET")) {
                send(socket, 405, "text/plain; charset=utf-8", "method not allowed");
                return;
            }

            if (path.equals("/ws/h264")) {
                String up = headers.get("upgrade");
                String key = headers.get("sec-websocket-key");
                if (up != null && up.equalsIgnoreCase("websocket") && key != null && key.length() > 0) {
                    wsHandshake(socket, key);
                    return;
                }
                send(socket, 400, "text/plain; charset=utf-8", "websocket only");
                return;
            }
            if (path.equals("/mse/live.mp4")) {
                startMse(socket);
                return;
            }
            if (path.equals("/") || path.equals("/index.html")) {
                send(socket, 200, "text/html; charset=utf-8", PAGE);
            } else if (path.equals("/api/status")) {
                send(socket, 200, "application/json; charset=utf-8", statusJson());
            } else if (path.equals("/api/caps")) {
                send(socket, 200, "application/json; charset=utf-8", capsJson());
            } else if (path.equals("/api/toggle")) {
                if (StreamService.running) {
                    ctx.stopService(new Intent(ctx, StreamService.class));
                } else {
                    startFromPrefs(ctx);
                }
                send(socket, 200, "application/json; charset=utf-8", "{\"ok\":true}");
            } else if (path.equals("/api/save")) {
                String mode = saveParams(params);
                boolean restarted = false, hot = false;
                if (StreamService.running) {
                    if ("full".equals(mode)) {
                        restartService(ctx);
                        restarted = true;
                    } else if (!"none".equals(mode)) {
                        boolean needFallback = false;
                        if (mode.contains("rot")) {
                            SharedPreferences sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
                            if (StreamService.applyOrientationLive(sp.getInt("rot", 0), sp.getBoolean("mirror", false))) hot = true;
                            else needFallback = true;
                        }
                        if (mode.contains("af")) {
                            if (StreamService.applyFocusLive()) hot = true;
                            else needFallback = true;
                        }
                        if (needFallback) { restartService(ctx); restarted = true; }
                    }
                }
                send(socket, 200, "application/json; charset=utf-8",
                        "{\"ok\":true,\"mode\":\"" + mode + "\",\"restarted\":" + restarted
                                + ",\"hot\":" + hot + "}");
            } else if (path.equals("/api/audio")) {
                SharedPreferences.Editor e = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit();
                boolean hot = false;
                if (params.containsKey("on")) {
                    boolean on = !"0".equals(params.get("on"));
                    e.putBoolean("mic", on);
                    hot = StreamService.setMicLive(on);
                }
                if (params.containsKey("gain")) {
                    int g = intOf(params.get("gain"), 100);
                    if (g < 0) g = 0;
                    if (g > 300) g = 300;
                    e.putInt("micGain", g);
                    if (StreamService.setGainLive(g)) hot = true;
                }
                e.putLong("savedAt", System.currentTimeMillis());
                e.apply();
                send(socket, 200, "application/json; charset=utf-8",
                        "{\"ok\":true,\"hot\":" + hot + ",\"mic\":" + StreamService.micOn
                                + ",\"micGain\":" + StreamService.micGain + "}");
            } else if (path.equals("/api/screen")) {
                if (params.containsKey("grantadmin")) {
                    openDeviceAdmin();
                    send(socket, 200, "application/json; charset=utf-8", "{\"ok\":true}");
                } else if (params.containsKey("grant")) {
                    openWriteSettings();
                    send(socket, 200, "application/json; charset=utf-8", "{\"ok\":true}");
                } else {
                    boolean on = !"0".equals(params.get("on"));
                    send(socket, 200, "application/json; charset=utf-8", screen(ctx, on));
                }
            } else if (path.equals("/api/start")) {
                int w = intOf(params.get("w"), 1280);
                int hh = intOf(params.get("h"), 720);
                int fps = intOf(params.get("fps"), 30);
                int port2 = intOf(params.get("port"), 8554);
                String push = params.get("push");
                if (push == null) push = "";
                startService(ctx, w, hh, fps, port2, 0, push.trim());
                send(socket, 200, "application/json; charset=utf-8", "{\"ok\":true}");
            } else if (path.equals("/api/stop")) {
                ctx.stopService(new Intent(ctx, StreamService.class));
                send(socket, 200, "application/json; charset=utf-8", "{\"ok\":true}");
            } else if (path.equals("/favicon.ico")) {
                send(socket, 204, "text/plain", "");
            } else {
                send(socket, 404, "text/plain; charset=utf-8", "404");
            }
        } catch (Exception e) {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    // ---------------- 参数 / 服务控制 ----------------

    static void startService(Context ctx, int w, int h, int fps, int port, int bitrate, String push) {
        if (bitrate <= 0) {
            long px = (long) w * h;
            bitrate = (int) Math.max(1200000, Math.min(8000000, px * fps / 12));
        }
        Intent i = new Intent(ctx, StreamService.class);
        i.putExtra("port", port);
        i.putExtra("width", w);
        i.putExtra("height", h);
        i.putExtra("fps", fps);
        i.putExtra("bitrate", bitrate);
        i.putExtra("pushUrl", push);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
    }

    static void startFromPrefs(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        startService(ctx,
                sp.getInt("w", 1280), sp.getInt("h", 720), sp.getInt("fps", 30),
                sp.getInt("port", 8554), sp.getInt("bitrate", 0),
                sp.getString("push", ""));
    }

    static void restartService(final Context ctx) {
        ctx.stopService(new Intent(ctx, StreamService.class));
        new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(1200); } catch (InterruptedException ignored) { }
                startFromPrefs(ctx);
            }
        }, "restart").start();
    }

    /** 保存参数，返回需要采取的动作：full=需重启推流 / af=热更新对焦 / rot=热更新画面方向 / none=无变化 */
    private String saveParams(Map<String, String> p) {
        SharedPreferences sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        SharedPreferences.Editor e = sp.edit();
        boolean full = false, afCh = false, rotCh = false;
        if (p.containsKey("w")) {
            int v = intOf(p.get("w"), 1280);
            if (v != sp.getInt("w", 1280)) { e.putInt("w", v); full = true; }
        }
        if (p.containsKey("h")) {
            int v = intOf(p.get("h"), 720);
            if (v != sp.getInt("h", 720)) { e.putInt("h", v); full = true; }
        }
        if (p.containsKey("fps")) {
            int v = intOf(p.get("fps"), 30);
            if (v != sp.getInt("fps", 30)) { e.putInt("fps", v); full = true; }
        }
        if (p.containsKey("port")) {
            int v = intOf(p.get("port"), 8554);
            if (v != sp.getInt("port", 8554)) { e.putInt("port", v); full = true; }
        }
        if (p.containsKey("front")) {
            boolean v = !"0".equals(p.get("front"));
            if (v != sp.getBoolean("front", false)) { e.putBoolean("front", v); full = true; }
        }
        if (p.containsKey("push")) {
            String v = p.get("push").trim();
            if (!v.equals(sp.getString("push", ""))) { e.putString("push", v); full = true; }
        }
        if (p.containsKey("af")) {
            boolean v = !"0".equals(p.get("af"));
            if (v != sp.getBoolean("af", true)) { e.putBoolean("af", v); afCh = true; }
        }
        if (p.containsKey("rot")) {
            int v = intOf(p.get("rot"), 0) % 360;
            if (v != sp.getInt("rot", 0)) { e.putInt("rot", v); rotCh = true; }
        }
        if (p.containsKey("mirror")) {
            boolean v = !"0".equals(p.get("mirror"));
            if (v != sp.getBoolean("mirror", false)) { e.putBoolean("mirror", v); rotCh = true; }
        }
        e.putLong("savedAt", System.currentTimeMillis());
        e.apply();
        if (full) return "full";
        if (afCh && rotCh) return "af+rot";
        if (afCh) return "af";
        if (rotCh) return "rot";
        return "none";
    }

    // ---------------- 屏幕开关 ----------------

    private void openWriteSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
            i.setData(Uri.parse("package:" + ctx.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Exception ignored) { }
    }

    private void openDeviceAdmin() {
        try {
            ComponentName cn = new ComponentName(ctx, AdminReceiver.class);
            Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
            i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, cn);
            i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "用于让网页一键立即熄屏");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Exception ignored) { }
    }

    private static boolean isAdminActive(Context ctx) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm != null && dpm.isAdminActive(new ComponentName(ctx, AdminReceiver.class));
        } catch (Exception e) {
            return false;
        }
    }

    /** on=true 立即点亮并直达 App 界面；on=false 立即锁屏（设备管理员 lockNow） */
    static String screen(Context ctx, boolean on) {
        try {
            if (!on) {
                if (isAdminActive(ctx)) {
                    DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
                    dpm.lockNow();
                    return "{\"ok\":true,\"screenOn\":false}";
                }
                // 没授权设备管理员：退化为息屏超时，同时请用户授权（下次就即时了）
                if (Build.VERSION.SDK_INT >= 23 && Settings.System.canWrite(ctx)) {
                    SharedPreferences sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
                    int cur = Settings.System.getInt(ctx.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, 60000);
                    if (cur > 3000) sp.edit().putInt("origTimeout", cur).apply();
                    Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, 1000);
                }
                return "{\"ok\":false,\"needAdmin\":true}";
            }
            // 亮屏：先点亮，再把 App 拉到前台并跳过锁屏
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "EzCam::wake");
            wl.acquire(3000);
            if (Build.VERSION.SDK_INT >= 23 && Settings.System.canWrite(ctx)) {
                SharedPreferences sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
                int orig = sp.getInt("origTimeout", 60000);
                Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, Math.max(orig, 60000));
            }
            // 用全屏通知把界面顶到锁屏之上（Android/EMUI 对普通 startActivity 会挡住）
            wakeByFullScreenNotification(ctx);
            try {
                Intent i = new Intent(ctx, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                i.putExtra("wake", true);
                ctx.startActivity(i);
            } catch (Exception ignored) { }
            return "{\"ok\":true,\"screenOn\":true}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + esc(e.getMessage()) + "\"}";
        }
    }

    private static void wakeByFullScreenNotification(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            String chId = "ezcam_wake";
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(chId, "亮屏唤醒", NotificationManager.IMPORTANCE_HIGH);
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
            Intent i = new Intent(ctx, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra("wake", true);
            PendingIntent pi = PendingIntent.getActivity(ctx, 11, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, chId) : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.presence_video_online)
                    .setContentTitle("Ez Cam")
                    .setContentText("屏幕已点亮")
                    .setPriority(Notification.PRIORITY_MAX)
                    .setCategory(Notification.CATEGORY_CALL)
                    .setFullScreenIntent(pi, true)
                    .setAutoCancel(true);
            nm.notify(9, b.build());
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        NotificationManager m2 = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                        if (m2 != null) m2.cancel(9);
                    } catch (Exception ignored) { }
                }
            }, 4000);
        } catch (Throwable ignored) { }
    }

    private static boolean isScreenOn(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (Build.VERSION.SDK_INT >= 20) return pm.isInteractive();
            return pm.isScreenOn();
        } catch (Exception e) {
            return true;
        }
    }

    private static int[] battery(Context ctx) {
        int level = -1, charging = 0;
        try {
            Intent i = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) {
                int lv = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (lv >= 0 && sc > 0) level = lv * 100 / sc;
                int st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                charging = (st == BatteryManager.BATTERY_STATUS_CHARGING
                        || st == BatteryManager.BATTERY_STATUS_FULL) ? 1 : 0;
            }
        } catch (Exception ignored) { }
        return new int[]{level, charging};
    }

    // ---------------- JSON ----------------

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<>();
        if (q == null || q.isEmpty()) return m;
        for (String kv : q.split("&")) {
            int p = kv.indexOf('=');
            if (p <= 0) continue;
            try {
                String k = URLDecoder.decode(kv.substring(0, p), "UTF-8");
                String v = URLDecoder.decode(kv.substring(p + 1), "UTF-8");
                m.put(k, v);
            } catch (Exception ignored) { }
        }
        return m;
    }

    private static int intOf(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private String statusJson() {
        int[] bat = battery(ctx);
        SharedPreferences sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"running\":").append(StreamService.running).append(",");
        sb.append("\"w\":").append(StreamService.curW).append(",");
        sb.append("\"h\":").append(StreamService.curH).append(",");
        sb.append("\"fps\":").append(StreamService.curFps).append(",");
        sb.append("\"bitrate\":").append(StreamService.curBitrate).append(",");
        sb.append("\"clients\":").append(StreamService.clients).append(",");
        sb.append("\"url\":\"").append(esc(StreamService.url)).append("\",");
        sb.append("\"pushUrl\":\"").append(esc(StreamService.curPushUrl)).append("\",");
        sb.append("\"pushState\":\"").append(esc(StreamService.pushState)).append("\",");
        sb.append("\"frames\":").append(StreamService.framesSent()).append(",");
        sb.append("\"kbps\":").append(StreamService.curKbps).append(",");
        sb.append("\"uptime\":").append(StreamService.uptimeSec()).append(",");
        sb.append("\"ip\":\"").append(esc(localIp())).append("\",");
        sb.append("\"webPort\":").append(port).append(",");
        sb.append("\"whep\":\"").append(esc(whepUrl())).append("\",");
        sb.append("\"securePort\":").append(SECURE_PORT).append(",");
        sb.append("\"codec\":\"").append(avcCodec()).append("\",");
        sb.append("\"admin\":").append(isAdminActive(ctx)).append(",");
        sb.append("\"af\":").append(sp.getBoolean("af", true)).append(",");
        sb.append("\"bps\":").append(StreamService.curBps).append(",");
        sb.append("\"battery\":").append(bat[0]).append(",");
        sb.append("\"charging\":").append(bat[1] == 1).append(",");
        sb.append("\"screenOn\":").append(isScreenOn(ctx)).append(",");
        sb.append("\"mic\":").append(StreamService.micOn).append(",");
        sb.append("\"micGain\":").append(StreamService.micGain).append(",");
        sb.append("\"audio\":").append(StreamService.audioRunning).append(",");
        sb.append("\"audioInfo\":\"").append(esc(StreamService.audioInfo)).append("\",");
        sb.append("\"saved\":{\"w\":").append(sp.getInt("w", 1280))
                .append(",\"h\":").append(sp.getInt("h", 720))
                .append(",\"fps\":").append(sp.getInt("fps", 30))
                .append(",\"port\":").append(sp.getInt("port", 8554))
                .append(",\"af\":").append(sp.getBoolean("af", true))
                .append(",\"rot\":").append(sp.getInt("rot", 0))
                .append(",\"mirror\":").append(sp.getBoolean("mirror", false))
                .append(",\"mic\":").append(sp.getBoolean("mic", true))
                .append(",\"micGain\":").append(sp.getInt("micGain", 100))
                .append(",\"front\":").append(sp.getBoolean("front", false))
                .append(",\"push\":\"").append(esc(sp.getString("push", ""))).append("\"}");
        sb.append("}");
        return sb.toString();
    }

    private String pushConfig() {
        String push = StreamService.curPushUrl;
        if (push == null || push.isEmpty()) {
            push = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("push", "");
        }
        if (push == null) return "";
        push = push.trim();
        if (!push.toLowerCase(Locale.US).startsWith("rtsp://")) return "";
        return push;
    }

    private String pushHost() {
        String push = pushConfig();
        if (push.isEmpty()) return null;
        String rest = push.substring(7);
        int slash = rest.indexOf('/');
        if (slash < 0) return null;
        String hostPort = rest.substring(0, slash);
        int colon = hostPort.indexOf(':');
        return colon > 0 ? hostPort.substring(0, colon) : hostPort;
    }

    private String pushPath() {
        String push = pushConfig();
        if (push.isEmpty()) return "";
        String rest = push.substring(7);
        int slash = rest.indexOf('/');
        return slash < 0 ? "" : rest.substring(slash);
    }

    /** WebRTC 信令地址（上游 MediaMTX 的 WHEP 端点） */
    private String whepUrl() {
        String host = pushHost();
        String p = pushPath();
        if (host == null || p.isEmpty()) return "";
        return "http://" + host + ":8889" + p + "/whep";
    }

    private String capsJson() {
        boolean front = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).getBoolean("front", false);
        CameraCaps.Info ci = CameraCaps.scan(ctx, front);
        StringBuilder sb = new StringBuilder("{\"maxFps\":").append(ci.maxFps).append(",\"sizes\":[");
        for (int i = 0; i < ci.sizes.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("{\"w\":").append(ci.sizes.get(i)[0]).append(",\"h\":").append(ci.sizes.get(i)[1]).append("}");
        }
        sb.append("],\"fps\":[");
        for (int i = 0; i < ci.fps.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(ci.fps.get(i));
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    public static String localIp() { return Net.localIp(); }

    // ---------------- 输出 ----------------

    private void sendBytes(Socket socket, int code, String type, byte[] data) throws IOException {
        OutputStream out = socket.getOutputStream();
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(" ")
                .append(code == 200 ? "OK" : code == 404 ? "Not Found" : code == 502 ? "Bad Gateway" : "Error").append("\r\n");
        sb.append("Content-Type: ").append(type).append("\r\n");
        sb.append("Content-Length: ").append(data.length).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        out.write(data);
        out.flush();
        try { socket.close(); } catch (IOException ignored) { }
    }

    // ---------------- 本地 WebSocket H.264 预览（WebCodecs 解码，局域网近零延迟） ----------------

    private static final Object WS_LOCK = new Object();
    private static final List<WsClient> WS_CLIENTS = new ArrayList<WsClient>();
    private static byte[] wsLastKey;
    private static double wsLastKeyPts;

    /** StreamService 每编码出一帧就调这里；没有浏览器在看时立即返回，几乎零开销 */
    static void onH264(byte[] data, long ptsUs, boolean key) {
        if (instance == null) return;
        synchronized (WS_LOCK) {
            if (key) { wsLastKey = withParamSets(data); wsLastKeyPts = (double) ptsUs; }
            if (!WS_CLIENTS.isEmpty()) {
                for (WsClient c : WS_CLIENTS) c.offer(data, (double) ptsUs);
            }
        }
        synchronized (MSE_LOCK) {
            for (MseClient c : MSE_CLIENTS) c.offer(data, ptsUs, key);
        }
    }

    private static byte[] withParamSets(byte[] frame) {
        byte[][] ps = StreamService.paramSets();
        if (ps == null || ps[0] == null || ps[1] == null) return frame;
        byte[] sc = {0, 0, 0, 1};
        int n = 8 + ps[0].length + ps[1].length + frame.length;
        byte[] out = new byte[n];
        int o = 0;
        System.arraycopy(sc, 0, out, o, 4); o += 4;
        System.arraycopy(ps[0], 0, out, o, ps[0].length); o += ps[0].length;
        System.arraycopy(sc, 0, out, o, 4); o += 4;
        System.arraycopy(ps[1], 0, out, o, ps[1].length); o += ps[1].length;
        System.arraycopy(frame, 0, out, o, frame.length);
        return out;
    }

    private static final class WsClient {
        private final Socket socket;
        private final OutputStream out;
        private final BlockingQueue<Object[]> q = new ArrayBlockingQueue<Object[]>(6);
        private volatile boolean alive = true;

        WsClient(Socket s, OutputStream o) { socket = s; out = o; }

        void offer(byte[] d, double pts) {
            if (!q.offer(new Object[]{d, pts})) { q.poll(); q.offer(new Object[]{d, pts}); }
        }

        void start() {
            Thread t = new Thread(new Runnable() {
                @Override public void run() { loop(); }
            }, "ws-h264");
            t.setDaemon(true);
            t.start();
        }

        private void loop() {
            try {
                socket.setSoTimeout(0);
                while (alive) {
                    Object[] f = (Object[]) q.take();
                    byte[] d = (byte[]) f[0];
                    int len = d.length + 8;
                    byte[] hdr;
                    if (len < 126) hdr = new byte[]{(byte) 0x82, (byte) len};
                    else if (len < 65536) hdr = new byte[]{(byte) 0x82, (byte) 126, (byte) (len >> 8), (byte) len};
                    else hdr = new byte[]{(byte) 0x82, (byte) 127, 0, 0, 0, 0,
                            (byte) (len >>> 24), (byte) (len >>> 16), (byte) (len >>> 8), (byte) len};
                    byte[] pb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                            .putDouble((Double) f[1]).array();
                    synchronized (out) {
                        out.write(hdr);
                        out.write(pb);
                        out.write(d);
                        out.flush();
                    }
                }
            } catch (Throwable ignored) {
                // 客户端断开
            } finally {
                alive = false;
                synchronized (WS_LOCK) { WS_CLIENTS.remove(this); }
                try { socket.close(); } catch (IOException ignored) { }
            }
        }
    }

    private void wsHandshake(Socket socket, String key) throws Exception {
        String src = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
        byte[] sha = MessageDigest.getInstance("SHA-1").digest(src.getBytes("UTF-8"));
        String accept = android.util.Base64.encodeToString(sha, android.util.Base64.NO_WRAP);
        OutputStream out = socket.getOutputStream();
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes("UTF-8"));
        out.flush();
        WsClient c = new WsClient(socket, out);
        synchronized (WS_LOCK) {
            WS_CLIENTS.add(c);
            if (wsLastKey != null) c.offer(wsLastKey, wsLastKeyPts);
        }
        c.start();
        Log.i(TAG, "WebSocket 预览客户端接入，当前 " + WS_CLIENTS.size() + " 个");
    }

    // ---------------- MSE 预览：HTTP chunked + fMP4，普通 HTTP 也能播 ----------------

    private static final Object MSE_LOCK = new Object();
    private static final List<MseClient> MSE_CLIENTS = new ArrayList<MseClient>();

    private static final class MseClient {
        private final Socket socket;
        private final OutputStream out;
        private final BlockingQueue<Object[]> q = new ArrayBlockingQueue<Object[]>(64);
        private final List<byte[]> samples = new ArrayList<byte[]>();
        private final List<Boolean> keys = new ArrayList<Boolean>();
        private int seq = 1;
        private long baseDts = 0;
        private final int durTicks;
        private boolean initSent = false;
        private boolean firstKey = false;
        private volatile boolean alive = true;

        MseClient(Socket s, OutputStream o) {
            socket = s;
            out = o;
            durTicks = Math.max(1, 90000 / Math.max(1, StreamService.curFps));
        }

        void offer(byte[] d, long ptsUs, boolean key) {
            if (!alive) return;
            if (!q.offer(new Object[]{d, ptsUs, key})) {
                q.poll();
                q.offer(new Object[]{d, ptsUs, key});
            }
        }

        void start() {
            Thread t = new Thread(new Runnable() {
                @Override public void run() { loop(); }
            }, "mse-send");
            t.setDaemon(true);
            t.start();
        }

        private void loop() {
            try {
                socket.setSoTimeout(0);
                while (alive) {
                    Object[] f = (Object[]) q.take();
                    byte[] data = (byte[]) f[0];
                    long ptsUs = (Long) f[1];
                    boolean key = (Boolean) f[2];
                    if (!initSent) {
                        byte[][] ps = StreamService.paramSets();
                        if (ps == null) continue;
                        writeChunk(Mp4Muxer.init(StreamService.curW, StreamService.curH, ps[0], ps[1]));
                        baseDts = 0;
                        initSent = true;
                    }
                    if (!firstKey) {
                        if (!key) continue;
                        firstKey = true;
                    }
                    samples.add(Mp4Muxer.toAvcc(data));
                    keys.add(Boolean.valueOf(key));
                    if ((key && samples.size() > 0) || samples.size() >= 8) flush();
                }
            } catch (Throwable ignored) {
                // 客户端断开
            } finally {
                alive = false;
                synchronized (MSE_LOCK) { MSE_CLIENTS.remove(this); }
                try { socket.close(); } catch (IOException ignored) { }
            }
        }

        private void flush() throws IOException {
            if (samples.isEmpty()) return;
            int n = samples.size();
            byte[][] arr = samples.toArray(new byte[n][]);
            boolean[] fl = new boolean[n];
            for (int i = 0; i < n; i++) fl[i] = keys.get(i).booleanValue();
            writeChunk(Mp4Muxer.fragment(baseDts, seq++, arr, fl, durTicks));
            baseDts += (long) durTicks * n;
            samples.clear();
            keys.clear();
        }

        private void writeChunk(byte[] data) throws IOException {
            out.write((Integer.toHexString(data.length) + "\r\n").getBytes("UTF-8"));
            out.write(data);
            out.write("\r\n".getBytes("UTF-8"));
            out.flush();
        }
    }

    private void startMse(Socket socket) {
        try {
            OutputStream out = socket.getOutputStream();
            String hdr = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: video/mp4\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Transfer-Encoding: chunked\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes("UTF-8"));
            out.flush();
            MseClient c = new MseClient(socket, out);
            synchronized (MSE_LOCK) { MSE_CLIENTS.add(c); }
            c.start();
            Log.i(TAG, "MSE 预览客户端接入，当前 " + MSE_CLIENTS.size() + " 个");
        } catch (Throwable e) {
            Log.e(TAG, "dispatch 异常 " + e);
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private static String avcCodec() {
        byte[][] ps = StreamService.paramSets();
        if (ps == null || ps[0] == null || ps[0].length < 4) return "avc1.42E01E";
        byte[] s = ps[0];
        return String.format(Locale.US, "avc1.%02X%02X%02X", s[1] & 0xFF, s[2] & 0xFF, s[3] & 0xFF);
    }

    private void send(Socket socket, int code, String type, String body) throws IOException {
        byte[] data = body.getBytes("UTF-8");
        OutputStream out = socket.getOutputStream();
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(" ")
                .append(code == 200 ? "OK" : code == 404 ? "Not Found" : code == 204 ? "No Content" : "Error").append("\r\n");
        sb.append("Content-Type: ").append(type).append("\r\n");
        sb.append("Content-Length: ").append(data.length).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        out.write(data);
        out.flush();
        try { socket.close(); } catch (IOException ignored) { }
    }

    private static final String PAGE = buildPage();

    private static String buildPage() {
        StringBuilder b = new StringBuilder();
        b.append("<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>")
                .append("<meta name='viewport' content='width=device-width,initial-scale=1'>")
                .append("<meta name='theme-color' content='#080b10'>")
                .append("<title>Ez Cam 控制台</title>")
                .append("<style>")
                .append("*{box-sizing:border-box}")
                .append(":root{--bg:#080b10;--card:#111721;--line:#1e2733;--txt:#e8eff7;--dim:#8b98a5;--green:#3fb950;--blue:#4493f8;--red:#f85149}")
                .append("body{margin:0;background:radial-gradient(1200px 600px at 20% -10%,#16202c 0%,#080b10 60%) fixed;color:var(--txt);font:14px/1.55 -apple-system,'PingFang SC','Microsoft YaHei',sans-serif}")
                .append("header{position:sticky;top:0;z-index:9;background:rgba(8,11,16,.78);backdrop-filter:blur(10px);border-bottom:1px solid var(--line);padding:0}")
                .append(".brand{display:flex;align-items:center;gap:10px;flex:1;min-width:0}")
                .append(".logo{width:26px;height:26px;border-radius:8px;display:grid;place-items:center;background:linear-gradient(135deg,#238636,#2ea043);color:#fff;font-size:12px;font-weight:700}")
                .append(".brand b{display:block;font-size:15px;letter-spacing:.3px}.brand em{font-style:normal;font-size:11px;color:var(--dim)}")
                .append(".hwrap{max-width:1200px;margin:0 auto;padding:12px 18px;display:flex;align-items:center;gap:12px}.badge{display:inline-flex;align-items:center;gap:6px;padding:5px 12px;border-radius:999px;background:#161d26;border:1px solid var(--line);font-size:12px;color:var(--dim);white-space:nowrap}")
                .append(".badge.on{color:#7ee787;border-color:#2ea04366;background:#0d1f14}")
                .append("main{max-width:1200px;margin:0 auto;padding:18px}")
                .append(".grid{display:grid;grid-template-columns:minmax(0,1.45fr) minmax(0,1fr);gap:16px;align-items:start}")
                .append(".card{background:linear-gradient(180deg,#121924,#0f151d);border:1px solid var(--line);border-radius:16px;padding:16px;box-shadow:0 12px 30px #0006;min-width:0}")
                .append(".card h3{margin:0;font-size:12px;letter-spacing:.6px;color:var(--dim);text-transform:uppercase;font-weight:600}")
                .append(".cardHead{display:flex;align-items:center;justify-content:space-between;margin-bottom:10px}")
                .append(".chip{font-size:11px;padding:3px 9px;border-radius:999px;border:1px solid var(--line);color:var(--dim)}")
                .append(".player{position:relative;background:#000;border-radius:12px;overflow:hidden;aspect-ratio:16/9;border:1px solid #0c1117}")
                .append(".player canvas,.player video{width:100%;height:100%;background:#000;display:block;object-fit:contain}")
                .append(".player .ph{position:absolute;inset:0;display:flex;align-items:center;justify-content:center;color:#5b6773;font-size:13px}")
                .append(".stats{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:8px;margin-top:12px}")
                .append(".st{background:#0d131b;border:1px solid var(--line);border-radius:11px;padding:9px 11px;min-width:0}")
                .append(".st span{display:block;font-size:11px;color:var(--dim)}")
                .append(".st b{display:block;font-size:14px;margin-top:2px;word-break:break-all}")
                .append(".kv{display:grid;grid-template-columns:auto minmax(0,1fr);gap:8px 14px;font-size:13px}")
                .append(".kv span:nth-child(odd){color:var(--dim)}.kv span:nth-child(even){word-break:break-all}")
                .append("label{display:block;color:var(--dim);font-size:11px;margin:12px 0 5px}")
                .append("select,input{width:100%;background:#0b1017;border:1px solid #263140;color:var(--txt);border-radius:10px;padding:10px 12px;font-size:14px;transition:border .15s,box-shadow .15s}")
                .append("select:focus,input:focus{outline:none;border-color:#4493f8;box-shadow:0 0 0 3px #4493f822}")
                .append(".fields{display:grid;grid-template-columns:1fr 1fr;gap:0 12px}")
                .append("input[type=range]{-webkit-appearance:none;appearance:none;background:transparent;border:0;padding:0;height:38px;width:100%}")
                .append("input[type=range]::-webkit-slider-runnable-track{height:6px;border-radius:6px;background:#1c2532;border:1px solid #263140}")
                .append("input[type=range]::-webkit-slider-thumb{-webkit-appearance:none;width:16px;height:16px;margin-top:-6px;border-radius:50%;background:linear-gradient(180deg,#79b8ff,#2f81f7);box-shadow:0 0 0 3px #2f81f733}")
                .append(".row{display:flex;gap:10px;flex-wrap:wrap;margin-top:14px}.row button{flex:1;min-width:110px}")
                .append("button{border:0;border-radius:11px;padding:11px 16px;font-size:14px;font-weight:600;cursor:pointer;transition:filter .15s,transform .1s}")
                .append("button:hover{filter:brightness(1.08)}button:active{transform:translateY(1px)}")
                .append(".primary{background:linear-gradient(180deg,#2ea043,#238636);color:#fff}")
                .append(".danger{background:linear-gradient(180deg,#da3633,#b62324);color:#fff}")
                .append(".ghost{background:#1a2129;color:var(--txt);border:1px solid var(--line)}")
                .append("button:disabled{opacity:.45;cursor:not-allowed}")
                .append("a{color:#7cc4ff;text-decoration:none;word-break:break-all}")
                .append("small{color:#6b7784}.hint{color:#d29922}")
                .append(".foot{color:#4d5865;font-size:11px;margin-top:10px;line-height:1.6}")
                .append("aside{display:flex;flex-direction:column;gap:16px;min-width:0}")
                .append("@media(max-width:920px){main{padding:12px}.grid{grid-template-columns:1fr}.stats{grid-template-columns:repeat(2,minmax(0,1fr))}.kv{grid-template-columns:1fr;gap:2px 0}.kv span:nth-child(even){margin-bottom:6px}.fields{grid-template-columns:1fr}.hwrap{padding:10px 12px;gap:8px}.brand b{font-size:15px}.sub{font-size:11px;white-space:nowrap}.badge{font-size:11px;padding:4px 9px}}")
                .append("</style></head><body>");

        b.append("<header><div class='hwrap'><div class='brand'><span class='logo'>◉</span><div><b>Ez Cam</b><em>手机推流控制台</em></div></div><span class='badge' id='hd'>连接中…</span></div></header>")
                .append("<main><div class='grid'>")
                .append("<section class='card'><div class='cardHead'><h3>实时画面</h3><span class='chip' id='liveTag'>本地直连</span></div>")
                .append("<div class='player'><canvas id='pv' width='1280' height='720'></canvas><video id='mv' playsinline muted style='display:none'></video><div class='ph' id='ph'>暂无画面</div></div>")
                .append("<div class='stats'>")
                .append("<div class='st'><span>运行</span><b id='s1'>-</b></div>")
                .append("<div class='st'><span>分辨率</span><b id='s2'>-</b></div>")
                .append("<div class='st'><span>帧率</span><b id='s3'>-</b></div>")
                .append("<div class='st'><span>码率</span><b id='s4'>-</b></div>")
                .append("<div class='st'><span>网络速率</span><b id='s16'>-</b></div>")
                .append("<div class='st'><span>已发送帧</span><b id='s6'>-</b></div>")
                .append("<div class='st'><span>运行时长</span><b id='s7'>-</b></div>")
                .append("<div class='st'><span>拉流客户端</span><b id='s8'>-</b></div>")
                .append("<div class='st'><span>编码</span><b id='s5'>H.264</b></div>")
                .append("</div>")
                .append("<div class='cardHead' style='margin-top:16px'><h3>运行详情</h3></div>")
                .append("<div class='kv'>")
                .append("<span>本地 RTSP</span><span id='s9'>-</span>")
                .append("<span>推送地址</span><span id='s10'>-</span>")
                .append("<span>推送状态</span><span id='s11'>-</span>")
                .append("<span>预览地址</span><span id='s12'>-</span>")
                .append("<span>音轨</span><span id='s18'>-</span>")
                .append("</div>")
                .append("<div class='foot' id='hl'></div>")
                .append("</section>")
                .append("<aside>")
                .append("<section class='card'><h3>参数设置</h3>")
                .append("<div class='fields'>")
                .append("<div><label>分辨率</label><select id='res'></select></div>")
                .append("<div><label>帧率</label><select id='fps'></select></div>")
                .append("<div><label>自动对焦</label><select id='af'><option value='0'>锁定对焦</option><option value='1'>连续自动对焦</option></select></div>")
                .append("<div><label>画面旋转</label><select id='rot'><option value='0'>0°（正常）</option><option value='90'>90°</option><option value='180'>180°</option><option value='270'>270°</option></select></div>")
                .append("<div><label>水平镜像</label><select id='mir'><option value='0'>关闭</option><option value='1'>开启</option></select></div>")
                .append("<div><label>本地 RTSP 端口</label><input id='port' value='8554' inputmode='numeric'></div>")
                .append("<div><label>麦克风</label><select id='mic'><option value='1'>开启</option><option value='0'>关闭（静音）</option></select></div>")
                .append("<div><label>摄像头</label><select id='front'><option value='0'>后置</option><option value='1'>前置</option></select></div>")
                .append("<div style='grid-column:span 2'><label>麦克风音量 <b id='gainV' style='color:#7cc4ff'>100%</b></label><input id='gain' type='range' min='0' max='200' step='10' value='100'></div>")
                .append("</div>")
                .append("<label>推送地址（留空=不推送）</label><input id='push' placeholder='rtsp://192.168.1.100:8554/live'>")
                .append("<div class='row'><button class='ghost' id='bSave'>保存参数</button><button class='ghost' id='bScreen'>熄屏</button></div>")
                .append("<small id='cap' style='display:block;margin-top:10px'></small>")
                .append("<small class='hint' id='tip' style='display:block;margin-top:8px'></small>")
                .append("</section>")
                .append("<section class='card'><h3>设备状态</h3><div class='kv' style='margin-top:10px'>")
                .append("<span>手机 IP</span><span id='s13'>-</span>")
                .append("<span>屏幕</span><span id='s14'>-</span>")
                .append("<span>电量</span><span id='s15'>-</span>")
                .append("</div>")
                .append("<div class='row'><button class='primary' id='bToggle'>开始推流</button></div>")
                .append("<div class='foot'>时间、电量与网络速率已叠加在画面内。</div>")
                .append("</section>")
                .append("</aside>")
                .append("</div></main>");


        b.append("<script>")
                .append("var sizes=[],fpsList=[],synced=false,pc=null,curWhep='',tries=0;")
                .append("function q(i){return document.getElementById(i)||{style:{},textContent:'',innerHTML:'',options:[],className:'',value:''}}")
                .append("function fmt(n){return n>=1000000?(n/1000000).toFixed(1)+' Mbps':(n/1000).toFixed(0)+' kbps'}function netRate(b){return b>=1048576?(b/1048576).toFixed(1)+' M/s':(b>=1024?(b/1024).toFixed(0)+' K/s':b+' B/s')}")
                .append("function dur(s){s=Math.floor(s||0);var h=Math.floor(s/3600),m=Math.floor(s%3600/60),x=s%60;return (h?h+':':'')+(m<10&&h?'0':'')+m+':'+(x<10?'0':'')+x}")
                .append("function loadCaps(){fetch('/api/caps').then(function(r){return r.json()}).then(function(c){")
                .append("sizes=c.sizes;fpsList=c.fps;var rs=q('res'),fs=q('fps');rs.innerHTML='';fs.innerHTML='';")
                .append("sizes.forEach(function(s){var o=document.createElement('option');o.value=s.w+'x'+s.h;o.textContent=s.w+'x'+s.h;rs.appendChild(o)});")
                .append("fpsList.forEach(function(f){var o=document.createElement('option');o.value=f;o.textContent=f+' fps';fs.appendChild(o)});")
                .append("q('cap').textContent='相机最高 '+c.maxFps+' fps · 可选 '+sizes.length+' 种分辨率';")
                .append("}).catch(function(){q('cap').textContent='能力读取失败'})}")
                .append("function showMsg(t){q('ph').style.display='flex';q('ph').textContent=t;q('pv').style.display='none';if(q('mv'))q('mv').style.display='none'}")
                .append("function stopWhep(){if(pc){try{pc.close()}catch(e){}}pc=null;var v=q('pv');try{v.srcObject=null}catch(e){}}")
                .append("var cvs=q('pv'),cx=cvs.getContext('2d'),dec=null,ws=null,codecCur='',decPts=0;")
                .append("var secureSrc=location.protocol=='https:'||location.hostname=='localhost'||location.hostname=='127.0.0.1';")
                .append("function stopLocal(){if(ws){try{ws.close()}catch(e){}}ws=null;if(dec){try{dec.close()}catch(e){}}dec=null;codecCur=\"\";}")
                .append("function hx(v){var s=v.toString(16);return s.length<2?\"0\"+s:s}")
                .append("function nalStart(b,k){if(b[k]===0&&b[k+1]===0&&b[k+2]===1)return k+3;if(b[k]===0&&b[k+1]===0&&b[k+2]===0&&b[k+3]===1)return k+4;return -1}")
                .append("function codecOf(b){for(var k=0;k+4<b.length;k++){var s=nalStart(b,k);if(s<0)continue;var t=b[s]&0x1f;if(t===7&&s+3<b.length)return \"avc1.\"+hx(b[s+1])+hx(b[s+2])+hx(b[s+3])}return null}")
                .append("function isKey(b){for(var k=0;k+4<b.length;k++){var s=nalStart(b,k);if(s<0)continue;if((b[s]&0x1f)===5)return true}return false}")
                .append("function initDec(codec){if(dec){try{dec.close()}catch(e){}};dec=new VideoDecoder({output:function(f){try{if(cvs.width!==f.displayWidth||cvs.height!==f.displayHeight){cvs.width=f.displayWidth;cvs.height=f.displayHeight}cx.drawImage(f,0,0)}catch(e){}f.close();q(\"ph\").style.display=\"none\";cvs.style.display=\"block\"},error:function(){dec=null;codecCur=\"\";}});dec.configure({codec:codec,avc:{format:\"annexb\"},optimizeForLatency:true})}")
                .append("function startLocal(){")
                .append("if(!secureSrc){showMsg('浏览器要求安全来源才能本地解码：用 https://'+location.hostname+':8443/（首次点“继续前往”），或把 8080 转发到本机 localhost 后访问 http://localhost:端口/');return}")
                .append("if(!(\"VideoDecoder\" in window)){showMsg(\"当前浏览器不支持 WebCodecs，请用 Chrome / Edge，或用 RTSP 播放\");return}")
                .append("if(ws&&(ws.readyState===0||ws.readyState===1))return;")
                .append("var proto=location.protocol===\"https:\"?\"wss://\":\"ws://\";")
                .append("ws=new WebSocket(proto+location.host+\"/ws/h264\");ws.binaryType=\"arraybuffer\";")
                .append("ws.onmessage=function(ev){var buf=ev.data;if(!buf||buf.byteLength<9)return;var dv=new DataView(buf);var pts=dv.getFloat64(0,true);var d=new Uint8Array(buf,8);var key=isKey(d);var codec=codecOf(d);if(codec&&codec!==codecCur){codecCur=codec;initDec(codec)}if(!dec)return;if(pts<=decPts)pts=decPts+1;decPts=pts;try{dec.decode(new EncodedVideoChunk({type:key?\"key\":\"delta\",timestamp:pts,data:d}))}catch(e){}};")
                .append("ws.onclose=function(){ws=null;setTimeout(function(){if(q(\"s1\").textContent===\"运行中\")startLocal()},1500)};")
                .append("}")
                .append("var mv=q('mv'),ms=null,sb=null,mseOn=false,mseCodec='',msePending=[];")
                .append("function msePump(){if(!sb||sb.updating||!msePending.length)return;try{sb.appendBuffer(msePending.shift())}catch(e){if(e.name==='QuotaExceededError'){try{sb.remove(0,Math.max(0,mv.currentTime-2))}catch(x){}}}}")
                .append("function mseSync(){if(!mseOn||!mv.buffered||!mv.buffered.length)return;var e=mv.buffered.end(mv.buffered.length-1);if(e-mv.currentTime>0.9)mv.currentTime=e-0.3;if(mv.paused)mv.play().catch(function(){})}")
                .append("function stopMse(){mseOn=false;if(sb&&ms&&ms.readyState==='open'){try{ms.endOfStream()}catch(e){}}sb=null;msePending=[];if(mv){try{mv.pause();mv.removeAttribute('src');mv.load()}catch(e){}}ms=null}")
                .append("function startMse(codec){")
                .append("if(mseOn)return;")
                .append("if(!window.MediaSource){showMsg('当前浏览器不支持 MSE，请用 RTSP 播放');return}")
                .append("mseOn=true;mseCodec=codec||'avc1.42E01E';")
                .append("q('pv').style.display='none';mv.style.display='block';if(q('ph'))q('ph').style.display='none';")
                .append("ms=new MediaSource();mv.src=URL.createObjectURL(ms);")
                .append("ms.addEventListener('sourceopen',function(){")
                .append("try{sb=ms.addSourceBuffer('video/mp4; codecs='+String.fromCharCode(34)+mseCodec+String.fromCharCode(34))}catch(e){showMsg('MSE 初始化失败：'+e.message);mseOn=false;return}")
                .append("sb.addEventListener('updateend',msePump);")
                .append("fetch('/mse/live.mp4').then(function(r){if(!r.ok)throw new Error('HTTP '+r.status);var rd=r.body.getReader();")
                .append("(function loop(){rd.read().then(function(x){if(x.done){mseOn=false;return}msePending.push(new Uint8Array(x.value));msePump();loop()})})()")
                .append("}).catch(function(e){showMsg('MSE 连接失败：'+e.message);mseOn=false});")
                .append("});")
                .append("mv.onloadedmetadata=function(){mv.play().catch(function(){})};")
                .append("}")
                .append("function poll(){fetch('/api/status').then(function(r){return r.json()}).then(function(s){")
                .append("q('dot').className='dot'+(s.running?' on':'');q('hd').textContent=s.running?'推流中':'空闲';")
                .append("q('s1').textContent=s.running?'运行中':'已停止';")
                .append("q('s2').textContent=s.w+' × '+s.h;q('s3').textContent=s.fps+' fps';")
                .append("q('s4').textContent=fmt(s.bitrate);q('s16').textContent=netRate(s.bps||0);q('s6').textContent=s.frames;q('s7').textContent=dur(s.uptime);")
                .append("q('s8').textContent=s.clients+' 个';")
                .append("q('s9').textContent=s.url||'-';q('s10').textContent=s.pushUrl||'未设置';")
                .append("q('s11').textContent=s.pushState||'-';")
                .append("q('s12').textContent=((location.protocol=='https:'?'wss://':'ws://')+location.host+'/ws/h264');")
                .append("q('s18').textContent=(s.audio?(s.audioInfo||'AAC 44.1kHz'):'无音轨')+' · '+(s.mic?('麦克风开 '+s.micGain+'%'):'麦克风关（静音）');")
                .append("q('s13').textContent=s.ip+':'+s.webPort;")
                .append("q('s14').textContent=(s.screenOn?'亮屏':'熄屏')+(s.admin?'':'（未授权管理员）');")
                .append("q('s15').textContent=(s.battery<0?'未知':s.battery+'%')+(s.charging?' · 充电中':'');")
                .append("q('bScreen').textContent=s.screenOn?'熄屏':'亮屏';")
                .append("q('bToggle').textContent=s.running?'停止推流':'开始推流';")
                .append("q('bToggle').className=s.running?'danger':'primary';")
                .append("if(!synced&&sizes.length&&s.saved){")
                .append("var rv=s.saved.w+'x'+s.saved.h;")
                .append("if(Array.prototype.some.call(q('res').options,function(o){return o.value===rv}))q('res').value=rv;")
                .append("if(Array.prototype.some.call(q('fps').options,function(o){return o.value==s.saved.fps}))q('fps').value=s.saved.fps;")
                .append("q('port').value=s.saved.port;q('push').value=s.saved.push||'';q('af').value=s.saved.af?'1':'0';q('rot').value=(s.saved.rot||0);q('mir').value=s.saved.mirror?'1':'0';q('mic').value=s.saved.mic?'1':'0';q('front').value=s.saved.front?'1':'0';q('gain').value=s.saved.micGain||100;q('gainV').textContent=(s.saved.micGain||100)+'%';synced=true}")
                .append("q('hl').innerHTML='手机页面：http://'+s.ip+':'+s.webPort+'/';")
                .append("var pu=s.whep||'';")
                .append("if(!s.running){showMsg('未启动推流');stopLocal();stopMse();return}")
                .append("if(secureSrc){startLocal()}else{startMse(s.codec)}")
                .append("}).catch(function(e){q('hd').textContent='连接已断开 '+(e&&e.message?e.message:'')})}")
                .append("q('bToggle').onclick=function(){var b=q('bToggle');b.disabled=true;fetch('/api/toggle').then(function(){setTimeout(function(){b.disabled=false;poll()},1800)})};")
                .append("q('bSave').onclick=function(){var r=q('res').value.split('x');var b=q('bSave');b.disabled=true;")
                .append("var u='/api/save?w='+r[0]+'&h='+r[1]+'&fps='+q('fps').value+'&port='+q('port').value+'&af='+q('af').value+'&rot='+q('rot').value+'&mirror='+q('mir').value+'&front='+q('front').value+'&push='+encodeURIComponent(q('push').value);")
                .append("fetch('/api/audio?on='+q('mic').value+'&gain='+q('gain').value);")
                .append("fetch(u).then(function(r){return r.json()}).then(function(j){q('tip').textContent=j.restarted?'已保存，正在重启推流…':(j.mode==='none'?'已保存（无变化）':'已保存，已热生效，无需重启');setTimeout(function(){b.disabled=false;poll()},j.restarted?3000:900)}).catch(function(){q('tip').textContent='保存失败';b.disabled=false})};")
                .append("q('gain').oninput=function(){q('gainV').textContent=q('gain').value+'%'};")
                .append("q('gain').onchange=function(){fetch('/api/audio?gain='+q('gain').value).then(function(){q('tip').textContent='音量已调至 '+q('gain').value+'%（已热生效）'});};")
                .append("q('mic').onchange=function(){fetch('/api/audio?on='+q('mic').value).then(function(r){return r.json()}).then(function(j){q('tip').textContent=j.mic?'麦克风已开启':'麦克风已关闭（静音，音轨保持）'})};")
                .append("q('bScreen').onclick=function(){var wantOn=q('bScreen').textContent==='亮屏';")
                .append("fetch('/api/screen?on='+(wantOn?1:0)).then(function(r){return r.json()}).then(function(j){")
                .append("if(j.needAdmin){q('tip').textContent='请勾选「激活此设备管理应用」以启用即时熄屏';fetch('/api/screen?grantadmin=1')}")
                .append("else if(j.needWriteSettings){q('tip').textContent='请在手机上允许「修改系统设置」';fetch('/api/screen?grant=1')}")
                .append("else{q('tip').textContent=wantOn?'亮屏指令已发送':'熄屏指令已发送';setTimeout(poll,700)}})};")
                .append("loadCaps();poll();setInterval(poll,2000);setInterval(mseSync,400);")
                .append("</script>")
                .append("</body></html>");
        return b.toString();
    }
}