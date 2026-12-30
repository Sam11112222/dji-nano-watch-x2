package com.sam11112222.nanowatch;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.SparseArray;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * BLE side: scan for Osmo Nano (manufacturer id 0x08AA, model 0x19, or name OsmoNano-*),
 * GATT fff4/fff5, MTU 500, arm with 01 00 on fff4, session wake, pair (approve "OSMO"
 * on the camera / Vision Dock first time), wake camera, read Wi-Fi SSID/password,
 * keepalive every second while connected. The session wake (00/2B) + wake (53/10)
 * bring the camera AP up; 07/47 ConnectToWiFi is deliberately NOT sent — it is not
 * part of DJI Mimo's flow and the osmosis project found it correlated with the
 * camera dropping the link, so it stays a last-resort fallback we do not need here
 * because credentials are read over BLE first.
 */
@SuppressLint("MissingPermission") // permissions are requested by the Activity before use
public final class BleLink {
    public interface Listener {
        void onStage(String stage);
        void onCredentials(String deviceName, String address, String ssid, String password);
        void onError(String message);
        void onLog(String msg);
    }

    private static final UUID SERVICE = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_CONTROL = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_DATA = UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int DJI_COMPANY_ID = 0x08AA;
    private static final int MODEL_NANO = 0x19;

    private final Context context;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Duml.FrameReader readerControl = new Duml.FrameReader();
    private final Duml.FrameReader readerData = new Duml.FrameReader();
    private final AtomicBoolean finished = new AtomicBoolean(false);

    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic charControl, charData;
    private String deviceName = "", deviceAddress = "", ssid, password;
    private Integer pairStatus = null;
    private boolean paired = false, refused = false, credentialsSent = false;
    private long pairingSentAt = 0;
    private int pairingRetries = 0;
    private String preferredAddress;

    public BleLink(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public void start(String preferredAddress) {
        this.preferredAddress = preferredAddress;
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) { fail("这块手表没有蓝牙硬件"); return; }
        if (!adapter.isEnabled()) { fail("蓝牙没开：请先在手表设置里打开蓝牙"); return; }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { fail("蓝牙扫描不可用，请确认蓝牙已打开"); return; }
        listener.onStage("正在寻找 Osmo Nano…\n请确认相机已开机，且手机 DJI Mimo 已关闭");
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        try { scanner.startScan(null, settings, scanCallback); }
        catch (Exception e) { fail("蓝牙扫描启动失败：" + e.getMessage()); return; }
        handler.postDelayed(() -> {
            if (!finished.get() && gatt == null)
                fail("没找到 Osmo Nano。\n请确认：相机已开机并在手表附近、手机 DJI Mimo 已关闭、相机没有连着别的设备");
        }, 20000);
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult result) {
            if (finished.get() || gatt != null) return;
            BluetoothDevice device = result.getDevice();
            ScanRecord record = result.getScanRecord();
            String name = record != null && record.getDeviceName() != null
                    ? record.getDeviceName() : device.getName();
            boolean isNano = false;
            if (record != null) {
                SparseArray<byte[]> mfr = record.getManufacturerSpecificData();
                byte[] data = mfr.get(DJI_COMPANY_ID);
                if (data != null && data.length >= 2 && (data[0] & 0xFF) == MODEL_NANO) isNano = true;
            }
            if (name != null && name.startsWith("OsmoNano")) isNano = true;
            if (!isNano) return;
            if (preferredAddress != null && !preferredAddress.equalsIgnoreCase(device.getAddress())
                    && name == null) return;
            deviceName = name != null ? name : "Osmo Nano";
            deviceAddress = device.getAddress();
            listener.onLog("找到相机 " + deviceName + " " + deviceAddress);
            stopScan();
            listener.onStage("找到 " + deviceName + "，正在蓝牙连接…");
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        }

