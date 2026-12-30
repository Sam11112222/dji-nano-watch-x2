package com.sam11112222.nanowatch;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * One UDP datalink session with the camera (192.168.2.1:9004) after the TCP 7001 poke.
 * Sends acks every 25 ms, resends unacknowledged data packets, answers the camera's own
 * requests, delivers access units and status pushes. Nano live-view sequence:
 * register 00/81, live-view source 02/09, start transmitting 09/A8 -> 0x41.
 */
public final class Datalink {
    public interface Listener {
        void onAccessUnit(byte[] au, boolean keyframe, int codec);
        void onCameraStatus(int recordState, int captureMode, int elapsedSec, int remainSec);
        void onBattery(int percent);
        void onCommandReply(int cmdSet, int cmdId, int resultCode);
        void onSessionReady();
        void onSessionFailed(String reason);
        void onLog(String msg);
        /** Small-print diagnostics for the watch screen (bind/poke/port/packets). */
        default void onDiagnostics(String diag) {}
        /** Handshake succeeded on this port; the app saves it for next time. */
        default void onPortConnected(int port) {}
        /** Internal connect cycle (re-poke + re-handshake), 1-based. */
        default void onAttempt(int cycle, int maxCycles) {}
    }

    /**
     * Binds sockets to the camera Wi-Fi network. Implemented by the Activity with
     * android.net.Network.bindSocket, which is more reliable than process binding
     * alone (bindProcessToNetwork can silently return false, e.g. under a VPN)
     * and throws with a concrete error. Kept as an interface so this class stays
     * pure Java and unit-testable on a desktop JVM.
     */
    public interface SocketBinder {
        void bind(Socket socket) throws IOException;
        void bind(DatagramSocket socket) throws IOException;
    }

    public static final String CAMERA_HOST = "192.168.2.1";
    private static final int POKE_PORT = 7001;
    private static final int DATALINK_PORT = 9004;
    /** Alternate datalink port of some rebadged models (no TCP poke). */
    private static final int ALT_DATALINK_PORT = 10004;
    private static final String[] STATUS_TOPICS = {
            "cam_expo_param", "cam_image_effect", "cam_lapse_param", "cam_lens_state"};

    private final Listener listener;
    private final String hostName;
    private SocketBinder socketBinder;
    /** Port found by an earlier port scan; tried before 9004/10004. */
    private int preferredPort = 0;
    private volatile int activePort = DATALINK_PORT;
    public volatile int packetsReceived = 0;
    private volatile String pokeResult = "唤醒包未发送";
    private volatile String socketBindResult = "套接字未绑定（无网络对象）";
    private final int session = 0x1000 + new Random().nextInt(0xE000);
    private final int baseSeq = (0x1000 + new Random().nextInt(0xE000)) & 0xFFF8;

    private volatile boolean stopped = false;
    private DatagramSocket sock;
    private InetAddress host;
    private int linkSeq = 0, dataSeq = 0, dataCount = 0, messageSeq = 0xA000;
    private final int[] cursors = {0, 0, 0}; // video, data, extra
    private final List<Object[]> unacked = new ArrayList<>(); // {seq, packet, sentAtMs}
    private boolean acksSeen = false;
    private int ackedCursor = -1;
    private long lastAckAt = 0;
    private int resent = 0;
    public volatile long lastVideoAt = 0;
    public volatile long lastPacketAt = 0;
    public volatile boolean ready = false;
    private DatalinkProtocol.FrameAssembler assembler;
    private volatile String silenceReason = null;

    public Datalink(Listener listener) { this(listener, CAMERA_HOST); }

    /** Host override exists for the simulated-camera integration test. */
    public Datalink(Listener listener, String hostName) {
        this.listener = listener;
        this.hostName = hostName;
        cursors[1] = baseSeq; cursors[2] = baseSeq;
    }

    /** Bind every socket of this session to the camera Wi-Fi network. */
    public void setSocketBinder(SocketBinder binder) { this.socketBinder = binder; }

    /** Saved datalink port from a previous scan (0 = none, use 9004/10004). */
    public void setPreferredPort(int port) { this.preferredPort = port; }

    public int activePort() { return activePort; }

    private void emitDiagnostics() {
        String diag = "诊断：端口 " + activePort + "，已收包 " + packetsReceived
                + "\n" + pokeResult + "\n" + socketBindResult;
        listener.onDiagnostics(diag);
        listener.onLog(diag.replace('\n', ' '));
    }

    public static void poke() throws IOException { poke(CAMERA_HOST); }

    public static void poke(String hostName) throws IOException { poke(hostName, null); }

    public static void poke(String hostName, SocketBinder binder) throws IOException {
        poke(hostName, POKE_PORT, binder);
    }

