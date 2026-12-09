/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Log;

import java.nio.ByteBuffer;

/**
 * 麦克风采集。
 * 两种输出格式：
 *  - pcma：G.711 A-law，8kHz 单声道，20ms 一包，浏览器 WebRTC 可直接播放。
 *  - aac ：AAC-LC 44.1kHz 单声道。音质好，用于 RTSP/HLS 记录，但 MediaMTX 不转发给 WebRTC。
 * 关麦时不读麦克风（真正停止采集），但仍持续送静音帧，保证音轨不掉线。
 */
public class AudioCapture {

    public interface Sink { void onAudio(byte[] payload, long ptsUs); }

    private static final String TAG = "EzCam";
    public static final int PCM_RATE = 8000;
    public static final int PCM_PACKET_SAMPLES = 160;    // 20ms
    public static final int AAC_RATE = 44100;
    public static final int AAC_FRAME_SAMPLES = 1024;
    public static final int AAC_BITRATE = 64000;

    private final boolean pcma;
    private volatile boolean running = false;
    private volatile boolean muted = false;
    private volatile int gainPct = 100;
    private Thread thread;
    private Sink sink;
    private AudioRecord record;
    private MediaCodec codec;

    public AudioCapture(boolean pcma) { this.pcma = pcma; }

    public int sampleRate() { return pcma ? PCM_RATE : AAC_RATE; }
    public boolean isRunning() { return running; }
    public int gain() { return gainPct; }

    public void setGain(int pct) { gainPct = pct < 0 ? 0 : (pct > 300 ? 300 : pct); }
    public void setMuted(boolean m) { muted = m; }

    public void start(Sink s) {
        if (running) return;
        sink = s;
        running = true;
        thread = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "audio-cap");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() { running = false; thread = null; }

    private void loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        try {
            int sr = sampleRate();
            int pktSamples = pcma ? PCM_PACKET_SAMPLES : AAC_FRAME_SAMPLES;
            int minBuf = AudioRecord.getMinBufferSize(sr,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf * 3, pktSamples * 2 * 8);
            record = new AudioRecord(MediaRecorder.AudioSource.MIC, sr,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes);
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "麦克风初始化失败（权限或占用？）");
                record.release();
                record = null;
                running = false;
                return;
            }

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            if (!pcma) {
                MediaFormat fmt = MediaFormat.createAudioFormat("audio/mp4a-latm", sr, 1);
                fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE);
                fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AAC_FRAME_SAMPLES * 2 * 2);
                if (Build.VERSION.SDK_INT >= 23) {
                    fmt.setInteger(MediaFormat.KEY_CHANNEL_MASK, AudioFormat.CHANNEL_IN_MONO);
                }
                codec = MediaCodec.createEncoderByType("audio/mp4a-latm");
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
            }

            short[] pcm = new short[pktSamples];
            long startUs = System.nanoTime() / 1000L;
            long samplesDone = 0;
            boolean recording = false;

            while (running) {
                boolean wantRec = !muted;
                if (wantRec && !recording) {
                    try { record.startRecording(); recording = true; } catch (Exception ignored) { }
                } else if (!wantRec && recording) {
                    try { record.stop(); } catch (Exception ignored) { }
                    recording = false;
                }

                int read = 0;
                if (recording) {
                    read = record.read(pcm, 0, pktSamples);
                    if (read < 0) read = 0;
                }
                int g = gainPct;
                if (!recording || g == 0) {
                    for (int i = 0; i < pktSamples; i++) pcm[i] = 0;
                } else if (g != 100) {
                    for (int i = 0; i < pktSamples; i++) {
                        int v = (pcm[i] * g) / 100;
                        pcm[i] = (short) (v > 32767 ? 32767 : (v < -32768 ? -32768 : v));
                    }
                }
                if (read < pktSamples) for (int i = read; i < pktSamples; i++) pcm[i] = 0;

                long ptsUs = startUs + samplesDone * 1000000L / sr;
                samplesDone += pktSamples;

                if (pcma) {
                    byte[] law = new byte[pktSamples];
                    for (int i = 0; i < pktSamples; i++) law[i] = alaw(pcm[i]);
                    Sink s = sink;
                    if (s != null && running) s.onAudio(law, ptsUs);
                } else {
                    int inIdx = codec.dequeueInputBuffer(20000);
                    if (inIdx >= 0) {
                        ByteBuffer in = codec.getInputBuffer(inIdx);
                        if (in != null) {
                            in.clear();
                            in.asShortBuffer().put(pcm);
                            codec.queueInputBuffer(inIdx, 0, pktSamples * 2, ptsUs, 0);
                        }
                    }
                    while (true) {
                        int outIdx = codec.dequeueOutputBuffer(info, 0);
                        if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                        if (outIdx < 0) continue;
                        ByteBuffer ob = codec.getOutputBuffer(outIdx);
                        if (ob != null && info.size > 0
                                && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            byte[] aac = new byte[info.size];
                            ob.position(info.offset);
                            ob.get(aac, 0, info.size);
                            Sink s = sink;
                            if (s != null && running) s.onAudio(aac, info.presentationTimeUs);
                        }
                        codec.releaseOutputBuffer(outIdx, false);
                    }
                }
            }
        } catch (Throwable e) {
            Log.e(TAG, "音频采集异常", e);
        } finally {
            running = false;
            try {
                if (record != null) {
                    if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) record.stop();
                    record.release();
                }
            } catch (Throwable ignored) { }
            record = null;
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Throwable ignored) { }
            codec = null;
            Log.i(TAG, "音频采集已停止");
        }
    }

    /** 16bit 线性 PCM → G.711 A-law（标准实现） */
    private static final int[] SEG_END = {0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF, 0x1FFF, 0x3FFF, 0x7FFF};

    private static byte alaw(int pcm) {
        int mask;
        if (pcm >= 0) {
            mask = 0xD5;
        } else {
            mask = 0x55;
            pcm = -pcm - 1;
        }
        if (pcm > 32767) pcm = 32767;
        int seg = 0;
        for (int i = 0; i < 8; i++) {
            if (pcm <= SEG_END[i]) { seg = i; break; }
            seg = i;
        }
        int aval;
        if (seg >= 8) {
            aval = 0x7F;
        } else {
            aval = seg << 4;
            if (seg < 2) aval |= (pcm >> 4) & 0x0F;
            else aval |= (pcm >> (seg + 3)) & 0x0F;
        }
        return (byte) (aval ^ mask);
    }

    /** AAC-LC / 44100 / 单声道 的 AudioSpecificConfig（SDP fmtp config 字段） */
    public static String configHex() { return "1210"; }
}
