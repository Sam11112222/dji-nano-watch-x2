import com.sam11112222.nanowatch.Datalink;
import com.sam11112222.nanowatch.DatalinkProtocol;
import com.sam11112222.nanowatch.Duml;

import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Simulated-camera integration test: a fake Nano on 127.0.0.1 (TCP 7001 poke +
 * UDP 9004 datalink) drives the real Datalink class through handshake, live-view
 * start, video delivery, status/battery pushes, a camera request and record start.
 */
public final class FakeCameraTest {
    private static int checks = 0;
    private static void check(boolean cond, String name) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + name);
        System.out.println("ok - " + name);
    }

    public static void main(String[] args) throws Exception {
        // Some sandboxes forbid UDP sockets entirely; detect and skip loudly.
        try {
            DatagramSocket probe = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            probe.setSoTimeout(500);
            probe.send(new DatagramPacket(new byte[]{1}, 1,
                    InetAddress.getByName("127.0.0.1"), probe.getLocalPort()));
            probe.receive(new DatagramPacket(new byte[8], 8));
            probe.close();
        } catch (Exception e) {
            System.out.println("SKIPPED FakeCameraTest: UDP loopback unavailable in this "
                    + "environment (" + e + "). Run ./run-tests.sh on a normal machine.");
            return;
        }
        CountDownLatch auLatch = new CountDownLatch(1);
        CountDownLatch statusLatch = new CountDownLatch(1);
        CountDownLatch batteryLatch = new CountDownLatch(1);
        CountDownLatch replyLatch = new CountDownLatch(1);
        AtomicReference<byte[]> gotAu = new AtomicReference<>();
        AtomicInteger gotBattery = new AtomicInteger(-1);
        AtomicInteger gotMode = new AtomicInteger(-1);

        Datalink datalink = new Datalink(new Datalink.Listener() {
            public void onAccessUnit(byte[] au, boolean key, int codec) {
                if (key) { gotAu.set(au); auLatch.countDown(); }
            }
            public void onCameraStatus(int rs, int mode, int elapsed, int remain) {
                gotMode.set(mode); statusLatch.countDown();
            }
            public void onBattery(int pct) { gotBattery.set(pct); batteryLatch.countDown(); }
            public void onCommandReply(int s, int i, int r) {
                if (s == 0x02 && i == 0x02 && r == 0) replyLatch.countDown();
            }
            public void onSessionReady() {}
            public void onSessionFailed(String reason) { System.out.println("session failed: " + reason); }
            public void onLog(String msg) { System.out.println("[datalink] " + msg); }
        }, "127.0.0.1");

        // Fake camera TCP poke listener.
        ServerSocket tcp = new ServerSocket(7001, 1, InetAddress.getByName("127.0.0.1"));
        Thread pokeThread = new Thread(() -> {
            try (Socket s = tcp.accept()) {
                InputStream in = s.getInputStream();
                byte[] buf = new byte[256];
                int n = in.read(buf);
                List<Duml.Message> msgs = Duml.parseAll(buf, 0, Math.max(n, 0));
                check(msgs.size() == 1 && msgs.get(0).cmdSet == 0x07 && msgs.get(0).cmdId == 0x45,
                        "poke carries pairing frame 07/45");
                Thread.sleep(500);
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        pokeThread.setDaemon(true);
        pokeThread.start();

        DatagramSocket udp = new DatagramSocket(9004, InetAddress.getByName("127.0.0.1"));
        udp.setSoTimeout(500);
        Thread client = new Thread(datalink::run, "client-datalink");
        client.setDaemon(true);
        client.start();

        List<String> commands = new ArrayList<>();
        boolean handshakeDone = false, videoSent = false, recordSeen = false, answerSeen = false;
        InetAddress clientAddr = null;
        int clientPort = 0, session = 0;
        int videoSeq = 0x2000;
        long deadline = System.currentTimeMillis() + 15000;
        byte[] buf = new byte[65535];

        while (System.currentTimeMillis() < deadline
                && !(videoSent && recordSeen && answerSeen && replyLatch.getCount() == 0)) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try { udp.receive(p); } catch (Exception timeout) { continue; }
            clientAddr = p.getAddress(); clientPort = p.getPort();
            int len = p.getLength();
            if (len < 8) continue;
            session = DatalinkProtocol.getU16(buf, 2);
            int kind = buf[6] & 0xFF;
            if (kind == DatalinkProtocol.PKT_HANDSHAKE && !handshakeDone) {
                handshakeDone = true;
                check(len == 8 + 40, "handshake packet is 48 bytes");
                byte[] reply = DatalinkProtocol.linkPacket(0, session, 0x2000, new byte[0]);
                udp.send(new DatagramPacket(reply, reply.length, clientAddr, clientPort));
                continue;
            }
            if (kind != DatalinkProtocol.PKT_DATA) continue;
            // data packet: 8 link + 12 routing + DUML
            List<Duml.Message> msgs = Duml.parseAll(buf, 20, len - 20);
            for (Duml.Message m : msgs) {
                String cmd = String.format("%02x/%02x flags=%02x recv=%02x", m.cmdSet, m.cmdId, m.flags, m.receiver);
                commands.add(cmd);
                System.out.println("[fake-camera] got " + cmd);
                if (m.cmdSet == 0x09 && m.cmdId == 0xA8 && !videoSent) {
                    videoSent = true;
                    sendStatusAndBattery(udp, clientAddr, clientPort, session);
                    videoSeq = sendVideo(udp, clientAddr, clientPort, session, videoSeq);
                    // Camera asks "who are you" — client must answer with 62-byte record.
                    Duml.Message ask = new Duml.Message(0x48, 0x02, 0x1234, 0x40, 0x00, 0x81, new byte[0]);
                    byte[] pkt = DatalinkProtocol.linkPacket(3, session, 0x3000, ask.encode());
                    udp.send(new DatagramPacket(pkt, pkt.length, clientAddr, clientPort));
                }
                if (m.cmdSet == 0x00 && m.cmdId == 0x81 && m.isReply()) {
                    answerSeen = m.payload.length == 62;
                }
                if (m.cmdSet == 0x02 && m.cmdId == 0x02 && m.payload.length == 1 && m.payload[0] == 1) {
                    recordSeen = true;
                    Duml.Message reply = new Duml.Message(0x01, 0x02, m.seq, 0x80, 0x02, 0x02, new byte[]{0});
                    byte[] pkt = DatalinkProtocol.linkPacket(3, session, 0x3008, reply.encode());
                    udp.send(new DatagramPacket(pkt, pkt.length, clientAddr, clientPort));
                }
            }
            if (videoSent && auLatch.getCount() == 0 && !recordSeen) {
                datalink.record(true);
                recordSeen = false; // wait for the packet itself
                Thread.sleep(50);
            }
        }

        check(handshakeDone, "handshake completed");
        check(commands.stream().anyMatch(c -> c.startsWith("00/81")), "register 00/81 sent");
        check(commands.stream().anyMatch(c -> c.startsWith("02/09")), "live view source 02/09 sent");
        check(commands.stream().anyMatch(c -> c.startsWith("09/a8") && c.contains("recv=41")),
                "live view start 09/A8 to 0x41 sent");
        check(auLatch.await(2, TimeUnit.SECONDS), "keyframe AU delivered to listener");
        check(gotAu.get() != null && gotAu.get().length > 10, "AU payload non-trivial");
        check(statusLatch.await(2, TimeUnit.SECONDS) && gotMode.get() == 1, "camera status push parsed (video mode)");
        check(batteryLatch.await(2, TimeUnit.SECONDS) && gotBattery.get() == 87, "battery push parsed (87%)");
        check(answerSeen, "camera 00/81 request answered with 62-byte record");
        check(recordSeen, "record start 02/02 [01] received by camera");
        check(replyLatch.await(2, TimeUnit.SECONDS), "record reply delivered to listener");

        datalink.stop();
        udp.close(); tcp.close();
        System.out.println("ALL " + checks + " FAKE-CAMERA CHECKS PASSED");
    }

    private static void sendStatusAndBattery(DatagramSocket udp, InetAddress addr, int port, int session)
            throws Exception {
        byte[] status = new byte[60];
        status[0] = 0x01; status[4] = 0x01; status[57] = 0x01; // idle, video mode
        Duml.Message sm = new Duml.Message(0x01, 0x02, 0x1111, 0x00, 0x02, 0x80, status);
        byte[] body = new byte[26 + sm.encode().length]; // pad so packet >= 34 with cursors area
        System.arraycopy(sm.encode(), 0, body, 26, sm.encode().length);
        byte[] pkt = DatalinkProtocol.linkPacket(1, session, 0x2FF0, body);
        udp.send(new DatagramPacket(pkt, pkt.length, addr, port));

        byte[] battery = new byte[34];
        battery[20] = 87;
        Duml.Message bm = new Duml.Message(0x05, 0x02, 0x1112, 0x00, 0x0D, 0x02, battery);
        byte[] pkt2 = DatalinkProtocol.linkPacket(3, session, 0x2FF8, bm.encode());
        udp.send(new DatagramPacket(pkt2, pkt2.length, addr, port));
    }

    private static int sendVideo(DatagramSocket udp, InetAddress addr, int port, int session, int seq)
            throws Exception {
        byte[] sei = new byte[32];
        sei[2] = 1; sei[3] = 6; sei[4] = (byte) 0xF0; sei[5] = 0x19; sei[31] = (byte) 0x80;
        byte[] sps = hex("0000000167640028acd940a02ff9701105000003001000000301e078c18cb0");
        byte[] pps = hex("0000000168ce38e2");
        byte[] idr = new byte[300];
        idr[2] = 0; idr[3] = 1; idr[4] = 0x65; idr[5] = (byte) 0x88;
        // fix start code: 00 00 00 01 65
        idr[0] = 0; idr[1] = 0; idr[2] = 0; idr[3] = 1; idr[4] = 0x65;
        Arrays.fill(idr, 6, idr.length, (byte) 0xAB);
        byte[] au = concat(sei, sps, pps, idr);

        byte[] picture = new byte[16 + au.length];
        picture[2] = 1; picture[3] = (byte) 0xFF;
        picture[4] = (byte) au.length; picture[5] = (byte) (au.length >>> 8);
        picture[8] = (byte) 0x90;
        System.arraycopy(au, 0, picture, 16, au.length);

        int chunk = 140;
        for (int off = 0; off < picture.length; off += chunk) {
            int n = Math.min(chunk, picture.length - off);
            byte[] body = new byte[12 + n];
            body[8] = 7; // transport group at packet offset 16 = body offset 8
            System.arraycopy(picture, off, body, 12, n);
            byte[] pkt = DatalinkProtocol.linkPacket(2, session, seq, body);
            udp.send(new DatagramPacket(pkt, pkt.length, addr, port));
            seq = (seq + 8) & 0xFFFF;
            Thread.sleep(2);
        }
        return seq;
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0; for (byte[] p : parts) len += p.length;
        byte[] out = new byte[len]; int pos = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, pos, p.length); pos += p.length; }
        return out;
    }
}