        @Override public void onScanFailed(int errorCode) {
            fail("蓝牙扫描失败（错误码 " + errorCode + "）。请确认已授予蓝牙/定位权限");
        }
    };

    private void stopScan() {
        if (scanner != null) {
            try { scanner.stopScan(scanCallback); } catch (Exception ignored) {}
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                listener.onLog("BLE 已连接，请求 MTU 500");
                if (!g.requestMtu(500)) g.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (!finished.get() && !credentialsSent)
                    fail("蓝牙连接断开（status=" + status + "）。请靠近相机后重试");
            }
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            listener.onLog("MTU=" + mtu);
            g.discoverServices();
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService service = g.getService(SERVICE);
            if (service == null) { fail("相机蓝牙服务 fff0 不存在，可能不是 Osmo Nano"); return; }
            charControl = service.getCharacteristic(CHAR_CONTROL);
            charData = service.getCharacteristic(CHAR_DATA);
            if (charControl == null || charData == null) { fail("相机蓝牙特征 fff4/fff5 不完整"); return; }
            enableNotify(g, charControl);
            handler.postDelayed(() -> enableNotify(g, charData), 250);
            handler.postDelayed(BleLink.this::armAndPair, 600);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic c, byte[] value) {
            Duml.FrameReader reader = CHAR_CONTROL.equals(c.getUuid()) ? readerControl : readerData;
            for (Duml.Message m : reader.feed(value)) handle(m);
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            onCharacteristicChanged(g, c, c.getValue());
        }
    };

    private void enableNotify(BluetoothGatt g, BluetoothGattCharacteristic c) {
        g.setCharacteristicNotification(c, true);
        BluetoothGattDescriptor d = c.getDescriptor(CCCD);
        if (d != null) {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            } else {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(d);
            }
        }
    }

    private void armAndPair() {
        if (finished.get() || gatt == null) return;
        // Arm: write 01 00 to the fff4 characteristic value, with response.
        writeChar(charControl, new byte[]{0x01, 0x00}, true);
        handler.postDelayed(() -> {
            send(new Duml.Message(Duml.ADDR_APP, Duml.ADDR_SESSION, 0x802B,
                    Duml.FLAG_REQUEST, 0x00, 0x2B, new byte[]{0x04, 0x00}));
            handler.postDelayed(this::sendPairing, 150);
        }, 250);
    }

    private void sendPairing() {
        pairingSentAt = System.currentTimeMillis();
        send(Duml.pairingMessage());
        listener.onStage("已发送配对请求…\n第一次连接时，请在相机/Vision Dock 屏幕上确认「OSMO」");
        handler.postDelayed(this::pairingWatchdog, 2500);
    }

    private void pairingWatchdog() {
        if (finished.get() || paired) return;
        if (refused) { fail("配对被拒绝或确认超时。请重新连接，并在相机屏幕上点确认"); return; }
        if (pairStatus == null && pairingRetries < 2) {
            pairingRetries++;
            listener.onLog("配对无回应，重发（" + pairingRetries + "）");
            send(Duml.pairingMessage());
            handler.postDelayed(this::pairingWatchdog, 2500);
            return;
        }
        if (System.currentTimeMillis() - pairingSentAt > 90000) {
            fail("配对超时：90 秒内没有在相机上确认。请重试并在相机/Vision Dock 上确认「OSMO」");
            return;
        }
        handler.postDelayed(this::pairingWatchdog, 2000);
    }

    private void onPaired() {
        if (paired) return;
        paired = true;
        listener.onLog("配对完成，唤醒相机并读取 Wi-Fi 信息");
        listener.onStage("配对成功，正在读取相机 Wi-Fi 信息…");
        handler.postDelayed(() -> {
            send(new Duml.Message(Duml.ADDR_APP, Duml.ADDR_WAKE, 0x8053,
                    Duml.FLAG_REQUEST, 0x53, 0x10, new byte[4]));
            startKeepalive();
            askCredentials(1);
        }, 150);
    }

    private void startKeepalive() {
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (finished.get()) return;
                send(new Duml.Message(Duml.ADDR_APP, Duml.ADDR_SESSION, 0x802B,
                        Duml.FLAG_REQUEST, 0x00, 0x2B, new byte[]{0x01, 0x01}));
                handler.postDelayed(this, 1000);
            }
        }, 1000);
    }

    private void askCredentials(int attempt) {
        if (finished.get() || credentialsSent) return;
        handler.postDelayed(() -> {
            if (ssid == null) send(new Duml.Message(Duml.ADDR_APP, Duml.ADDR_WIFI, 0x8007,
                    Duml.FLAG_REQUEST, 0x07, 0x07, new byte[0]));
            handler.postDelayed(() -> {
                if (password == null) send(new Duml.Message(Duml.ADDR_APP, Duml.ADDR_WIFI, 0x800E,
                        Duml.FLAG_REQUEST, 0x07, 0x0E, new byte[0]));
            }, 500);
        }, 700);
        handler.postDelayed(() -> {
            if (credentialsSent || finished.get()) return;
            if (ssid != null && password != null) { deliverCredentials(); return; }
            if (attempt < 3) askCredentials(attempt + 1);
            else fail("相机没有发来 Wi-Fi 名称/密码。\n可能原因：相机未激活、固件状态异常，或已被手机 App 占用。请关闭 DJI Mimo 后重试");
        }, 4500);
    }

    private void deliverCredentials() {
        if (credentialsSent) return;
        credentialsSent = true;
        // No 07/47 ConnectToWiFi here: not in Mimo's flow and linked to link drops
        // (see class comment). Session wake + 53/10 already woke the camera/AP;
        // just give the AP a moment before the Activity joins it.
        listener.onLog("已取得 Wi-Fi：" + ssid + "（不发送 07/47）");
        handler.postDelayed(() ->
                listener.onCredentials(deviceName, deviceAddress, ssid, password), 600);
    }

    private void handle(Duml.Message m) {
        if (m.needsReply()) {
            // Answer the camera's own requests or it drops the link.
            byte[] payload = (m.cmdSet == 0x00 && m.cmdId == 0x81)
                    ? Duml.appInfoReply() : m.payload;
            send(m.answer(payload, 0xC0, Duml.ADDR_APP));
            if (m.cmdSet == 0x07 && m.cmdId == 0x46) approval(m.payload);
            return;
        }
        if (m.cmdSet == 0x07 && m.cmdId == 0x45 && m.payload.length >= 2) {
            pairStatus = m.payload[1] & 0xFF;
            listener.onLog("配对状态 0x" + Integer.toHexString(pairStatus));
            if (pairStatus == 0x01) onPaired();
            else if (pairStatus == 0x02)
                listener.onStage("请在相机/Vision Dock 屏幕上确认「OSMO」配对…");
            else if (pairStatus == 0x06)
                fail("相机忙，请稍等几秒后重新连接");
        } else if (m.cmdSet == 0x07 && m.cmdId == 0x46) {
            approval(m.payload);
        } else if (m.cmdSet == 0x07 && (m.cmdId == 0x07 || m.cmdId == 0x0E)) {
            credential(m.cmdId, m.payload);
        }
    }

    private void approval(byte[] payload) {
        if (payload.length > 0 && payload[0] == 0x01) onPaired();
        else refused = true;
    }

    private void credential(int cmdId, byte[] payload) {
        if (payload.length < 2) return;
        int len = payload[1] & 0xFF;
        if (len == 0 || 2 + len > payload.length) return;
        String value = new String(payload, 2, len, StandardCharsets.UTF_8);
        if (cmdId == 0x07) ssid = value; else password = value;
        if (ssid != null && password != null) deliverCredentials();
    }

    private void send(Duml.Message m) {
        if (charData != null) writeChar(charData, m.encode(), false);
    }

    @SuppressWarnings("deprecation")
    private void writeChar(BluetoothGattCharacteristic c, byte[] value, boolean withResponse) {
        if (gatt == null || c == null) return;
        int type = withResponse ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(c, value, type);
        } else {
            c.setWriteType(type);
            c.setValue(value);
            gatt.writeCharacteristic(c);
        }
    }

    private void fail(String message) {
        if (finished.compareAndSet(false, true)) {
            stopScan();
            listener.onError(message);
        }
    }

    public void close() {
        finished.set(true);
        stopScan();
        handler.removeCallbacksAndMessages(null);
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) {}
            gatt = null;
        }
    }
}
