/*
 * Ez Cam - Android RTSP camera
 * Copyright (C) 2026 Ez Cam contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.github.mrlihx.ezcam;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.provider.Settings;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class MainActivity extends Activity {

    private EditText etPort, etPush;
    private Spinner spRes, spFps, spRot, spMir;
    private Button btnMic, btnCam;
    private android.widget.SeekBar sbGain;
    private TextView tvGain;
    private TextView tvUrl, tvState, tvCap, tvWeb;
    private Button btnToggle, btnScreen, btnAf;
    private final Handler ui = new Handler();

    private WebServer webServer;
    private static final int WEB_PORT = 8080;
    private final List<int[]> sizes = new ArrayList<>();   // {w,h}
    private final List<Integer> fpsList = new ArrayList<>();
    private int maxFps = 30;

    private static final int C_BG = 0xFF0B0F14, C_CARD = 0xFF151B23, C_INPUT = 0xFF1A2129;
    private static final int C_LINE = 0xFF232C36, C_TEXT = 0xFFE6EDF3, C_DIM = 0xFF8B98A5;
    private static final int C_GREEN = 0xFF238636, C_RED = 0xFFB62324, C_ACCENT = 0xFF58A6FF;

    private View dotView;
    private TextView tvSub;

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable roundStroke(int color, int strokeColor, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        g.setStroke(dp(1), strokeColor);
        return g;
    }

    private TextView text(String s, int color, float size) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(size);
        return t;
    }

    private TextView sectionText(String s) {
        TextView t = text(s, C_DIM, 12);
        t.setPadding(0, dp(12), 0, dp(6));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(roundStroke(C_CARD, C_LINE, 14));
        c.setPadding(dp(16), dp(14), dp(16), dp(16));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(10);
        c.setLayoutParams(p);
        return c;
    }

    /** 自绘 Spinner 外框：圆角描边 + 右侧箭头，避免被系统主题背景覆盖 */
    private View spinnerBox(Spinner sp) {
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setBackground(roundStroke(C_INPUT, C_LINE, 10));
        sp.setBackground(null);
        sp.setPadding(dp(12), dp(8), dp(28), dp(8));
        box.addView(sp, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER_VERTICAL));
        TextView arrow = text("\u25BE", C_DIM, 13);
        android.widget.FrameLayout.LayoutParams alp = new android.widget.FrameLayout.LayoutParams(
                dp(20), ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.gravity = android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL;
        alp.rightMargin = dp(8);
        box.addView(arrow, alp);
        return box;
    }

    private Button pill(String label, int color) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setStateListAnimator(null);
        b.setBackground(round(color, 12));
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        return b;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        super.onCreate(savedInstanceState);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(0xFF0B0F14);
            getWindow().setNavigationBarColor(0xFF0B0F14);
        }
        int pad = dp(16);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(C_BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, dp(20), pad, dp(24));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 顶栏：状态点 + 标题
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);

        dotView = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFF30363D);
        dotView.setBackground(dotBg);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dlp.rightMargin = dp(10);
        head.addView(dotView, dlp);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = text("Ez Cam", C_TEXT, 22);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        titles.addView(title);
        tvSub = text("RTSP / 网页控制台推流端", C_DIM, 12);
        titles.addView(tvSub);
        head.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 状态卡
        LinearLayout statusCard = card();
        tvUrl = text("未启动", C_GREEN, 15);
        tvUrl.setTypeface(android.graphics.Typeface.MONOSPACE);
        statusCard.addView(tvUrl);
        tvState = text("空闲", C_DIM, 13);
        tvState.setPadding(0, dp(6), 0, 0);
        statusCard.addView(tvState);
        tvWeb = text("Web 控制台启动中…", C_ACCENT, 13);
        tvWeb.setPadding(0, dp(6), 0, 0);
        statusCard.addView(tvWeb);
        tvCap = text("相机能力未读取", 0xFF6B7885, 12);
        tvCap.setPadding(0, dp(6), 0, 0);
        statusCard.addView(tvCap);
        root.addView(statusCard);

        // 参数卡
        LinearLayout cfgCard = card();
        cfgCard.addView(sectionText("输出参数"));

        LinearLayout rowRes = new LinearLayout(this);
        rowRes.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout colRes = new LinearLayout(this);
        colRes.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colRes.setLayoutParams(colLp);
        colRes.addView(label("分辨率"));
        spRes = new Spinner(this);
        colRes.addView(spinnerBox(spRes), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rowRes.addView(colRes);

        LinearLayout colFps = new LinearLayout(this);
        colFps.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp2.leftMargin = dp(12);
        colFps.setLayoutParams(colLp2);
        colFps.addView(label("帧率"));
        spFps = new Spinner(this);
        colFps.addView(spinnerBox(spFps), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rowRes.addView(colFps);
        cfgCard.addView(rowRes);

        LinearLayout rowOrient = new LinearLayout(this);
        rowOrient.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout colRot = new LinearLayout(this);
        colRot.setOrientation(LinearLayout.VERTICAL);
        colRot.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        colRot.addView(label("画面旋转"));
        spRot = new Spinner(this);
        spRot.setAdapter(new DarkAdapter(Arrays.asList(
                new String[]{"0°  正常", "90°  顺时针", "180°  倒置", "270°  逆时针"})));
        colRot.addView(spinnerBox(spRot), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rowOrient.addView(colRot);

        LinearLayout colMir = new LinearLayout(this);
        colMir.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mirLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mirLp.leftMargin = dp(12);
        colMir.setLayoutParams(mirLp);
        colMir.addView(label("水平镜像"));
        spMir = new Spinner(this);
        spMir.setAdapter(new DarkAdapter(Arrays.asList(new String[]{"关闭", "开启"})));
        colMir.addView(spinnerBox(spMir), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rowOrient.addView(colMir);
        cfgCard.addView(rowOrient);

        LinearLayout gainHead = new LinearLayout(this);
        gainHead.setOrientation(LinearLayout.HORIZONTAL);
        gainHead.setGravity(android.view.Gravity.CENTER_VERTICAL);
        gainHead.setPadding(0, dp(12), 0, 0);
        TextView gl = text("麦克风音量", C_DIM, 12);
        gainHead.addView(gl, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tvGain = text("100%", 0xFF7CC4FF, 12);
        gainHead.addView(tvGain);
        cfgCard.addView(gainHead);

        sbGain = new android.widget.SeekBar(this);
        sbGain.setMax(200);
        sbGain.setProgress(100);
        sbGain.setPadding(0, dp(8), 0, dp(4));
        if (Build.VERSION.SDK_INT >= 21) {
            sbGain.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFF2F81F7));
            sbGain.setThumbTintList(android.content.res.ColorStateList.valueOf(0xFF58A6FF));
        }
        sbGain.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar sb, int p, boolean fromUser) {
                tvGain.setText(p + "%");
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar sb) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar sb) {
                int p = sb.getProgress();
                getSharedPreferences("cfg", MODE_PRIVATE).edit().putInt("micGain", p).apply();
                boolean hot = StreamService.setGainLive(p);
                toast(hot ? "麦克风音量 " + p + "%（已生效）" : "音量已保存，下次推流生效");
            }
        });
        cfgCard.addView(sbGain);


        cfgCard.addView(label("本机端口"));
        etPort = numField("8554", "8554");
        etPort.setBackground(roundStroke(C_INPUT, C_LINE, 10));
        cfgCard.addView(etPort, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        cfgCard.addView(label("推送地址"));
        etPush = new EditText(this);
        etPush.setHint("rtsp://192.168.1.100:8554/live");
        etPush.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        etPush.setTextColor(C_TEXT);
        etPush.setTextSize(14);
        etPush.setHintTextColor(0xFF6B7885);
        etPush.setSingleLine(true);
        etPush.setBackground(roundStroke(C_INPUT, C_LINE, 10));
        etPush.setPadding(dp(12), dp(6), dp(12), dp(6));
        cfgCard.addView(etPush, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button btnSave = pill("保存参数", 0xFF2F81F7);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        saveLp.topMargin = dp(16);
        cfgCard.addView(btnSave, saveLp);
        btnSave.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { saveFromUi(); }
        });
        cfgCard.addView(text("分辨率 / 帧率 / 端口 / 推送地址改动会重启推流，其余即时生效", C_DIM, 11));
        // 参数卡放到控制卡之后（常用操作优先）

        // 控制卡
        LinearLayout ctrlCard = card();
        ctrlCard.addView(sectionText("控制"));

        btnToggle = pill("开始推流", C_GREEN);
        ctrlCard.addView(btnToggle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        btnToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggle(); }
        });

        LinearLayout rowBtns = new LinearLayout(this);
        rowBtns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        blp2.topMargin = dp(12);

        btnScreen = pill("熄屏", 0xFF1C2530);
        btnScreen.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleScreen(); }
        });
        rowBtns.addView(btnScreen, blp2);

        btnAf = pill(afLabel(), 0xFF1C2530);
        btnAf.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleAutoFocus(); }
        });
        LinearLayout.LayoutParams blp3 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        blp3.topMargin = dp(12);
        blp3.leftMargin = dp(12);
        rowBtns.addView(btnAf, blp3);
        ctrlCard.addView(rowBtns);

        btnMic = pill(micLabel(), 0xFF1C2530);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        mlp.topMargin = dp(12);
        btnMic.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleMic(); }
        });
        ctrlCard.addView(btnMic, mlp);

        btnCam = pill(camLabel(), 0xFF1C2530);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        clp.topMargin = dp(12);
        btnCam.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleCamera(); }
        });
        ctrlCard.addView(btnCam, clp);

        root.addView(ctrlCard);
        root.addView(cfgCard);

        root.setFocusableInTouchMode(true);
        root.setFocusable(true);
        setContentView(scroll);
        root.requestFocus();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        handleWake(getIntent());
        // 打开 App 即启动内置 Web 控制台（伴随进程存活）
        webServer = WebServer.start(this, WEB_PORT);
        loadPrefs();
        queryCameraCapabilities();
        restoreSelection();
        refresh();
        ui.postDelayed(ticker, 1000);
    }

    /** 下拉框黑底黑字修复：统一白色文字 + 深色弹层背景 */
    private class DarkAdapter extends ArrayAdapter<String> {
        DarkAdapter(List<String> items) {
            super(MainActivity.this, android.R.layout.simple_spinner_item, items);
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        }
        private TextView style(TextView t) {
            t.setTextColor(C_TEXT);
            t.setTextSize(14);
            return t;
        }
        @Override public View getView(int position, View convertView, ViewGroup parent) {
            TextView t = (TextView) super.getView(position, convertView, parent);
            style(t);
            t.setBackground(null);
            t.setPadding(dp(2), 0, 0, 0);
            return t;
        }
        @Override public View getDropDownView(int position, View convertView, ViewGroup parent) {
            TextView t = new TextView(MainActivity.this);
            t.setText(getItem(position) == null ? "" : getItem(position));
            t.setTextColor(C_TEXT);
            t.setTextSize(14);
            t.setBackgroundColor(C_INPUT);
            t.setPadding(dp(16), dp(13), dp(16), dp(13));
            return t;
        }
    }

    private LinearLayout.LayoutParams lp(int margin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = margin;
        return p;
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(C_DIM);
        t.setTextSize(12);
        t.setPadding(0, dp(12), 0, dp(6));
        return t;
    }

    private EditText numField(String hint, String def) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(def);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setTextColor(C_TEXT);
        e.setTextSize(14);
        e.setHintTextColor(0xFF6B7885);
        e.setSingleLine(true);
        e.setPadding(dp(12), dp(6), dp(12), dp(6));
        return e;
    }

    /** 读取当前摄像头支持的分辨率与最高帧率，填充下拉框 */
    private void queryCameraCapabilities() {
        boolean front = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("front", false);
        CameraCaps.Info ci = CameraCaps.scan(this, front);
        sizes.clear();
        sizes.addAll(ci.sizes);
        fpsList.clear();
        fpsList.addAll(ci.fps);
        maxFps = ci.maxFps;

        List<String> resList = new ArrayList<>();
        for (int[] s : sizes) resList.add(s[0] + "x" + s[1]);
        spRes.setAdapter(new DarkAdapter(resList));
        spRes.setPopupBackgroundDrawable(roundStroke(0xFF0B1017, 0xFF2A3644, 12));

        List<String> fpsLabels = new ArrayList<>();
        for (Integer f : fpsList) fpsLabels.add(f + " fps");
        spFps.setAdapter(new DarkAdapter(fpsLabels));
        spFps.setPopupBackgroundDrawable(roundStroke(0xFF0B1017, 0xFF2A3644, 12));

        tvCap.setText("相机 " + ci.cameraId + " · " + sizes.size() + " 种分辨率 · 最高 " + maxFps + " fps");
        if (webServer != null && webServer.isRunning()) {
            String ip = WebServer.localIp();
            tvWeb.setText("控制台 http://" + ip + ":8080/\n加密访问 https://" + ip + ":8443/");
        } else {
            tvWeb.setText("Web 控制台启动失败（端口被占用）");
        }
    }

    private void restoreSelection() {
        SharedPreferences sp = getSharedPreferences("cfg", Context.MODE_PRIVATE);
        int w = sp.getInt("w", 1280), h = sp.getInt("h", 720), fps = sp.getInt("fps", 30);
        int resIndex = -1, hdIndex = -1;
        for (int i = 0; i < sizes.size(); i++) {
            int[] s = sizes.get(i);
            if (s[0] == w && s[1] == h) { resIndex = i; break; }
            if (s[0] == 1280 && s[1] == 720 && hdIndex < 0) hdIndex = i;
        }
        if (resIndex < 0) resIndex = hdIndex >= 0 ? hdIndex : 0;
        if (resIndex >= 0) spRes.setSelection(resIndex);

        int fpsIndex = -1;
        for (int i = 0; i < fpsList.size(); i++) {
            if (fpsList.get(i) == fps) { fpsIndex = i; break; }
        }
        if (fpsIndex < 0) fpsIndex = fpsList.size() - 1;   // 默认用最高帧率
        if (fpsIndex >= 0) spFps.setSelection(fpsIndex);

        int rot = sp.getInt("rot", 0) % 360;
        spRot.setSelection(rot / 90);
        spMir.setSelection(sp.getBoolean("mirror", false) ? 1 : 0);
        int g = sp.getInt("micGain", 100);
        if (sbGain != null) { sbGain.setProgress(g); if (tvGain != null) tvGain.setText(g + "%"); }
    }

    private int selW() { int i = spRes.getSelectedItemPosition(); return i < 0 ? 1280 : sizes.get(i)[0]; }
    private int selH() { int i = spRes.getSelectedItemPosition(); return i < 0 ? 720 : sizes.get(i)[1]; }
    private int selFps() { int i = spFps.getSelectedItemPosition(); return i < 0 ? 30 : fpsList.get(i); }
    private int selRot() { int i = spRot.getSelectedItemPosition(); return i < 0 ? 0 : i * 90 % 360; }
    private boolean selMirror() { return spMir.getSelectedItemPosition() == 1; }

    private void loadPrefs() {
        SharedPreferences sp = getSharedPreferences("cfg", Context.MODE_PRIVATE);
        etPort.setText(String.valueOf(sp.getInt("port", 8554)));
        etPush.setText(sp.getString("push", ""));
    }

    private void savePrefs() {
        SharedPreferences.Editor e = getSharedPreferences("cfg", Context.MODE_PRIVATE).edit();
        e.putInt("port", parseInt(etPort.getText().toString(), 8554));
        e.putInt("w", selW());
        e.putInt("h", selH());
        e.putInt("fps", selFps());
        e.putString("push", etPush.getText().toString().trim());
        e.putInt("rot", selRot());
        e.putBoolean("mirror", selMirror());
        e.putInt("micGain", sbGain == null ? 100 : sbGain.getProgress());
        e.apply();
    }

    private int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private void toggle() {
        if (StreamService.running) {
            stopService(new Intent(this, StreamService.class));
            ui.postDelayed(new Runnable() { @Override public void run() { refresh(); } }, 400);
            return;
        }
        if (Build.VERSION.SDK_INT >= 23
                && (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)) {
            requestPermissions(new String[]{Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        startStream();
    }

    private void startStream() {
        savePrefs();
        int w = selW(), h = selH(), fps = selFps();
        android.util.Log.i("EzCam", "界面选择 " + w + "x" + h + "@" + fps + " 端口 " + etPort.getText());
        long px = (long) w * h;
        int bitrate = (int) Math.max(1200000, Math.min(8000000, px * fps / 12));
        Intent i = new Intent(this, StreamService.class);
        i.putExtra("port", parseInt(etPort.getText().toString(), 8554));
        i.putExtra("width", w);
        i.putExtra("height", h);
        i.putExtra("fps", fps);
        i.putExtra("bitrate", bitrate);
        i.putExtra("pushUrl", etPush.getText().toString().trim());
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        ui.postDelayed(new Runnable() { @Override public void run() { refresh(); } }, 1500);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == 1 && res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) startStream();
    }

    private String afLabel() {
        boolean af = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("af", true);
        return af ? "对焦：连续自动" : "对焦：锁定";
    }

    /** 手机端保存参数：只有分辨率/帧率/端口/推送地址变化才重启推流 */
    private void saveFromUi() {
        SharedPreferences sp = getSharedPreferences("cfg", Context.MODE_PRIVATE);
        int ow = sp.getInt("w", 1280), oh = sp.getInt("h", 720);
        int of = sp.getInt("fps", 30), op = sp.getInt("port", 8554);
        String opush = sp.getString("push", "");
        int orot = sp.getInt("rot", 0) % 360;
        boolean omir = sp.getBoolean("mirror", false);
        int nw = selW(), nh = selH(), nf = selFps();
        int np = parseInt(etPort.getText().toString(), 8554);
        String npush = etPush.getText().toString().trim();
        int nrot = selRot();
        boolean nmir = selMirror();
        savePrefs();
        boolean needRestart = nw != ow || nh != oh || nf != of || np != op || !npush.equals(opush);
        boolean orientCh = nrot != orot || nmir != omir;
        if (StreamService.running) {
            if (needRestart) {
                WebServer.restartService(this);
                toast("已保存，正在按新参数重启推流");
            } else {
                if (orientCh) StreamService.applyOrientationLive(nrot, nmir);
                StreamService.applyFocusLive();
                toast(orientCh ? "已保存，旋转/镜像已即时生效" : "已保存，未重启推流");
            }
        } else {
            toast("参数已保存，下次开始推流时生效");
        }
    }

    private void toast(String m) {
        Toast.makeText(this, m, Toast.LENGTH_SHORT).show();
        tvState.setText(m);
    }

    private String camLabel() {
        boolean front = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("front", false);
        return front ? "摄像头：前置（点击切后置）" : "摄像头：后置（点击切前置）";
    }

    /** 切前后摄：必须重启采集管线（编码器尺寸随摄像头变化） */
    private void toggleCamera() {
        boolean front = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("front", false);
        boolean next = !front;
        getSharedPreferences("cfg", MODE_PRIVATE).edit().putBoolean("front", next).apply();
        if (btnCam != null) btnCam.setText(camLabel());
        queryCameraCapabilities();
        if (StreamService.running) {
            WebServer.restartService(this);
            toast(next ? "已切换前置摄像头，正在重启推流" : "已切换后置摄像头，正在重启推流");
        } else {
            toast(next ? "已设为前置，开始推流时生效" : "已设为后置，开始推流时生效");
        }
    }

    private String micLabel() {
        boolean on = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("mic", true);
        return on ? "麦克风：开启" : "麦克风：关闭";
    }

    private void toggleMic() {
        boolean on = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("mic", true);
        boolean next = !on;
        getSharedPreferences("cfg", MODE_PRIVATE).edit().putBoolean("mic", next).apply();
        btnMic.setText(micLabel());
        StreamService.setMicLive(next);
        toast(next ? "麦克风已开启" : "麦克风已关闭（静音，音轨保持）");
    }

    private void toggleAutoFocus() {
        boolean af = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("af", true);
        getSharedPreferences("cfg", MODE_PRIVATE).edit().putBoolean("af", !af).apply();
        btnAf.setText(afLabel());
        if (StreamService.running) StreamService.applyFocusLive();
    }

    private void refresh() {
        boolean on = StreamService.running;
        btnToggle.setText(on ? "停止推流" : "开始推流");
        btnToggle.setBackground(round(on ? C_RED : C_GREEN, 12));
        btnAf.setText(afLabel());
        if (btnMic != null) btnMic.setText(micLabel());
        if (btnCam != null) btnCam.setText(camLabel());
        tvUrl.setText(on ? StreamService.url : "未启动");
        tvUrl.setTextColor(on ? C_GREEN : C_DIM);
        String ps = StreamService.pushState == null ? "" : StreamService.pushState;
        String push = ps.startsWith("已推送") ? "正在推流" : ps;
        tvState.setText(on ? (StreamService.clients + " 个本机客户端 · " + push) : "空闲");
        try {
            GradientDrawable d = (GradientDrawable) dotView.getBackground();
            d.setColor(on ? C_GREEN : 0xFF30363D);
        } catch (Throwable ignored) { }
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            checkPrefsSync();
            refresh();
            ui.postDelayed(this, 1000);
        }
    };

    private long lastSavedAt = 0;

    /** 从 SharedPreferences 回填控件（网页保存后保持一致） */
    private void syncFromPrefs() {
        SharedPreferences sp = getSharedPreferences("cfg", Context.MODE_PRIVATE);
        etPort.setText(String.valueOf(sp.getInt("port", 8554)));
        etPush.setText(sp.getString("push", ""));
        int w = sp.getInt("w", 1280), h = sp.getInt("h", 720), fps = sp.getInt("fps", 30);
        for (int i = 0; i < sizes.size(); i++) {
            if (sizes.get(i)[0] == w && sizes.get(i)[1] == h) { spRes.setSelection(i); break; }
        }
        for (int i = 0; i < fpsList.size(); i++) {
            if (fpsList.get(i) == fps) { spFps.setSelection(i); break; }
        }
        spRot.setSelection((sp.getInt("rot", 0) % 360) / 90);
        spMir.setSelection(sp.getBoolean("mirror", false) ? 1 : 0);
        int g2 = sp.getInt("micGain", 100);
        if (sbGain != null) { sbGain.setProgress(g2); if (tvGain != null) tvGain.setText(g2 + "%"); }
        tvState.setText("参数已同步（网页保存）");
    }

    /** 网页点「亮屏」会把 App 拉到前台，这里短暂保持屏幕常亮 */
    private boolean pendingWake = false;

    private void handleWake(Intent intent) {
        if (intent == null || !intent.getBooleanExtra("wake", false)) return;
        pendingWake = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        ensureSystemBars();
        ui.postDelayed(new Runnable() {
            @Override public void run() { dismissKeyguard(); }
        }, 600);
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
                ensureSystemBars();
            }
        }, 30000);
    }

    /** 恢复到普通窗口：清掉全屏标记，强制状态栏与导航栏可见 */
    private void ensureSystemBars() {
        try {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.flags &= ~WindowManager.LayoutParams.FLAG_FULLSCREEN;
            getWindow().setAttributes(lp);
            android.view.View d = getWindow().getDecorView();
            d.setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_VISIBLE);
            if (Build.VERSION.SDK_INT >= 21) {
                getWindow().setStatusBarColor(0xFF0B0F14);
                getWindow().setNavigationBarColor(0xFF0B0F14);
            }
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ensureSystemBars();
        if (pendingWake) {
            ui.postDelayed(new Runnable() {
                @Override public void run() { dismissKeyguard(); }
            }, 300);
        }
    }

    private KeyguardManager.KeyguardLock keyguardLock;

    private void dismissKeyguard() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            if (km == null) return;
            if (Build.VERSION.SDK_INT >= 27) {
                try {
                    setShowWhenLocked(true);
                    setTurnScreenOn(true);
                } catch (Throwable ignored) { }
            }
            if (Build.VERSION.SDK_INT >= 26) {
                // API 26 起官方接口：无密码/仅滑动锁屏会被直接解除
                try {
                    km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                        @Override public void onDismissSucceeded() { pendingWake = false; }
                        @Override public void onDismissError() { pendingWake = false; }
                        @Override public void onDismissCancelled() { }
                    });
                } catch (Throwable ignored) { }
            }
            if (keyguardLock == null) keyguardLock = km.newKeyguardLock("EzCam");
            keyguardLock.disableKeyguard();          // 兼容旧机型
            if (!km.isKeyguardLocked()) pendingWake = false;
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleWake(intent);
    }

    /** 网页点了「保存参数」会写 savedAt，这里发现变化就把界面同步过来 */
    private void checkPrefsSync() {
        long at = getSharedPreferences("cfg", Context.MODE_PRIVATE).getLong("savedAt", 0);
        if (at != 0 && at != lastSavedAt) {
            lastSavedAt = at;
            syncFromPrefs();
        }
    }

    private void toggleScreen() {
        boolean wantOn = "亮屏".equals(btnScreen.getText().toString());
        String res = WebServer.screen(this, wantOn);
        btnScreen.setText(wantOn ? "熄屏" : "亮屏");
        if (res.contains("needAdmin")) {
            tvState.setText("请激活「设备管理员」以实现即时熄屏");
            try {
                ComponentName cn = new ComponentName(this, AdminReceiver.class);
                Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, cn);
                i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "用于一键立即熄屏");
                startActivity(i);
            } catch (Exception ignored) { }
            return;
        }
        if (res.contains("needWriteSettings")) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception ignored) { }
            tvState.setText("请允许「修改系统设置」后再回来点一次");
            return;
        }
        tvState.setText(wantOn ? "已亮屏" : "已熄屏");
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}