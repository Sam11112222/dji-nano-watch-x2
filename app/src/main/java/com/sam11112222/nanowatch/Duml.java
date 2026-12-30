package com.sam11112222.nanowatch;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * DUML frame codec (original implementation from the public protocol facts
 * documented by the MIT-licensed osmosis / osmocam projects; see NOTICE).
 *
 * Frame: 55 | len+version u16le | crc8 | sender | receiver | seq u16le |
 *        flags | cmdSet | cmdId | payload | crc16 u16le
 * CRC-8: reflected poly 0x8C, init 0x77. CRC-16: reflected poly 0x8408, init 0x3692.
 */
public final class Duml {
    public static final int FLAG_REQUEST = 0x40;
    public static final int FLAG_REPLY = 0x80;

    public static final int ADDR_APP = 0x02;
    public static final int ADDR_CAMERA = 0x01;
    public static final int ADDR_WIFI = 0x07;
    public static final int ADDR_LIVEVIEW = 0x41;
    public static final int ADDR_SESSION = 0xF0;
    public static final int ADDR_WAKE = 0x1C;
    public static final int ADDR_TOPICS = 0x28;

    private static final int[] CRC8_TABLE = reflectedTable(0x8C, 8);
    private static final int[] CRC16_TABLE = reflectedTable(0x8408, 16);

    private Duml() {}

    private static int[] reflectedTable(int poly, int bits) {
        int[] table = new int[256];
        for (int i = 0; i < 256; i++) {
            int v = i;
            for (int b = 0; b < 8; b++) v = (v & 1) != 0 ? (v >>> 1) ^ poly : v >>> 1;
            table[i] = bits == 8 ? v & 0xFF : v & 0xFFFF;
        }
        return table;
    }

    public static int crc8(byte[] data, int off, int len) {
        int v = 0x77;
        for (int i = off; i < off + len; i++) v = CRC8_TABLE[(v ^ data[i]) & 0xFF];
        return v;
    }

    public static int crc16(byte[] data, int off, int len) {
        int v = 0x3692;
        for (int i = off; i < off + len; i++) {
            v = (v >>> 8) ^ CRC16_TABLE[(v ^ data[i]) & 0xFF];
        }
        return v & 0xFFFF;
    }

    public static final class Message {
        public final int sender, receiver, seq, flags, cmdSet, cmdId;
        public final byte[] payload;

        public Message(int sender, int receiver, int seq, int flags, int cmdSet, int cmdId, byte[] payload) {
            this.sender = sender; this.receiver = receiver; this.seq = seq & 0xFFFF;
            this.flags = flags; this.cmdSet = cmdSet; this.cmdId = cmdId;
            this.payload = payload == null ? new byte[0] : payload;
        }

        public boolean isReply() { return (flags & FLAG_REPLY) != 0; }
        public boolean needsReply() { return (flags & (FLAG_REQUEST | FLAG_REPLY)) == FLAG_REQUEST; }

        public byte[] encode() {
            int size = 13 + payload.length;
            byte[] f = new byte[size];
            f[0] = 0x55;
            int lenField = (size & 0x3FF) | (1 << 10);
            f[1] = (byte) lenField; f[2] = (byte) (lenField >>> 8);
            f[3] = (byte) crc8(f, 0, 3);
            f[4] = (byte) sender; f[5] = (byte) receiver;
            f[6] = (byte) seq; f[7] = (byte) (seq >>> 8);
            f[8] = (byte) flags; f[9] = (byte) cmdSet; f[10] = (byte) cmdId;
            System.arraycopy(payload, 0, f, 11, payload.length);
            int crc = crc16(f, 0, size - 2);
            f[size - 2] = (byte) crc; f[size - 1] = (byte) (crc >>> 8);
            return f;
        }

        public Message answer(byte[] answerPayload, int answerFlags, int answerSender) {
            return new Message(answerSender, sender, seq, answerFlags, cmdSet, cmdId, answerPayload);
        }
    }

    /** Reassembles frames from a stream that may split/join them (BLE notifications). */
    public static final class FrameReader {
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

