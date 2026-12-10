package com.stec.mirror;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import com.github.serezhka.airplay.protocol.mirror.H264SpsDimensions;
import com.github.serezhka.airplay.server.Playback;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Receives decrypted AirPlay mirror data and plays it:
 * H.264 (Annex-B) video into a Surface and AAC-ELD audio into an AudioTrack.
 */
public class MirrorPlayer implements Playback {

    private static final String TAG = "StecMirror";
    private static final byte[] EMPTY = new byte[0];

    public interface Listener {
        void onMirrorStarted();
        void onVideoSize(int width, int height);
        void onMirrorStopped();
    }

    private final Listener listener;
    private volatile Surface surface;

    // ---------- video ----------
    private final LinkedBlockingQueue<byte[]> videoQueue = new LinkedBlockingQueue<>(240);
    private Thread videoThread;
    private MediaCodec videoCodec;
    private byte[] lastConfig;      // SPS+PPS buffer (Annex-B)
    private byte[] lastSps;
    private boolean firstFrameShown;
    private volatile boolean videoReset;

    // ---------- audio ----------
    private final LinkedBlockingQueue<byte[]> audioQueue = new LinkedBlockingQueue<>(400);
    private Thread audioThread;
    private volatile AudioStreamInfo audioInfo;
    private volatile float volume = 1f;

    public MirrorPlayer(Listener listener) {
        this.listener = listener;
    }

    /** Called by the activity when the display surface appears or disappears. */
    public void setSurface(Surface s) {
        surface = s;
        videoReset = true;            // rebuild decoder against the new surface
        videoQueue.offer(EMPTY);      // wake the thread
    }

    // =================================================================== video

    @Override
    public void onVideoFormat(VideoStreamInfo videoStreamInfo) {
        Log.i(TAG, "video format " + videoStreamInfo);
        startVideoThread();
    }

    @Override
    public void onVideo(byte[] bytes) {
        startVideoThread();
        if (!videoQueue.offer(bytes)) {
            // decoder is behind: drop the oldest frame rather than stall the network thread
            videoQueue.poll();
            videoQueue.offer(bytes);
        }
    }

    @Override
    public void onVideoSrcDisconnect() {
        Log.i(TAG, "video disconnected");
        stopVideoThread();
        listener.onMirrorStopped();
    }

    @Override
    public void onPresentationEnded() {
        stopVideoThread();
        stopAudioThread();
        listener.onMirrorStopped();
    }

    private synchronized void startVideoThread() {
        if (videoThread != null) return;
        videoQueue.clear();
        firstFrameShown = false;
        videoThread = new Thread(this::videoLoop, "mirror-video");
        videoThread.start();
    }

