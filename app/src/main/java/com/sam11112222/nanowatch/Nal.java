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

    public static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
