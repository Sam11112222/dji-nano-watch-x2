package com.sam11112222.nanowatch;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Finds the camera's UDP datalink port by trying ports until one answers,
 * instead of assuming 9004. Only ever probes the camera itself
 * (192.168.2.1 by default) and only ever sends the harmless datalink
 * handshake packet — never record/settings commands.
 *
 * Stages, stopping as soon as a port is verified:
 *   1. Known DJI/video UDP ports, each with a formal handshake check
 *      (TCP 7001 poke first, as in the normal session).
 *   2. Every UDP port 1-65535: handshake packets are batch-sent from one
 *      socket bound to the camera Wi-Fi network, rate-limited so the
 *      camera and the watch Wi-Fi are not flooded. Any reply from the
 *      camera makes its source port a candidate; candidates are then
 *      verified with a fresh session — only a handshake-type reply from
 *      that exact port counts as found.
 *   3. TCP connect scan of all ports (parallel, short timeout) to list
 *      open ports for diagnostics; plausible poke ports found open are
 *      poked and the known UDP ports retried after each poke.
 *
 * Pure Java (socket binding via {@link Datalink.SocketBinder}) so the
 * planning/判定 logic is unit-testable on a desktop JVM.
 */
public final class PortScanner {
    public interface Listener {
        /** stage: 1 known UDP, 2 full UDP, 3 TCP. scanned/total for the stage. */
        void onProgress(int stage, int scanned, int total,
                        List<Integer> candidates, List<Integer> openTcpPorts);
        /** A port answered a formal handshake; scanner sockets are closed. */
        void onFound(int port);
        /** Scan ended without a verified port (or was cancelled). */
        void onFinished(boolean cancelled, List<Integer> candidates,
                        List<Integer> openTcpPorts, String message);
        void onLog(String msg);
    }

    /** DJI / video-related UDP ports tried first, most likely first. */
    public static final int[] KNOWN_UDP_PORTS =
            {9004, 10004, 9003, 9005, 7001, 554, 8554, 1935, 8080};

    public static final int FIRST_PORT = 1;
    public static final int LAST_PORT = 65535;
    public static final int TOTAL_PORTS = LAST_PORT - FIRST_PORT + 1;

    // Full-scan pacing: 200 handshake packets (48 bytes each) per 250 ms
    // batch = 800 packets/s, ~38 KB/s. Fast enough to cover all ports in
    // about 80 s, slow enough not to flood the camera's network stack or
    // the watch Wi-Fi with ICMP unreachable replies.
    public static final int BATCH_SIZE = 200;
    public static final int BATCH_PERIOD_MS = 250;

    private static final int TCP_WORKERS = 96;
    private static final int TCP_TIMEOUT_MS = 250;
    private static final int MAX_CANDIDATES_TO_VERIFY = 64;
    private static final int MAX_POKE_ATTEMPTS = 8;
    /** Open TCP ports we never poke: well-known services that would only
     *  receive garbage from a DUML pairing frame. */
    private static final int[] NO_POKE_PORTS =
            {21, 22, 23, 53, 80, 443, 554, 1935, 8080, 8554};

    private final String hostName;
    private final Datalink.SocketBinder binder;
    private final Listener listener;
    private final Random random = new Random();

    private volatile boolean stopped = false;
    private volatile DatagramSocket udpSock;
    private final Set<Socket> activeTcpSockets =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private InetAddress host;

    private final List<Integer> candidates = new ArrayList<>();
    private final Set<Integer> candidateSet = new HashSet<>();
    private final Set<Integer> verifiedFailed = new HashSet<>();
    private final List<Integer> openTcpPorts =
            Collections.synchronizedList(new ArrayList<>());
    private int packetsReceived = 0;
    private String pokeResult = "唤醒包未发送";

    public PortScanner(Datalink.SocketBinder binder, Listener listener) {
        this(Datalink.CAMERA_HOST, binder, listener);
    }

    /** Host override exists for tests; the app always scans the camera. */
    public PortScanner(String hostName, Datalink.SocketBinder binder, Listener listener) {
        this.hostName = hostName;
        this.binder = binder;
        this.listener = listener;
    }

    // ------------------------------------------------------------ pure logic

    /** Port order for a normal session: saved port first, then 9004, then 10004. */
    public static int[] datalinkPortOrder(int savedPort) {
        List<Integer> order = new ArrayList<>();
        if (savedPort >= FIRST_PORT && savedPort <= LAST_PORT) order.add(savedPort);
        if (!order.contains(9004)) order.add(9004);
        if (!order.contains(10004)) order.add(10004);
        int[] out = new int[order.size()];
        for (int i = 0; i < order.size(); i++) out[i] = order.get(i);
        return out;
    }