        public synchronized List<Message> feed(byte[] data) {
            pending.write(data, 0, data.length);
            byte[] buf = pending.toByteArray();
            List<Message> out = new ArrayList<>();
            int pos = 0;
            while (true) {
                int start = -1;
                for (int i = pos; i < buf.length; i++) if (buf[i] == 0x55) { start = i; break; }
                if (start < 0) { pos = buf.length; break; }
                pos = start;
                if (buf.length - pos < 4) break;
                if (crc8(buf, pos, 3) != (buf[pos + 3] & 0xFF)) { pos++; continue; }
                int size = (buf[pos + 1] & 0xFF) | ((buf[pos + 2] & 0xFF) << 8);
                size &= 0x3FF;
                if (size < 13) { pos++; continue; }
                if (buf.length - pos < size) break;
                int expect = (buf[pos + size - 2] & 0xFF) | ((buf[pos + size - 1] & 0xFF) << 8);
                if (crc16(buf, pos, size - 2) == expect) {
                    byte[] payload = new byte[size - 13];
                    System.arraycopy(buf, pos + 11, payload, 0, payload.length);
                    int seq = (buf[pos + 6] & 0xFF) | ((buf[pos + 7] & 0xFF) << 8);
                    out.add(new Message(buf[pos + 4] & 0xFF, buf[pos + 5] & 0xFF, seq,
                            buf[pos + 8] & 0xFF, buf[pos + 9] & 0xFF, buf[pos + 10] & 0xFF, payload));
                }
                pos += size;
            }
            pending.reset();
            if (pos < buf.length) pending.write(buf, pos, buf.length - pos);
            return out;
        }
    }

    public static List<Message> parseAll(byte[] data, int off, int len) {
        byte[] slice = new byte[len];
        System.arraycopy(data, off, slice, 0, len);
        return new FrameReader().feed(slice);
    }

    // ---- fixed protocol payloads (facts from the open-source references) ----

    /** App identity the MIT-licensed osmosis project uses; camera remembers pairing under it. */
    public static final String APP_IDENTITY = "284ae5b8d76b3375a04a6417ad71bea3";
    public static final String PAIR_TOKEN = "osmo";

    public static byte[] packString(String s) {
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[raw.length + 1];
        out[0] = (byte) raw.length;
        System.arraycopy(raw, 0, out, 1, raw.length);
        return out;
    }

    public static Message pairingMessage() {
        byte[] a = packString(APP_IDENTITY), b = packString(PAIR_TOKEN);
        byte[] p = new byte[a.length + b.length];
        System.arraycopy(a, 0, p, 0, a.length);
        System.arraycopy(b, 0, p, a.length, b.length);
        return new Message(ADDR_APP, ADDR_WIFI, 0x8092, FLAG_REQUEST, 0x07, 0x45, p);
    }

    private static byte[] appRecord(int gap, int tail) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0); o.write('A'); o.write('P'); o.write('P');
        for (int i = 0; i < gap; i++) o.write(0);
        o.write(2);
        for (int i = 0; i < 8; i++) o.write(0);
        o.write(2); o.write(8);
        for (int i = 0; i < tail; i++) o.write(0);
        return o.toByteArray();
    }

    /**
     * Payload of a 00/99 subscription to a named status topic (sent to ADDR_TOPICS).
     * Layout from the MIT-licensed osmocam/osmo-client protocol docs:
     * 02 02 00 00 | subscription id u32le | 3 zero bytes | (name len+6) u16le |
     * name len u16le | name | 4 zero bytes. Camera replies 00 = subscribed,
     * 01 = no such topic on this model; re-subscribing does not duplicate pushes.
     */
    public static byte[] topicSubscription(String name, int subscriptionId) {
        byte[] raw = name.getBytes(StandardCharsets.UTF_8);
        byte[] p = new byte[15 + raw.length + 4];
        p[0] = 0x02; p[1] = 0x02;
        p[4] = (byte) subscriptionId; p[5] = (byte) (subscriptionId >>> 8);
        p[6] = (byte) (subscriptionId >>> 16); p[7] = (byte) (subscriptionId >>> 24);
        int withHeader = raw.length + 6;
        p[11] = (byte) withHeader; p[12] = (byte) (withHeader >>> 8);
        p[13] = (byte) raw.length; p[14] = (byte) (raw.length >>> 8);
        System.arraycopy(raw, 0, p, 15, raw.length);
        return p;
    }

    /** 64-byte registration payload for 00/81 on the datalink. */
    public static byte[] registerPayload() { return appRecord(38, 11); }
    /** 62-byte answer when the camera asks 00/81 ("who are you"). */
    public static byte[] appInfoReply() { return appRecord(37, 10); }
}
