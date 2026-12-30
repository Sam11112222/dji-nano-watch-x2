package com.sam11112222.nanowatch;

import java.io.ByteArrayOutputStream;

/**
 * Pure wire-format helpers for the UDP datalink (port 9004) and video picture
 * reassembly. Kept Android-free so unit tests can run on a desktop JVM.
 *
 * Link header (8 bytes): u16le 0x8000|len, u16le session, u16le seq, u8 type, u8 xor(0..6).
 * Types: 0 handshake, 1/3 camera link packets, 2 video, 4 client ack, 5 client data (DUML).
 * Sequences advance in steps of 8; link and data sequences are separate counters.
 */
public final class DatalinkProtocol {
    public static final int PKT_HANDSHAKE = 0;
    public static final int PKT_LINK = 1;
    public static final int PKT_VIDEO = 2;
    public static final int PKT_LINK_DATA = 3;
    public static final int PKT_ACK = 4;
    public static final int PKT_DATA = 5;

    public static final int SEQ_STEP = 8;
    public static final int VIDEO_HEADER_SIZE = 20; // 8 link + 12
    public static final int GROUP_OFFSET = 16;

    private DatalinkProtocol() {}

    static void putU16(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF); o.write((v >>> 8) & 0xFF);
    }

    public static int getU16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    public static byte[] linkPacket(int kind, int session, int seq, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        putU16(o, 0x8000 | ((8 + body.length) & 0x3FFF));
        putU16(o, session);
        putU16(o, seq);
        o.write(kind);
        byte[] head = o.toByteArray();
        int xor = 0;
        for (byte b : head) xor ^= b & 0xFF;
        o.write(xor);
        o.write(body, 0, body.length);
        return o.toByteArray();
    }

    /** Handshake body: base seq + three channel blocks + fixed tail (values the camera accepts). */
    public static byte[] handshakeBody(int baseSeq) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        putU16(o, baseSeq);
        int[][] channels = {{100, 100}, {256, 400}, {20, 100}};
        for (int[] ch : channels) {
            putU16(o, ch[0]); putU16(o, ch[1]); putU16(o, 1472); putU16(o, 20);
            o.write(0); putU16(o, 100);
        }
        o.write(1); o.write(1); o.write(4); o.write(1); o.write(2);
        return o.toByteArray();
    }

    /** Ack body: three cursor groups (video/data/extra), each cursor twice + 4 zero bytes, then 00 00. */
    public static byte[] ackBody(int video, int data, int extra) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int cursor : new int[]{video, data, extra}) {
            putU16(o, cursor); putU16(o, cursor);
            o.write(0); o.write(0); o.write(0); o.write(0);
        }
        o.write(0); o.write(0);
        return o.toByteArray();
    }

    /** 12-byte routing header in front of a DUML frame inside a type-5 data packet. */
    public static byte[] routingHeader(int prevSeq, int seq, int counter) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        putU16(o, prevSeq); putU16(o, seq);
        o.write(0); o.write(0); o.write(0); o.write(0);
        o.write(counter & 0xFF); o.write(1); o.write(0); o.write(0);
        return o.toByteArray();
    }

    public static int pictureHeaderSize(byte[] data, int off, int len) {
        int size = data[off + 8] & 0x3F;
        return (size >= 12 && size <= len) ? size : 16;
    }

    /**
     * Rebuilds access units from video packet payloads (after the 20-byte header).
     * First packet of a picture: 00 00 01 FF, u32le AU size, header-length byte at +8.
     * Nothing is delivered before the first keyframe carrying parameter sets.
     */
    public static final class FrameAssembler {
        public interface Sink { void onAccessUnit(byte[] au, boolean keyframe, int codec); }

        private final Sink sink;
        private ByteArrayOutputStream data = new ByteArrayOutputStream();
        private int need = 0;
        private boolean headers = false;
        private int group = -1, finishedGroup = -1;
        private int nextSeq = -1;
        private boolean synced = false;
        private boolean dropping = false;
        private byte[] pendingParams = null;
        public int codec = Nal.CODEC_AVC;
        public int truncated = 0;
        public int keyframes = 0;
        public int delivered = 0;

        public FrameAssembler(Sink sink) { this.sink = sink; }

        public synchronized void add(int seq, int grp, byte[] pkt, int off, int len) {
            boolean lost = nextSeq >= 0 && seq != nextSeq;
            nextSeq = (seq + SEQ_STEP) & 0xFFFF;
            boolean isPictureStart = len >= 12 && pkt[off] == 0 && pkt[off + 1] == 0
                    && pkt[off + 2] == 1 && pkt[off + 3] == (byte) 0xFF;
            if (isPictureStart) {
                if (data.size() > 0) finish(true);
                else if (lost && !dropping) truncated++;
                dropping = false;
                headers = true;
                need = (pkt[off + 4] & 0xFF) | ((pkt[off + 5] & 0xFF) << 8)
                        | ((pkt[off + 6] & 0xFF) << 16) | ((pkt[off + 7] & 0xFF) << 24);
                int hdr = pictureHeaderSize(pkt, off, len);
                off += hdr; len -= hdr;
            } else if (need > 0) {
                if (lost) { finish(true); dropping = true; return; }
            } else if (headers) {
                if (!dropping) { dropping = true; truncated++; }
                return;
            } else {
                // No picture headers on this camera: split on transport group change.
                if (grp == finishedGroup) return;
                if (group >= 0 && grp != group) finish(false);
                if (group < 0) group = grp;
                data.write(pkt, off, len);
                return;
            }
            int part = Math.min(len, need);
            if (part > 0) { data.write(pkt, off, part); need -= part; }
            if (need == 0) finish(false);
        }

        public synchronized void finishIfIdleGroup() {
            if (group >= 0) finish(false);
        }

        private void finish(boolean shortPicture) {
            byte[] au = data.toByteArray();
            data = new ByteArrayOutputStream();
            need = 0;
            finishedGroup = group; group = -1;
            if (shortPicture) truncated++;
            au = Nal.stripPrivateSei(au);
            if (au.length == 0) return;
            int[] ps = Nal.parameterSets(au);
            if (ps != null) codec = ps[1];
            if (Nal.isParameterSetsOnly(au, codec)) {
                pendingParams = ps != null ? slice(au, ps[0]) : au;
                return;
            }
            if (pendingParams != null) {
                byte[] merged = new byte[pendingParams.length + au.length];
                System.arraycopy(pendingParams, 0, merged, 0, pendingParams.length);
                System.arraycopy(au, 0, merged, pendingParams.length, au.length);
                au = merged;
                pendingParams = null;
                ps = Nal.parameterSets(au);
            }
            boolean key = Nal.isKeyframe(au, codec);
            if (key && !shortPicture) keyframes++;
            if (!synced) {
                if (ps == null || !key) return;
                synced = true;
                au = slice(au, ps[0]);
            }
            delivered++;
            sink.onAccessUnit(au, key, codec);
        }

        private static byte[] slice(byte[] b, int from) {
            if (from <= 0) return b;
            byte[] out = new byte[b.length - from];
            System.arraycopy(b, from, out, 0, out.length);
            return out;
        }
    }
}