    public static int batchCount() {
        return (TOTAL_PORTS + BATCH_SIZE - 1) / BATCH_SIZE;
    }

    /** Inclusive [start, end] port range of batch {@code index} (0-based). */
    public static int[] batchRange(int index) {
        int start = FIRST_PORT + index * BATCH_SIZE;
        int end = Math.min(LAST_PORT, start + BATCH_SIZE - 1);
        return new int[]{start, end};
    }

    /** Nominal full-scan send rate in packets per second. */
    public static int scanRatePps() {
        return BATCH_SIZE * 1000 / BATCH_PERIOD_MS;
    }

    /** True when the packet is a datalink handshake-type reply. */
    public static boolean isHandshakeReply(byte[] buf, int len) {
        return len >= 8 && (buf[6] & 0xFF) == DatalinkProtocol.PKT_HANDSHAKE;
    }

    /**
     * A reply makes its source port a candidate only when it really came
     * from the camera address; anything else on the network is ignored.
     */
    public static boolean isCandidateReply(InetAddress source, InetAddress camera) {
        return source != null && camera != null && source.equals(camera);
    }

    public static boolean isPokeCandidate(int tcpPort) {
        if (tcpPort == 7001) return false; // already poked in stage 1
        for (int p : NO_POKE_PORTS) if (p == tcpPort) return false;
        return tcpPort >= FIRST_PORT && tcpPort <= LAST_PORT;
    }

    // ------------------------------------------------------------ scan engine

    public void stop() {
        stopped = true;
        DatagramSocket s = udpSock;
        if (s != null) s.close();
        for (Socket tcp : activeTcpSockets) {
            try { tcp.close(); } catch (IOException ignored) {}
        }
    }

    public boolean isStopped() { return stopped; }

