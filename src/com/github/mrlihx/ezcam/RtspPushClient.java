/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * RTSP 推流客户端：手机主动 ANNOUNCE/SETUP/RECORD 到 MediaMTX，
 * RTP over TCP interleaved 发送 H264。断线自动重连。
 */
public class RtspPushClient {

    public interface Logger { void log(String msg); }

    private static final int MTU = 1400;
    private static final int RTP_HEADER = 12;

    private final String url;
    private final Logger logger;

    private String host = "";
    private int port = 8554;
    private String path = "/";

    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile InputStream in;
    private volatile boolean connected;
    private volatile boolean running;
    private volatile String lastError = "";
    private volatile boolean sentParams = false;
    private volatile boolean waitingIdr = true;

    private volatile byte[] sps;
    private volatile byte[] pps;

    private int seq = (int) (Math.random() * 0xFFFF);
    private int lastTs = -1;   // 保证 RTP 时间戳严格递增，重复时间戳会让播放端花屏/打嗝
    public volatile long txBytes = 0;
    private final int ssrc = 0x4C485843;
    private int cseq = 1;

    /** 发送队列：编码线程只入队，真正写 socket 由独立线程完成，网络卡住不会拖住采集 */
    private static final class Frame {
        final byte[] data; final long ptsUs;
        Frame(byte[] d, long p) { data = d; ptsUs = p; }
    }
    private static final class AudioPkt {
        final byte[] data; final long ptsUs;
        AudioPkt(byte[] d, long p) { data = d; ptsUs = p; }
    }
    private static final int QUEUE_MAX = 12;
    private final ArrayBlockingQueue<Object> queue = new ArrayBlockingQueue<Object>(QUEUE_MAX);

    private volatile int audioCh = 2;
    private volatile boolean audioPcma = true;
    private int aSeq = (int) (Math.random() * 0xFFFF);
    private final int aSsrc = 0x4C485844;
    private int aLastTs = -1;

    public RtspPushClient(String url, Logger logger) {
        this.url = url;
        this.logger = logger;
        parseUrl(url);
    }

    private void parseUrl(String u) {
        try {
            String s = u.trim();
            if (!s.toLowerCase(Locale.US).startsWith("rtsp://")) s = "rtsp://" + s;
            s = s.substring(7);
            int slash = s.indexOf('/');
            String hostPort = slash >= 0 ? s.substring(0, slash) : s;
            path = slash >= 0 ? s.substring(slash) : "/";
            int colon = hostPort.indexOf(':');
            if (colon > 0) {
                host = hostPort.substring(0, colon);
                port = Integer.parseInt(hostPort.substring(colon + 1));
            } else {
                host = hostPort;
                port = 8554;
            }
            if (path.isEmpty()) path = "/";
        } catch (Exception e) {
            log("URL 解析失败，用默认值");
        }
    }

    public void setParameterSets(byte[] s, byte[] p) { sps = s; pps = p; }

    /** true=G.711A(8k, 浏览器可听) false=AAC(44.1k, 音质好但 WebRTC 不支持) */
    public void setAudioPcma(boolean v) { audioPcma = v; }

    public boolean isConnected() { return connected; }

    public String lastError() { return lastError; }

