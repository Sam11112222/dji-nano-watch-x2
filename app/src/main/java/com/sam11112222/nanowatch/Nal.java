package com.sam11112222.nanowatch;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/** Annex-B H.264/H.265 helpers: NAL scan, parameter sets, keyframe detection, private-SEI removal. */
public final class Nal {
    public static final int CODEC_AVC = 0;
    public static final int CODEC_HEVC = 1;

    private Nal() {}

    /** Offsets of each NAL unit's first byte (after a 00 00 01 start code). */
    public static List<Integer> nalStarts(byte[] unit) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i + 2 < unit.length; i++) {
            if (unit[i] == 0 && unit[i + 1] == 0 && unit[i + 2] == 1) {
                out.add(i + 3);
                i += 2;
            }
        }
        return out;
    }

    private static boolean isAvcProfile(int b) {
        switch (b) {
            case 44: case 66: case 77: case 83: case 86: case 88: case 100: case 110:
            case 118: case 122: case 128: case 134: case 135: case 138: case 139:
            case 144: case 244: return true;
            default: return false;
        }
    }

    /** Returns {offsetOfStartCode, codec} of the first parameter set, or null. */
    public static int[] parameterSets(byte[] unit) {
        for (int at : nalStarts(unit)) {
            if (at + 1 >= unit.length) continue;
            int first = unit[at] & 0xFF, second = unit[at + 1] & 0xFF;
            int codec = -1;
            if ((first == 0x40 || first == 0x42 || first == 0x44) && second == 0x01) codec = CODEC_HEVC;
            else if ((first & 0x80) == 0 && (first & 0x1F) == 7 && isAvcProfile(second)) codec = CODEC_AVC;
            if (codec >= 0) {
                int start = at - 3;
                if (start > 0 && unit[start - 1] == 0) start--;
                return new int[]{start, codec};
            }
        }
        return null;
    }

    public static boolean hasParameterSets(byte[] unit) { return parameterSets(unit) != null; }

    /** True if the AU contains a keyframe slice (AVC IDR type 5 / HEVC IRAP 16-21). */
    public static boolean isKeyframe(byte[] unit, int codec) {
        for (int at : nalStarts(unit)) {
            if (at >= unit.length) continue;
            int first = unit[at] & 0xFF;
            if (codec == CODEC_HEVC) {
                int type = (first >>> 1) & 0x3F;
                if (type >= 16 && type <= 21) return true;
            } else {
                if ((first & 0x80) == 0 && (first & 0x1F) == 5) return true;
            }
        }
        return false;
    }

    /** True if the AU is parameter sets only (no slice). */
    public static boolean isParameterSetsOnly(byte[] unit, int codec) {
        boolean params = false;
        for (int at : nalStarts(unit)) {
            if (at >= unit.length) continue;
            int first = unit[at] & 0xFF;
            if (codec == CODEC_HEVC) {
                int type = (first >>> 1) & 0x3F;
                if (type >= 32 && type <= 34) params = true;
                else if (type < 32) return false;
            } else {
                int type = first & 0x1F;
                if ((first & 0x80) == 0 && (type == 7 || type == 8)) params = true;
                else if ((first & 0x80) == 0 && (type == 1 || type == 5)) return false;
            }
        }
        return params;
    }

    /** Extract one NAL (with 4-byte start code) of the given AVC type, or null. */
    public static byte[] extractAvcNal(byte[] unit, int wantType) {
        List<Integer> starts = nalStarts(unit);
        for (int i = 0; i < starts.size(); i++) {
            int at = starts.get(i);
            if (at >= unit.length) continue;
            int first = unit[at] & 0xFF;
            if ((first & 0x80) != 0 || (first & 0x1F) != wantType) continue;
            int end = unit.length;
            if (i + 1 < starts.size()) {
                end = starts.get(i + 1) - 3;
                if (end > at && unit[end - 1] == 0) end--;
            }
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(0); o.write(0); o.write(0); o.write(1);
            o.write(unit, at, end - at);
            return o.toByteArray();
        }
        return null;
    }

    private static final byte[] PRIVATE_SEI = {0, 0, 1, 6, (byte) 0xF0, 0x19};
    private static final int PRIVATE_SEI_SIZE = 3 + 3 + 25 + 1;

    /**
     * The Nano adds a private SEI (type 6, payload type 0xF0, 25 raw unescaped bytes, 0x80 stop)
     * to each picture. The raw bytes can contain 00 00 01, so remove the whole SEI by fixed length.
     */
    public static byte[] stripPrivateSei(byte[] unit) {
        int search = 0;
        byte[] cur = unit;
        while (true) {
            int i = indexOf(cur, PRIVATE_SEI, search);
            if (i < 0) return cur;
            int end = i + PRIVATE_SEI_SIZE;
            if (end > cur.length || cur[end - 1] != (byte) 0x80) { search = i + 1; continue; }
            int start = i;
            if (start > 0 && cur[start - 1] == 0) start--; // 4-byte start code
            byte[] next = new byte[cur.length - (end - start)];
            System.arraycopy(cur, 0, next, 0, start);
            System.arraycopy(cur, end, next, start, cur.length - end);
            cur = next;
            search = start;
        }
    }

    /**
     * Picture size from the AVC SPS inside an access unit, or null when there
     * is no SPS / it cannot be parsed. This is how a portrait stream
     * (720x1280) is told apart from a landscape one (1280x720) before the
     * decoder reports its output format — the 02/80 status push carries no
     * orientation field (checked against the osmo-client protocol doc).
     */
    public static int[] avcSpsDimensions(byte[] unit) {
        byte[] sps = extractAvcNal(unit, 7);
        if (sps == null || sps.length < 8) return null;
        // Strip start code + NAL header, remove emulation-prevention bytes.
        ByteArrayOutputStream rbsp = new ByteArrayOutputStream();
        for (int i = 5; i < sps.length; i++) {
            if (i + 2 < sps.length && sps[i] == 0 && sps[i + 1] == 0 && sps[i + 2] == 3) {
                rbsp.write(0); rbsp.write(0); i += 2;
            } else {
                rbsp.write(sps[i]);
            }
        }
        BitReader br = new BitReader(rbsp.toByteArray());
        try {
            int profile = br.u(8);
            br.u(8); br.u(8); // constraint flags + level
            br.ue(); // sps id
            int chromaFormat = 1;
            if (profile == 100 || profile == 110 || profile == 122 || profile == 244
                    || profile == 44 || profile == 83 || profile == 86 || profile == 118
                    || profile == 128 || profile == 138 || profile == 139 || profile == 134
                    || profile == 135) {
                chromaFormat = br.ue();
                if (chromaFormat == 3) br.u(1); // separate colour plane
                br.ue(); // bit depth luma - 8
                br.ue(); // bit depth chroma - 8
                br.u(1); // qpprime y zero transform bypass
                if (br.u(1) == 1) return null; // scaling matrices: not parsed
            }
            br.ue(); // log2 max frame num - 4
            int pocType = br.ue();
            if (pocType == 0) {
                br.ue();
            } else if (pocType == 1) {
                br.u(1); br.se(); br.se();
                int cycles = br.ue();
                for (int i = 0; i < cycles; i++) br.se();
            }
            br.ue(); // max num ref frames
            br.u(1); // gaps in frame num allowed
            int widthMb = br.ue() + 1;
            int heightMap = br.ue() + 1;
            int frameMbsOnly = br.u(1);
            if (frameMbsOnly == 0) br.u(1); // mb adaptive frame field
            br.u(1); // direct 8x8 inference
            int cropLeft = 0, cropRight = 0, cropTop = 0, cropBottom = 0;
            if (br.u(1) == 1) {
                cropLeft = br.ue(); cropRight = br.ue();
                cropTop = br.ue(); cropBottom = br.ue();
            }
            int width = widthMb * 16;
            int height = (2 - frameMbsOnly) * heightMap * 16;
            // Crop units depend on chroma subsampling (4:2:0 -> 2x2 luma).
            int subW = chromaFormat == 1 || chromaFormat == 2 ? 2 : 1;
            int subH = chromaFormat == 1 ? 2 : 1;
            if (chromaFormat == 0) { subW = 1; subH = 2 - frameMbsOnly; }
            width -= (cropLeft + cropRight) * subW;
            height -= (cropTop + cropBottom) * subH * (2 - frameMbsOnly);
            if (width <= 0 || height <= 0 || width > 8192 || height > 8192) return null;
            return new int[]{width, height};
        } catch (Exception e) {
            return null;
        }
    }

    /** Minimal Exp-Golomb bit reader for SPS parsing. */
    private static final class BitReader {
        private final byte[] data;
        private int pos = 0;
        BitReader(byte[] data) { this.data = data; }
        int u(int bits) {
            int v = 0;
            for (int i = 0; i < bits; i++) {
                int byteIdx = pos >>> 3;
                if (byteIdx >= data.length) throw new IndexOutOfBoundsException();
                v = (v << 1) | ((data[byteIdx] >>> (7 - (pos & 7))) & 1);
                pos++;
            }
            return v;
        }
        int ue() {
            int zeros = 0;
            while (u(1) == 0) {
                zeros++;
                if (zeros > 31) throw new IllegalArgumentException("bad ue");
            }
            return (1 << zeros) - 1 + (zeros == 0 ? 0 : u(zeros));
        }
        int se() {
            int v = ue();
            return (v % 2 == 1) ? (v + 1) / 2 : -v / 2;
        }
    }

    public static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