    /** Blocking scan; run on a worker thread. Exactly one terminal callback. */
    public void run() {
        try {
            host = InetAddress.getByName(hostName);
            // Same hard timing as a normal connect: Wi-Fi already joined and
            // bound by the Activity, wait 2 s for the camera to be ready,
            // then TCP 7001 poke, only then UDP handshakes (9004 first).
            listener.onLog("Wi-Fi 已连接，等待相机就绪 2 秒后发送 7001 唤醒包");
            try { Thread.sleep(Datalink.POKE_DELAY_MS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (stopped) { finishCancelled(); return; }
            poke(7001);
            openUdpSocket();

            int found = scanKnownPorts();
            if (found > 0) { finishFound(found); return; }
            if (stopped) { finishCancelled(); return; }

            found = scanAllUdpPorts();
            if (found > 0) { finishFound(found); return; }
            if (stopped) { finishCancelled(); return; }

            closeUdpSocket();
            scanTcpPorts();
            if (stopped) { finishCancelled(); return; }

            found = pokeOpenPortsAndRetry();
            if (found > 0) { finishFound(found); return; }
            if (stopped) { finishCancelled(); return; }

            listener.onFinished(false, snapshot(candidates), snapshot(openTcpPorts),
                    "全部端口都试过了，没有找到能握手的 UDP 端口。已收包 " + packetsReceived
                            + "。" + pokeResult
                            + "。请确认相机开机、手机 DJI Mimo 已关闭、手表连的是相机 Wi-Fi，"
                            + "然后再扫一次；下方开放端口/候选端口可拍照反馈。");
        } catch (Exception e) {
            if (stopped) finishCancelled();
            else listener.onFinished(false, snapshot(candidates), snapshot(openTcpPorts),
                    "扫描出错：" + e.getMessage());
        } finally {
            closeUdpSocket();
        }
    }

    private void finishFound(int port) {
        closeUdpSocket();
        listener.onLog("扫描找到 datalink 端口 " + port);
        listener.onFound(port);
    }

    private void finishCancelled() {
        closeUdpSocket();
        listener.onFinished(true, snapshot(candidates), snapshot(openTcpPorts),
                "扫描已取消");
    }

    private void poke(int tcpPort) {
        try {
            Datalink.poke(hostName, tcpPort, binder);
            pokeResult = "唤醒包 TCP " + tcpPort + "：成功";
        } catch (IOException e) {
            pokeResult = "唤醒包 TCP " + tcpPort + "：失败 " + e.getMessage();
        }
        listener.onLog(pokeResult);
    }

    private void openUdpSocket() throws IOException {
        udpSock = new DatagramSocket();
        if (binder != null) binder.bind(udpSock);
        try { udpSock.setReceiveBufferSize(1 << 20); } catch (Exception ignored) {}
    }

    private void closeUdpSocket() {
        DatagramSocket s = udpSock;
        udpSock = null;
        if (s != null) s.close();
    }

    /** Stage 1: known ports, formal handshake each. @return verified port or -1. */
    private int scanKnownPorts() {
        for (int i = 0; i < KNOWN_UDP_PORTS.length && !stopped; i++) {
            progress(1, i, KNOWN_UDP_PORTS.length);
            int port = KNOWN_UDP_PORTS[i];
            if (verifyPort(port, 3, 300)) return port;
            verifiedFailed.add(port);
        }
        progress(1, KNOWN_UDP_PORTS.length, KNOWN_UDP_PORTS.length);
        // A known-port probe may have drawn a reply from another source
        // port; verify those candidates before the full scan.
        return verifyQueuedCandidates();
    }

    /** Stage 2: every UDP port, batch-sent and rate-limited. */
    private int scanAllUdpPorts() {
        int session = 0x1000 + random.nextInt(0xE000);
        int baseSeq = (0x1000 + random.nextInt(0xE000)) & 0xFFF8;
        byte[] packet = DatalinkProtocol.linkPacket(DatalinkProtocol.PKT_HANDSHAKE,
                session, baseSeq, DatalinkProtocol.handshakeBody(baseSeq));
        int scanned = 0;
        for (int b = 0; b < batchCount() && !stopped; b++) {
            long batchStart = System.currentTimeMillis();
            int[] range = batchRange(b);
            for (int port = range[0]; port <= range[1] && !stopped; port++) {
                try {
                    udpSock.send(new DatagramPacket(packet, packet.length, host, port));
                } catch (IOException ignored) {
                    if (stopped) return -1;
                }
                scanned++;
            }
            // Drain whatever replied; handshake-type replies are verified
            // immediately so a hit ends the scan early, other candidates
            // queue for after the sweep so chatty services cannot stall it.
            List<Integer> urgent = drainReplies(5);
            for (int candidate : urgent) {
                if (stopped) return -1;
                if (verifyPort(candidate, 5, 350)) return candidate;
                verifiedFailed.add(candidate);
            }
            progress(2, scanned, TOTAL_PORTS);
            long elapsed = System.currentTimeMillis() - batchStart;
            long sleep = BATCH_PERIOD_MS - elapsed;
            if (sleep > 0 && !stopped) {
                try { Thread.sleep(sleep); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return -1; }
            }
        }
        if (stopped) return -1;
        // Late replies after the last batch.
        List<Integer> urgent = drainReplies(1500);
        for (int candidate : urgent) {
            if (verifyPort(candidate, 5, 350)) return candidate;
            verifiedFailed.add(candidate);
        }
        progress(2, TOTAL_PORTS, TOTAL_PORTS);
        return verifyQueuedCandidates();
    }

    /**
     * Collect replies for up to {@code waitMs}. Records every camera reply's
     * source port as a candidate; returns candidates whose reply was
     * handshake-type (worth verifying right away).
     */
    private List<Integer> drainReplies(int waitMs) {
        List<Integer> urgent = new ArrayList<>();
        byte[] buf = new byte[65535];
        long deadline = System.currentTimeMillis() + waitMs;
        try {
            udpSock.setSoTimeout(Math.max(1, waitMs));
            while (!stopped) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try { udpSock.receive(p); }
                catch (IOException timeout) { break; }
                packetsReceived++;
                if (!isCandidateReply(p.getAddress(), host)) continue;
                int sourcePort = p.getPort();
                recordCandidate(sourcePort);
                if (isHandshakeReply(buf, p.getLength())
                        && !verifiedFailed.contains(sourcePort)
                        && !urgent.contains(sourcePort)) {
                    urgent.add(sourcePort);
                }
                if (System.currentTimeMillis() >= deadline) break;
                udpSock.setSoTimeout((int) Math.max(1,
                        deadline - System.currentTimeMillis()));
            }
        } catch (IOException ignored) {
            // Socket closed by stop() or a transient error; caller checks stopped.
        }
        return urgent;
    }

    private void recordCandidate(int port) {
        if (candidateSet.add(port)) {
            candidates.add(port);
            listener.onLog("候选端口 " + port + " 有回应");
        }
    }

    /** Verify queued (not yet failed) candidates, capped to stay finite. */
    private int verifyQueuedCandidates() {
        int checked = 0;
        for (int candidate : new ArrayList<>(candidates)) {
            if (stopped) return -1;
            if (verifiedFailed.contains(candidate)) continue;
            if (++checked > MAX_CANDIDATES_TO_VERIFY) {
                listener.onLog("候选端口太多，只验证了前 " + MAX_CANDIDATES_TO_VERIFY + " 个");
                break;
            }
            if (verifyPort(candidate, 5, 350)) return candidate;
            verifiedFailed.add(candidate);
        }
        return -1;
    }

    /**
     * Formal handshake check with a fresh session: only a handshake-type
     * reply from the camera at exactly this port counts. Replies from other
     * source ports are recorded as candidates.
     */
    private boolean verifyPort(int port, int attempts, int windowMs) {
        int session = 0x1000 + random.nextInt(0xE000);
        int baseSeq = (0x1000 + random.nextInt(0xE000)) & 0xFFF8;
        byte[] body = DatalinkProtocol.handshakeBody(baseSeq);
        int seq = baseSeq;
        byte[] buf = new byte[65535];
        for (int attempt = 0; attempt < attempts && !stopped; attempt++) {
            byte[] packet = DatalinkProtocol.linkPacket(
                    DatalinkProtocol.PKT_HANDSHAKE, session, seq, body);
            seq = (seq + DatalinkProtocol.SEQ_STEP) & 0xFFFF;
            try {
                udpSock.send(new DatagramPacket(packet, packet.length, host, port));
            } catch (IOException e) {
                return false;
            }
            long deadline = System.currentTimeMillis() + windowMs;
            while (!stopped && System.currentTimeMillis() < deadline) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    udpSock.setSoTimeout((int) Math.max(1,
                            deadline - System.currentTimeMillis()));
                    udpSock.receive(p);
                } catch (IOException timeout) {
                    break;
                }
                packetsReceived++;
                if (!isCandidateReply(p.getAddress(), host)) continue;
                recordCandidate(p.getPort());
                if (p.getPort() == port && isHandshakeReply(buf, p.getLength())) {
                    listener.onLog("端口 " + port + " 握手验证成功");
                    return true;
                }
            }
        }
        return false;
    }

    /** Stage 3: parallel TCP connect scan, open ports reported. */
    private void scanTcpPorts() {
        final AtomicInteger nextPort = new AtomicInteger(FIRST_PORT);
        final AtomicInteger done = new AtomicInteger(0);
        Thread[] workers = new Thread[TCP_WORKERS];
        for (int i = 0; i < TCP_WORKERS; i++) {
            workers[i] = new Thread(() -> {
                while (!stopped) {
                    int port = nextPort.getAndIncrement();
                    if (port > LAST_PORT) return;
                    Socket tcp = new Socket();
                    activeTcpSockets.add(tcp);
                    try {
                        if (binder != null) binder.bind(tcp);
                        tcp.connect(new InetSocketAddress(host, port), TCP_TIMEOUT_MS);
                        openTcpPorts.add(port);
                        listener.onLog("TCP 端口 " + port + " 开放");
                    } catch (IOException ignored) {
                        // Closed (RST), filtered (timeout) or cancelled.
                    } finally {
                        activeTcpSockets.remove(tcp);
                        try { tcp.close(); } catch (IOException ignored) {}
                    }
                    int n = done.incrementAndGet();
                    if (n % 1024 == 0 || n == TOTAL_PORTS) progress(3, n, TOTAL_PORTS);
                }
            }, "portscan-tcp-" + i);
            workers[i].setDaemon(true);
            workers[i].start();
        }
        for (Thread w : workers) {
            try { w.join(); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stop();
                return;
            }
        }
        Collections.sort(openTcpPorts);
        progress(3, TOTAL_PORTS, TOTAL_PORTS);
    }

    /** Poke plausible open TCP ports, retrying known UDP ports after each. */
    private int pokeOpenPortsAndRetry() {
        List<Integer> toPoke = new ArrayList<>();
        for (int port : snapshot(openTcpPorts)) {
            if (isPokeCandidate(port)) toPoke.add(port);
            if (toPoke.size() >= MAX_POKE_ATTEMPTS) break;
        }
        if (toPoke.isEmpty()) return -1;
        try {
            openUdpSocket();
        } catch (IOException e) {
            listener.onLog("重开 UDP 套接字失败：" + e.getMessage());
            return -1;
        }
        for (int tcpPort : toPoke) {
            if (stopped) return -1;
            listener.onLog("尝试 poke TCP " + tcpPort + " 后再握手");
            poke(tcpPort);
            for (int udpPort : new int[]{9004, 10004}) {
                if (verifyPort(udpPort, 5, 350)) return udpPort;
            }
        }
        return -1;
    }

    private void progress(int stage, int scanned, int total) {
        listener.onProgress(stage, scanned, total,
                snapshot(candidates), snapshot(openTcpPorts));
    }

    private static List<Integer> snapshot(List<Integer> list) {
        synchronized (list) {
            return new ArrayList<>(list);
        }
    }
}