    public void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "rtsp-push");
        t.setDaemon(true);
        t.start();
        Thread w = new Thread(new Runnable() {
            @Override public void run() { writeLoop(); }
        }, "rtsp-push-w");
        w.setDaemon(true);
        w.start();
    }

    /** 独立写线程：网络断开时只丢帧，绝不阻塞编码器输出 */
    private void writeLoop() {
        while (running) {
            Object item;
            try {
                item = queue.poll(15, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (item == null) continue;
            if (!connected) { queue.clear(); continue; }
            OutputStream o = out;
            if (o == null) { queue.clear(); continue; }
            try {
                if (item instanceof Frame) sendFrame(o, (Frame) item);
                else if (item instanceof AudioPkt) sendAudio(o, (AudioPkt) item);
            } catch (IOException e) {
                log("推送中断: " + e.getMessage());
                queue.clear();
                closeQuietly();
            }
        }
    }

    public void stop() {
        running = false;
        closeQuietly();
    }

    private void loop() {
        while (running) {
            if (!connected) {
                try { doPublish(); }
                catch (Exception e) {
                    lastError = e.getMessage();
                    log("推流连接失败(" + host + ":" + port + "): " + e.getMessage());
                }
            }
            try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
        }
    }

    private void doPublish() throws IOException {
        if (sps == null || pps == null) return;   // 等编码器给出参数集
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.connect(new InetSocketAddress(host, port), 5000);
        InputStream si = s.getInputStream();
        OutputStream so = s.getOutputStream();

        String target = "rtsp://" + host + ":" + port + path;
        String sdp = buildSdp();
        cseq = 1;
        String announce = "ANNOUNCE " + target + " RTSP/1.0\r\n"
                + "CSeq: " + (cseq++) + "\r\n"
                + "User-Agent: EzCam/1.0\r\n"
                + "Content-Type: application/sdp\r\n"
                + "Content-Length: " + sdp.getBytes("UTF-8").length + "\r\n\r\n" + sdp;
        so.write(announce.getBytes("UTF-8"));
        so.flush();
        String resp = readResponse(si);
        int code = statusCode(resp);
        if (code != 200) {
            s.close();
            throw new IOException("ANNOUNCE 返回 " + code);
        }

        String setup = "SETUP " + target + "/track1 RTSP/1.0\r\n"
                + "CSeq: " + (cseq++) + "\r\n"
                + "User-Agent: EzCam/1.0\r\n"
                + "Transport: RTP/AVP/TCP;unicast;interleaved=0-1;mode=record\r\n\r\n";
        so.write(setup.getBytes("UTF-8"));
        so.flush();
        resp = readResponse(si);
        code = statusCode(resp);
        if (code != 200) {
            s.close();
            throw new IOException("SETUP 返回 " + code);
        }
        String session = headerValue(resp, "Session");
        if (session == null) session = "1";

        String setupA = "SETUP " + target + "/track2 RTSP/1.0\r\n"
                + "CSeq: " + (cseq++) + "\r\n"
                + "User-Agent: EzCam/1.0\r\n"
                + "Session: " + session + "\r\n"
                + "Transport: RTP/AVP/TCP;unicast;interleaved=" + audioCh + "-" + (audioCh + 1)
                + ";mode=record\r\n\r\n";
        so.write(setupA.getBytes("UTF-8"));
        so.flush();
        resp = readResponse(si);
        if (statusCode(resp) != 200) {
            s.close();
            throw new IOException("SETUP(track2) 返回 " + statusCode(resp));
        }

        String record = "RECORD " + target + " RTSP/1.0\r\n"
                + "CSeq: " + (cseq++) + "\r\n"
                + "User-Agent: EzCam/1.0\r\n"
                + "Session: " + session + "\r\n\r\n";
        so.write(record.getBytes("UTF-8"));
        so.flush();
        resp = readResponse(si);
        code = statusCode(resp);
        if (code != 200) {
            s.close();
            throw new IOException("RECORD 返回 " + code);
        }

        socket = s;
        in = si;
        out = so;
        lastError = "";
        sentParams = false;
        waitingIdr = true;
        queue.clear();               // 丢掉断线期间积压的旧帧
        connected = true;
        log("已推流到 " + target);
    }

    private String buildSdp() {
        String fmtp = "a=fmtp:96 packetization-mode=1";
        if (sps != null && pps != null) {
            fmtp += ";sprop-parameter-sets=" + b64(sps) + "," + b64(pps)
                    + ";profile-level-id=" + profileLevelId();
        }
        return "v=0\r\n"
                + "o=- 0 0 IN IP4 0.0.0.0\r\n"
                + "s=EzCam\r\n"
                + "c=IN IP4 0.0.0.0\r\n"
                + "t=0 0\r\n"
                + "m=video 0 RTP/AVP 96\r\n"
                + "a=rtpmap:96 H264/90000\r\n"
                + fmtp + "\r\n"
                + "a=control:track1\r\n"
                + (audioPcma
                    ? ("m=audio 0 RTP/AVP 8\r\n"
                        + "a=rtpmap:8 PCMA/8000/1\r\n"
                        + "a=control:track2\r\n")
                    : ("m=audio 0 RTP/AVP 97\r\n"
                        + "a=rtpmap:97 MPEG4-GENERIC/44100/1\r\n"
                        + "a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;"
                        + "indexlength=3;indexdeltalength=3;config=" + AudioCapture.configHex() + "\r\n"
                        + "a=control:track2\r\n"));
    }

    private String profileLevelId() {
        byte[] s = sps;
        if (s == null || s.length < 4) return "42e01f";
        return String.format(Locale.US, "%02x%02x%02x", s[1], s[2], s[3]);
    }

    private static String b64(byte[] d) {
        return android.util.Base64.encodeToString(d, android.util.Base64.NO_WRAP);
    }

    private int statusCode(String resp) {
        try {
            String line = resp.split("\r\n")[0];
            String[] p = line.split(" ");
            return Integer.parseInt(p[1]);
        } catch (Exception e) {
            return -1;
        }
    }

    private String headerValue(String resp, String name) {
        for (String line : resp.split("\r\n")) {
            int i = line.indexOf(':');
            if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase(name)) {
                return line.substring(i + 1).trim().split(";")[0];
            }
        }
        return null;
    }

    private String readResponse(InputStream is) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = is.read()) != -1) {
            sb.append((char) b);
            int n = sb.length();
            if (n >= 4 && sb.charAt(n - 4) == '\r' && sb.charAt(n - 3) == '\n'
                    && sb.charAt(n - 2) == '\r' && sb.charAt(n - 1) == '\n') break;
        }
        return sb.toString();
    }

    private void log(String m) { if (logger != null) logger.log(m); }

    private void closeQuietly() {
        connected = false;
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
        socket = null;
        out = null;
        in = null;
    }

    /** 编码器每帧调用：只入队，立刻返回，写 socket 交给 writeLoop */
    public void onFrame(byte[] data, long ptsUs, boolean keyframe) {
        if (!connected || data == null || data.length == 0) return;
        if (!queue.offer(new Frame(data, ptsUs))) {
            queue.poll();              // 队列满：丢最旧帧
            waitingIdr = true;         // 丢过帧必须等下一个 I 帧，避免画面撕裂
            queue.offer(new Frame(data, ptsUs));
        }
    }

    /** 音频帧入口：只入队，不阻塞采集线程 */
    public void onAudio(byte[] aac, long ptsUs) {
        if (!connected || aac == null || aac.length == 0) return;
        while (!queue.offer(new AudioPkt(aac, ptsUs))) {
            Object dropped = queue.poll();
            if (dropped instanceof Frame) continue;   // 优先丢视频帧
        }
    }

    private void sendFrame(OutputStream o, Frame f) throws IOException {
        byte[] data = f.data;
        long ptsUs = f.ptsUs;
        {
            int ts = (int) ((ptsUs & 0xFFFFFFFFL) * 90L / 1000L);
            if (lastTs >= 0 && (ts - lastTs) <= 0) ts = lastTs + 3000;   // 重复/回退时按 30fps 步进
            lastTs = ts;
            java.util.List<byte[]> nals = new java.util.ArrayList<byte[]>(4);
            boolean hasIdr = false, hasSlice = false;
            int i = 0, len = data.length;
            while (i + 3 < len) {
                int sc = -1, scLen = 0;
                for (int k = i; k + 2 < len; k++) {
                    if (data[k] == 0 && data[k + 1] == 0 && data[k + 2] == 1) { sc = k; scLen = 3; break; }
                    if (k + 3 < len && data[k] == 0 && data[k + 1] == 0 && data[k + 2] == 0 && data[k + 3] == 1) { sc = k; scLen = 4; break; }
                }
                if (sc < 0) break;
                int begin = sc + scLen;
                int next = len;
                for (int k = begin; k + 2 < len; k++) {
                    if (data[k] == 0 && data[k + 1] == 0 && data[k + 2] == 1) { next = k; break; }
                    if (k + 3 < len && data[k] == 0 && data[k + 1] == 0 && data[k + 2] == 0 && data[k + 3] == 1) { next = k; break; }
                }
                int end = next;
                while (end > begin && data[end - 1] == 0) end--;
                if (end > begin) {
                    int type = data[begin] & 0x1F;
                    byte[] nal = new byte[end - begin];
                    System.arraycopy(data, begin, nal, 0, nal.length);
                    if (type == 7) sps = nal;
                    else if (type == 8) pps = nal;
                    else if (type == 5) { nals.add(nal); hasIdr = true; hasSlice = true; }
                    else if (type == 1) { nals.add(nal); hasSlice = true; }
                }
                i = next;
                if (next >= len) break;
            }
            if (!hasSlice) return;
            if (waitingIdr) {
                if (!hasIdr) return;          // 起播先等 I 帧，避免绿屏
                waitingIdr = false;
            }
            java.util.List<byte[]> send = new java.util.ArrayList<byte[]>(nals.size() + 2);
            if (hasIdr && !sentParams && sps != null && pps != null) {
                send.add(sps);
                send.add(pps);
                sentParams = true;
            }
            send.addAll(nals);
            // 整个访问单元只在最后一个 NAL 打 marker，MediaMTX 才认得出关键帧边界
            for (int k = 0; k < send.size(); k++) {
                sendNal(o, send.get(k), ts, k == send.size() - 1);
            }
            o.flush();
        }
    }

    private void sendNal(OutputStream o, byte[] nal, int ts, boolean marker) throws IOException {
        int maxPayload = MTU - RTP_HEADER;
        if (nal.length <= maxPayload) {
            byte[] pkt = new byte[RTP_HEADER + nal.length];
            fillHeader(pkt, ts, marker);
            System.arraycopy(nal, 0, pkt, RTP_HEADER, nal.length);
            writeInterleaved(o, pkt);
        } else {
            int fragSize = maxPayload - 2;
            int offset = 1, remain = nal.length - 1;
            boolean first = true;
            int nalType = nal[0] & 0x1F;
            int nalRefIdc = nal[0] & 0x60;
            while (remain > 0) {
                int size = Math.min(fragSize, remain);
                boolean last = (remain - size) <= 0;
                byte[] pkt = new byte[RTP_HEADER + 2 + size];
                fillHeader(pkt, ts, marker && last);
                pkt[RTP_HEADER] = (byte) (nalRefIdc | 28);
                int fuHeader = nalType;
                if (first) fuHeader |= 0x80;
                if (last) fuHeader |= 0x40;
                pkt[RTP_HEADER + 1] = (byte) fuHeader;
                System.arraycopy(nal, offset, pkt, RTP_HEADER + 2, size);
                writeInterleaved(o, pkt);
                offset += size;
                remain -= size;
                first = false;
            }
        }
    }

    /** G.711A：RTP 头直接跟 160 字节 A-law；AAC：RFC 3640 AU-Header 封装 */
    private void sendAudio(OutputStream o, AudioPkt p) throws IOException {
        byte[] d = p.data;
        int sr = audioPcma ? AudioCapture.PCM_RATE : AudioCapture.AAC_RATE;
        int step = audioPcma ? AudioCapture.PCM_PACKET_SAMPLES : AudioCapture.AAC_FRAME_SAMPLES;
        int ts = (int) ((p.ptsUs * sr / 1000000L) & 0xFFFFFFFFL);
        if (aLastTs >= 0 && ts <= aLastTs) ts = aLastTs + step;
        aLastTs = ts;
        if (audioPcma) {
            byte[] pkt = new byte[RTP_HEADER + d.length];
            bufAudioHeader(pkt, ts, 8, 0);
            System.arraycopy(d, 0, pkt, RTP_HEADER, d.length);
            writeInterleavedCh(o, audioCh, pkt);
        } else {
            byte[] pkt = new byte[RTP_HEADER + 4 + d.length];
            bufAudioHeader(pkt, ts, 97, 0x80);
            pkt[12] = 0x00; pkt[13] = 0x10;
            int h = (d.length << 3);
            pkt[14] = (byte) ((h >> 8) & 0xFF);
            pkt[15] = (byte) (h & 0xFF);
            System.arraycopy(d, 0, pkt, 16, d.length);
            writeInterleavedCh(o, audioCh, pkt);
        }
    }

    private void bufAudioHeader(byte[] buf, int ts, int pt, int markerBit) {
        buf[0] = (byte) 0x80;
        buf[1] = (byte) (markerBit | pt);
        buf[2] = (byte) ((aSeq >> 8) & 0xFF);
        buf[3] = (byte) (aSeq & 0xFF);
        aSeq = (aSeq + 1) & 0xFFFF;
        buf[4] = (byte) ((ts >> 24) & 0xFF);
        buf[5] = (byte) ((ts >> 16) & 0xFF);
        buf[6] = (byte) ((ts >> 8) & 0xFF);
        buf[7] = (byte) (ts & 0xFF);
        buf[8] = (byte) ((aSsrc >> 24) & 0xFF);
        buf[9] = (byte) ((aSsrc >> 16) & 0xFF);
        buf[10] = (byte) ((aSsrc >> 8) & 0xFF);
        buf[11] = (byte) (aSsrc & 0xFF);
    }

    private void writeInterleavedCh(OutputStream o, int ch, byte[] payload) throws IOException {
        byte[] hdr = new byte[4];
        hdr[0] = 0x24;
        hdr[1] = (byte) ch;
        hdr[2] = (byte) ((payload.length >> 8) & 0xFF);
        hdr[3] = (byte) (payload.length & 0xFF);
        o.write(hdr);
        o.write(payload);
        txBytes += payload.length + 4;
    }

    private void fillHeader(byte[] buf, int ts, boolean marker) {
        buf[0] = (byte) 0x80;
        buf[1] = (byte) ((marker ? 0x80 : 0x00) | 96);
        buf[2] = (byte) ((seq >> 8) & 0xFF);
        buf[3] = (byte) (seq & 0xFF);
        seq = (seq + 1) & 0xFFFF;
        buf[4] = (byte) ((ts >> 24) & 0xFF);
        buf[5] = (byte) ((ts >> 16) & 0xFF);
        buf[6] = (byte) ((ts >> 8) & 0xFF);
        buf[7] = (byte) (ts & 0xFF);
        buf[8] = (byte) ((ssrc >> 24) & 0xFF);
        buf[9] = (byte) ((ssrc >> 16) & 0xFF);
        buf[10] = (byte) ((ssrc >> 8) & 0xFF);
        buf[11] = (byte) (ssrc & 0xFF);
    }

    private void writeInterleaved(OutputStream o, byte[] payload) throws IOException {
        byte[] hdr = new byte[4];
        hdr[0] = 0x24;
        hdr[1] = 0;
        hdr[2] = (byte) ((payload.length >> 8) & 0xFF);
        hdr[3] = (byte) (payload.length & 0xFF);
        o.write(hdr);
        o.write(payload);
        txBytes += payload.length + 4;
    }
}