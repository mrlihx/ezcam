/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import java.io.ByteArrayOutputStream;

/** 极简 fMP4 封装：单视频轨，供浏览器 MediaSource 近实时播放 */
public final class Mp4Muxer {

    private static final int TS = 90000;

    private Mp4Muxer() { }

    private static void u8(ByteArrayOutputStream o, int v) { o.write(v & 0xFF); }

    private static void u16(ByteArrayOutputStream o, int v) {
        o.write((v >>> 8) & 0xFF);
        o.write(v & 0xFF);
    }

    private static void u32(ByteArrayOutputStream o, long v) {
        o.write((int) ((v >>> 24) & 0xFF));
        o.write((int) ((v >>> 16) & 0xFF));
        o.write((int) ((v >>> 8) & 0xFF));
        o.write((int) (v & 0xFF));
    }

    private static void u64(ByteArrayOutputStream o, long v) {
        u32(o, (v >>> 32) & 0xFFFFFFFFL);
        u32(o, v & 0xFFFFFFFFL);
    }

    private static void fourcc(ByteArrayOutputStream o, String s) {
        for (int i = 0; i < 4; i++) o.write(i < s.length() ? s.charAt(i) : ' ');
    }

    private static void box(ByteArrayOutputStream out, String type, byte[] payload) {
        u32(out, 8L + payload.length);
        fourcc(out, type);
        out.write(payload, 0, payload.length);
    }

    private static void matrix(ByteArrayOutputStream o) {
        u32(o, 0x00010000L); u32(o, 0); u32(o, 0);
        u32(o, 0); u32(o, 0x00010000L); u32(o, 0);
        u32(o, 0); u32(o, 0); u32(o, 0x40000000L);
    }

    /** 初始化段：ftyp + moov（含 avcC） */
    public static byte[] init(int w, int h, byte[] sps, byte[] pps) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream p;

        p = new ByteArrayOutputStream();
        fourcc(p, "isom"); u32(p, 512);
        fourcc(p, "isom"); fourcc(p, "iso6"); fourcc(p, "mp41");
        box(out, "ftyp", p.toByteArray());

