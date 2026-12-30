package com.sam11112222.nanowatch;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** MediaCodec hardware decoder fed with Annex-B access units on a worker thread. */
public final class VideoDecoder {
    public interface Listener {
        void onVideoSize(int width, int height);
        /** Rotation metadata from the stream, degrees clockwise (0 if none). */
        default void onVideoRotation(int degrees) {}
        void onDecoderError(String message);
        void onFirstFrame();
    }

    private static final class Au {
        final byte[] data; final boolean key; final int codec;
        Au(byte[] d, boolean k, int c) { data = d; key = k; codec = c; }
    }

    private final Listener listener;
    private final ArrayBlockingQueue<Au> queue = new ArrayBlockingQueue<>(12);
    private volatile boolean running = false;
    private volatile Surface surface;
    private Thread thread;
    private int currentCodec = -1;
    private int configuredW = 0, configuredH = 0;
    private volatile boolean firstFrameSent = false;
    public volatile int dropped = 0;

    public VideoDecoder(Listener listener) { this.listener = listener; }

    public void setSurface(Surface surface) { this.surface = surface; }

    /** Next decoded frame counts as a first frame again (new session). */
    public void resetFirstFrame() { firstFrameSent = false; }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "video-decoder");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        queue.clear();
        if (thread != null) thread.interrupt();
    }

    /** Non-blocking; drops oldest non-keyframe pressure by discarding when full. */
    public void feed(byte[] au, boolean keyframe, int codec) {
        if (!running) return;
        Au item = new Au(au, keyframe, codec);
        if (!queue.offer(item)) {
            queue.poll();
            dropped++;
            queue.offer(item);
        }
    }

    private void loop() {
        MediaCodec codec = null;
        long pts = 0;
        try {
            while (running) {
                Au au = queue.poll(200, TimeUnit.MILLISECONDS);
                if (au == null) {
                    if (codec != null) drain(codec);
                    continue;
                }
                if (surface == null || !surface.isValid()) continue;
                // Portrait shooting may switch the stream to 720x1280 (or
                // back). The SPS in each keyframe says the true size; when
                // it changes, rebuild the codec at the new size instead of
                // stretching the old 1280x720 configuration.
                int[] spsSize = au.codec == Nal.CODEC_AVC
                        ? Nal.avcSpsDimensions(au.data) : null;
                boolean sizeChanged = spsSize != null
                        && (spsSize[0] != configuredW || spsSize[1] != configuredH);
                if (codec == null || au.codec != currentCodec || sizeChanged) {
                    if (codec != null) { try { codec.stop(); codec.release(); } catch (Exception ignored) {} }
                    firstFrameSent = false;
                    int w = spsSize != null ? spsSize[0] : 1280;
                    int h = spsSize != null ? spsSize[1] : 720;
                    codec = createCodec(au, w, h);
                    currentCodec = au.codec;
                    configuredW = w; configuredH = h;
                    if (codec == null) { configuredW = 0; configuredH = 0; continue; }
                    listener.onVideoSize(w, h);
                }
                int idx = codec.dequeueInputBuffer(5000);
                if (idx < 0) { dropped++; drain(codec); continue; }
                ByteBuffer in = codec.getInputBuffer(idx);
                if (in == null) { codec.queueInputBuffer(idx, 0, 0, pts, 0); continue; }
                in.clear();
                int len = Math.min(au.data.length, in.capacity());
                in.put(au.data, 0, len);
                pts += 33333;
                codec.queueInputBuffer(idx, 0, len, pts,
                        au.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                drain(codec);
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            if (running) listener.onDecoderError("视频解码失败：" + e.getMessage());
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
        }
    }

    private MediaCodec createCodec(Au first, int width, int height) {
        try {
            String mime = first.codec == Nal.CODEC_HEVC
                    ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
            MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
            if (first.codec == Nal.CODEC_AVC) {
                byte[] sps = Nal.extractAvcNal(first.data, 7);
                byte[] pps = Nal.extractAvcNal(first.data, 8);
                if (sps != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                if (pps != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
            }
            if (Build.VERSION.SDK_INT >= 30) {
                try { format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Exception ignored) {}
            }
            try { format.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Exception ignored) {}
            MediaCodec codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, surface, null, 0);
            codec.start();
            return codec;
        } catch (Exception e) {
            listener.onDecoderError("无法创建视频解码器（"
                    + (first.codec == Nal.CODEC_HEVC ? "H.265" : "H.264") + "）：" + e.getMessage());
            return null;
        }
    }

    private void drain(MediaCodec codec) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int idx = codec.dequeueOutputBuffer(info, 0);
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = codec.getOutputFormat();
                int w = f.containsKey(MediaFormat.KEY_WIDTH) ? f.getInteger(MediaFormat.KEY_WIDTH) : 1280;
                int h = f.containsKey(MediaFormat.KEY_HEIGHT) ? f.getInteger(MediaFormat.KEY_HEIGHT) : 720;
                if (f.containsKey("crop-right") && f.containsKey("crop-left"))
                    w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
                if (f.containsKey("crop-bottom") && f.containsKey("crop-top"))
                    h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
                listener.onVideoSize(w, h);
                int rotation = f.containsKey(MediaFormat.KEY_ROTATION)
                        ? f.getInteger(MediaFormat.KEY_ROTATION) : 0;
                listener.onVideoRotation(rotation);
            } else if (idx >= 0) {
                // Any output buffer is a decoded frame. Do not gate on
                // info.size: some devices report size 0 for buffers rendered
                // straight to the surface, which left the "waiting for
                // picture" overlay up over a live picture on the real watch.
                codec.releaseOutputBuffer(idx, true);
                if (!firstFrameSent) {
                    firstFrameSent = true;
                    listener.onFirstFrame();
                }
            } else {
                return;
            }
        }
    }
}
