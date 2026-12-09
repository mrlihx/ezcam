/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/** 启动时按本机当前 IP 现签自签证书，保存到应用私有目录复用 */
public final class CertGen {

    static final String PASS = "ezcam123456";
    private static final String CRT = "ezcam.crt";
    private static final String KEY = "ezcam.key";
    private static final String PREF_IP = "certIp";

    private CertGen() { }

    public static SSLContext build(Context ctx) throws Exception {
        File dir = ctx.getFilesDir();
        File crt = new File(dir, CRT);
        File key = new File(dir, KEY);
        String ip = Net.localIp();
        String saved = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).getString(PREF_IP, "");
        if (!crt.exists() || !key.exists() || !ip.equals(saved)) {
            generate(crt, key, ip);
            ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().putString(PREF_IP, ip).commit();
            Log.i("EzCam", "已为 " + ip + " 生成自签证书");
        }
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(readAll(crt)));
        PrivateKey pk = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(readAll(key)));
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("ezcam", pk, PASS.toCharArray(), new Certificate[]{cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, PASS.toCharArray());
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), null, null);
        return ssl;
    }

    /** 生成 RSA 密钥对并自签 X.509 v3（SAN 含当前 IP、127.0.0.1、localhost） */
    public static void generate(File crtFile, File keyFile, String ip) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048, new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();
        PrivateKey priv = kp.getPrivate();
        PublicKey pub = kp.getPublic();

        byte[] serial = new byte[8];
        new SecureRandom().nextBytes(serial);
        serial[0] = (byte) (serial[0] & 0x7F);
        if (serial[0] == 0) serial[0] = 1;
        BigInteger serialNo = new BigInteger(1, serial);

        byte[] oidSha256 = oid(0x06, new byte[]{0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B});
        byte[] algId = seq(oidSha256, tlv(0x05, new byte[0]));

        byte[] name = seq(
                set(seq(oid(0x06, new byte[]{0x55, 0x04, 0x0A}), utf8("EzCam"))),
                set(seq(oid(0x06, new byte[]{0x55, 0x04, 0x03}), utf8("EzCam"))));

        long now = System.currentTimeMillis();
        byte[] validity = seq(utc(new Date(now - 86400000L)), utc(new Date(now + 3650L * 86400000L)));

        byte[] spki = pub.getEncoded();

        byte[] ipBytes = parseIp(ip);
        byte[] san = seq(
                ctxImp(7, ipBytes),
                ctxImp(7, new byte[]{127, 0, 0, 1}),
                ctxImp(2, "localhost".getBytes("US-ASCII")));
        byte[] extSan = seq(oid(0x06, new byte[]{0x55, 0x1D, 0x11}), octet(san));
        byte[] extBc = seq(oid(0x06, new byte[]{0x55, 0x1D, 0x13}), bool(true),
                octet(seq(bool(true))));
        byte[] kuValue = new byte[]{0x05, (byte) 0xA0};
        byte[] extKu = seq(oid(0x06, new byte[]{0x55, 0x1D, 0x0F}), bool(true),
                octet(tlv(0x03, kuValue)));
        byte[] extEku = seq(oid(0x06, new byte[]{0x55, 0x1D, 0x25}),
                octet(seq(oid(0x06, new byte[]{0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01}))));
        byte[] exts = tlv(0xA3, seq(extSan, extBc, extKu, extEku));

        byte[] tbs = seq(
                tlv(0xA0, integer(BigInteger.valueOf(2))),
                integer(serialNo),
                algId,
                name,
                validity,
                name,
                spki,
                exts);

        Signature sg = Signature.getInstance("SHA256withRSA");
        sg.initSign(priv);
        sg.update(tbs);
        byte[] sig = sg.sign();
        byte[] cert = seq(tbs, algId, tlv(0x03, cat(new byte[]{0x00}, sig)));

        write(crtFile, cert);
        write(keyFile, priv.getEncoded());
    }

    // ---------- DER 编码 ----------

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    private static byte[] tlv(int tag, byte[] val) {
        byte[] len = derLen(val.length);
        byte[] out = new byte[1 + len.length + val.length];
        out[0] = (byte) tag;
        System.arraycopy(len, 0, out, 1, len.length);
        System.arraycopy(val, 0, out, 1 + len.length, val.length);
        return out;
    }

    private static byte[] derLen(int n) {
        if (n < 0x80) return new byte[]{(byte) n};
        int bytes = 0;
        int t = n;
        while (t > 0) { bytes++; t >>= 8; }
        byte[] out = new byte[1 + bytes];
        out[0] = (byte) (0x80 | bytes);
        for (int i = 0; i < bytes; i++) out[1 + i] = (byte) ((n >> (8 * (bytes - 1 - i))) & 0xFF);
        return out;
    }

    private static byte[] seq(byte[]... parts) { return tlv(0x30, cat(parts)); }

    private static byte[] set(byte[]... parts) { return tlv(0x31, cat(parts)); }

    private static byte[] integer(BigInteger v) { return tlv(0x02, v.toByteArray()); }

    private static byte[] oid(int tag, byte[] raw) { return tlv(tag, raw); }

    private static byte[] utf8(String s) { return tlv(0x0C, s.getBytes(java.nio.charset.Charset.forName("UTF-8"))); }

    private static byte[] bool(boolean b) { return tlv(0x01, new byte[]{(byte) (b ? 0xFF : 0x00)}); }

    private static byte[] octet(byte[] d) { return tlv(0x04, d); }

    private static byte[] ctxImp(int n, byte[] v) { return tlv(0x80 | n, v); }

    private static byte[] utc(Date d) {
        SimpleDateFormat f = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(0x17, f.format(d).getBytes(java.nio.charset.Charset.forName("US-ASCII")));
    }

    private static byte[] parseIp(String ip) {
        String[] p = ip.split("\\.");
        byte[] b = new byte[]{127, 0, 0, 1};
        if (p.length == 4) {
            try {
                for (int i = 0; i < 4; i++) b[i] = (byte) Integer.parseInt(p[i]);
            } catch (NumberFormatException ignored) { }
        }
        return b;
    }

    private static byte[] readAll(File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            return o.toByteArray();
        } finally { in.close(); }
    }

    private static void write(File f, byte[] data) throws Exception {
        FileOutputStream o = new FileOutputStream(f);
        try { o.write(data); o.flush(); } finally { o.close(); }
    }
}
