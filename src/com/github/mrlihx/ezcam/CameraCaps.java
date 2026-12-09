/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaRecorder;
import android.util.Range;
import android.util.Size;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/** 相机能力扫描：手机 App 与 Web 控制台共用同一份实现。 */
public class CameraCaps {
    private CameraCaps() {}

    public static class Info {
        public String cameraId = "";
        public int maxFps = 30;
        public final List<int[]> sizes = new ArrayList<int[]>();
        public final List<Integer> fps = new ArrayList<Integer>();
    }

    public static Info scan(Context ctx, boolean wantFront) {
        Info info = new Info();
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            int want = wantFront ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            String hit = null, any = null;
            for (String id : cm.getCameraIdList()) {
                if (any == null) any = id;
                Integer f = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == want) { hit = id; break; }
            }
            String camId = hit != null ? hit : any;
            if (camId == null) return info;
            info.cameraId = camId;

            CameraCharacteristics ch = cm.getCameraCharacteristics(camId);
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] arr = null;
            if (map != null) {
                arr = map.getOutputSizes(android.media.MediaCodec.class);
                if (arr == null || arr.length == 0) arr = map.getOutputSizes(MediaRecorder.class);
            }
            TreeSet<String> supported = new TreeSet<String>();
            if (arr != null) for (Size sz : arr) supported.add(sz.getWidth() + "x" + sz.getHeight());
            for (int[] c : Caps.SIZE_CANDIDATES) {
                if (supported.contains(c[0] + "x" + c[1])) info.sizes.add(new int[]{c[0], c[1]});
            }
            if (info.sizes.isEmpty()) info.sizes.add(new int[]{1280, 720});
            Collections.sort(info.sizes, new Comparator<int[]>() {
                @Override public int compare(int[] a, int[] b) { return b[0] * b[1] - a[0] * a[1]; }
            });

            Range<Integer>[] ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges != null) {
                for (Range<Integer> r : ranges) if (r.getUpper() > info.maxFps) info.maxFps = r.getUpper();
            }
            for (int f : Caps.FPS_CANDIDATES) if (f <= info.maxFps) info.fps.add(f);
            if (info.fps.isEmpty()) info.fps.add(30);
        } catch (Exception ignored) { }
        if (info.sizes.isEmpty()) info.sizes.add(new int[]{1280, 720});
        if (info.fps.isEmpty()) info.fps.add(30);
        return info;
    }
}
