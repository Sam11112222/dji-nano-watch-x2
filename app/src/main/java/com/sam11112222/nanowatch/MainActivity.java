package com.sam11112222.nanowatch;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Nano 取景器 — live view of a DJI Osmo Nano on a round watch screen.
 * V1 (MANUAL_WIFI=false): BLE pair -> credentials -> WifiNetworkSpecifier -> datalink.
 * V2 (MANUAL_WIFI=true):  user joins the camera AP in system settings -> datalink directly.
 */
public final class MainActivity extends Activity implements TextureView.SurfaceTextureListener {
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextureView texture;
    private TextView statusBar, centerText;
    private LinearLayout centerPanel, bottomBar;
    private Button primaryBtn, recordBtn, wifiSettingsBtn, manualContinueBtn;
    private VideoDecoder decoder;
    private BleLink ble;
    private Datalink datalink;
    private Thread datalinkThread;

    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback wifiCallback;
    private Network boundNetwork;

    private volatile boolean wantConnected = false;
    private volatile boolean streaming = false;
    private String ssid, wifiPassword, cameraName, cameraAddress;
    private int batteryPercent = -1, recordState = 0, captureMode = 1, recordElapsed = 0;
    private int videoW = 1280, videoH = 720;
    private boolean fillMode = false;
    private float panX = 0, panY = 0;
    private int reconnectAttempts = 0;
    private long lastKeyframeRequestAt = 0;
    private int stallKeyframeRequests = 0;
    private boolean controlsVisible = true;

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            tickWatchdog();
            ui.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        buildUi();
        decoder = new VideoDecoder(new VideoDecoder.Listener() {
            @Override public void onVideoSize(int w, int h) {
                ui.post(() -> { videoW = w; videoH = h; applyTransform(); updateStatus(); });
            }
            @Override public void onDecoderError(String message) {
                ui.post(() -> showCenter(message + "\n可点「断开」后重新连接", true));
            }
            @Override public void onFirstFrame() {
                ui.post(() -> {
                    streaming = true;
                    reconnectAttempts = 0;
                    stallKeyframeRequests = 0;
                    hideCenter();
                    updateStatus();
                    updateButtons();
                });
            }
        });
        decoder.start();
        ui.postDelayed(watchdog, 1000);
        showIdle();
    }

    // ---------------------------------------------------------------- UI

    private TextView text(String s, float size, int color) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private Button button(String label) {
        Button b = new Button(this);
        b.setText(label); b.setTextSize(15);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(0xCC1F6FEB);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(6, 4, 6, 4);
        b.setLayoutParams(lp);
        b.setPadding(22, 10, 22, 10);
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        texture = new TextureView(this);
        texture.setSurfaceTextureListener(this);
        root.addView(texture, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        statusBar = text("", 13, Color.WHITE);
        statusBar.setBackgroundColor(0x99000000);
        statusBar.setPadding(10, 6, 10, 6);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        sp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        sp.topMargin = 26;
        root.addView(statusBar, sp);

        centerPanel = new LinearLayout(this);
        centerPanel.setOrientation(LinearLayout.VERTICAL);
        centerPanel.setGravity(Gravity.CENTER);
        centerPanel.setPadding(48, 30, 48, 30);
        centerText = text("", 16, Color.WHITE);
        centerText.setLineSpacing(4, 1.1f);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(centerText);
        centerPanel.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        wifiSettingsBtn = button("打开 Wi-Fi 设置");
        wifiSettingsBtn.setVisibility(View.GONE);
        wifiSettingsBtn.setOnClickListener(v -> openWifiSettings());
        centerPanel.addView(wifiSettingsBtn);
        manualContinueBtn = button("已连上相机 Wi-Fi，继续");
        manualContinueBtn.setVisibility(View.GONE);
        manualContinueBtn.setOnClickListener(v -> {
            hideCenter();
            startDatalink();
        });
        centerPanel.addView(manualContinueBtn);
        root.addView(centerPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER);
        primaryBtn = button("连接相机");
        primaryBtn.setOnClickListener(v -> {
            if (wantConnected) disconnectAll("已断开");
            else startConnect();
        });
        bottomBar.addView(primaryBtn);
        recordBtn = button("开始录制");
        recordBtn.setVisibility(View.GONE);
        recordBtn.setOnClickListener(v -> onRecordPressed());
        bottomBar.addView(recordBtn);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        bp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        bp.bottomMargin = 30;
        root.addView(bottomBar, bp);

        GestureDetector gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                fillMode = !fillMode;
                panX = 0; panY = 0;
                applyTransform();
                toast(fillMode ? "放大裁切（可拖动画面）" : "完整显示（四角在圆内）");
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                controlsVisible = !controlsVisible;
                statusBar.setVisibility(controlsVisible ? View.VISIBLE : View.GONE);
                bottomBar.setVisibility(controlsVisible ? View.VISIBLE : View.GONE);
                return true;
            }
            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (fillMode) {
                    panX -= dx; panY -= dy;
                    applyTransform();
                    return true;
                }
                return false;
            }
        });
        texture.setOnTouchListener((v, event) -> gestures.onTouchEvent(event));
        setContentView(root);
    }

    /** Fit: whole 16:9 frame inscribed in the circle. Fill: height fills screen, drag to pan. */
    private void applyTransform() {
        int vw = texture.getWidth(), vh = texture.getHeight();
        if (vw == 0 || vh == 0 || videoW == 0 || videoH == 0) return;
        float aspect = (float) videoW / videoH;
        float drawW, drawH;
        if (fillMode) {
            drawH = vh;
            drawW = drawH * aspect;
            if (drawW < vw) { drawW = vw; drawH = drawW / aspect; }
        } else {
            float d = Math.min(vw, vh);
            drawW = d * aspect / (float) Math.sqrt(aspect * aspect + 1);
            drawH = drawW / aspect;
        }
        float maxPanX = Math.max(0, (drawW - vw) / 2f);
        float maxPanY = Math.max(0, (drawH - vh) / 2f);
        panX = Math.max(-maxPanX, Math.min(maxPanX, panX));
        panY = Math.max(-maxPanY, Math.min(maxPanY, panY));
        Matrix m = new Matrix();
        m.setScale(drawW / vw, drawH / vh);
        m.postTranslate((vw - drawW) / 2f + panX, (vh - drawH) / 2f + panY);
        texture.setTransform(m);
    }

    private void showCenter(String message, boolean showWifiButtons) {
        centerText.setText(message);
        centerPanel.setVisibility(View.VISIBLE);
        wifiSettingsBtn.setVisibility(showWifiButtons ? View.VISIBLE : View.GONE);
        manualContinueBtn.setVisibility(showWifiButtons ? View.VISIBLE : View.GONE);
    }

    private void hideCenter() { centerPanel.setVisibility(View.GONE); }

    private void showIdle() {
        SharedPreferences prefs = prefs();
        String saved = prefs.getString("cameraName", null);
        if (BuildVariant.MANUAL_WIFI) {
            showCenter("Nano 取景器（手动 Wi-Fi 版）\n\n"
                    + "1. 先让相机开机，并关闭手机 DJI Mimo\n"
                    + "2. 在手表 Wi-Fi 设置里连接相机热点\n"
                    + "   （名称形如 OsmoNano-XXXX，密码在相机\n"
                    + "    设置/说明书中，或先用直连版获取）\n"
                    + "3. 回到这里点「连接相机」", true);
        } else if (saved != null) {
            showCenter("Nano 取景器\n\n上次相机：" + saved + "\n点「连接相机」一键重连\n\n"
                    + "请确认相机已开机、手机 DJI Mimo 已关闭", false);
        } else {
            showCenter("Nano 取景器\n\n点「连接相机」后将通过蓝牙寻找\nOsmo Nano 并自动连接其 Wi-Fi\n\n"
                    + "请确认相机已开机、手机 DJI Mimo 已关闭", false);
        }
        updateStatus();
        updateButtons();
    }

    private void updateStatus() {
        StringBuilder sb = new StringBuilder();
        if (streaming) sb.append("● 实时画面");
        else if (wantConnected) sb.append("连接中…");
        else sb.append("未连接");
        if (batteryPercent >= 0) sb.append("  电量 ").append(batteryPercent).append('%');
        if (recordState == 2) sb.append("  ●录制中 ").append(formatTime(recordElapsed));
        else if (recordState == 1) sb.append("  正在开始录制…");
        else if (recordState == 3) sb.append("  正在停止…");
        if (streaming) sb.append(fillMode ? "  放大" : "  完整");
        statusBar.setText(sb.toString());
    }

    private String formatTime(int sec) {
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    private void updateButtons() {
        primaryBtn.setText(wantConnected ? "断开" : "连接相机");
        recordBtn.setVisibility(streaming ? View.VISIBLE : View.GONE);
        if (captureMode == 0x05) recordBtn.setText("拍照");
        else if (recordState == 2) recordBtn.setText("停止录制");
        else recordBtn.setText("开始录制");
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ---------------------------------------------------------------- flow

    private SharedPreferences prefs() { return getSharedPreferences("nano", MODE_PRIVATE); }

    private void startConnect() {
        if (!ensurePermissions()) return;
        wantConnected = true;
        streaming = false;
        reconnectAttempts = 0;
        updateStatus(); updateButtons();
        if (BuildVariant.MANUAL_WIFI) {
            showCenter("正在连接相机（192.168.2.1）…\n若一直连不上，请先在 Wi-Fi 设置里\n确认已连上相机热点", true);
            startDatalink();
        } else {
            String savedAddr = prefs().getString("cameraAddress", null);
            ble = new BleLink(this, bleListener);
            ble.start(savedAddr);
        }
    }

    private final BleLink.Listener bleListener = new BleLink.Listener() {
        @Override public void onStage(String stage) {
            ui.post(() -> { if (wantConnected) showCenter(stage, false); });
        }
        @Override public void onCredentials(String name, String address, String s, String p) {
            ui.post(() -> {
                cameraName = name; cameraAddress = address; ssid = s; wifiPassword = p;
                prefs().edit().putString("cameraName", name).putString("cameraAddress", address)
                        .putString("ssid", s).putString("wifiPassword", p).apply();
                if (wantConnected) joinCameraWifi();
            });
        }
        @Override public void onError(String message) {
            ui.post(() -> {
                if (!wantConnected) return;
                // Fall back to saved credentials / manual Wi-Fi if we have them.
                String savedSsid = prefs().getString("ssid", null);
                String savedPass = prefs().getString("wifiPassword", null);
                if (savedSsid != null && savedPass != null) {
                    ssid = savedSsid; wifiPassword = savedPass;
                    showCenter(message + "\n\n已保存过相机 Wi-Fi，正在尝试直接连接：\n" + ssid, true);
                    joinCameraWifi();
                } else {
                    wantConnected = false;
                    showCenter(message, false);
                    updateStatus(); updateButtons();
                }
            });
        }
        @Override public void onLog(String msg) { android.util.Log.i("NanoWatch", msg); }
    };

    private void joinCameraWifi() {
        showCenter("正在连接相机 Wi-Fi：\n" + ssid + "\n\n系统弹出确认时请点「连接」", true);
        WifiNetworkSpecifier specifier = new WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(wifiPassword)
                .build();
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build();
        releaseWifiCallback();
        wifiCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                boundNetwork = network;
                connectivity.bindProcessToNetwork(network);
                ui.post(() -> {
                    if (!wantConnected) return;
                    showCenter("Wi-Fi 已连接，正在打开实时画面…", false);
                    startDatalink();
                });
            }
            @Override public void onUnavailable() {
                ui.post(() -> {
                    if (!wantConnected) return;
                    showCenter("自动连接 Wi-Fi 失败。\n\n请手动连接：\nWi-Fi 名称：" + ssid
                            + "\nWi-Fi 密码：" + wifiPassword
                            + "\n\n在手表 Wi-Fi 设置里连上后，\n回到这里点「已连上相机 Wi-Fi，继续」", true);
                });
            }
            @Override public void onLost(Network network) {
                ui.post(() -> {
                    if (wantConnected && streaming) {
                        streaming = false;
                        showCenter("相机 Wi-Fi 已断开，正在尝试重连…", true);
                        updateStatus(); updateButtons();
                    }
                });
            }
        };
        try {
            connectivity.requestNetwork(request, wifiCallback, 45000);
        } catch (Exception e) {
            showCenter("请求 Wi-Fi 连接失败：" + e.getMessage()
                    + "\n\n请手动连接：\nWi-Fi 名称：" + ssid + "\nWi-Fi 密码：" + wifiPassword, true);
        }
    }

    private void releaseWifiCallback() {
        if (wifiCallback != null) {
            try { connectivity.unregisterNetworkCallback(wifiCallback); } catch (Exception ignored) {}
            wifiCallback = null;
        }
        if (boundNetwork != null) {
            connectivity.bindProcessToNetwork(null);
            boundNetwork = null;
        }
    }

    private void openWifiSettings() {
        try { startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); }
        catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
            catch (Exception ignored) { toast("无法打开设置，请从手表设置进入 Wi-Fi"); }
        }
    }

    private void startDatalink() {
        stopDatalink();
        datalink = new Datalink(datalinkListener);
        datalinkThread = new Thread(datalink::run, "datalink");
        datalinkThread.setDaemon(true);
        datalinkThread.start();
    }

    private void stopDatalink() {
        if (datalink != null) { datalink.stop(); datalink = null; }
    }

    private final Datalink.Listener datalinkListener = new Datalink.Listener() {
        @Override public void onAccessUnit(byte[] au, boolean keyframe, int codec) {
            decoder.feed(au, keyframe, codec);
        }
        @Override public void onCameraStatus(int rs, int mode, int elapsed, int remain) {
            ui.post(() -> {
                recordState = rs; captureMode = mode; recordElapsed = elapsed;
                updateStatus(); updateButtons();
            });
        }
        @Override public void onBattery(int percent) {
            ui.post(() -> { batteryPercent = percent; updateStatus(); });
        }
        @Override public void onCommandReply(int cmdSet, int cmdId, int result) {
            if (result != 0 && cmdSet == 0x02 && (cmdId == 0x02 || cmdId == 0x01)) {
                ui.post(() -> toast("相机拒绝了该操作（代码 0x"
                        + Integer.toHexString(result) + "），请看相机当前模式"));
            }
        }
        @Override public void onSessionReady() {
            ui.post(() -> { if (wantConnected && !streaming)
                showCenter("已连接相机，等待实时画面…", false); });
        }
        @Override public void onSessionFailed(String reason) {
            ui.post(() -> onDatalinkFailed(reason));
        }
        @Override public void onLog(String msg) { android.util.Log.i("NanoWatch", msg); }
    };

    private void onDatalinkFailed(String reason) {
        if (!wantConnected) return;
        streaming = false;
        reconnectAttempts++;
        updateStatus(); updateButtons();
        if (reconnectAttempts <= 3) {
            showCenter("连接中断：" + reason + "\n\n正在自动重连（第 " + reconnectAttempts + " 次）…", true);
            ui.postDelayed(() -> { if (wantConnected) startDatalink(); }, 1500L * reconnectAttempts);
        } else if (!BuildVariant.MANUAL_WIFI && ssid != null) {
            showCenter("多次重连失败：" + reason
                    + "\n\n请确认相机开机、手机 DJI Mimo 已关闭。\n可手动连接 Wi-Fi 后继续：\n"
                    + "名称：" + ssid + "\n密码：" + wifiPassword, true);
            reconnectAttempts = 0;
        } else {
            showCenter("连接失败：" + reason
                    + "\n\n请确认已在 Wi-Fi 设置里连上相机热点\n（名称形如 OsmoNano-XXXX），\n且手机 DJI Mimo 已关闭，然后点继续", true);
            reconnectAttempts = 0;
        }
    }

    private void tickWatchdog() {
        if (!wantConnected || datalink == null || !datalink.ready) return;
        long now = System.currentTimeMillis();
        long lastVideo = datalink.lastVideoAt;
        if (streaming && lastVideo > 0 && now - lastVideo > 2500
                && now - lastKeyframeRequestAt > 5000) {
            lastKeyframeRequestAt = now;
            stallKeyframeRequests++;
            if (stallKeyframeRequests <= 2) {
                toast("画面卡住，正在请求新关键帧…");
                datalink.requestKeyframe();
            } else {
                stallKeyframeRequests = 0;
                streaming = false;
                showCenter("画面长时间无更新，正在重启连接…", true);
                updateStatus(); updateButtons();
                startDatalink();
            }
        } else if (!streaming && datalink.lastPacketAt > 0
                && now - datalink.lastPacketAt > 8000) {
            showCenter("相机长时间无回应，正在重启连接…", true);
            startDatalink();
        }
        if (recordState == 2) updateStatus();
    }

    private void onRecordPressed() {
        if (datalink == null || !streaming) return;
        if (captureMode == 0x05) {
            datalink.takePhoto();
            toast("已发送拍照指令");
        } else if (recordState == 2) {
            datalink.record(false);
            toast("已发送停止录制指令");
        } else {
            datalink.record(true);
            toast("已发送开始录制指令");
        }
    }

    private void disconnectAll(String message) {
        wantConnected = false;
        streaming = false;
        stopDatalink();
        if (ble != null) { ble.close(); ble = null; }
        releaseWifiCallback();
        batteryPercent = -1; recordState = 0;
        showCenter(message + "\n\n点「连接相机」可重新连接", false);
        updateStatus(); updateButtons();
    }

    // ---------------------------------------------------------------- permissions / lifecycle

    private boolean ensurePermissions() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.BLUETOOTH_SCAN);
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else if (!BuildVariant.MANUAL_WIFI) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES") != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.NEARBY_WIFI_DEVICES");
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 1);
            showCenter("需要蓝牙/附近设备权限才能寻找相机。\n请在系统弹窗中允许后，再点「连接相机」", false);
            return false;
        }
        return true;
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        boolean ok = results.length > 0;
        for (int r : results) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
        if (ok) startConnect();
        else showCenter("权限被拒绝，无法寻找/连接相机。\n请到手表设置-应用权限中允许蓝牙与定位后重试", false);
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        decoder.setSurface(new Surface(st));
        applyTransform();
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { applyTransform(); }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        decoder.setSurface(null);
        return true;
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}

    @Override protected void onDestroy() {
        ui.removeCallbacks(watchdog);
        wantConnected = false;
        stopDatalink();
        if (ble != null) ble.close();
        releaseWifiCallback();
        if (decoder != null) decoder.stop();
        super.onDestroy();
    }
}
