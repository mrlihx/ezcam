/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 极简 RTSP 服务端：只支持 H264、RTP over TCP(interleaved)，专供 MediaMTX/VLC 拉流。
 * 设计目标：长时间运行不卡死、不重启，断线客户端自动清理。
 */
public class RtspServer {

    private volatile boolean audioPcma = true;
    public void setAudioPcma(boolean v) { audioPcma = v; }

    public interface Logger { void log(String msg); }

    private static final int MTU = 1400;
    private static final int RTP_HEADER = 12;

    private final int port;
    private final Logger logger;
    private ServerSocket serverSocket;
    private volatile boolean running;

    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final AtomicInteger ssrcSeed = new AtomicInteger(0x4c485843);

    private volatile byte[] sps;
    private volatile byte[] pps;
    private volatile int width = 1280;
    private volatile int height = 720;
    private volatile long basePtsUs = 0;
    private int lastTs = -1;
    private volatile long frames = 0;

    public long frames() { return frames; }

    /** 编码器的 SPS/PPS 只在 csd-0/csd-1 里，必须由外部注入，否则拉流端没有参数集（绿屏/无帧） */
    public void setParameterSets(byte[] s, byte[] p) {
        if (s == null || p == null || s.length < 5 || p.length < 2) return;
        sps = s;
        pps = p;
        for (Client c : clients) c.sentParams = false;   // 让已连接的客户端在下一个 I 帧重取参数集
    }

    private final String sessionId = String.format(Locale.US, "%08X", (int) (System.nanoTime() & 0xFFFFFFFFL));

    public RtspServer(int port, Logger logger) {
        this.port = port;
        this.logger = logger;
    }

    public void setSize(int w, int h) { this.width = w; this.height = h; }

