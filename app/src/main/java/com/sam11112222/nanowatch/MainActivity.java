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
    private TextView statusBar, centerText, diagText;
    private ScrollView centerScroll;
    private LinearLayout centerPanel, bottomBar;
    private Button primaryBtn, recordBtn, wifiSettingsBtn, manualContinueBtn;
    private Button scanBtn, cancelScanBtn;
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
    private Network boundNetwork;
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
        b.setText(label); b.setTextSize(14);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(0xCC1F6FEB);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(6, 4, 6, 4);
        b.setLayoutParams(lp);
        b.setPadding(16, 8, 16, 8);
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
        centerPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        centerPanel.setPadding(8, 4, 8, 4);
        centerText = text("", 15, Color.WHITE);
        centerText.setLineSpacing(3, 1.08f);
        centerScroll = new ScrollView(this);
        centerScroll.setFillViewport(true);
        centerScroll.addView(centerText, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        centerPanel.addView(centerScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        diagText = text("", 11, 0xFF9ECBFF);
        diagText.setLineSpacing(2, 1.05f);
        diagText.setVisibility(View.GONE);
        centerPanel.addView(diagText, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        wifiSettingsBtn = button("打开 Wi-Fi 设置");
        wifiSettingsBtn.setVisibility(View.GONE);
        wifiSettingsBtn.setOnClickListener(v -> openWifiSettings());
        centerPanel.addView(wifiSettingsBtn);
        manualContinueBtn = button("已连上，继续");
        manualContinueBtn.setVisibility(View.GONE);
        manualContinueBtn.setOnClickListener(v -> { wantConnected = true; startDatalink(); });
        centerPanel.addView(manualContinueBtn);
        scanBtn = button("扫描端口连接");
        scanBtn.setVisibility(View.GONE);
        scanBtn.setOnClickListener(v -> startPortScan());
        centerPanel.addView(scanBtn);
        cancelScanBtn = button("取消扫描");
        cancelScanBtn.setVisibility(View.GONE);
        cancelScanBtn.setOnClickListener(v -> cancelPortScan());
        centerPanel.addView(cancelScanBtn);
        // Keep the panel inside the round screen's safe area and clear of the
        // bottom bar: side margins ~12% of a 466px screen, top below the status
        // bar, bottom reserved for the bottom buttons so nothing overlaps.
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        cp.leftMargin = 58; cp.rightMargin = 58;
        cp.topMargin = 66; cp.bottomMargin = 104;
        root.addView(centerPanel, cp);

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
        bp.bottomMargin = 20;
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
        showCenter(message, showWifiButtons, false);
    }

    private void showCenter(String message, boolean showWifiButtons, boolean showScanButton) {
        centerText.setText(message);
        centerPanel.setVisibility(View.VISIBLE);
        wifiSettingsBtn.setVisibility(showWifiButtons ? View.VISIBLE : View.GONE);
        manualContinueBtn.setVisibility(showWifiButtons ? View.VISIBLE : View.GONE);
        scanBtn.setVisibility(showScanButton ? View.VISIBLE : View.GONE);
        cancelScanBtn.setVisibility(View.GONE);
        // The centre Wi-Fi buttons and the bottom bar would overlap on the
        // round screen; show only one set at a time.
        bottomBar.setVisibility(showWifiButtons || showScanButton || !controlsVisible
                ? View.GONE : View.VISIBLE);
        refreshDiag();
        centerScroll.post(() -> centerScroll.scrollTo(0, 0));
    }

    private void hideCenter() {
        centerPanel.setVisibility(View.GONE);
        bottomBar.setVisibility(controlsVisible ? View.VISIBLE : View.GONE);
    }

    private void refreshDiag() {
        StringBuilder sb = new StringBuilder();
        if (!networkDiag.isEmpty()) sb.append(networkDiag);
        if (!datalinkDiag.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(datalinkDiag);
        }
        diagText.setText(sb.toString());
        diagText.setVisibility(sb.length() > 0 ? View.VISIBLE : View.GONE);
    }

    private void setNetworkDiag(String diag) {
        networkDiag = diag;
        android.util.Log.i("NanoWatch", diag.replace('\n', ' '));
        ui.post(this::refreshDiag);
    }

    private void showIdle() {
        SharedPreferences prefs = prefs();
        String saved = prefs.getString("cameraName", null);
        if (ssid == null) ssid = prefs.getString("ssid", null);
        if (wifiPassword == null) wifiPassword = prefs.getString("wifiPassword", null);
        if (BuildVariant.MANUAL_WIFI) {
            showCenter("Nano 取景器（手动 Wi-Fi 版）\n\n"
                    + "1. 先让相机开机，并关闭手机 DJI Mimo\n"
                    + "2. 在手表 Wi-Fi 设置里连接相机热点\n"
                    + "   （名称以相机无线信息为准，改过设备名\n"
                    + "    就不是 OsmoNano 开头；密码在相机\n"
                    + "    设置/说明书中，或先用直连版获取）\n"
                    + "3. 回到这里点「连接相机」", true, true);
        } else if (saved != null) {
            int savedPort = prefs.getInt("datalinkPort", 0);
            showCenter("Nano 取景器\n\n上次相机：" + saved + "\n点「连接相机」一键重连"
                    + (savedPort > 0 ? "\n已保存数据端口：" + savedPort : "")
                    + "\n\n请确认相机已开机、手机 DJI Mimo 已关闭", false, true);
        } else {
            showCenter("Nano 取景器\n\n点「连接相机」后将通过蓝牙寻找\nOsmo Nano 并自动连接其 Wi-Fi\n\n"
                    + "请确认相机已开机、手机 DJI Mimo 已关闭", false, true);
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
                boolean bound = connectivity.bindProcessToNetwork(network);
                String info = describeNetwork(network);
                setNetworkDiag(info + "\n进程绑定相机 Wi-Fi：" + (bound ? "成功"
                        : "失败（系统拒绝，常见原因：VPN/防火墙类应用不允许绕过；"
                        + "将改用逐套接字绑定继续尝试）"));
                ui.post(() -> {
                    if (!wantConnected) return;
                    showCenter("Wi-Fi 已连接，正在打开实时画面…", false);
                    startDatalink(network);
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
        if (network == null) {
            String current = describeCurrentWifi();
            setNetworkDiag(current);
            showCenter("没检测到相机 Wi-Fi 网络。\n\n" + wrongWifiHint()
                    + "\n请先在 Wi-Fi 设置里连接相机热点"
                    + (ssid != null ? "「" + ssid + "」" : "（名称见相机无线信息）")
                    + "，再回来点「已连上，继续」", true);
            return;
        }
        boolean bound = connectivity.bindProcessToNetwork(network);
        boundNetwork = network;
        String info = describeNetwork(network);
        boolean onCameraSubnet = info.contains("192.168.2.");
        setNetworkDiag(info + "\n进程绑定：" + (bound ? "成功"
                : "失败（将逐套接字绑定）")
                + (onCameraSubnet ? "" : "\n⚠ 不在相机网段 192.168.2.x"));
        if (!onCameraSubnet) {
            showCenter(wrongWifiHint() + "\n\n仍将尝试连接，但多半收不到画面。\n"
                    + "请连接相机热点"
                    + (ssid != null ? "「" + ssid + "」" : "（名称见相机无线信息）")
                    + " 后点「已连上，继续」", true);
            // Fall through and try anyway: the user may know better, and the
            // diagnostics will show exactly what happened.
        } else {
            showCenter("正在连接相机（192.168.2.1）…", false);
        }
        stopDatalink();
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
        if (!wantConnected) return;
        streaming = false;
        reconnectAttempts++;
        updateStatus(); updateButtons();
        if (reconnectAttempts <= 3) {
            showCenter("连接中断：" + reason + "\n\n正在自动重连（第 " + reconnectAttempts + " 次）…", true, true);
            ui.postDelayed(() -> { if (wantConnected) startDatalink(); }, 1500L * reconnectAttempts);
        } else if (!BuildVariant.MANUAL_WIFI && ssid != null) {
            showCenter("多次重连失败：" + reason
                    + "\n\n请确认相机开机、手机 DJI Mimo 已关闭。\n可手动连接 Wi-Fi 后继续：\n"
                    + "名称：" + ssid + "\n密码：" + wifiPassword, true, true);
            reconnectAttempts = 0;
        } else {
            showCenter("连接失败：" + reason
                    + "\n\n" + wrongWifiHint()
                    + "\n确认连上相机热点、手机 DJI Mimo 已关闭后，点「已连上，继续」", true, true);
            reconnectAttempts = 0;
        }
    }

    private void tickWatchdog() {
        if (scanning || !wantConnected || datalink == null || !datalink.ready) return;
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
            showCenter("扫描前请先连上相机 Wi-Fi。\n\n" + wrongWifiHint()
                    + "\n连上后回来点「扫描端口连接」。"
                    + "\n（扫描只针对相机 192.168.2.1）", true, true);
            return;
        }
        wantConnected = true;
        streaming = false;
        reconnectAttempts = 0;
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
        centerText.setText(message);
        centerPanel.setVisibility(View.VISIBLE);
        wifiSettingsBtn.setVisibility(View.GONE);
        manualContinueBtn.setVisibility(View.GONE);
        scanBtn.setVisibility(View.GONE);
        cancelScanBtn.setVisibility(View.VISIBLE);
        bottomBar.setVisibility(View.GONE);
        refreshDiag();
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
                showCenter(message
                        + "\n\n候选端口（有回应）：" + formatPorts(candidates)
                        + "\n开放 TCP 端口：" + formatPorts(openTcpPorts),
                        true, true);
                updateStatus(); updateButtons();
            });
        }
        @Override public void onLog(String msg) { android.util.Log.i("NanoWatch", msg); }
    };

    private void disconnectAll(String message) {
        wantConnected = false;
        streaming = false;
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
        stopPortScan();
        stopDatalink();
        if (ble != null) ble.close();
        releaseWifiCallback();
        if (decoder != null) decoder.stop();
        super.onDestroy();
    }
}
