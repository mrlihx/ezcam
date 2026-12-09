/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/** 本机局域网 IPv4 选取：优先 wlan/eth，跳过回环与虚拟网卡。 */
public class Net {
    private Net() {}

    public static String localIp() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            List<String> cand = new ArrayList<String>();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address)) continue;
                    String s = a.getHostAddress();
                    if (s == null || s.startsWith("127.") || s.startsWith("169.254.")) continue;
                    if (ni.getName().startsWith("wlan") || ni.getName().startsWith("eth")) return s;
                    cand.add(s);
                }
            }
            if (!cand.isEmpty()) return cand.get(0);
        } catch (Throwable ignored) { }
        return "127.0.0.1";
    }
}
