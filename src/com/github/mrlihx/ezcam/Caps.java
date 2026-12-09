/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

/** 相机档位白名单：手机 App 与控制台共用，避免两端列表不一致。 */
public class Caps {
    private Caps() {}

    public static final int[][] SIZE_CANDIDATES = {
            {640, 480}, {960, 540}, {1280, 720}, {1280, 960}, {1600, 900}, {1920, 1080}
    };

    public static final int[] FPS_CANDIDATES = {30, 60, 90, 120};
}