    private synchronized void stopVideoThread() {
        Thread t = videoThread;
        videoThread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(1000); } catch (InterruptedException ignored) { }
        }
        videoQueue.clear();
    }

    private void videoLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (!Thread.currentThread().isInterrupted()) {
                byte[] data = videoQueue.poll(100, TimeUnit.MILLISECONDS);
                if (videoReset) {
                    videoReset = false;
                    releaseVideoCodec();
                }
                if (data != null && data.length > 0) {
                    handleVideo(data);
                }
                drainVideo(info);
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            Log.e(TAG, "video loop", e);
        } finally {
            releaseVideoCodec();
        }
    }

    private void handleVideo(byte[] data) {
        byte[] sps = findNal(data, 7);
        boolean isConfig = sps != null;
        if (isConfig) {
            lastConfig = data;
            if (videoCodec != null && lastSps != null && !Arrays.equals(sps, lastSps)) {
                // phone rotated or changed resolution: start a fresh decoder
                releaseVideoCodec();
            }
            lastSps = sps;
        }
        if (videoCodec == null) {
            if (lastConfig == null || surface == null || !surface.isValid()) return;
            createVideoCodec();
            if (videoCodec == null) return;
            queue(videoCodec, lastConfig, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
            if (isConfig) return;
        }
        queue(videoCodec, data, isConfig ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG : 0);
    }

    private void createVideoCodec() {
        int w = 1920, h = 1080;
        byte[] spsNal = stripStartCode(lastSps);
        try {
            H264SpsDimensions.Dimensions d = H264SpsDimensions.parse(spsNal).orElse(null);
            if (d != null && d.width() > 0 && d.height() > 0) {
                w = d.width();
                h = d.height();
            }
        } catch (Exception e) {
            Log.w(TAG, "sps parse", e);
        }
        try {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);           // realtime
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            MediaCodec c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            try {
                c.configure(f, surface, null, 0);
            } catch (Exception lowLatencyRefused) {
                f.removeKey(MediaFormat.KEY_LOW_LATENCY);
                c.configure(f, surface, null, 0);
            }
            c.start();
            videoCodec = c;
            listener.onVideoSize(w, h);
            Log.i(TAG, "decoder " + c.getName() + " " + w + "x" + h);
        } catch (Exception e) {
            Log.e(TAG, "create decoder", e);
            videoCodec = null;
        }
    }

    private void drainVideo(MediaCodec.BufferInfo info) {
        MediaCodec c = videoCodec;
        if (c == null) return;
        try {
            while (true) {
                int idx = c.dequeueOutputBuffer(info, 0);
                if (idx >= 0) {
                    c.releaseOutputBuffer(idx, true);
                    if (!firstFrameShown) {
                        firstFrameShown = true;
                        listener.onMirrorStarted();
                    }
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = c.getOutputFormat();
                    int w = of.getInteger(MediaFormat.KEY_WIDTH);
                    int h = of.getInteger(MediaFormat.KEY_HEIGHT);
                    if (of.containsKey("crop-right") && of.containsKey("crop-left")) {
                        w = of.getInteger("crop-right") - of.getInteger("crop-left") + 1;
                    }
                    if (of.containsKey("crop-bottom") && of.containsKey("crop-top")) {
                        h = of.getInteger("crop-bottom") - of.getInteger("crop-top") + 1;
                    }
                    listener.onVideoSize(w, h);
                } else {
                    break;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "drain video", e);
            videoReset = true;
        }
    }

    private void releaseVideoCodec() {
        MediaCodec c = videoCodec;
        videoCodec = null;
        if (c != null) {
            try { c.stop(); } catch (Exception ignored) { }
            try { c.release(); } catch (Exception ignored) { }
        }
    }

    // =================================================================== audio

    @Override
    public void onAudioFormat(AudioStreamInfo info) {
        Log.i(TAG, "audio format " + info);
        stopAudioThread();
        audioInfo = info;
        if (info.getCompressionType() == AudioStreamInfo.CompressionType.AAC_ELD
                || info.getCompressionType() == AudioStreamInfo.CompressionType.AAC) {
            audioQueue.clear();
            audioThread = new Thread(this::audioLoop, "mirror-audio");
            audioThread.start();
        } else {
            Log.w(TAG, "audio codec not supported yet: " + info.getCompressionType());
        }
    }

    @Override
    public void onAudio(byte[] bytes) {
        if (audioThread == null) return;
        if (!audioQueue.offer(bytes)) {
            audioQueue.poll();
            audioQueue.offer(bytes);
        }
    }

    @Override
    public void onAudioSrcDisconnect() {
        stopAudioThread();
    }

    @Override
    public void onVolume(double v) {
        volume = (float) Math.max(0, Math.min(1, v));
    }

    @Override
    public double volume() {
        return volume;
    }

    private synchronized void stopAudioThread() {
        Thread t = audioThread;
        audioThread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(1000); } catch (InterruptedException ignored) { }
        }
        audioQueue.clear();
    }

    private void audioLoop() {
        AudioStreamInfo info = audioInfo;
        boolean eld = info.getCompressionType() == AudioStreamInfo.CompressionType.AAC_ELD;
        int rate = 44100, channels = 2;
        MediaCodec codec = null;
        AudioTrack track = null;
        try {
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels);
            if (eld) {
                f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD);
                // AudioSpecificConfig: AAC-ELD, 44.1 kHz, stereo, 480 samples per frame
                f.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[]{(byte) 0xF8, (byte) 0xE8, 0x50, 0x00}));
            } else {
                f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                f.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[]{0x12, 0x10}));
            }
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(f, null, null, 0);
            codec.start();

            int minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minBuf * 2, 16384))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();

            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            byte[] pcm = new byte[16384];
            float appliedVolume = -1;
            while (!Thread.currentThread().isInterrupted()) {
                byte[] data = audioQueue.poll(100, TimeUnit.MILLISECONDS);
                if (data != null && data.length > 0) {
                    queue(codec, data, 0);
                }
                int idx;
                while ((idx = codec.dequeueOutputBuffer(bi, 0)) >= 0) {
                    ByteBuffer out = codec.getOutputBuffer(idx);
                    if (out != null && bi.size > 0) {
                        if (pcm.length < bi.size) pcm = new byte[bi.size];
                        out.position(bi.offset);
                        out.get(pcm, 0, bi.size);
                        track.write(pcm, 0, bi.size);
                    }
                    codec.releaseOutputBuffer(idx, false);
                }
                if (appliedVolume != volume) {
                    appliedVolume = volume;
                    track.setVolume(appliedVolume);
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            Log.e(TAG, "audio loop", e);
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) { }
                try { codec.release(); } catch (Exception ignored) { }
            }
            if (track != null) {
                try { track.stop(); } catch (Exception ignored) { }
                track.release();
            }
        }
    }

    // =================================================================== helpers

    private static void queue(MediaCodec c, byte[] data, int flags) {
        int idx = c.dequeueInputBuffer(50_000);
        if (idx < 0) return;   // decoder busy: drop this unit
        ByteBuffer in = c.getInputBuffer(idx);
        if (in == null) return;
        in.clear();
        int n = Math.min(data.length, in.remaining());
        in.put(data, 0, n);
        c.queueInputBuffer(idx, 0, n, System.nanoTime() / 1000, flags);
    }

    /** Returns the NAL unit of the given type (with its start code) or null. */
    private static byte[] findNal(byte[] d, int type) {
        int i = 0;
        while (i + 4 < d.length) {
            int sc = startCode(d, i);
            if (sc > 0 && (d[i + sc] & 0x1F) == type) {
                int s = i;
                int j = i + sc;
                while (j + 3 < d.length && startCode(d, j) == 0) j++;
                int e = (j + 3 < d.length) ? j : d.length;
                return Arrays.copyOfRange(d, s, e);
            }
            i += sc > 0 ? sc : 1;
        }
        return null;
    }

    private static int startCode(byte[] d, int i) {
        if (i + 3 < d.length && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) return 4;
        if (i + 2 < d.length && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return 3;
        return 0;
    }

    private static byte[] stripStartCode(byte[] nal) {
        if (nal == null) return new byte[0];
        int sc = startCode(nal, 0);
        return sc > 0 ? Arrays.copyOfRange(nal, sc, nal.length) : nal;
    }

    public void release() {
        stopVideoThread();
        stopAudioThread();
    }
}