        ByteArrayOutputStream moov = new ByteArrayOutputStream();

        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, 0); u32(p, 0);
        u32(p, 1000); u32(p, 0);
        u32(p, 0x00010000L); u16(p, 0x0100); u16(p, 0);
        u32(p, 0); u32(p, 0);
        matrix(p);
        for (int i = 0; i < 6; i++) u32(p, 0);
        u32(p, 2);
        box(moov, "mvhd", p.toByteArray());

        ByteArrayOutputStream trak = new ByteArrayOutputStream();
        p = new ByteArrayOutputStream();
        u32(p, 3); u32(p, 0); u32(p, 0);
        u32(p, 1); u32(p, 0); u32(p, 0);
        u32(p, 0); u32(p, 0);
        u16(p, 0); u16(p, 0); u16(p, 0); u16(p, 0);
        matrix(p);
        u32(p, ((long) w) << 16); u32(p, ((long) h) << 16);
        box(trak, "tkhd", p.toByteArray());

        ByteArrayOutputStream mdia = new ByteArrayOutputStream();
        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, 0); u32(p, 0);
        u32(p, TS); u32(p, 0);
        u16(p, 0x55C4); u16(p, 0);
        box(mdia, "mdhd", p.toByteArray());

        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, 0); fourcc(p, "vide");
        for (int i = 0; i < 3; i++) u32(p, 0);
        for (byte c : "VideoHandler\u0000".getBytes()) p.write(c);
        box(mdia, "hdlr", p.toByteArray());

        ByteArrayOutputStream minf = new ByteArrayOutputStream();
        p = new ByteArrayOutputStream();
        u32(p, 1); u16(p, 0); u16(p, 0); u16(p, 0); u16(p, 0);
        box(minf, "vmhd", p.toByteArray());

        ByteArrayOutputStream dinf = new ByteArrayOutputStream();
        ByteArrayOutputStream dref = new ByteArrayOutputStream();
        u32(dref, 0); u32(dref, 1);
        p = new ByteArrayOutputStream();
        u32(p, 1);
        box(dref, "url ", p.toByteArray());
        box(dinf, "dref", dref.toByteArray());
        box(minf, "dinf", dinf.toByteArray());

        ByteArrayOutputStream stbl = new ByteArrayOutputStream();
        ByteArrayOutputStream avc1 = new ByteArrayOutputStream();
        for (int i = 0; i < 6; i++) u8(avc1, 0);
        u16(avc1, 1);
        u16(avc1, 0); u16(avc1, 0);
        for (int i = 0; i < 3; i++) u32(avc1, 0);
        u16(avc1, w); u16(avc1, h);
        u32(avc1, 0x00480000L); u32(avc1, 0x00480000L);
        u32(avc1, 0);
        u16(avc1, 1);
        for (int i = 0; i < 32; i++) u8(avc1, 0);
        u16(avc1, 0x0018);
        u16(avc1, 0xFFFF);

        ByteArrayOutputStream avcc = new ByteArrayOutputStream();
        u8(avcc, 1);
        u8(avcc, sps[1] & 0xFF);
        u8(avcc, sps[2] & 0xFF);
        u8(avcc, sps[3] & 0xFF);
        u8(avcc, 0xFF);
        u8(avcc, 0xE1);
        u16(avcc, sps.length);
        avcc.write(sps, 0, sps.length);
        u8(avcc, 1);
        u16(avcc, pps.length);
        avcc.write(pps, 0, pps.length);
        box(avc1, "avcC", avcc.toByteArray());

        ByteArrayOutputStream avc1Box = new ByteArrayOutputStream();
        box(avc1Box, "avc1", avc1.toByteArray());

        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, 1);
        byte[] entry = avc1Box.toByteArray();
        p.write(entry, 0, entry.length);
        box(stbl, "stsd", p.toByteArray());

        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, 0);
        box(stbl, "stts", p.toByteArray());
        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, 0);
        box(stbl, "stsc", p.toByteArray());
        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, 0); u32(p, 0);
        box(stbl, "stsz", p.toByteArray());
        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, 0);
        box(stbl, "stco", p.toByteArray());

        box(minf, "stbl", stbl.toByteArray());
        box(mdia, "minf", minf.toByteArray());
        box(trak, "mdia", mdia.toByteArray());
        box(moov, "trak", trak.toByteArray());

        ByteArrayOutputStream mvex = new ByteArrayOutputStream();
        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, 1); u32(p, 1);
        u32(p, 0); u32(p, 0); u32(p, 0x01010000L);
        box(mvex, "trex", p.toByteArray());
        box(moov, "mvex", mvex.toByteArray());
        box(out, "moov", moov.toByteArray());
        return out.toByteArray();
    }

    /** 一个媒体片段：moof + mdat，samples 为 AVCC（4 字节长度前缀）数据 */
    public static byte[] fragment(long baseDts, int seq, byte[][] samples,
                                  boolean[] keys, int durTicks) {
        int n = samples.length;
        int moofSize = 104 + 4 * n;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream moof = new ByteArrayOutputStream();
        ByteArrayOutputStream p;

        p = new ByteArrayOutputStream();
        u32(p, 0); u32(p, seq);
        box(moof, "mfhd", p.toByteArray());

        ByteArrayOutputStream traf = new ByteArrayOutputStream();
        p = new ByteArrayOutputStream();
        u32(p, 0x020038); u32(p, 1); u32(p, durTicks); u32(p, 0); u32(p, 0x01010000L);
        box(traf, "tfhd", p.toByteArray());

        p = new ByteArrayOutputStream();
        u32(p, 0x01000000);
        u64(p, baseDts);
        box(traf, "tfdt", p.toByteArray());

        p = new ByteArrayOutputStream();
        u32(p, 0x000205); u32(p, n); u32(p, moofSize + 8);
        u32(p, keys.length > 0 && keys[0] ? 0x02000000L : 0x01010000L);
        int total = 0;
        for (int i = 0; i < n; i++) {
            u32(p, samples[i].length);
            total += samples[i].length;
        }
        box(traf, "trun", p.toByteArray());
        box(moof, "traf", traf.toByteArray());
        box(out, "moof", moof.toByteArray());

        u32(out, 8L + total);
        fourcc(out, "mdat");
        for (int i = 0; i < n; i++) out.write(samples[i], 0, samples[i].length);
        return out.toByteArray();
    }

    /** Annex-B 转 AVCC（长度前缀），MP4 sample 必须是 AVCC */
    public static byte[] toAvcc(byte[] src) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(src.length + 16);
        int i = 0;
        while (i + 3 < src.length) {
            int sc = -1;
            if (src[i] == 0 && src[i + 1] == 0 && src[i + 2] == 1) sc = 3;
            else if (i + 4 < src.length && src[i] == 0 && src[i + 1] == 0 && src[i + 2] == 0 && src[i + 3] == 1) sc = 4;
            if (sc < 0) { i++; continue; }
            int from = i + sc;
            int j = from;
            int next = src.length;
            while (j + 3 < src.length) {
                if (src[j] == 0 && src[j + 1] == 0 && src[j + 2] == 1) { next = j; break; }
                if (j + 4 < src.length && src[j] == 0 && src[j + 1] == 0 && src[j + 2] == 0 && src[j + 3] == 1) { next = j; break; }
                j++;
            }
            int len = next - from;
            if (len > 0) { u32(o, len); o.write(src, from, len); }
            i = next;
        }
        return o.toByteArray();
    }
}
