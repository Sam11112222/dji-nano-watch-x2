package com.sam11112222.nanowatch;

/**
 * Pure, unit-testable policy for connection retries and picture rotation.
 * Kept free of Android types so desktop tests can pin the behaviour down.
 */
public final class SessionPolicy {
    private SessionPolicy() {}

    // ------------------------------------------------------------ retries

    /**
     * One tap on "连接相机" runs this many internal rounds (re-poke,
     * re-handshake, re-join Wi-Fi, BLE re-wake) before giving up and
     * showing the failure panel. On the real watch the first round often
     * races the camera AP/DHCP waking up, so a single round is not enough.
     */
    public static final int MAX_CONNECT_ROUNDS = 6;

    /** Overall budget for the internal rounds, from the first datalink try. */
    public static final long CONNECT_DEADLINE_MS = 150_000L;

    /** Backoff before round {@code round} (1-based; round 1 is immediate). */
    public static long retryDelayMs(int round) {
        switch (round) {
            case 1: return 0L;
            case 2: return 1_000L;
            case 3: return 2_000L;
            case 4: return 3_000L;
            case 5: return 5_000L;
            default: return 8_000L;
        }
    }

    /**
     * Whether another internal round should run after {@code failedRound}
     * failed, given how long the whole connect attempt has been running.
     */
    public static boolean shouldRetry(int failedRound, long elapsedMs) {
        return failedRound < MAX_CONNECT_ROUNDS && elapsedMs < CONNECT_DEADLINE_MS;
    }

    /**
     * Which recovery a failed round should take next, in priority order:
     * already on the camera subnet -> just retry the datalink; known SSID
     * -> re-join the camera Wi-Fi; otherwise re-wake over BLE. Every third
     * round re-wakes over BLE even with a known SSID, because a sleeping
     * camera may never bring its AP up for a plain Wi-Fi join.
     */
    public static final int RECOVER_DATALINK = 0;
    public static final int RECOVER_JOIN_WIFI = 1;
    public static final int RECOVER_BLE_WAKE = 2;
    public static final int RECOVER_WAIT_WIFI = 3; // manual variant: wait for the network

    public static int recoveryFor(int nextRound, boolean onCameraSubnet,
                                  boolean hasCredentials, boolean manualWifi) {
        if (onCameraSubnet) return RECOVER_DATALINK;
        if (manualWifi) return RECOVER_WAIT_WIFI;
        if (!hasCredentials) return RECOVER_BLE_WAKE;
        if (nextRound % 3 == 0) return RECOVER_BLE_WAKE;
        return RECOVER_JOIN_WIFI;
    }

    // ------------------------------------------------------------ manual gate (1.5)

    /**
     * The camera datalink may only be started/re-tried automatically inside
     * an attempt Sam explicitly tapped ("已连上，继续" or a port scan) and
     * only until a picture has streamed. Joining the camera Wi-Fi alone
     * never auto-connects the camera.
     */
    public static boolean mayAutoConnectCamera(boolean attemptActive,
                                               boolean streamedOnce) {
        return attemptActive && !streamedOnce;
    }

    /**
     * After a disconnect, return to the manual gate and wait for Sam
     * instead of auto-reconnecting: true once a picture has streamed, and
     * also before any tapped attempt (Wi-Fi joined but not yet continued).
     */
    public static boolean shouldReturnToManualGate(boolean streamedOnce,
                                                   boolean attemptActive) {
        return streamedOnce || !attemptActive;
    }

    /** True for an address/gateway pair that looks like the camera AP. */
    public static boolean isCameraSubnet(String ip, String gateway) {
        return (ip != null && ip.startsWith("192.168.2."))
                || "192.168.2.1".equals(gateway);
    }

    // ------------------------------------------------------------ rotation

    /** Manual rotation sentinel: follow the stream (size/rotation metadata). */
    public static final int ROTATION_AUTO = -1;

    /** Normalise any degree value to 0/90/180/270. */
    public static int normalizeRotation(int degrees) {
        int d = ((degrees % 360) + 360) % 360;
        return ((d + 45) / 90 * 90) % 360;
    }

    /** Next manual rotation when the rotate button is tapped. */
    public static int nextRotation(int effectiveDegrees) {
        return (normalizeRotation(effectiveDegrees) + 90) % 360;
    }

    /** Manual choice wins over the automatic one. */
    public static int effectiveRotation(int manualDegrees, int autoDegrees) {
        return manualDegrees == ROTATION_AUTO
                ? normalizeRotation(autoDegrees)
                : normalizeRotation(manualDegrees);
    }

    public static boolean swapsAxes(int degrees) {
        int d = normalizeRotation(degrees);
        return d == 90 || d == 270;
    }

    /**
     * Size of the picture's bounding box on a {@code viewW}x{@code viewH}
     * round screen. Fit: the whole frame inscribed in the circle (all four
     * corners inside). Fill: cover the screen (drag to pan). Rotation swaps
     * the effective aspect, so a portrait picture fits height-first.
     *
     * @return {boundingWidth, boundingHeight} in view pixels
     */
    public static float[] boundingSize(int viewW, int viewH, int videoW, int videoH,
                                       int rotationDegrees, boolean fill) {
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0)
            return new float[]{viewW, viewH};
        float aspect = (float) videoW / videoH;
        if (swapsAxes(rotationDegrees)) aspect = 1f / aspect;
        float boundW, boundH;
        if (fill) {
            boundH = viewH;
            boundW = boundH * aspect;
            if (boundW < viewW) { boundW = viewW; boundH = boundW / aspect; }
        } else {
            float d = Math.min(viewW, viewH);
            boundW = d * aspect / (float) Math.sqrt(aspect * aspect + 1);
            boundH = boundW / aspect;
        }
        return new float[]{boundW, boundH};
    }

    /**
     * Pre-rotation draw size for the texture: the bounding box with axes
     * swapped back when the picture is turned sideways.
     */
    public static float[] drawSize(int viewW, int viewH, int videoW, int videoH,
                                   int rotationDegrees, boolean fill) {
        float[] b = boundingSize(viewW, viewH, videoW, videoH, rotationDegrees, fill);
        return swapsAxes(rotationDegrees) ? new float[]{b[1], b[0]} : b;
    }
}
