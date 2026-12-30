package com.sam11112222.nanowatch;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.SurfaceTexture;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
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

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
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
    private TextView statusBar, recIndicator, titleText, subtitleText, centerText, diagText;
    private ScrollView centerScroll;
    private LinearLayout centerPanel, bottomBar;
    private Button primaryBtn, recordBtn, zoomBtn, wifiSettingsBtn, manualContinueBtn;
    private Button scanBtn, cancelScanBtn, rotateBtn;
    private VideoDecoder decoder;
    private BleLink ble;
    private Datalink datalink;
    private Thread datalinkThread;
    private PortScanner scanner;
    private Thread scanThread;
    private Network scanNetwork;
    private volatile boolean scanning = false;

    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback wifiCallback;
    private ConnectivityManager.NetworkCallback monitorCallback;
    private Network boundNetwork;
    private WifiManager.WifiLock wifiLock;
    // Internal connect rounds: one tap retries by itself (see SessionPolicy).
    private int connectRound = 1;
    private long connectStartedAt = 0;
    private volatile boolean awaitingCameraNetwork = false;
    private int recoveryGeneration = 0;
    private long lastRecoveryAt = 0;
    private int ipWaitGeneration = 0;
    private boolean retryPending = false;
    private long awaitingSince = 0;
    // 1.5 manual gate: joining the camera Wi-Fi never starts the datalink by
    // itself. Only Sam tapping "已连上，继续" (or a manual port scan) sets
    // connectAttemptActive; that one attempt may then retry internally.
    // Once a picture has streamed, any disconnect returns to the manual
    // gate instead of auto-reconnecting.
    private volatile boolean connectAttemptActive = false;
    private volatile boolean streamedOnce = false;
    private volatile boolean manualGate = false;
    // Picture rotation: manual choice (-1 = auto) wins over stream metadata.
    private int manualRotation = SessionPolicy.ROTATION_AUTO;
    private int autoRotation = 0;
    /** Latest network diagnostics (Wi-Fi name/IP/gateway/bind result), shown small-print. */
    private volatile String networkDiag = "";
    private volatile String datalinkDiag = "";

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

    /** While streaming, controls fade away a few seconds after they appear. */
    private static final long AUTO_HIDE_MS = 3500;
    private final Runnable autoHideControls = () -> {
        if (streaming && controlsVisible) {
            controlsVisible = false;
            applyControlsVisibility();
        }
    };

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            tickWatchdog();
            ui.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Lock the window orientation: the rotate button turns only the
        // video texture, never the whole UI (seen sideways on the watch).
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        manualRotation = prefs().getInt("manualRotation", SessionPolicy.ROTATION_AUTO);
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "NanoWatch");
                wifiLock.setReferenceCounted(false);
            }
        } catch (Exception ignored) {}
        buildUi();
        registerNetworkMonitor();
        decoder = new VideoDecoder(new VideoDecoder.Listener() {
            @Override public void onVideoSize(int w, int h) {
                ui.post(() -> { videoW = w; videoH = h; applyTransform(); updateStatus(); });
            }
            @Override public void onDecoderError(String message) {
                ui.post(() -> showManualGate(message + "\n点「已连上，继续」可重新连接"));
            }
            @Override public void onFirstFrame() {
                ui.post(() -> markStreaming());
            }
            @Override public void onVideoRotation(int degrees) {
                ui.post(() -> {
                    autoRotation = SessionPolicy.normalizeRotation(degrees);
                    applyTransform();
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

    /** Density-independent size, so layout is designed for the 466x466 round
     *  screen (about 233dp across at 320dpi), not for a phone. */
    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable capsule(int fillColor) {
        return capsule(fillColor, 0);
    }

    /** Frosted-glass capsule: translucent fill, hairline stroke. */
    private GradientDrawable capsule(int fillColor, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(999));
        d.setColor(fillColor);
        if (strokeColor != 0) d.setStroke(dp(1), strokeColor);
        return d;
    }

    /** The one accent in the UI: a restrained blue gradient capsule. */
    private GradientDrawable gradientCapsule() {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xFF2F81F7, 0xFF1F6FEB});
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(999));
        d.setStroke(dp(1), 0x66FFFFFF);
        return d;
    }

    /** Fade a control in/out instead of popping; no-op if already there. */
    private void fadeTo(View v, boolean visible) {
        boolean shown = v.getVisibility() == View.VISIBLE;
        if (visible == shown && (v.getAlpha() == 1f || !visible)) return;
        v.animate().cancel();
        if (visible) {
            v.setAlpha(0f);
            v.setVisibility(View.VISIBLE);
            v.animate().alpha(1f).setDuration(220).start();
        } else {
            v.animate().alpha(0f).setDuration(220)
                    .withEndAction(() -> v.setVisibility(View.GONE)).start();
        }
    }

    private GradientDrawable circle(int fillColor, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fillColor);
        if (strokeColor != 0) d.setStroke(dp(1.5f), strokeColor);
        return d;
    }

    /** Small translucent capsule button: readable and tappable, never a big
     *  blue rectangle over the picture. */
    private Button button(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setBackground(capsule(0x59000000, 0x40FFFFFF));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(16), dp(8), dp(16), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), dp(3), dp(4), dp(3));
        b.setLayoutParams(lp);
        return b;
    }

    /** Quiet secondary entry (e.g. port scan): small text, no fill. */
    private Button quietButton(String label) {
        Button b = button(label);
        b.setTextSize(12);
        b.setTextColor(0xFF9ECBFF);
        b.setBackground(capsule(0x00000000));
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        texture = new TextureView(this);
        texture.setSurfaceTextureListener(this);
        root.addView(texture, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Top status capsule, inside the circle's inscribed safe area:
        // on a 466px screen the chord near the top is narrow, so keep it
        // short, centred and ~14dp below the top edge.
        statusBar = text("", 12, Color.WHITE);
        statusBar.setBackground(capsule(0x59000000, 0x33FFFFFF));
        statusBar.setPadding(dp(12), dp(4), dp(12), dp(4));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        sp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        sp.topMargin = dp(16);
        root.addView(statusBar, sp);

        // Recording indicator: the only thing left on screen while recording
        // with controls auto-hidden. Small red dot + elapsed time.
        recIndicator = text("", 12, 0xFFFF6B6B);
        recIndicator.setBackground(capsule(0x59000000, 0x33FF6B6B));
        recIndicator.setPadding(dp(10), dp(3), dp(10), dp(3));
        recIndicator.setVisibility(View.GONE);
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        rp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        rp.topMargin = dp(16);
        root.addView(recIndicator, rp);

        // Centre panel: idle / connecting / failure / scanning only. Never
        // shown over the live picture. Kept inside the inscribed square of
        // the 466 circle (side ~330px, ~165dp) with room for the bottom
        // controls, so nothing is clipped by the round edge.
        centerPanel = new LinearLayout(this);
        centerPanel.setOrientation(LinearLayout.VERTICAL);
        centerPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        subtitleText = text("OSMO NANO · LIVE VIEW", 10, 0xFF8E8E93);
        subtitleText.setLetterSpacing(0.18f);
        subtitleText.setVisibility(View.GONE);
        centerPanel.addView(subtitleText);
        titleText = text("Nano 取景器", 22, Color.WHITE);
        titleText.setTypeface(Typeface.DEFAULT_BOLD);
        titleText.setLetterSpacing(0.04f);
        titleText.setPadding(0, dp(2), 0, 0);
        titleText.setVisibility(View.GONE);
        centerPanel.addView(titleText);
        centerText = text("", 13.5f, 0xFFE8E8E8);
        centerText.setLineSpacing(2, 1.12f);
        centerText.setPadding(0, dp(6), 0, 0);
        diagText = text("", 11, 0xFF9ECBFF);
        diagText.setLineSpacing(2, 1.08f);
        diagText.setPadding(0, dp(8), 0, 0);
        diagText.setVisibility(View.GONE);
        LinearLayout centerContent = new LinearLayout(this);
        centerContent.setOrientation(LinearLayout.VERTICAL);
        centerContent.setGravity(Gravity.CENTER_HORIZONTAL);
        centerContent.addView(centerText);
        centerContent.addView(diagText);
        centerScroll = new ScrollView(this);
        centerScroll.setFillViewport(true);
        centerScroll.setVerticalScrollBarEnabled(false);
        centerScroll.addView(centerContent, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        centerPanel.addView(centerScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        wifiSettingsBtn = button("打开 Wi-Fi 设置");
        wifiSettingsBtn.setVisibility(View.GONE);
        wifiSettingsBtn.setOnClickListener(v -> openWifiSettings());
        centerPanel.addView(wifiSettingsBtn);
        manualContinueBtn = button("已连上，继续");
        manualContinueBtn.setVisibility(View.GONE);
        manualContinueBtn.setOnClickListener(v -> onManualContinue());
        centerPanel.addView(manualContinueBtn);
        scanBtn = quietButton("扫描端口连接");
        scanBtn.setVisibility(View.GONE);
        scanBtn.setOnClickListener(v -> startPortScan());
        centerPanel.addView(scanBtn);
        cancelScanBtn = button("取消扫描");
        cancelScanBtn.setVisibility(View.GONE);
        cancelScanBtn.setOnClickListener(v -> cancelPortScan());
        centerPanel.addView(cancelScanBtn);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        // 466px circle: inscribed square starts ~68px (34dp) from each edge.
        // Side margins 40dp keep text/buttons clear of the arc; bottom
        // reserves the arc-hugging control row.
        cp.leftMargin = dp(40); cp.rightMargin = dp(40);
        cp.topMargin = dp(44); cp.bottomMargin = dp(64);
        root.addView(centerPanel, cp);

        // Bottom controls hugging the round bottom arc: a small round record
        // button and a small translucent disconnect capsule. Nothing big,
        // nothing blue, nothing covering the middle of the frame.
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER);
        recordBtn = new Button(this);
        recordBtn.setText("\u25CF");
        recordBtn.setTextSize(18);
        recordBtn.setTextColor(0xFFFF3B30);
        recordBtn.setAllCaps(false);
        recordBtn.setBackground(circle(0x66000000, 0xCCFFFFFF));
        recordBtn.setMinWidth(0);
        recordBtn.setMinimumWidth(0);
        recordBtn.setMinHeight(0);
        recordBtn.setMinimumHeight(0);
        recordBtn.setPadding(0, 0, 0, 0);
        recordBtn.setVisibility(View.GONE);
        recordBtn.setOnClickListener(v -> onRecordPressed());
        LinearLayout.LayoutParams recLp = new LinearLayout.LayoutParams(dp(46), dp(46));
        recLp.setMargins(dp(4), dp(2), dp(4), dp(2));
        recordBtn.setLayoutParams(recLp);
        primaryBtn = button("连接相机");
        primaryBtn.setOnClickListener(v -> {
            if (wantConnected) disconnectAll("已断开");
            else startConnect();
        });
        bottomBar.addView(primaryBtn);
        bottomBar.addView(recordBtn);
        zoomBtn = new Button(this);
        zoomBtn.setText("\u2295");
        zoomBtn.setTextSize(15);
        zoomBtn.setTextColor(Color.WHITE);
        zoomBtn.setAllCaps(false);
        zoomBtn.setBackground(circle(0x59000000, 0x40FFFFFF));
        zoomBtn.setMinWidth(0);
        zoomBtn.setMinimumWidth(0);
        zoomBtn.setMinHeight(0);
        zoomBtn.setMinimumHeight(0);
        zoomBtn.setPadding(0, 0, 0, 0);
        zoomBtn.setVisibility(View.GONE);
        zoomBtn.setOnClickListener(v -> {
            fillMode = !fillMode;
            panX = 0; panY = 0;
            applyTransform();
            updateStatus();
            updateButtons();
            scheduleAutoHide();
        });
        LinearLayout.LayoutParams zoomLp = new LinearLayout.LayoutParams(dp(38), dp(38));
        zoomLp.setMargins(dp(4), dp(2), dp(4), dp(2));
        zoomBtn.setLayoutParams(zoomLp);
        bottomBar.addView(zoomBtn);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        bp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        bp.bottomMargin = dp(18);
        root.addView(bottomBar, bp);

        // Rotate button: right edge, vertically centred, ALWAYS visible
        // while connecting/streaming (never part of the auto-hide controls).
        // Tap cycles 0 -> 90 -> 180 -> 270; long-press returns to auto.
        rotateBtn = new Button(this);
        rotateBtn.setText("\u21BB");
        rotateBtn.setTextSize(18);
        rotateBtn.setTextColor(Color.WHITE);
        rotateBtn.setAllCaps(false);
        rotateBtn.setBackground(circle(0x59000000, 0x40FFFFFF));
        rotateBtn.setMinWidth(0);
        rotateBtn.setMinimumWidth(0);
        rotateBtn.setMinHeight(0);
        rotateBtn.setMinimumHeight(0);
        rotateBtn.setPadding(0, 0, 0, 0);
        rotateBtn.setVisibility(View.GONE);
        rotateBtn.setOnClickListener(v -> {
            int effective = SessionPolicy.effectiveRotation(manualRotation, autoRotation);
            manualRotation = SessionPolicy.nextRotation(effective);
            prefs().edit().putInt("manualRotation", manualRotation).apply();
            panX = 0; panY = 0;
            applyTransform();
            toast("画面旋转 " + manualRotation + "°（长按恢复自动）");
        });
        rotateBtn.setOnLongClickListener(v -> {
            manualRotation = SessionPolicy.ROTATION_AUTO;
            prefs().edit().putInt("manualRotation", manualRotation).apply();
            panX = 0; panY = 0;
            applyTransform();
            toast("画面方向：自动");
            return true;
        });
        FrameLayout.LayoutParams rotLp = new FrameLayout.LayoutParams(dp(38), dp(38));
        rotLp.gravity = Gravity.CENTER_VERTICAL | Gravity.END;
        rotLp.rightMargin = dp(8);
        root.addView(rotateBtn, rotLp);

        GestureDetector gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                fillMode = !fillMode;
                panX = 0; panY = 0;
                applyTransform();
                updateStatus();
                if (streaming) {
                    controlsVisible = true;
                    applyControlsVisibility();
                    scheduleAutoHide();
                }
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (!streaming) return true;
                controlsVisible = !controlsVisible;
                applyControlsVisibility();
                if (controlsVisible) scheduleAutoHide();
                else cancelAutoHide();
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

    /** First frame is on screen: clear every overlay except the minimal
     *  controls, which then auto-hide after a few seconds. */
    private void markStreaming() {
        if (!wantConnected) return;
        boolean wasStreaming = streaming;
        streaming = true;
        streamedOnce = true;
        manualGate = false;
        reconnectAttempts = 0;
        connectRound = 1;
        awaitingCameraNetwork = false;
        stallKeyframeRequests = 0;
        hideCenter();
        updateStatus();
        updateButtons();
        if (!wasStreaming) {
            controlsVisible = true;
            applyControlsVisibility();
            scheduleAutoHide();
        }
    }

    private void scheduleAutoHide() {
        cancelAutoHide();
        if (streaming) ui.postDelayed(autoHideControls, AUTO_HIDE_MS);
    }

    private void cancelAutoHide() {
        ui.removeCallbacks(autoHideControls);
    }

    /** Single place deciding what overlays the picture. While streaming with
     *  controls hidden, only the tiny recording indicator may remain. */
    private void applyControlsVisibility() {
        boolean panelShown = centerPanel.getVisibility() == View.VISIBLE;
        boolean showControls = controlsVisible || !streaming;
        fadeTo(statusBar, showControls && !isRecording());
        fadeTo(recIndicator, isRecording() && (streaming || panelShown));
        fadeTo(bottomBar, showControls && !panelButtonsShown());
    }

    private boolean isRecording() {
        return recordState == 2 || recordState == 1 || recordState == 3;
    }

    /** Only while scanning does the panel replace the bottom bar; otherwise
     *  the panel reserves bottom space so both can show without overlap. */
    private boolean panelButtonsShown() {
        return cancelScanBtn.getVisibility() == View.VISIBLE;
    }

    /**
     * Fit: whole frame inscribed in the circle. Fill: cover, drag to pan.
     * Rotation (manual button or stream metadata) swaps the effective
     * aspect, so a portrait picture fits height-first in the round screen.
     */
    private void applyTransform() {
        int vw = texture.getWidth(), vh = texture.getHeight();
        if (vw == 0 || vh == 0 || videoW == 0 || videoH == 0) return;
        int rotation = SessionPolicy.effectiveRotation(manualRotation, autoRotation);
        float[] bound = SessionPolicy.boundingSize(vw, vh, videoW, videoH, rotation, fillMode);
        float[] draw = SessionPolicy.drawSize(vw, vh, videoW, videoH, rotation, fillMode);
        float maxPanX = Math.max(0, (bound[0] - vw) / 2f);
        float maxPanY = Math.max(0, (bound[1] - vh) / 2f);
        panX = Math.max(-maxPanX, Math.min(maxPanX, panX));
        panY = Math.max(-maxPanY, Math.min(maxPanY, panY));
        Matrix m = new Matrix();
        m.setTranslate(-vw / 2f, -vh / 2f);
        m.postScale(draw[0] / vw, draw[1] / vh);
        if (rotation != 0) m.postRotate(rotation);
        m.postTranslate(vw / 2f + panX, vh / 2f + panY);
        texture.setTransform(m);
    }

    private void showCenter(String message, boolean showWifiButtons) {
        showCenter(message, showWifiButtons, false);
    }

    private void showCenter(String message, boolean showWifiButtons, boolean showScanButton) {
        cancelAutoHide();
        controlsVisible = true;
        titleText.setVisibility(View.GONE);
        subtitleText.setVisibility(View.GONE);
        centerText.setText(message);
        centerPanel.setVisibility(View.VISIBLE);
        wifiSettingsBtn.setVisibility(showWifiButtons ? View.VISIBLE : View.GONE);
        manualContinueBtn.setVisibility(showWifiButtons ? View.VISIBLE : View.GONE);
        scanBtn.setVisibility(showScanButton ? View.VISIBLE : View.GONE);
        cancelScanBtn.setVisibility(View.GONE);
        refreshDiag();
        applyControlsVisibility();
        centerScroll.post(() -> centerScroll.scrollTo(0, 0));
    }

    private void hideCenter() {
        centerPanel.setVisibility(View.GONE);
        diagText.setVisibility(View.GONE);
        applyControlsVisibility();
    }

    private void refreshDiag() {
        StringBuilder sb = new StringBuilder();
        if (!networkDiag.isEmpty()) sb.append(networkDiag);
        if (!datalinkDiag.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(datalinkDiag);
        }
        diagText.setText(sb.toString());
        // Diagnostics belong to the failure/scan panel only, never over
        // the live picture.
        diagText.setVisibility(sb.length() > 0
                && centerPanel.getVisibility() == View.VISIBLE
                ? View.VISIBLE : View.GONE);
    }

    private void setNetworkDiag(String diag) {
        networkDiag = diag;
        android.util.Log.i("NanoWatch", diag.replace('\n', ' '));
        ui.post(this::refreshDiag);
    }

    private void showIdle() {
        manualGate = false;
        connectAttemptActive = false;
        SharedPreferences prefs = prefs();
        String saved = prefs.getString("cameraName", null);
        if (ssid == null) ssid = prefs.getString("ssid", null);
        if (wifiPassword == null) wifiPassword = prefs.getString("wifiPassword", null);
        String message;
        boolean wifiButtons;
        if (BuildVariant.MANUAL_WIFI) {
            message = "手动 Wi-Fi 版\n\n"
                    + "相机开机、关闭手机 DJI Mimo，\n"
                    + "在手表 Wi-Fi 设置里连上相机热点\n"
                    + "（名称以相机无线信息为准），\n"
                    + "回来点「连接相机」";
            wifiButtons = true;
        } else if (saved != null) {
            int savedPort = prefs.getInt("datalinkPort", 0);
            message = "上次相机：" + saved
                    + (savedPort > 0 ? "\n数据端口：" + savedPort : "")
                    + "\n\n相机开机、关闭手机 DJI Mimo，\n点「连接相机」一键重连";
            wifiButtons = false;
        } else {
            message = "通过蓝牙寻找 Osmo Nano，\n自动连接它的 Wi-Fi\n\n"
                    + "相机开机、关闭手机 DJI Mimo，\n点「连接相机」开始";
            wifiButtons = false;
        }
        showCenter(message, wifiButtons, true);
        titleText.setVisibility(View.VISIBLE);
        subtitleText.setVisibility(View.VISIBLE);
        updateStatus();
        updateButtons();
    }

    private void updateStatus() {
        StringBuilder sb = new StringBuilder();
        if (streaming) sb.append("\u25CF 已连接");
        else if (manualGate) sb.append("待连接");
        else if (scanning) sb.append("扫描中…");
        else if (wantConnected) sb.append("连接中…");
        else sb.append("未连接");
        if (batteryPercent >= 0) sb.append(" · ").append(batteryPercent).append('%');
        if (streaming && fillMode) sb.append(" · 放大");
        statusBar.setText(sb.toString());
        if (recordState == 2) recIndicator.setText("\u25CF " + formatTime(recordElapsed));
        else if (recordState == 1) recIndicator.setText("\u25CF 开始录制…");
        else if (recordState == 3) recIndicator.setText("\u25CF 停止中…");
        applyControlsVisibility();
    }

    private String formatTime(int sec) {
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    private void updateButtons() {
        if (wantConnected) {
            // Streaming/connecting: small frosted disconnect icon, out of
            // the way of the picture.
            primaryBtn.setText("\u2715");
            primaryBtn.setTextSize(13);
            primaryBtn.setBackground(circle(0x59000000, 0x40FFFFFF));
            primaryBtn.setPadding(0, 0, 0, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(38), dp(38));
            lp.setMargins(dp(4), dp(2), dp(4), dp(2));
            primaryBtn.setLayoutParams(lp);
        } else {
            // Idle: the one clear primary action, accent gradient capsule.
            primaryBtn.setText("连接相机");
            primaryBtn.setTextSize(15);
            primaryBtn.setBackground(gradientCapsule());
            primaryBtn.setPadding(dp(24), dp(10), dp(24), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(4), dp(3), dp(4), dp(3));
            primaryBtn.setLayoutParams(lp);
        }
        // Rotate button never auto-hides while a session is wanted.
        rotateBtn.setVisibility(wantConnected ? View.VISIBLE : View.GONE);
        zoomBtn.setVisibility(streaming ? View.VISIBLE : View.GONE);
        zoomBtn.setText(fillMode ? "\u2296" : "\u2295");
        recordBtn.setVisibility(streaming ? View.VISIBLE : View.GONE);
        if (captureMode == 0x05) {
            recordBtn.setText("\u25CB");
            recordBtn.setTextColor(Color.WHITE);
        } else if (recordState == 2) {
            recordBtn.setText("\u25A0");
            recordBtn.setTextColor(0xFFFF3B30);
        } else {
            recordBtn.setText("\u25CF");
            recordBtn.setTextColor(0xFFFF3B30);
        }
        applyControlsVisibility();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ---------------------------------------------------------------- flow

    private SharedPreferences prefs() { return getSharedPreferences("nano", MODE_PRIVATE); }

    private void resetConnectRounds() {
        connectRound = 1;
        connectStartedAt = System.currentTimeMillis();
        recoveryGeneration++;
        retryPending = false;
        awaitingCameraNetwork = false;
    }

    /**
     * Manual gate (1.5): Wi-Fi being joined, or a disconnect after a
     * picture has streamed, never starts/re-starts the camera connection
     * by itself. We stop here and wait for Sam to tap a button.
     */
    private void showManualGate(String message) {
        manualGate = true;
        connectAttemptActive = false;
        streaming = false;
        retryPending = false;
        awaitingCameraNetwork = false;
        recoveryGeneration++;
        ipWaitGeneration++;
        stopDatalink();
        showCenter(message, true, true);
        updateStatus(); updateButtons();
    }

    /** Sam tapped "已连上，继续": this one attempt may retry internally. */
    private void onManualContinue() {
        if (scanning) return;
        wantConnected = true;
        acquireWifiLock();
        Network network = findCameraNetwork();
        if (network == null || cameraNetworkScore(network) < 90) {
            setNetworkDiag(describeCurrentWifi());
            showManualGate("还没连上相机 Wi-Fi。\n\n" + wrongWifiHint()
                    + "\n连上后点「已连上，继续」");
            return;
        }
        manualGate = false;
        connectAttemptActive = true;
        streamedOnce = false;
        streaming = false;
        resetConnectRounds();
        updateStatus(); updateButtons();
        startDatalink(network);
    }

    private void acquireWifiLock() {
        // Low-latency WifiLock for the whole session: keeps the radio awake
        // and makes ColorOS less eager to roam away from the camera AP
        // (which has no internet, so the system loves to leave it).
        // MulticastLock is deliberately not held: the datalink is unicast
        // UDP to our own address/port, no multicast is involved.
        try { if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire(); }
        catch (Exception ignored) {}
    }

    private void releaseWifiLock() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); }
        catch (Exception ignored) {}
    }

    private void startConnect() {
        if (!ensurePermissions()) return;
        wantConnected = true;
        streaming = false;
        connectAttemptActive = false;
        streamedOnce = false;
        manualGate = false;
        reconnectAttempts = 0;
        resetConnectRounds();
        acquireWifiLock();
        updateStatus(); updateButtons();
        if (BuildVariant.MANUAL_WIFI) {
            // Manual variant: never auto-connect the camera. If already on
            // the camera Wi-Fi, stop at the gate for Sam's tap.
            if (cameraNetworkScore(findCameraNetwork()) >= 90) {
                showManualGate("已连上相机 Wi-Fi。\n\n点「已连上，继续」连接相机");
            } else {
                showManualGate("请先在 Wi-Fi 设置里连上相机热点"
                        + "（名称以相机无线信息为准），\n连上后回来点「已连上，继续」");
            }
        } else if (cameraNetworkScore(findCameraNetwork()) >= 90) {
            // Already on the camera Wi-Fi: stop at the manual gate (1.5).
            // Joining Wi-Fi must not auto-connect the camera.
            if (ssid == null) ssid = prefs().getString("ssid", null);
            if (wifiPassword == null) wifiPassword = prefs().getString("wifiPassword", null);
            showManualGate("已连上相机 Wi-Fi"
                    + (ssid != null ? "「" + ssid + "」" : "")
                    + "。\n\n点「已连上，继续」连接相机");
        } else {
            startBle();
        }
    }

    private void startBle() {
        if (ble != null) { ble.close(); ble = null; }
        String savedAddr = prefs().getString("cameraAddress", null);
        ble = new BleLink(this, bleListener);
        ble.start(savedAddr);
    }

    private final BleLink.Listener bleListener = new BleLink.Listener() {
        @Override public void onStage(String stage) {
            ui.post(() -> {
                if (wantConnected && !manualGate)
                    showCenter(stage + attemptSuffix(), false);
            });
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
                if (savedSsid != null && savedPass != null
                        && cameraNetworkScore(findCameraNetwork()) < 90
                        && connectRound % 3 != 0) {
                    ssid = savedSsid; wifiPassword = savedPass;
                    showCenter(message + "\n\n已保存过相机 Wi-Fi，正在尝试直接连接：\n" + ssid, true);
                    joinCameraWifi();
                } else {
                    scheduleConnectRetry(message);
                }
            });
        }
        @Override public void onLog(String msg) { android.util.Log.i("NanoWatch", msg); }
    };

    private void joinCameraWifi() {
        if (ssid == null || wifiPassword == null) { startBle(); return; }
        boundNetwork = null;
        awaitingCameraNetwork = true;
        awaitingSince = System.currentTimeMillis();
        showCenter("正在连接相机 Wi-Fi：\n" + ssid + attemptSuffix()
                + "\n\n系统弹出确认时请点「连接」", true);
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
                boolean bound = connectivity.bindProcessToNetwork(network);
                String info = describeNetwork(network);
                setNetworkDiag(info + "\n进程绑定相机 Wi-Fi：" + (bound ? "成功"
                        : "失败（系统拒绝，常见原因：VPN/防火墙类应用不允许绕过；"
                        + "将改用逐套接字绑定继续尝试）"));
                ui.post(() -> {
                    if (!wantConnected) return;
                    // Wait for DHCP first. Then: if Sam already tapped
                    // continue, this attempt proceeds; otherwise stop at
                    // the manual gate — Wi-Fi joining alone must not
                    // auto-connect the camera (1.5).
                    if (connectAttemptActive) {
                        showCenter("Wi-Fi 已连接，正在打开实时画面…" + attemptSuffix(), false);
                    }
                    waitForCameraIp(network);
                });
            }
            @Override public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                if (network.equals(boundNetwork) && hasCameraIp(network)) {
                    ui.post(() -> {
                        if (wantConnected && !streaming && awaitingCameraNetwork)
                            waitForCameraIp(network);
                    });
                }
            }
            @Override public void onUnavailable() {
                ui.post(() -> {
                    if (!wantConnected) return;
                    if (SessionPolicy.mayAutoConnectCamera(connectAttemptActive, streamedOnce)) {
                        scheduleConnectRetry("自动连接 Wi-Fi 失败（系统未接受或相机热点未出现）");
                    } else {
                        showManualGate("连接相机 Wi-Fi 失败（系统未接受或相机热点未出现）。\n\n"
                                + "请在 Wi-Fi 设置里手动连接相机热点，"
                                + "连上后点「已连上，继续」");
                    }
                });
            }
            @Override public void onLost(Network network) {
                ui.post(() -> {
                    if (!wantConnected) return;
                    // ColorOS roaming away from the no-internet camera AP.
                    // The specifier request is re-issued by the recovery
                    // round; keep the session wanted throughout.
                    if (network.equals(boundNetwork)) boundNetwork = null;
                    if (SessionPolicy.shouldReturnToManualGate(streamedOnce, connectAttemptActive)) {
                        if (!scanning) showManualGate("Wi-Fi 已断开或被系统切换。\n\n"
                                + "重新连上相机 Wi-Fi 后，点「已连上，继续」");
                    } else {
                        triggerWifiRecovery();
                    }
                });
            }
        };
        try {
            // No timeout: the request stays resident for the whole session,
            // which both holds the camera network and lets the system bring
            // it back. Releasing it after joining is what let the watch
            // wander off to a known internet Wi-Fi.
            connectivity.requestNetwork(request, wifiCallback);
        } catch (Exception e) {
            scheduleConnectRetry("请求 Wi-Fi 连接失败：" + e.getMessage());
        }
    }

    private String attemptSuffix() {
        return connectRound > 1
                ? "\n（正在自动重试，第 " + connectRound + " 次尝试）" : "";
    }

    private boolean hasCameraIp(Network network) {
        LinkProperties lp = connectivity.getLinkProperties(network);
        if (lp == null) return false;
        for (LinkAddress la : lp.getLinkAddresses()) {
            InetAddress a = la.getAddress();
            if (a != null && a.getHostAddress() != null
                    && a.getHostAddress().startsWith("192.168.2.")
                    && !"192.168.2.1".equals(a.getHostAddress())) return true;
        }
        return false;
    }

    /** Wait (briefly) for DHCP to hand us a camera-subnet address. */
    private void waitForCameraIp(Network network) {
        final int gen = ++ipWaitGeneration;
        final long deadline = System.currentTimeMillis() + 6000;
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (gen != ipWaitGeneration || !wantConnected || scanning) return;
                if (hasCameraIp(network) || System.currentTimeMillis() > deadline) {
                    awaitingCameraNetwork = false;
                    if (SessionPolicy.mayAutoConnectCamera(connectAttemptActive, streamedOnce)) {
                        startDatalink(network);
                    } else if (!scanning) {
                        // Wi-Fi is joined: stop at the manual gate (1.5).
                        showManualGate("已连上相机 Wi-Fi"
                                + (ssid != null ? "「" + ssid + "」" : "")
                                + "。\n\n点「已连上，继续」连接相机");
                    }
                } else {
                    ui.postDelayed(this, 300);
                }
            }
        };
        ui.post(poll);
    }

    /**
     * The watch left the camera Wi-Fi (system roaming) or the datalink died.
     * Recover by ourselves: re-join, re-bind, re-poke, re-handshake.
     */
    private void triggerWifiRecovery() {
        if (!wantConnected || scanning) return;
        if (SessionPolicy.shouldReturnToManualGate(streamedOnce, connectAttemptActive)) {
            // After a picture has streamed (or before Sam taps continue),
            // never auto-reconnect: back to the manual gate (1.5).
            showManualGate("连接已断开（Wi-Fi 被系统切换）。\n\n"
                    + "重新连上相机 Wi-Fi 后，点「已连上，继续」");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastRecoveryAt < 4000) return; // debounce callback storms
        lastRecoveryAt = now;
        boundNetwork = null; // stale network must not re-trigger recovery
        streaming = false;
        stopDatalink();
        updateStatus(); updateButtons();
        showCenter("Wi-Fi 被系统切换，正在自动重连…" + attemptSuffix()
                + "\n系统弹出确认时请点「连接」", true, true);
        scheduleConnectRetry("Wi-Fi 被系统切换");
    }

    /** One internal retry round; gives up to the failure panel only at the end. */
    private void scheduleConnectRetry(String reason) {
        if (!wantConnected || scanning || retryPending) return;
        if (streamedOnce) {
            showManualGate("连接已断开：" + reason
                    + "\n\n点「已连上，继续」重新连接");
            return;
        }
        streaming = false;
        updateStatus(); updateButtons();
        long elapsed = System.currentTimeMillis() - connectStartedAt;
        if (!SessionPolicy.shouldRetry(connectRound, elapsed)) {
            finalConnectFailure(reason);
            return;
        }
        connectRound++;
        retryPending = true;
        final int gen = ++recoveryGeneration;
        long delay = SessionPolicy.retryDelayMs(connectRound);
        showCenter((reason != null && reason.length() <= 24 ? reason + "\n" : "")
                + "正在连接…第 " + connectRound + " 次尝试"
                + "\n（不用手动重试，正在自动恢复）", true, true);
        ui.postDelayed(() -> {
            if (gen != recoveryGeneration || !wantConnected || scanning) return;
            retryPending = false;
            performRecoveryRound();
        }, delay);
    }

    private void performRecoveryRound() {
        Network cameraNet = findCameraNetwork();
        boolean onSubnet = cameraNetworkScore(cameraNet) >= 90;
        boolean hasCreds = ssid != null && wifiPassword != null;
        int action = SessionPolicy.recoveryFor(
                connectRound, onSubnet, hasCreds, BuildVariant.MANUAL_WIFI);
        switch (action) {
            case SessionPolicy.RECOVER_DATALINK:
                awaitingCameraNetwork = false;
                if (connectAttemptActive) {
                    startDatalink(cameraNet);
                } else {
                    // Wi-Fi came back before Sam tapped continue: gate.
                    showManualGate("已连上相机 Wi-Fi。\n\n点「已连上，继续」连接相机");
                }
                break;
            case SessionPolicy.RECOVER_JOIN_WIFI:
                joinCameraWifi();
                break;
            case SessionPolicy.RECOVER_BLE_WAKE:
                showCenter("正在通过蓝牙重新唤醒相机…" + attemptSuffix(), false);
                startBle();
                break;
            default: // manual variant: wait for the network to come back
                awaitingCameraNetwork = true;
                awaitingSince = System.currentTimeMillis();
                showCenter("相机 Wi-Fi 已被系统切走。\n\n" + wrongWifiHint()
                        + "\n请在 Wi-Fi 设置里重新连接相机热点，"
                        + "连上后这里会自动继续" + attemptSuffix(), true, true);
                pollForCameraNetwork(recoveryGeneration);
                break;
        }
    }

    /** Backstop poll while waiting for the camera Wi-Fi to reappear. */
    private void pollForCameraNetwork(final int gen) {
        ui.postDelayed(() -> {
            if (gen != recoveryGeneration || !wantConnected || streaming
                    || scanning || !awaitingCameraNetwork) return;
            Network n = findCameraNetwork();
            if (cameraNetworkScore(n) >= 90) {
                awaitingCameraNetwork = false;
                if (SessionPolicy.mayAutoConnectCamera(connectAttemptActive, streamedOnce)) waitForCameraIp(n);
                else showManualGate("已连上相机 Wi-Fi。\n\n点「已连上，继续」连接相机");
            } else if (System.currentTimeMillis() - connectStartedAt
                    < SessionPolicy.CONNECT_DEADLINE_MS) {
                pollForCameraNetwork(gen);
            } else {
                scheduleConnectRetry("等待相机 Wi-Fi 超时");
            }
        }, 3000);
    }

    private void finalConnectFailure(String reason) {
        // This attempt is over: back to the manual gate, no more retries
        // until Sam taps again (1.5).
        if (!BuildVariant.MANUAL_WIFI && ssid != null) {
            showManualGate("这一轮连接失败：" + reason
                    + "\n\n请确认相机开机、手机 DJI Mimo 已关闭。\n可手动连接 Wi-Fi 后继续：\n"
                    + "名称：" + ssid + "\n密码：" + wifiPassword);
        } else {
            showManualGate("连接失败：" + reason
                    + "\n\n" + wrongWifiHint()
                    + "\n确认连上相机热点、手机 DJI Mimo 已关闭后，点「已连上，继续」");
        }
    }

    /** Watch every Wi-Fi network so roaming away/back is noticed at once. */
    private void registerNetworkMonitor() {
        if (monitorCallback != null) return;
        monitorCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                ui.post(() -> {
                    if (!wantConnected || streaming || scanning) return;
                    if (cameraNetworkScore(network) < 90) return;
                    if (SessionPolicy.mayAutoConnectCamera(connectAttemptActive, streamedOnce)
                            && awaitingCameraNetwork) {
                        awaitingCameraNetwork = false;
                        recoveryGeneration++; // cancel pending retry round
                        waitForCameraIp(network);
                    } else if (manualGate) {
                        // Camera Wi-Fi (re)appeared while waiting at the
                        // gate: update the panel, do not auto-connect.
                        showManualGate("已连上相机 Wi-Fi"
                                + (ssid != null ? "「" + ssid + "」" : "")
                                + "。\n\n点「已连上，继续」连接相机");
                    }
                });
            }
            @Override public void onLost(Network network) {
                ui.post(() -> {
                    if (!wantConnected || scanning) return;
                    if (network.equals(boundNetwork)) {
                        boundNetwork = null;
                        if (SessionPolicy.shouldReturnToManualGate(streamedOnce, connectAttemptActive)) {
                            showManualGate("Wi-Fi 已断开或被系统切换。\n\n"
                                    + "重新连上相机 Wi-Fi 后，点「已连上，继续」");
                        } else {
                            triggerWifiRecovery();
                        }
                    }
                });
            }
        };
        try {
            connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                    monitorCallback);
        } catch (Exception ignored) {}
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

    private void startDatalink() { startDatalink(null); }

    /**
     * Start the UDP session bound to the camera Wi-Fi network. Without this the
     * watch sends via its default network (often the phone over Bluetooth) and
     * packets never reach 192.168.2.1 — the exact failure seen on the real
     * watch, where WLAN was still on the home Wi-Fi. {@code preferred} is the
     * WifiNetworkSpecifier network from the V1 flow; otherwise we enumerate all
     * networks and pick the Wi-Fi one on the camera subnet (192.168.2.x).
     */
    private void startDatalink(Network preferred) {
        Network network = preferred != null ? preferred : findCameraNetwork();
        if (network == null || cameraNetworkScore(network) < 90) {
            // Not on the camera Wi-Fi (never joined, or ColorOS roamed
            // away): recover by ourselves instead of dead-ending.
            setNetworkDiag(describeCurrentWifi());
            if (wantConnected && !scanning
                    && SessionPolicy.mayAutoConnectCamera(connectAttemptActive, streamedOnce)) {
                // Inside Sam's tapped attempt: internal rounds may recover.
                showCenter("Wi-Fi 被系统切换，正在自动重连…" + attemptSuffix()
                        + "\n系统弹出确认时请点「连接」", true, true);
                scheduleConnectRetry("不在相机 Wi-Fi 网段");
            } else {
                showManualGate("没检测到相机 Wi-Fi 网络。\n\n" + wrongWifiHint()
                        + "\n请先在 Wi-Fi 设置里连接相机热点"
                        + (ssid != null ? "「" + ssid + "」" : "（名称见相机无线信息）")
                        + "，再回来点「已连上，继续」");
            }
            return;
        }
        boolean bound = connectivity.bindProcessToNetwork(network);
        boundNetwork = network;
        awaitingCameraNetwork = false;
        String info = describeNetwork(network);
        setNetworkDiag(info + "\n进程绑定：" + (bound ? "成功"
                : "失败（将逐套接字绑定）"));
        // Datalink enforces the timing: wait 2 s after Wi-Fi join/bind,
        // then TCP 7001 poke, then UDP 9004 handshake.
        showCenter("Wi-Fi 已连接，等待相机就绪…" + attemptSuffix(), false);
        stopDatalink();
        decoder.resetFirstFrame();
        datalink = new Datalink(datalinkListener);
        datalink.setSocketBinder(socketBinderFor(network));
        datalink.setPreferredPort(prefs().getInt("datalinkPort", 0));
        datalinkThread = new Thread(datalink::run, "datalink");
        datalinkThread.setDaemon(true);
        datalinkThread.start();
    }

    /** Best Wi-Fi network for reaching the camera, or null if there is none. */
    private Network findCameraNetwork() {
        Network best = null;
        int bestScore = -1;
        for (Network n : connectivity.getAllNetworks()) {
            int score = cameraNetworkScore(n);
            if (score > bestScore) { bestScore = score; best = n; }
        }
        return best;
    }

    /**
     * How likely a network is the camera Wi-Fi: -1 not Wi-Fi, 10 Wi-Fi but
     * unknown subnet, 90 gateway is the camera, 100 our address is on
     * 192.168.2.x. Judged by subnet/gateway only, never by SSID name (the
     * camera Wi-Fi follows the renamable device name).
     */
    private int cameraNetworkScore(Network n) {
        if (n == null) return -1;
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(n);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return -1;
        int score = 10;
        LinkProperties lp = connectivity.getLinkProperties(n);
        if (lp != null) {
            for (LinkAddress la : lp.getLinkAddresses()) {
                InetAddress a = la.getAddress();
                if (a != null && a.getHostAddress() != null
                        && a.getHostAddress().startsWith("192.168.2.")) score = 100;
            }
            for (RouteInfo r : lp.getRoutes()) {
                InetAddress gw = r.getGateway();
                if (gw != null && "192.168.2.1".equals(gw.getHostAddress()))
                    score = Math.max(score, 90);
            }
        }
        return score;
    }

    private Datalink.SocketBinder socketBinderFor(final Network net) {
        return new Datalink.SocketBinder() {
            @Override public void bind(Socket socket) throws IOException { net.bindSocket(socket); }
            @Override public void bind(DatagramSocket socket) throws IOException { net.bindSocket(socket); }
        };
    }

    /** "当前 Wi-Fi：名称，本机 IP，网关" for one network; SSID may be unknown. */
    private String describeNetwork(Network network) {
        StringBuilder sb = new StringBuilder();
        String name = wifiSsid(network);
        sb.append("当前 Wi-Fi：").append(name != null ? name : "（名称未知）");
        LinkProperties lp = connectivity.getLinkProperties(network);
        String ip = null, gateway = null;
        if (lp != null) {
            for (LinkAddress la : lp.getLinkAddresses()) {
                InetAddress a = la.getAddress();
                if (a != null && a.getHostAddress() != null && a.getHostAddress().contains(".")) {
                    ip = a.getHostAddress();
                    if (ip.startsWith("192.168.2.")) break;
                }
            }
            for (RouteInfo r : lp.getRoutes()) {
                InetAddress gw = r.getGateway();
                if (gw != null && gw.getHostAddress() != null && gw.getHostAddress().contains(".")) {
                    gateway = gw.getHostAddress();
                    if ("192.168.2.1".equals(gateway)) break;
                }
            }
        }
        sb.append("，IP ").append(ip != null ? ip : "未知");
        sb.append("，网关 ").append(gateway != null ? gateway : "未知");
        if (ssid != null) sb.append("\n相机 Wi-Fi 应为：").append(ssid);
        return sb.toString();
    }

    private String describeCurrentWifi() {
        Network n = findCameraNetwork();
        if (n != null) return describeNetwork(n);
        String name = wifiSsid(null);
        return "当前 Wi-Fi：" + (name != null ? name : "（未连接/名称未知）")
                + (ssid != null ? "\n相机 Wi-Fi 应为：" + ssid : "");
    }

    /** Explicit "you are on the wrong Wi-Fi" hint when not on 192.168.2.x. */
    private String wrongWifiHint() {
        String name = wifiSsid(null);
        String shown = name != null ? "「" + name + "」" : "";
        // Judged by subnet/gateway/saved SSID only — the camera's Wi-Fi name
        // follows the (renamable) device name, so never judge by name prefix.
        return "当前网络不在相机网段 192.168.2.x，连的可能不是相机 Wi-Fi" + shown
                + "。请连接相机 Wi-Fi"
                + (ssid != null ? "「" + ssid + "」" : "（名称见相机无线信息，改过设备名就不是 OsmoNano 开头）")
                + "。";
    }

    private String wifiSsid(Network network) {
        try {
            if (network != null && Build.VERSION.SDK_INT >= 31) {
                NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
                if (caps != null && caps.getTransportInfo() instanceof WifiInfo) {
                    String s = cleanSsid(((WifiInfo) caps.getTransportInfo()).getSSID());
                    if (s != null) return s;
                }
            }
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) return cleanSsid(info.getSSID());
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String cleanSsid(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.startsWith("\"") && s.endsWith("\"") && s.length() > 1)
            s = s.substring(1, s.length() - 1);
        if (s.isEmpty() || "<unknown ssid>".equalsIgnoreCase(s)) return null;
        return s;
    }

    private void stopDatalink() {
        if (datalink != null) { datalink.stop(); datalink = null; }
    }

    private final Datalink.Listener datalinkListener = new Datalink.Listener() {
        @Override public void onAccessUnit(byte[] au, boolean keyframe, int codec) {
            decoder.feed(au, keyframe, codec);
            if (keyframe && wantConnected && !streaming) {
                // Belt and braces with the decoder's first-frame callback:
                // video is flowing, so the waiting overlay must go.
                ui.post(() -> markStreaming());
            }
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
                showCenter("已连接相机（端口 "
                        + (datalink != null ? datalink.activePort() : 9004)
                        + "），等待实时画面…", false); });
        }
        @Override public void onPortConnected(int port) {
            prefs().edit().putInt("datalinkPort", port).apply();
            android.util.Log.i("NanoWatch", "已保存数据端口 " + port);
        }
        @Override public void onAttempt(int cycle, int maxCycles) {
            ui.post(() -> {
                if (wantConnected && !streaming && !scanning)
                    showCenter("Wi-Fi 已连接，等待相机就绪…"
                            + (connectRound > 1 || cycle > 1
                                ? "\n正在连接…第 " + connectRound + " 次尝试"
                                  + (cycle > 1 ? "（内部第 " + cycle + "/" + maxCycles + " 轮）" : "")
                                : ""), false);
            });
        }
        @Override public void onSessionFailed(String reason) {
            ui.post(() -> onDatalinkFailed(reason));
        }
        @Override public void onLog(String msg) { android.util.Log.i("NanoWatch", msg); }
        @Override public void onDiagnostics(String diag) {
            datalinkDiag = diag;
            ui.post(() -> refreshDiag());
        }
    };

    private void onDatalinkFailed(String reason) {
        if (!wantConnected || scanning) return;
        streaming = false;
        reconnectAttempts++;
        updateStatus(); updateButtons();
        if (streamedOnce) {
            // Was streaming, now disconnected: no auto-reconnect (1.5).
            showManualGate("连接已断开：" + reason
                    + "\n\n点「已连上，继续」重新连接");
            return;
        }
        // Inside the attempt Sam tapped: internal rounds keep trying
        // (re-join / BLE re-wake / re-poke, 2 s -> 7001 -> 9004).
        scheduleConnectRetry(reason);
    }

    private void tickWatchdog() {
        if (recordState == 2) updateStatus();
        if (scanning || !wantConnected) return;
        if (awaitingCameraNetwork && SessionPolicy.mayAutoConnectCamera(connectAttemptActive, streamedOnce)
                && !BuildVariant.MANUAL_WIFI
                && awaitingSince > 0
                && System.currentTimeMillis() - awaitingSince > 25000) {
            awaitingSince = System.currentTimeMillis();
            scheduleConnectRetry("等待相机 Wi-Fi 出现超时");
            return;
        }
        // Roaming check: bound network gone / no longer on camera subnet.
        if ((streaming || datalink != null) && boundNetwork != null
                && cameraNetworkScore(boundNetwork) < 90
                && cameraNetworkScore(findCameraNetwork()) < 90) {
            if (SessionPolicy.shouldReturnToManualGate(streamedOnce, connectAttemptActive)) {
                showManualGate("连接已断开（Wi-Fi 被系统切换）。\n\n"
                        + "重新连上相机 Wi-Fi 后，点「已连上，继续」");
            } else {
                triggerWifiRecovery();
            }
            return;
        }
        if (datalink == null || !datalink.ready) return;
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
                // Was streaming: stop at the manual gate (1.5).
                showManualGate("画面长时间无更新，连接已断开。\n\n"
                        + "点「已连上，继续」重新连接");
            }
        } else if (!streaming && datalink.lastPacketAt > 0
                && now - datalink.lastPacketAt > 8000) {
            if (streamedOnce) {
                showManualGate("相机长时间无回应，连接已断开。\n\n"
                        + "点「已连上，继续」重新连接");
            } else if (connectAttemptActive) {
                showCenter("相机长时间无回应，正在自动重连…", true);
                scheduleConnectRetry("相机长时间无回应");
            }
        }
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

    // ---------------------------------------------------------------- port scan

    /**
     * "扫描端口连接": try every port on the camera until one answers the
     * datalink handshake. Only ever probes 192.168.2.1, and only after the
     * watch is on the camera Wi-Fi subnet — otherwise it would scan the
     * wrong network entirely.
     */
    private void startPortScan() {
        if (scanning) return;
        stopDatalink();
        Network network = cameraNetworkScore(boundNetwork) >= 90
                ? boundNetwork : findCameraNetwork();
        if (network == null || cameraNetworkScore(network) < 90) {
            setNetworkDiag(describeCurrentWifi());
            showManualGate("扫描前请先连上相机 Wi-Fi。\n\n" + wrongWifiHint()
                    + "\n连上后回来点「扫描端口连接」。"
                    + "\n（扫描只针对相机 192.168.2.1）");
            return;
        }
        wantConnected = true;
        manualGate = false;
        connectAttemptActive = true;
        streamedOnce = false;
        streaming = false;
        reconnectAttempts = 0;
        acquireWifiLock();
        scanNetwork = network;
        boundNetwork = network;
        boolean bound = connectivity.bindProcessToNetwork(network);
        setNetworkDiag(describeNetwork(network) + "\n进程绑定：" + (bound ? "成功"
                : "失败（将逐套接字绑定）"));
        scanning = true;
        updateStatus(); updateButtons();
        showScanning("正在扫描相机端口…\n只扫描相机 192.168.2.1\n"
                + "先试已知端口，再逐个试全部端口，\n找到能握手的就自动连接");
        scanner = new PortScanner(socketBinderFor(network), scanListener);
        scanThread = new Thread(scanner::run, "portscan");
        scanThread.setDaemon(true);
        scanThread.start();
    }

    private void showScanning(String message) {
        cancelAutoHide();
        controlsVisible = true;
        titleText.setVisibility(View.GONE);
        subtitleText.setVisibility(View.GONE);
        centerText.setText(message);
        centerPanel.setVisibility(View.VISIBLE);
        wifiSettingsBtn.setVisibility(View.GONE);
        manualContinueBtn.setVisibility(View.GONE);
        scanBtn.setVisibility(View.GONE);
        cancelScanBtn.setVisibility(View.VISIBLE);
        refreshDiag();
        applyControlsVisibility();
    }

    private void cancelPortScan() {
        if (!scanning) return;
        showScanning("正在取消扫描…");
        stopPortScan();
    }

    private void stopPortScan() {
        if (scanner != null) { scanner.stop(); scanner = null; }
    }

    private static String formatPorts(List<Integer> ports) {
        if (ports.isEmpty()) return "无";
        StringBuilder sb = new StringBuilder();
        int shown = Math.min(ports.size(), 24);
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append(", ");
            sb.append(ports.get(i));
        }
        if (ports.size() > shown) sb.append(" …共 ").append(ports.size()).append(" 个");
        return sb.toString();
    }

    private final PortScanner.Listener scanListener = new PortScanner.Listener() {
        @Override public void onProgress(int stage, int scanned, int total,
                                         List<Integer> candidates,
                                         List<Integer> openTcpPorts) {
            String stageName = stage == 1 ? "阶段一：已知端口"
                    : stage == 2 ? "阶段二：UDP 全端口" : "阶段三：TCP 全端口";
            String text = "正在扫描相机端口（只扫 192.168.2.1）\n"
                    + stageName + "\n已扫 " + scanned + "/" + total
                    + "\n候选端口：" + formatPorts(candidates)
                    + (stage == 3 ? "\n开放 TCP 端口：" + formatPorts(openTcpPorts) : "");
            ui.post(() -> { if (scanning) showScanning(text); });
        }
        @Override public void onFound(int port) {
            ui.post(() -> {
                scanning = false;
                scanner = null;
                prefs().edit().putInt("datalinkPort", port).apply();
                toast("找到相机数据端口 " + port);
                showCenter("找到能握手的端口：" + port
                        + "\n已保存，下次连接优先用这个端口。\n正在打开实时画面…", false);
                updateStatus(); updateButtons();
                startDatalink(scanNetwork);
            });
        }
        @Override public void onFinished(boolean cancelled, List<Integer> candidates,
                                         List<Integer> openTcpPorts, String message) {
            ui.post(() -> {
                scanning = false;
                scanner = null;
                showManualGate(message
                        + "\n\n候选端口（有回应）：" + formatPorts(candidates)
                        + "\n开放 TCP 端口：" + formatPorts(openTcpPorts));
            });
        }
        @Override public void onLog(String msg) { android.util.Log.i("NanoWatch", msg); }
    };

    private void disconnectAll(String message) {
        wantConnected = false;
        connectAttemptActive = false;
        streamedOnce = false;
        manualGate = false;
        recoveryGeneration++;
        ipWaitGeneration++;
        retryPending = false;
        awaitingCameraNetwork = false;
        releaseWifiLock();
        streaming = false;
        cancelAutoHide();
        controlsVisible = true;
        decoder.resetFirstFrame();
        stopPortScan();
        stopDatalink();
        if (ble != null) { ble.close(); ble = null; }
        releaseWifiCallback();
        batteryPercent = -1; recordState = 0;
        networkDiag = ""; datalinkDiag = "";
        showCenter(message + "\n\n点「连接相机」可重新连接", false, true);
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
        recoveryGeneration++;
        ipWaitGeneration++;
        releaseWifiLock();
        if (monitorCallback != null) {
            try { connectivity.unregisterNetworkCallback(monitorCallback); }
            catch (Exception ignored) {}
            monitorCallback = null;
        }
        stopPortScan();
        stopDatalink();
        if (ble != null) ble.close();
        releaseWifiCallback();
        if (decoder != null) decoder.stop();
        super.onDestroy();
    }
}