    public void start() throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(port), 16);
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "rtsp-accept");
        t.setDaemon(true);
        t.start();
        log("RTSP 服务已启动，端口 " + port);
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) { }
        for (Client c : clients) c.close();
        clients.clear();
    }

    public int playingClients() {
        int n = 0;
        for (Client c : clients) if (c.playing) n++;
        return n;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = serverSocket.accept();
                s.setTcpNoDelay(true);
                s.setSoTimeout(0);
                Client c = new Client(s);
                clients.add(c);
                c.start();
                log("客户端接入 " + s.getRemoteSocketAddress());
            } catch (IOException e) {
                if (running) log("accept 异常: " + e.getMessage());
                else break;
            }
        }
    }

    private void log(String m) { if (logger != null) logger.log(m); }

    /** 编码器输出一帧 Annex-B 数据 */
    public void onFrame(byte[] data, long ptsUs, boolean keyframe) {
        if (data == null || data.length == 0) return;
        if (clients.isEmpty()) return;

        java.util.List<byte[]> nals = new java.util.ArrayList<byte[]>(4);
        boolean hasIdr = false, hasSlice = false;

        int i = 0;
        int len = data.length;
        while (i + 3 < len) {
            int sc = -1;
            int scLen = 0;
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
            while (end > begin && data[end - 1] == 0) end--;   // 去掉尾部 0 填充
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

        if (basePtsUs == 0) basePtsUs = ptsUs;
        int ts = (int) (((ptsUs - basePtsUs) & 0xFFFFFFFFL) * 90L / 1000L);
        if (lastTs >= 0 && (ts - lastTs) <= 0) ts = lastTs + 3000;
        lastTs = ts;
        frames++;

        java.util.List<byte[]> withParams = null;
        if (hasIdr && sps != null && pps != null) {
            withParams = new java.util.ArrayList<byte[]>(nals.size() + 2);
            withParams.add(sps);
            withParams.add(pps);
            withParams.addAll(nals);
        }
        for (Client c : clients) {
            if (!c.playing) continue;
            if (c.waitingIdr) {
                if (!hasIdr) continue;              // 等 I 帧，避免拉流端绿屏
                c.waitingIdr = false;
            }
            // 每个客户端在起播时补一次 SPS/PPS
            if (!c.sentParams && hasIdr && withParams != null) {
                c.sentParams = true;
                sendAu(c, withParams, ts);
            } else {
                sendAu(c, nals, ts);
            }
        }
    }

    /** 音频 AU：AAC 帧直接分发给所有在播客户端 */
    public void onAudio(byte[] aac, long ptsUs) {
        if (aac == null || aac.length == 0 || clients.isEmpty()) return;
        for (Client c : clients) {
            if (!c.playing) continue;
            c.sendAudio(aac, ptsUs);
        }
    }

    /** 整个访问单元只在最后一个 NAL 打 marker，播放器才认得出关键帧边界 */
    private void sendAu(Client c, java.util.List<byte[]> nals, int ts) {
        for (int k = 0; k < nals.size(); k++) {
            c.sendNal(nals.get(k), ts, k == nals.size() - 1);
        }
    }

    private class Client {
        final Socket socket;
        InputStream in;
        OutputStream out;
        volatile boolean playing;
        volatile boolean closed;
        volatile boolean waitingIdr = true;
        volatile boolean sentParams = false;
        int seq = (int) (Math.random() * 0xFFFF);
        final int ssrc = ssrcSeed.incrementAndGet();
        int channel = 0;
        int audioChannel = 2;
        int aSeq = (int) (Math.random() * 0xFFFF);
        final int aSsrc = 0x4C485845;
        int aLastTs = -1;

        Client(Socket s) {
            this.socket = s;
            try {
                in = s.getInputStream();
                out = s.getOutputStream();
            } catch (IOException e) {
                close();
            }
        }

        void start() {
            Thread t = new Thread(new Runnable() {
                @Override public void run() { serve(); }
            }, "rtsp-client");
            t.setDaemon(true);
            t.start();
        }

        void close() {
            closed = true;
            playing = false;
            try { socket.close(); } catch (IOException ignored) { }
            clients.remove(this);
        }

        void fillRtpHeader(byte[] buf, int ts, boolean marker) {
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

        void sendNal(byte[] nal, int ts, boolean marker) {
            int maxPayload = MTU - RTP_HEADER;
            if (nal.length <= maxPayload) {
                byte[] pkt = new byte[RTP_HEADER + nal.length];
                fillRtpHeader(pkt, ts, marker);
                System.arraycopy(nal, 0, pkt, RTP_HEADER, nal.length);
                writeInterleaved(pkt);
            } else {
                int fragSize = maxPayload - 2;
                int offset = 1;
                int remain = nal.length - 1;
                boolean first = true;
                int nalType = nal[0] & 0x1F;
                int nalRefIdc = nal[0] & 0x60;
                while (remain > 0) {
                    int size = Math.min(fragSize, remain);
                    byte[] pkt = new byte[RTP_HEADER + 2 + size];
                    boolean last = (remain - size) <= 0;
                    fillRtpHeader(pkt, ts, marker && last);
                    pkt[RTP_HEADER] = (byte) (nalRefIdc | 28);          // FU indicator
                    int fuHeader = nalType;
                    if (first) fuHeader |= 0x80;                        // Start
                    if (last) fuHeader |= 0x40;                         // End
                    pkt[RTP_HEADER + 1] = (byte) fuHeader;
                    System.arraycopy(nal, offset, pkt, RTP_HEADER + 2, size);
                    writeInterleaved(pkt);
                    offset += size;
                    remain -= size;
                    first = false;
                }
            }
        }

        void sendAudio(byte[] d, long ptsUs) {
            try {
                int sr = audioPcma ? AudioCapture.PCM_RATE : AudioCapture.AAC_RATE;
                int step = audioPcma ? AudioCapture.PCM_PACKET_SAMPLES : AudioCapture.AAC_FRAME_SAMPLES;
                int ts = (int) ((ptsUs * sr / 1000000L) & 0xFFFFFFFFL);
                if (aLastTs >= 0 && ts <= aLastTs) ts = aLastTs + step;
                aLastTs = ts;
                int extra = audioPcma ? 0 : 4;
                byte[] pkt = new byte[12 + extra + d.length];
                pkt[0] = (byte) 0x80;
                pkt[1] = (byte) (audioPcma ? 8 : (0x80 | 97));
                pkt[2] = (byte) ((aSeq >> 8) & 0xFF);
                pkt[3] = (byte) (aSeq & 0xFF);
                aSeq = (aSeq + 1) & 0xFFFF;
                pkt[4] = (byte) ((ts >> 24) & 0xFF);
                pkt[5] = (byte) ((ts >> 16) & 0xFF);
                pkt[6] = (byte) ((ts >> 8) & 0xFF);
                pkt[7] = (byte) (ts & 0xFF);
                pkt[8] = (byte) ((aSsrc >> 24) & 0xFF);
                pkt[9] = (byte) ((aSsrc >> 16) & 0xFF);
                pkt[10] = (byte) ((aSsrc >> 8) & 0xFF);
                pkt[11] = (byte) (aSsrc & 0xFF);
                if (audioPcma) {
                    System.arraycopy(d, 0, pkt, 12, d.length);
                } else {
                    pkt[12] = 0x00; pkt[13] = 0x10;
                    int h = (d.length << 3);
                    pkt[14] = (byte) ((h >> 8) & 0xFF);
                    pkt[15] = (byte) (h & 0xFF);
                    System.arraycopy(d, 0, pkt, 16, d.length);
                }
                writeInterleaved(audioChannel, pkt);
            } catch (Throwable ignored) { }
        }

        synchronized void writeInterleaved(int ch, byte[] payload) {
            if (closed) return;
            try {
                byte[] hdr = new byte[4];
                hdr[0] = 0x24;
                hdr[1] = (byte) ch;
                hdr[2] = (byte) ((payload.length >> 8) & 0xFF);
                hdr[3] = (byte) (payload.length & 0xFF);
                out.write(hdr);
                out.write(payload);
            } catch (IOException e) {
                close();
            }
        }

        synchronized void writeInterleaved(byte[] payload) {
            if (closed) return;
            try {
                byte[] hdr = new byte[4];
                hdr[0] = 0x24;
                hdr[1] = (byte) channel;
                hdr[2] = (byte) ((payload.length >> 8) & 0xFF);
                hdr[3] = (byte) (payload.length & 0xFF);
                out.write(hdr);
                out.write(payload);
            } catch (IOException e) {
                close();
            }
        }

        private void serve() {
            try {
                in = socket.getInputStream();
                out = socket.getOutputStream();
                while (!closed && running) {
                    String request = readRequest();
                    if (request == null) break;
                    if (!handle(request)) break;
                }
            } catch (IOException e) {
                // 客户端断开属于常态
            } finally {
                close();
            }
        }

        private String readRequest() throws IOException {
            StringBuilder sb = new StringBuilder();
            int b;
            while ((b = in.read()) != -1) {
                sb.append((char) b);
                int n = sb.length();
                if (n >= 4 && sb.charAt(n - 4) == '\r' && sb.charAt(n - 3) == '\n'
                        && sb.charAt(n - 2) == '\r' && sb.charAt(n - 1) == '\n') break;
                if (n >= 2 && sb.charAt(n - 2) == '\n' && sb.charAt(n - 1) == '\n') break;
            }
            if (sb.length() == 0) return null;
            return sb.toString();
        }

        private boolean handle(String request) throws IOException {
            String[] lines = request.split("\n");
            if (lines.length == 0) return false;
            String[] first = lines[0].trim().split(" ");
            if (first.length < 3) return false;
            String method = first[0];
            String uri = first[1];
            String cseq = "1";
            String transport = null;
            for (int i = 1; i < lines.length; i++) {
                String l = lines[i];
                int p = l.indexOf(':');
                if (p <= 0) continue;
                String k = l.substring(0, p).trim().toLowerCase(Locale.US);
                String v = l.substring(p + 1).trim();
                if (k.equals("cseq")) cseq = v;
                else if (k.equals("transport")) transport = v;
            }

            if (method.equals("OPTIONS")) {
                respond(cseq, "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER\r\n");
                return true;
            }
            if (method.equals("DESCRIBE")) {
                String sdp = buildSdp();
                String extra = "Content-Base: " + uri + "/\r\n"
                        + "Content-Type: application/sdp\r\n"
                        + "Content-Length: " + sdp.getBytes("UTF-8").length + "\r\n";
                respond(cseq, extra);
                out.write(sdp.getBytes("UTF-8"));
                out.flush();
                return true;
            }
            if (method.equals("SETUP")) {
                boolean audioTrack = uri != null && uri.toLowerCase(Locale.US).contains("track2");
                int ch = audioTrack ? 2 : 0;
                if (transport != null && transport.toUpperCase(Locale.US).contains("TCP")) {
                    int idx = transport.indexOf("interleaved=");
                    if (idx >= 0) {
                        try { ch = Integer.parseInt(transport.substring(idx + 12).split("[^0-9]")[0]); }
                        catch (Exception ignored) { }
                    }
                }
                if (audioTrack) audioChannel = ch; else channel = ch;
                String extra = "Transport: RTP/AVP/TCP;unicast;interleaved=" + ch + "-" + (ch + 1)
                        + ";ssrc=" + String.format(Locale.US, "%08X", ssrc) + "\r\n"
                        + "Session: " + sessionId + ";timeout=60\r\n";
                respond(cseq, extra);
                return true;
            }
            if (method.equals("PLAY")) {
                waitingIdr = true;
                sentParams = false;
                playing = true;
                respond(cseq, "Session: " + sessionId + ";timeout=60\r\n"
                        + "Range: npt=0.000-\r\n");
                log("开始拉流 → " + socket.getRemoteSocketAddress());
                return true;
            }
            if (method.equals("GET_PARAMETER") || method.equals("SET_PARAMETER")) {
                respond(cseq, "Session: " + sessionId + ";timeout=60\r\n");
                return true;
            }
            if (method.equals("TEARDOWN")) {
                respond(cseq, "Session: " + sessionId + "\r\n");
                return false;
            }
            respond(cseq, "");
            return true;
        }

        private void respond(String cseq, String extraHeaders) throws IOException {
            StringBuilder sb = new StringBuilder();
            sb.append("RTSP/1.0 200 OK\r\n");
            sb.append("CSeq: ").append(cseq).append("\r\n");
            sb.append("Server: EzCam/1.0\r\n");
            if (extraHeaders != null) sb.append(extraHeaders);
            sb.append("\r\n");
            out.write(sb.toString().getBytes("UTF-8"));
            out.flush();
        }

        private String buildSdp() {
            byte[] s = sps, p = pps;
            String fmtp = "a=fmtp:96 packetization-mode=1";
            if (s != null && p != null) {
                fmtp += ";sprop-parameter-sets=" + b64(s) + "," + b64(p);
            }
            return "v=0\r\n"
                    + "o=- 0 0 IN IP4 0.0.0.0\r\n"
                    + "s=Ez Cam\r\n"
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
    }

    private static String b64(byte[] d) {
        return android.util.Base64.encodeToString(d, android.util.Base64.NO_WRAP);
    }

    public String localUrl(String ip) {
        return "rtsp://" + ip + ":" + port + "/";
    }

    public String getIpAddress() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                java.net.NetworkInterface nif = en.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                java.util.Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        String ip = a.getHostAddress();
                        if (ip != null && ip.startsWith("192.168.") ) return ip;
                        if (ip != null) return ip;
                    }
                }
            }
        } catch (Exception ignored) { }
        return "0.0.0.0";
    }
}