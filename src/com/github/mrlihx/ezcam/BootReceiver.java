/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 开机自启：插电当常驻摄像头用，掉电重启后自动恢复推流 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        Intent i = new Intent(context, StreamService.class);
        i.putExtra("port", context.getSharedPreferences("cfg", Context.MODE_PRIVATE).getInt("port", 8554));
        i.putExtra("width", context.getSharedPreferences("cfg", Context.MODE_PRIVATE).getInt("w", 1280));
        i.putExtra("height", context.getSharedPreferences("cfg", Context.MODE_PRIVATE).getInt("h", 720));
        i.putExtra("fps", 30);
        i.putExtra("bitrate", 2500000);
        i.putExtra("pushUrl", context.getSharedPreferences("cfg", Context.MODE_PRIVATE)
                .getString("push", ""));
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i);
        else context.startService(i);
    }
}