    /** Poke a specific TCP port (port scan tries plausible open ports). */
    public static void poke(String hostName, int tcpPort, SocketBinder binder)
            throws IOException {
        try (Socket tcp = new Socket()) {
            if (binder != null) binder.bind(tcp);
            tcp.connect(new InetSocketAddress(hostName, tcpPort), 900);
            tcp.getOutputStream().write(Duml.pairingMessage().encode());
            tcp.getOutputStream().flush();
            Thread.sleep(250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void stop() {
        stopped = true;
        DatagramSocket s = sock;
        if (s != null) s.close();
    }

    public boolean isStopped() { return stopped; }

    /** Internal re-poke/re-handshake cycles before giving up to the UI. */
    static final int MAX_CYCLES = 3;
    /** Settle delay after Wi-Fi join/bind, before the TCP 7001 poke. */
    static final long POKE_DELAY_MS = 2000L;

    /** Blocking session loop; run on a worker thread. */
    public void run() {
        try {
            host = InetAddress.getByName(hostName);
            sock = new DatagramSocket();
            if (socketBinder != null) {
                try {
                    socketBinder.bind(sock);
                    socketBindResult = "套接字绑定相机 Wi-Fi：成功";
                } catch (IOException e) {
                    socketBindResult = "套接字绑定相机 Wi-Fi：失败 " + e.getMessage();
                    listener.onLog(socketBindResult);
                }
            }
            try { sock.setReceiveBufferSize(2 << 20); } catch (Exception ignored) {}
            sock.setSoTimeout(250);
            emitDiagnostics();
            // Saved scan port first, then 9004, then the alternate 10004
            // some rebadged models use (no poke needed there).
            int[] portOrder = PortScanner.datalinkPortOrder(preferredPort);
            boolean connected = false;
            StringBuilder tried = new StringBuilder();
            // One tap must not depend on the camera AP/DHCP/datalink all
            // being ready in the same instant: cycle re-poke + handshake a
            // few times with growing pauses. On the real watch the first
            // cycle often races the AP waking up and only a later one lands.
            for (int cycle = 1; cycle <= MAX_CYCLES && !stopped && !connected; cycle++) {
                listener.onAttempt(cycle, MAX_CYCLES);
                // Hard timing rule (Sam, from real-watch testing): after the
                // Wi-Fi is up and bound, wait a full 2 s for the camera to
                // be ready, THEN send the TCP 7001 poke, and only after the
                // poke send the UDP 9004 handshake. Never 9004 before or
                // alongside 7001. Every retry cycle keeps this order.
                try { Thread.sleep(POKE_DELAY_MS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (stopped) return;
                try {
                    poke(hostName, socketBinder);
                    pokeResult = "唤醒包 TCP 7001：成功";
                    listener.onLog("已发送唤醒包（TCP 7001，第 " + cycle + " 轮）");
                } catch (IOException e) {
                    pokeResult = "唤醒包 TCP 7001：失败 " + e.getMessage();
                    listener.onLog("唤醒包发送失败，继续尝试 UDP：" + e.getMessage());
                }
                emitDiagnostics();
                for (int i = 0; i < portOrder.length && !stopped; i++) {
                    int port = portOrder[i];
                    if (cycle == 1) {
                        if (tried.length() > 0) tried.append("、");
                        tried.append(port);
                    }
                    int attempts = cycle == 1 ? (i == 0 ? 16 : 8) : (i == 0 ? 12 : 6);
                    if (handshake(port, attempts)) { connected = true; break; }
                }
                if (!connected && cycle < MAX_CYCLES && !stopped)
                    listener.onLog("第 " + cycle + " 轮握手无回应，下一轮重新等就绪→7001→9004");
            }
            if (!connected) {
                if (stopped) return;
                activePort = portOrder[0];
                emitDiagnostics();
                throw new IOException("相机没有回应 UDP 握手（已试端口 " + tried
                        + "，已收包 " + packetsReceived + "）。" + pokeResult
                        + "。请看下方诊断：确认当前连的是相机 Wi-Fi（192.168.2.x 网段），"
                        + "且手机 DJI Mimo 已关闭；也可以点「扫描端口连接」"
                        + "把每一个端口都试一遍");
            }
            listener.onPortConnected(activePort);
            startLiveView();
            ready = true;
            listener.onSessionReady();
            Thread ack = new Thread(this::ackLoop, "datalink-ack");
            ack.setDaemon(true);
            ack.start();
            receiveLoop();
            if (!stopped) listener.onSessionFailed(silenceReason != null
                    ? silenceReason : "与相机的连接已断开");
        } catch (Exception e) {
            if (!stopped) listener.onSessionFailed(String.valueOf(e.getMessage()));
        } finally {
            ready = false;
            stopped = true;
            if (sock != null) sock.close();
        }
    }

    /** @return true when the camera answered the handshake on {@code port}. */
    private boolean handshake(int port, int attempts) {
        activePort = port;
        byte[] body = DatalinkProtocol.handshakeBody(baseSeq);
        byte[] buf = new byte[65535];
        for (int attempt = 0; attempt < attempts && !stopped; attempt++) {
            sendLink(DatalinkProtocol.PKT_HANDSHAKE, body);
            long deadline = System.currentTimeMillis() + 350;
            while (System.currentTimeMillis() < deadline && !stopped) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try { sock.receive(p); } catch (IOException timeout) { break; }
                packetsReceived++;
                lastPacketAt = System.currentTimeMillis();
                if (p.getLength() >= 8 && (buf[6] & 0xFF) == DatalinkProtocol.PKT_HANDSHAKE) {
                    linkSeq = dataSeq = (baseSeq + DatalinkProtocol.SEQ_STEP) & 0xFFFF;
                    listener.onLog("UDP 握手成功（端口 " + port + "）");
                    emitDiagnostics();
                    return true;
                }
            }
        }
        emitDiagnostics();
        return false;
    }

    private void startLiveView() {
        send(0x00, 0x81, Duml.registerPayload(), Duml.ADDR_CAMERA, Duml.FLAG_REQUEST);
        // Named status topics (same set osmo-client subscribes to on the Nano);
        // camera replies 00 subscribed / 01 no such topic, pushes arrive as 00/99.
        for (int i = 0; i < STATUS_TOPICS.length; i++) {
            send(0x00, 0x99, Duml.topicSubscription(STATUS_TOPICS[i], 0x6A00 + i),
                    Duml.ADDR_TOPICS, Duml.FLAG_REQUEST);
        }
        byte[] source = new byte[11]; source[10] = 0x03;
        send(0x02, 0x09, source, Duml.ADDR_CAMERA, Duml.FLAG_REQUEST);
        requestKeyframe();
        listener.onLog("已请求实时画面");
    }

    /** Re-ask for the live view; the Nano answers with a fresh keyframe. */
    public void requestKeyframe() {
        send(0x09, 0xA8, new byte[]{0, 4, 2, 0, 0, 0, 0, 0, 0, 0},
                Duml.ADDR_LIVEVIEW, Duml.FLAG_REQUEST);
    }

    /** Record start/stop (02/02) or photo shutter (02/01) — verified Nano commands. */
    public void record(boolean start) {
        send(0x02, 0x02, new byte[]{(byte) (start ? 1 : 0)}, Duml.ADDR_CAMERA, Duml.FLAG_REQUEST);
    }

    public void takePhoto() {
        send(0x02, 0x01, new byte[]{1}, Duml.ADDR_CAMERA, Duml.FLAG_REQUEST);
    }

    public synchronized int send(int cmdSet, int cmdId, byte[] payload, int receiver, int flags) {
        int seq = messageSeq;
        messageSeq = (messageSeq + 1) & 0xFFFF;
        sendData(new Duml.Message(Duml.ADDR_APP, receiver, seq, flags, cmdSet, cmdId, payload));
        return seq;
    }

    private synchronized void sendLink(int kind, byte[] body) {
        if (sock == null || sock.isClosed()) return;
        byte[] packet = DatalinkProtocol.linkPacket(kind, session, linkSeq, body);
        try { sock.send(new DatagramPacket(packet, packet.length, host, activePort)); }
        catch (IOException ignored) {}
        linkSeq = (linkSeq + DatalinkProtocol.SEQ_STEP) & 0xFFFF;
    }

    private synchronized void sendData(Duml.Message msg) {
        if (sock == null || sock.isClosed()) return;
        int seq = dataSeq;
        byte[] routing = DatalinkProtocol.routingHeader((seq - DatalinkProtocol.SEQ_STEP) & 0xFFFF, seq, dataCount);
        byte[] frame = msg.encode();
        byte[] body = new byte[routing.length + frame.length];
        System.arraycopy(routing, 0, body, 0, routing.length);
        System.arraycopy(frame, 0, body, routing.length, frame.length);
        byte[] packet = DatalinkProtocol.linkPacket(DatalinkProtocol.PKT_DATA, session, seq, body);
        try { sock.send(new DatagramPacket(packet, packet.length, host, activePort)); }
        catch (IOException ignored) {}
        unacked.add(new Object[]{seq, packet, System.currentTimeMillis()});
        while (unacked.size() > 256) unacked.remove(0);
        dataSeq = (seq + DatalinkProtocol.SEQ_STEP) & 0xFFFF;
        dataCount = (dataCount + 1) & 0xFF;
    }

    private void ackLoop() {
        while (!stopped) {
            sendLink(DatalinkProtocol.PKT_ACK,
                    DatalinkProtocol.ackBody(cursors[0], cursors[1], cursors[2]));
            resendUnacked();
            try { Thread.sleep(25); } catch (InterruptedException e) { return; }
        }
    }

    private synchronized void resendUnacked() {
        if (unacked.isEmpty() || !acksSeen || sock == null || sock.isClosed()) return;
        long now = System.currentTimeMillis();
        long firstSent = (Long) unacked.get(0)[2];
        if (now - firstSent < 300) return;
        if (resent > 0 && now - lastAckAt > 5000) return;
        for (Object[] e : unacked) {
            byte[] packet = (byte[]) e[1];
            try { sock.send(new DatagramPacket(packet, packet.length, host, activePort)); }
            catch (IOException ignored) {}
            e[2] = now;
        }
        resent += unacked.size();
    }

    private synchronized void onAckCursor(int cursor) {
        if (cursor == ackedCursor) return;
        ackedCursor = cursor;
        lastAckAt = System.currentTimeMillis();
        int idx = -1;
        for (int i = 0; i < unacked.size(); i++) {
            if ((Integer) unacked.get(i)[0] == cursor) { idx = i; break; }
        }
        if (idx >= 0) {
            unacked.subList(0, idx + 1).clear();
            acksSeen = true;
        }
    }

    private void receiveLoop() {
        assembler = new DatalinkProtocol.FrameAssembler(
                (au, key, codec) -> listener.onAccessUnit(au, key, codec));
        byte[] buf = new byte[65535];
        long videoAt = 0;
        while (!stopped) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try { sock.receive(p); }
            catch (IOException e) {
                if (stopped) return;
                if (assembler != null) assembler.finishIfIdleGroup();
                continue;
            }
            long now = System.currentTimeMillis();
            packetsReceived++;
            lastPacketAt = now;
            int len = p.getLength();
            if (len < DatalinkProtocol.VIDEO_HEADER_SIZE) continue;
            int seq = DatalinkProtocol.getU16(buf, 4);
            int kind = buf[6] & 0xFF;
            if (kind == DatalinkProtocol.PKT_VIDEO) {
                cursors[0] = seq;
                lastVideoAt = now;
                videoAt = now;
                assembler.add(seq, buf[DatalinkProtocol.GROUP_OFFSET] & 0xFF,
                        buf, DatalinkProtocol.VIDEO_HEADER_SIZE, len - DatalinkProtocol.VIDEO_HEADER_SIZE);
                continue;
            }
            if (kind == DatalinkProtocol.PKT_LINK && len >= 34) {
                if (now - videoAt > 500) cursors[0] = DatalinkProtocol.getU16(buf, 10);
                cursors[1] = DatalinkProtocol.getU16(buf, 18);
                int extra = DatalinkProtocol.getU16(buf, 26);
                cursors[2] = extra;
                onAckCursor(extra);
            } else if (kind == DatalinkProtocol.PKT_LINK_DATA) {
                cursors[1] = seq;
            }
            for (Duml.Message m : Duml.parseAll(buf, 8, len - 8)) handleMessage(m);
        }
    }

    private void handleMessage(Duml.Message m) {
        if (m.needsReply()) {
            byte[] payload;
            if (m.cmdSet == 0x00 && m.cmdId == 0x81) payload = Duml.appInfoReply();
            else if (m.cmdSet == 0x00 && m.cmdId == 0x88 && m.payload.length > 0 && m.payload[0] == 0x19)
                payload = new byte[]{0x1A, 0, 0, 0, 0};
            else payload = new byte[]{0};
            sendData(m.answer(payload, Duml.FLAG_REPLY, Duml.ADDR_APP));
            return;
        }
        if (m.cmdSet == 0x02 && m.cmdId == 0x80 && m.payload.length >= 58) {
            int recordState = (m.payload[0] & 0xFF) >>> 6;
            int remain = u32(m.payload, 17);
            int elapsed = u32(m.payload, 29);
            int mode = m.payload[57] & 0xFF;
            listener.onCameraStatus(recordState, mode, elapsed, remain);
        } else if (m.cmdSet == 0x0D && m.cmdId == 0x02 && m.payload.length >= 21) {
            int pct = m.payload[20] & 0xFF;
            if (pct <= 100) listener.onBattery(pct);
        } else if (m.isReply() && m.payload.length > 0) {
            listener.onCommandReply(m.cmdSet, m.cmdId, m.payload[0] & 0xFF);
        }
    }

    private static int u32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }
}
