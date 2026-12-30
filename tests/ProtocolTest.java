import com.sam11112222.nanowatch.DatalinkProtocol;
import com.sam11112222.nanowatch.Duml;
import com.sam11112222.nanowatch.Nal;
import com.sam11112222.nanowatch.PortScanner;
import com.sam11112222.nanowatch.SessionPolicy;

import java.util.ArrayList;
import java.util.Arrays;
import java.net.InetAddress;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Desktop JVM tests for the pure protocol layer. Run via ./run-tests.sh */
public final class ProtocolTest {
    private static int checks = 0;

    private static void check(boolean cond, String name) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + name);
        System.out.println("ok - " + name);
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    public static void main(String[] args) {
        // Known DUML vectors documented in osmosis MEDIA_PROTOCOL.md.
        // Record start: 02/02 payload 01, seq bytes 02 04 (LE 0x0402)
        Duml.Message rec = new Duml.Message(0x02, 0x01, 0x0402, 0x40, 0x02, 0x02, new byte[]{1});
        check(hex(rec.encode()).equals("550e046602010204400202014e61"),
                "DUML encode matches documented record-start frame");
        Duml.Message stop = new Duml.Message(0x02, 0x01, 0x0402, 0x40, 0x02, 0x02, new byte[]{0});
        check(hex(stop.encode()).equals("550e04660201020440020200c770"),
                "DUML encode matches documented record-stop frame");
        Duml.Message mode = new Duml.Message(0x02, 0x01, 0x0402, 0x40, 0x02, 0xE1, new byte[]{1});
        check(hex(mode.encode()).equals("550e0466020102044002e101bfa2"),
                "DUML encode matches documented video-mode frame");

        // Pairing frame structure: 07/45, identity+token pack-strings.
        byte[] pairing = Duml.pairingMessage().encode();
        check(pairing[0] == 0x55 && pairing[9] == 0x07 && pairing[10] == 0x45, "pairing cmd 07/45");
        check(pairing[11] == 32, "pairing identity length 32");
        check(new String(pairing, 12, 32).equals(Duml.APP_IDENTITY), "pairing identity value");
        check(pairing[44] == 4 && new String(pairing, 45, 4).equals("osmo"), "pairing token osmo");
        List<Duml.Message> parsed = Duml.parseAll(pairing, 0, pairing.length);
        check(parsed.size() == 1 && parsed.get(0).cmdId == 0x45, "pairing frame round-trips CRC");

        // FrameReader: split delivery + leading noise + bad CRC dropped.
        Duml.FrameReader reader = new Duml.FrameReader();
        byte[] frame = rec.encode();
        List<Duml.Message> got = new ArrayList<>();
        got.addAll(reader.feed(new byte[]{0x00, 0x11, 0x55}));
        got.addAll(reader.feed(Arrays.copyOfRange(frame, 1, 7)));
        check(got.isEmpty(), "split frame not delivered early");
        got.addAll(reader.feed(Arrays.copyOfRange(frame, 7, frame.length)));
        check(got.size() == 1 && got.get(0).cmdSet == 0x02 && got.get(0).payload[0] == 1,
                "split frame reassembled");
        byte[] bad = frame.clone(); bad[bad.length - 1] ^= 0xFF;
        check(new Duml.FrameReader().feed(bad).isEmpty(), "bad CRC16 frame dropped");

        // Register / app-info payload sizes.
        check(Duml.registerPayload().length == 64, "register payload 64 bytes");
        check(Duml.appInfoReply().length == 62, "app info reply 62 bytes");
        check(Duml.registerPayload()[1] == 'A' && Duml.registerPayload()[3] == 'P', "APP marker");

        // Topic subscription payload (00/99), vector from osmocam protocol docs:
        // struct <4sI3xHH of (02 02 00 00, 0x6A00, len+6, len) + name + 4 zeros.
        byte[] topic = Duml.topicSubscription("cam_expo_param", 0x6A00);
        check(hex(topic).equals("02020000006a000000000014000e00"
                + "63616d5f6578706f5f706172616d00000000"), "topic subscription payload vector");
        check(Duml.ADDR_TOPICS == 0x28, "topics address 0x28");

        // Link packet header + xor.
        byte[] lp = DatalinkProtocol.linkPacket(5, 0x1234, 0x0100, new byte[]{1, 2, 3});
        check(DatalinkProtocol.getU16(lp, 0) == (0x8000 | 11), "link header length field");
        check(DatalinkProtocol.getU16(lp, 2) == 0x1234 && DatalinkProtocol.getU16(lp, 4) == 0x0100,
                "link header session/seq");
        int xor = 0; for (int i = 0; i < 7; i++) xor ^= lp[i] & 0xFF;
        check((lp[7] & 0xFF) == xor, "link header xor byte");

        // Handshake body: 2 + 3*11 + 5 = 40 bytes, documented channel values.
        byte[] hs = DatalinkProtocol.handshakeBody(0x2000);
        check(hs.length == 40, "handshake body 40 bytes");
        check(DatalinkProtocol.getU16(hs, 0) == 0x2000, "handshake base seq");
        check(hex(Arrays.copyOfRange(hs, 2, 13)).equals("64006400c0051400006400"),
                "handshake channel block 1 matches protocol doc");
        check(hex(Arrays.copyOfRange(hs, 13, 24)).equals("00019001c0051400006400"),
                "handshake channel block 2 matches protocol doc");
        check(hex(Arrays.copyOfRange(hs, 35, 40)).equals("0101040102"), "handshake tail");

        // Ack body 26 bytes; routing header 12 bytes.
        check(DatalinkProtocol.ackBody(1, 2, 3).length == 26, "ack body 26 bytes");
        byte[] routing = DatalinkProtocol.routingHeader(0x100, 0x108, 7);
        check(routing.length == 12 && DatalinkProtocol.getU16(routing, 0) == 0x100
                && DatalinkProtocol.getU16(routing, 2) == 0x108 && routing[8] == 7 && routing[9] == 1,
                "routing header fields");

        // Private SEI stripping, including embedded 00 00 01 inside raw bytes.
        byte[] sei = new byte[32];
        sei[0] = 0; sei[1] = 0; sei[2] = 1; sei[3] = 6; sei[4] = (byte) 0xF0; sei[5] = 0x19;
        sei[10] = 0; sei[11] = 0; sei[12] = 1; sei[13] = 0x67; // fake start code inside
        sei[31] = (byte) 0x80;
        byte[] sps = hex("0000000167640028acd940a02ff9701105000003001000000301e078c18cb0");
        byte[] idr = hex("00000001658884");
        byte[] au = concat(sei, sps, idr);
        byte[] stripped = Nal.stripPrivateSei(au);
        check(Arrays.equals(stripped, concat(sps, idr)), "private SEI removed by fixed length");
        check(Nal.hasParameterSets(stripped), "SPS detected after SEI strip");
        check(Nal.isKeyframe(stripped, Nal.CODEC_AVC), "IDR detected");
        check(!Nal.isParameterSetsOnly(stripped, Nal.CODEC_AVC), "AU with slice is not PS-only");
        check(Nal.isParameterSetsOnly(sps, Nal.CODEC_AVC), "SPS alone is PS-only");
        check(Nal.extractAvcNal(stripped, 7) != null, "SPS extraction");
        int[] ps = Nal.parameterSets(stripped);
        check(ps != null && ps[0] == 0 && ps[1] == Nal.CODEC_AVC, "parameter set offset/codec");

        // FrameAssembler: picture split across packets, SEI inside, P-frame before keyframe dropped.
        List<byte[]> delivered = new ArrayList<>();
        List<Boolean> keys = new ArrayList<>();
        DatalinkProtocol.FrameAssembler asm = new DatalinkProtocol.FrameAssembler(
                (data, key, codec) -> { delivered.add(data); keys.add(key); });
        byte[] pFrame = hex("00000001419a");
        asm.add(0x100, 1, picturePacket(pFrame), 0, picturePacket(pFrame).length);
        check(delivered.isEmpty(), "P-frame before first keyframe dropped");
        byte[] keyAu = concat(sei, sps, hex("0000000168ce38e2"), idr);
        byte[] pkt = picturePacket(keyAu);
        int half = pkt.length / 2;
        asm.add(0x108, 2, pkt, 0, half);
        check(delivered.isEmpty(), "partial keyframe not delivered");
        asm.add(0x110, 2, pkt, half, pkt.length - half);
        check(delivered.size() == 1 && keys.get(0), "split keyframe assembled and delivered");
        check(Nal.indexOf(delivered.get(0), new byte[]{6, (byte) 0xF0, 0x19}, 0) < 0,
                "delivered AU has no private SEI");
        byte[] p2 = picturePacket(pFrame);
        asm.add(0x118, 3, p2, 0, p2.length);
        check(delivered.size() == 2 && !keys.get(1), "P-frame after sync delivered");
        check(asm.keyframes == 1 && asm.delivered == 2, "assembler counters");

        // Lost packet inside a picture: truncated, next picture still works.
        byte[] big = picturePacket(concat(sps, idr, new byte[200]));
        asm.add(0x120, 4, big, 0, 40);
        asm.add(0x130, 4, big, 40, big.length - 40); // seq gap
        check(asm.truncated >= 1, "lost packet counted as truncated");
        byte[] p3 = picturePacket(pFrame);
        asm.add(0x138, 5, p3, 0, p3.length);
        check(delivered.size() == 3, "stream recovers after lost packet");

        // Port scan planning: known ports first, 9004 before 10004.
        check(PortScanner.KNOWN_UDP_PORTS[0] == 9004
                && PortScanner.KNOWN_UDP_PORTS[1] == 10004, "known ports start 9004, 10004");
        Set<Integer> known = new HashSet<>();
        for (int p : PortScanner.KNOWN_UDP_PORTS) known.add(p);
        check(known.size() == PortScanner.KNOWN_UDP_PORTS.length
                && known.contains(7001) && known.contains(554)
                && known.contains(8554) && known.contains(1935)
                && known.contains(8080), "known ports unique and cover DJI/video ports");

        // Session port order: saved -> 9004 -> 10004, de-duplicated.
        check(Arrays.equals(PortScanner.datalinkPortOrder(0), new int[]{9004, 10004}),
                "port order without saved port");
        check(Arrays.equals(PortScanner.datalinkPortOrder(12345),
                new int[]{12345, 9004, 10004}), "port order saved first");
        check(Arrays.equals(PortScanner.datalinkPortOrder(10004), new int[]{10004, 9004}),
                "port order saved 10004 de-duplicated");
        check(Arrays.equals(PortScanner.datalinkPortOrder(9004), new int[]{9004, 10004}),
                "port order saved 9004 de-duplicated");
        check(Arrays.equals(PortScanner.datalinkPortOrder(70000), new int[]{9004, 10004}),
                "port order ignores invalid saved port");

        // Full-scan batches cover 1..65535 exactly once, in order.
        check(PortScanner.TOTAL_PORTS == 65535, "full scan covers 65535 ports");
        int covered = 0;
        int expectStart = 1;
        boolean batchesOk = true;
        for (int b = 0; b < PortScanner.batchCount(); b++) {
            int[] range = PortScanner.batchRange(b);
            if (range[0] != expectStart || range[1] < range[0]
                    || range[1] - range[0] + 1 > PortScanner.BATCH_SIZE) batchesOk = false;
            covered += range[1] - range[0] + 1;
            expectStart = range[1] + 1;
        }
        check(batchesOk && covered == 65535 && expectStart == 65536,
                "scan batches cover every port exactly once");
        int pps = PortScanner.scanRatePps();
        check(pps >= 300 && pps <= 1000, "scan rate limited to " + pps + " pps");

        // Candidate / handshake-reply judgement.
        byte[] hsReply = DatalinkProtocol.linkPacket(
                DatalinkProtocol.PKT_HANDSHAKE, 0x1234, 0x100, new byte[40]);
        check(PortScanner.isHandshakeReply(hsReply, hsReply.length),
                "handshake-type reply recognised");
        byte[] ackReply = DatalinkProtocol.linkPacket(
                DatalinkProtocol.PKT_ACK, 0x1234, 0x100, new byte[26]);
        check(!PortScanner.isHandshakeReply(ackReply, ackReply.length),
                "non-handshake reply not counted as handshake");
        check(!PortScanner.isHandshakeReply(hsReply, 4), "short packet not a handshake reply");
        try {
            InetAddress camera = InetAddress.getByName("192.168.2.1");
            check(PortScanner.isCandidateReply(camera, camera),
                    "reply from camera is a candidate");
            check(!PortScanner.isCandidateReply(
                    InetAddress.getByName("192.168.2.99"), camera),
                    "reply from other host is not a candidate");
            check(!PortScanner.isCandidateReply(null, camera),
                    "missing source is not a candidate");
        } catch (Exception e) {
            throw new AssertionError("address parsing failed: " + e);
        }

        // TCP poke candidates: skip 7001 (already poked) and known services.
        check(PortScanner.isPokeCandidate(9004) && PortScanner.isPokeCandidate(12345),
                "unknown open TCP ports are poke candidates");
        check(!PortScanner.isPokeCandidate(7001) && !PortScanner.isPokeCandidate(80)
                && !PortScanner.isPokeCandidate(554) && !PortScanner.isPokeCandidate(0),
                "7001/known services/invalid are not poke candidates");

        // ---- 1.4: SPS picture size (portrait vs landscape stream) ----
        // Real x264 SPS vectors: 1280x720 and 720x1280.
        byte[] spsLand = hex("000000016764001facd9405005bb011000000300100000030020f1831960");
        byte[] spsPort = hex("000000016764001facd940b40a1b011000000300100000030020f1831960");
        int[] dimLand = Nal.avcSpsDimensions(concat(spsLand, idr));
        check(dimLand != null && dimLand[0] == 1280 && dimLand[1] == 720,
                "SPS dimensions landscape 1280x720");
        int[] dimPort = Nal.avcSpsDimensions(concat(spsPort, idr));
        check(dimPort != null && dimPort[0] == 720 && dimPort[1] == 1280,
                "SPS dimensions portrait 720x1280");
        check(Nal.avcSpsDimensions(idr) == null, "no SPS -> no dimensions");
        check(Nal.avcSpsDimensions(new byte[]{0,0,0,1,0x67,0x64}) == null,
                "truncated SPS -> no dimensions");

        // ---- 1.4: internal connect rounds ----
        check(SessionPolicy.MAX_CONNECT_ROUNDS >= 4, "multiple internal connect rounds");
        check(SessionPolicy.retryDelayMs(1) == 0
                && SessionPolicy.retryDelayMs(2) > 0
                && SessionPolicy.retryDelayMs(3) >= SessionPolicy.retryDelayMs(2)
                && SessionPolicy.retryDelayMs(6) >= SessionPolicy.retryDelayMs(5),
                "retry backoff grows");
        check(SessionPolicy.shouldRetry(1, 0)
                && SessionPolicy.shouldRetry(SessionPolicy.MAX_CONNECT_ROUNDS - 1, 1000)
                && !SessionPolicy.shouldRetry(SessionPolicy.MAX_CONNECT_ROUNDS, 1000)
                && !SessionPolicy.shouldRetry(1, SessionPolicy.CONNECT_DEADLINE_MS),
                "retry stops at round cap and deadline");
        check(SessionPolicy.recoveryFor(2, true, true, false)
                == SessionPolicy.RECOVER_DATALINK, "on subnet -> retry datalink");
        check(SessionPolicy.recoveryFor(2, false, true, false)
                == SessionPolicy.RECOVER_JOIN_WIFI, "off subnet with creds -> re-join Wi-Fi");
        check(SessionPolicy.recoveryFor(3, false, true, false)
                == SessionPolicy.RECOVER_BLE_WAKE, "every 3rd round re-wakes over BLE");
        check(SessionPolicy.recoveryFor(2, false, false, false)
                == SessionPolicy.RECOVER_BLE_WAKE, "no creds -> BLE wake");
        check(SessionPolicy.recoveryFor(2, false, false, true)
                == SessionPolicy.RECOVER_WAIT_WIFI, "manual variant waits for Wi-Fi");
        check(SessionPolicy.recoveryFor(2, true, false, true)
                == SessionPolicy.RECOVER_DATALINK, "manual on subnet -> datalink");
        check(SessionPolicy.isCameraSubnet("192.168.2.70", "192.168.2.1")
                && SessionPolicy.isCameraSubnet(null, "192.168.2.1")
                && !SessionPolicy.isCameraSubnet("192.168.31.50", "192.168.31.1")
                && !SessionPolicy.isCameraSubnet(null, null),
                "camera subnet judgement by IP/gateway");

        // ---- 1.4: rotation ----
        check(SessionPolicy.normalizeRotation(0) == 0
                && SessionPolicy.normalizeRotation(90) == 90
                && SessionPolicy.normalizeRotation(450) == 90
                && SessionPolicy.normalizeRotation(-90) == 270,
                "rotation normalised to quadrants");
        check(SessionPolicy.nextRotation(0) == 90
                && SessionPolicy.nextRotation(90) == 180
                && SessionPolicy.nextRotation(270) == 0,
                "rotate button cycles 0-90-180-270-0");
        check(SessionPolicy.effectiveRotation(SessionPolicy.ROTATION_AUTO, 90) == 90
                && SessionPolicy.effectiveRotation(180, 90) == 180
                && SessionPolicy.effectiveRotation(0, 90) == 0,
                "manual rotation wins over auto");
        // Fit in the 466 circle: landscape 16:9 corners inside, portrait too.
        float[] fitLand = SessionPolicy.boundingSize(466, 466, 1280, 720, 0, false);
        check(fitLand[0] > fitLand[1]
                && Math.hypot(fitLand[0], fitLand[1]) <= 466.5f,
                "landscape fit inscribed in circle");
        float[] fitPort = SessionPolicy.boundingSize(466, 466, 720, 1280, 0, false);
        check(fitPort[1] > fitPort[0]
                && Math.hypot(fitPort[0], fitPort[1]) <= 466.5f
                && Math.abs(fitPort[0] - fitLand[1]) < 1f
                && Math.abs(fitPort[1] - fitLand[0]) < 1f,
                "portrait fit inscribed, swapped vs landscape");
        float[] fitRot = SessionPolicy.boundingSize(466, 466, 1280, 720, 90, false);
        check(Math.abs(fitRot[0] - fitPort[0]) < 1f
                && Math.abs(fitRot[1] - fitPort[1]) < 1f,
                "rotating landscape 90 gives portrait bounding box");
        float[] drawRot = SessionPolicy.drawSize(466, 466, 1280, 720, 90, false);
        check(Math.abs(drawRot[0] - fitLand[0]) < 1f
                && Math.abs(drawRot[1] - fitLand[1]) < 1f,
                "pre-rotation draw size swaps back");
        float[] fillPort = SessionPolicy.boundingSize(466, 466, 720, 1280, 0, true);
        check(fillPort[1] >= 466f && fillPort[0] >= 466f * 0.5f,
                "portrait fill covers screen height");

        // ---- 1.5: manual gate ----
        check(!SessionPolicy.mayAutoConnectCamera(false, false),
                "Wi-Fi joined alone never auto-connects the camera");
        check(SessionPolicy.mayAutoConnectCamera(true, false),
                "tapped attempt may retry internally before first frame");
        check(!SessionPolicy.mayAutoConnectCamera(true, true),
                "no auto-reconnect after a picture has streamed");
        check(SessionPolicy.shouldReturnToManualGate(true, true)
                && SessionPolicy.shouldReturnToManualGate(false, false)
                && !SessionPolicy.shouldReturnToManualGate(false, true),
                "disconnect returns to manual gate except inside tapped attempt");

        System.out.println("ALL " + checks + " CHECKS PASSED");
    }

    private static byte[] picturePacket(byte[] au) {
        byte[] pkt = new byte[16 + au.length];
        pkt[2] = 1; pkt[3] = (byte) 0xFF;
        pkt[4] = (byte) au.length; pkt[5] = (byte) (au.length >>> 8);
        pkt[6] = (byte) (au.length >>> 16); pkt[7] = (byte) (au.length >>> 24);
        pkt[8] = (byte) 0x90; // 16-byte picture header (Nano)
        System.arraycopy(au, 0, pkt, 16, au.length);
        return pkt;
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0; for (byte[] p : parts) len += p.length;
        byte[] out = new byte[len]; int pos = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, pos, p.length); pos += p.length; }
        return out;
    }
}
