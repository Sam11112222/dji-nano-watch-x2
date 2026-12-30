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
    }

    public static final String CAMERA_HOST = "192.168.2.1";
    private static final int POKE_PORT = 7001;
    private static final int DATALINK_PORT = 9004;

    private final Listener listener;
    private final String hostName;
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

    public Datalink(Listener listener) { this(listener, CAMERA_HOST); }

    /** Host override exists for the simulated-camera integration test. */
    public Datalink(Listener listener, String hostName) {
        this.listener = listener;
        this.hostName = hostName;
        cursors[1] = baseSeq; cursors[2] = baseSeq;
    }

    public static void poke() throws IOException { poke(CAMERA_HOST); }

    public static void poke(String hostName) throws IOException {
        try (Socket tcp = new Socket()) {
            tcp.connect(new InetSocketAddress(hostName, POKE_PORT), 1500);
            tcp.getOutputStream().write(Duml.pairingMessage().encode());
            tcp.getOutputStream().flush();
            Thread.sleep(400);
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

    /** Blocking session loop; run on a worker thread. */
    public void run() {
        try {
            try {
                poke(hostName);
                listener.onLog("已发送唤醒包（TCP 7001）");
            } catch (IOException e) {
                listener.onLog("唤醒包发送失败，继续尝试 UDP：" + e.getMessage());
            }
            host = InetAddress.getByName(hostName);
            sock = new DatagramSocket();
            try { sock.setReceiveBufferSize(2 << 20); } catch (Exception ignored) {}
            sock.setSoTimeout(250);
            handshake();
            startLiveView();
            ready = true;
            listener.onSessionReady();
            Thread ack = new Thread(this::ackLoop, "datalink-ack");
            ack.setDaemon(true);
            ack.start();
            receiveLoop();
            if (!stopped) listener.onSessionFailed("与相机的连接已断开");
        } catch (Exception e) {
            if (!stopped) listener.onSessionFailed(String.valueOf(e.getMessage()));
        } finally {
            ready = false;
            if (sock != null) sock.close();
        }
    }

    private void handshake() throws IOException {
        byte[] body = DatalinkProtocol.handshakeBody(baseSeq);
        byte[] buf = new byte[65535];
        for (int attempt = 0; attempt < 30 && !stopped; attempt++) {
            sendLink(DatalinkProtocol.PKT_HANDSHAKE, body);
            long deadline = System.currentTimeMillis() + 350;
            while (System.currentTimeMillis() < deadline && !stopped) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try { sock.receive(p); } catch (IOException timeout) { break; }
                lastPacketAt = System.currentTimeMillis();
                if (p.getLength() >= 8 && (buf[6] & 0xFF) == DatalinkProtocol.PKT_HANDSHAKE) {
                    linkSeq = dataSeq = (baseSeq + DatalinkProtocol.SEQ_STEP) & 0xFFFF;
                    listener.onLog("UDP 握手成功");
                    return;
                }
            }
        }
        throw new IOException("相机没有回应 UDP 握手（9004）。请确认已连上相机 Wi-Fi，且手机 DJI Mimo 已关闭");
    }

    private void startLiveView() {
        send(0x00, 0x81, Duml.registerPayload(), Duml.ADDR_CAMERA, Duml.FLAG_REQUEST);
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
        try { sock.send(new DatagramPacket(packet, packet.length, host, DATALINK_PORT)); }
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
        try { sock.send(new DatagramPacket(packet, packet.length, host, DATALINK_PORT)); }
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
            try { sock.send(new DatagramPacket(packet, packet.length, host, DATALINK_PORT)); }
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
