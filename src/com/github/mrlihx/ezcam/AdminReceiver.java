/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 只用来执行 lockNow()：网页点「熄屏」时立即锁屏 */
public class AdminReceiver extends DeviceAdminReceiver {
    @Override public void onEnabled(Context c, Intent i) { Log.i("EzCam", "设备管理员已启用"); }
    @Override public void onDisabled(Context c, Intent i) { Log.i("EzCam", "设备管理员已停用"); }
}
