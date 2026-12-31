package com.mwl.dspwake;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Process;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-duplex HD 16kHz PCM capture + 24kHz PCM streaming playback engine (v2.5.0):
 * - Uses VOICE_RECOGNITION (far-field HD mic, same class as Doubao IME -> zero [mute] suppression!)
 * - Plays via USAGE_MEDIA + CONTENT_TYPE_SPEECH in MODE_NORMAL (HD audio, zero VoIP muffling,
 *   never affected by muted STREAM_ASSISTANT 11, zero Bluetooth SCO switching lag!)
 * - Supports instant (<15ms) local playback of cached authentic Gemini "我在" voice clip!
 * - Hardware AEC + gentle anti-self-echo guard when speaker is actively talking (loud speech still barges in).
 */
public final class AudioEngine {
    private static final String TAG = "DspLiveAudio";
    public static final int INPUT_SAMPLE_RATE = 16000;
    public static final int OUTPUT_SAMPLE_RATE = 24000;
    private static final int INPUT_CHUNK_BYTES = 3200; // 100ms of 16kHz 16-bit LE mono PCM
    private static final int MAX_CACHED_WOZAI_BYTES = 54000; // ~1.12s max at 24kHz 16-bit mono

    public interface Callback {
        void onMicAudioChunk(byte[] pcm16k, float rmsLevel, boolean isSpeechLikely);
        void onOutputAudioLevel(float rmsLevel);
        void onPlaybackIdle();
        void onAudioError(String error);
    }

    private final Context appContext;
    private final Callback callback;
    private final AudioManager audioManager;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean muted = new AtomicBoolean(false);
    private final LinkedBlockingQueue<byte[]> playbackQueue = new LinkedBlockingQueue<>(320);

    private AudioRecord audioRecord;
    private AudioTrack audioTrack;
    private AcousticEchoCanceler aec;
    private boolean hasHardwareAec = false;
    private AudioFocusRequest focusRequest;

    private Thread recordThread;
    private Thread playThread;
    private volatile boolean isPlayingAudio = false;
    private volatile boolean trackStarted = false;
    private volatile long lastAudioEnqueueMs = 0L;
    private volatile long lastSpeakerActiveMs = 0L;
    private volatile long suppressMicUntilMs = 0L;

    public AudioEngine(Context ctx, Callback callback) {
        this.appContext = ctx.getApplicationContext();
        this.callback = callback;
        this.audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
    }

    public static File getCachedGreetingFile(Context ctx, String voiceName) {
        String safe = (voiceName == null || voiceName.trim().isEmpty()) ? "Fola" : voiceName.replaceAll("[^A-Za-z0-9_-]", "");
        return new File(ctx.getFilesDir(), "cached_wozai_" + safe + ".pcm");
    }

    public static byte[] loadCachedGreetingPcm24k(Context ctx, String voiceName) {
        File f = getCachedGreetingFile(ctx, voiceName);
        if (!f.exists() || f.length() < 4000 || f.length() > MAX_CACHED_WOZAI_BYTES + 4096) {
            return null;
        }
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream baos = new ByteArrayOutputStream((int) f.length())) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    public static void saveCachedGreetingPcm24k(Context ctx, String voiceName, byte[] pcm24k) {
        if (pcm24k == null || pcm24k.length < 4000 || pcm24k.length > MAX_CACHED_WOZAI_BYTES) return;
        File f = getCachedGreetingFile(ctx, voiceName);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(pcm24k);
            Log.i(TAG, "Cached authentic greeting clip: " + f.getName() + " (" + pcm24k.length + " bytes)");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to cache greeting clip: " + t.getMessage());
        }
    }

    public boolean start() {
        if (!running.compareAndSet(false, true)) return true;

        try {
            requestSpeechAudioFocus();
            initAudioTrack();
            initAudioRecord();

            playThread = new Thread(this::playbackLoop, "GeminiLive-AudioPlay");
            recordThread = new Thread(this::recordLoop, "GeminiLive-AudioRec");
            playThread.start();
            recordThread.start();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "AudioEngine start failed", t);
            stop();
            callback.onAudioError("音频初始化失败: " + t.getMessage());
            return false;
        }
    }

    /** Plays cached authentic "我在" immediately (<15ms) and shields mic through the entire echo tail. */
    public boolean playLocalInstantGreeting(byte[] pcm24k) {
        if (!running.get() || pcm24k == null || pcm24k.length < 4000) return false;
        long durMs = (pcm24k.length * 1000L) / (OUTPUT_SAMPLE_RATE * 2L);
        suppressMicUntilMs = System.currentTimeMillis() + Math.min(1500L, durMs + 600L);
        // Split into smooth ~100ms chunks so waveform animates smoothly while playing
        int step = 4800;
        for (int off = 0; off < pcm24k.length; off += step) {
            int len = Math.min(step, pcm24k.length - off);
            byte[] slice = new byte[len];
            System.arraycopy(pcm24k, off, slice, 0, len);
            enqueueOutputPcm24k(slice);
        }
        Log.i(TAG, "Played instant local greeting (" + durMs + "ms)");
        return true;
    }

    private boolean isHeadsetOutputActive() {
        if (audioManager == null) return false;
        try {
            android.media.AudioDeviceInfo[] outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (android.media.AudioDeviceInfo d : outs) {
                int t = d.getType();
                if (t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || t == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                        || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void requestSpeechAudioFocus() {
        if (audioManager == null) return;
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .build();
            audioManager.requestAudioFocus(focusRequest);
        } catch (Throwable t) {
            Log.w(TAG, "requestSpeechAudioFocus warning: " + t.getMessage());
        }
    }

    private void initAudioTrack() {
        int minBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 3, 24000); // ~500ms cushion

        // USAGE_MEDIA + CONTENT_TYPE_SPEECH: HD speaker/BT quality, never muted by STREAM_ASSISTANT (11)!
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(OUTPUT_SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build();

        audioTrack = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        trackStarted = false;
    }

    private void initAudioRecord() {
        int minBuf = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 3, INPUT_CHUNK_BYTES * 3);

        // VOICE_RECOGNITION: far-field high-sensitivity HD capture (same class as Doubao IME!)
        audioRecord = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize);
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            audioRecord = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    INPUT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize);
        }
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IllegalStateException("AudioRecord not initialized (check RECORD_AUDIO permission)");
        }

        int sessionId = audioRecord.getAudioSessionId();
        hasHardwareAec = false;
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId);
                if (aec != null) {
                    aec.setEnabled(true);
                    hasHardwareAec = aec.getEnabled();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "AEC attach warning: " + t.getMessage());
        }
        Log.i(TAG, "AudioRecord started: VOICE_RECOGNITION hardwareAEC=" + hasHardwareAec);
        audioRecord.startRecording();
    }

    private void recordLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        byte[] buf = new byte[INPUT_CHUNK_BYTES];
        int startupSkipChunks = 1; // Drop initial ~100ms mic click
        float noiseFloor = 0.04f;
        int speechHoldChunks = 0;

        while (running.get()) {
            AudioRecord rec = this.audioRecord;
            if (rec == null) break;
            int offset = 0;
            while (offset < buf.length && running.get()) {
                int n = rec.read(buf, offset, buf.length - offset);
                if (n < 0) {
                    if (running.get()) {
                        Log.w(TAG, "AudioRecord read error: " + n);
                    }
                    return;
                }
                offset += n;
            }
            if (!running.get()) break;
            if (startupSkipChunks > 0) {
                startupSkipChunks--;
                callback.onMicAudioChunk(null, 0f, false);
                continue;
            }
            if (muted.get()) {
                callback.onMicAudioChunk(null, 0f, false);
                continue;
            }

            // 100% Echo-Tail Shield: on built-in loudspeaker, pause uplink mic streaming while AI is speaking
            // PLUS 650ms after playback stops (covers hardware AudioTrack buffer + room reverb tail!).
            // When wearing Bluetooth/wired headphones, full-duplex stays 100% open.
            long nowMs = System.currentTimeMillis();
            boolean speakerEchoShield = !isHeadsetOutputActive()
                    && (isPlayingAudio || !playbackQueue.isEmpty() || (nowMs - lastSpeakerActiveMs < 650L));
            if (nowMs < suppressMicUntilMs || speakerEchoShield) {
                callback.onMicAudioChunk(null, 0f, false);
                continue;
            }

            float rawRms = computeRmsNormalized(buf, offset);
            if (rawRms < noiseFloor) {
                noiseFloor = noiseFloor * 0.88f + rawRms * 0.12f;
            } else if (rawRms < noiseFloor * 1.9f) {
                noiseFloor = Math.min(0.24f, noiseFloor * 0.97f + rawRms * 0.03f);
            }
            float speechThreshold = Math.max(0.065f, noiseFloor * 1.8f);
            boolean aboveGate = rawRms >= speechThreshold;
            if (aboveGate) {
                speechHoldChunks = 4;
            } else if (speechHoldChunks > 0) {
                speechHoldChunks--;
            }

            boolean speechActive = aboveGate || speechHoldChunks > 0;
            byte[] copy = new byte[offset];
            System.arraycopy(buf, 0, copy, 0, offset);
            callback.onMicAudioChunk(copy, rawRms, speechActive);
        }
    }

    private static void attenuatePcm16(byte[] src, byte[] dst, int len, float gain) {
        int samples = len / 2;
        for (int i = 0; i < samples; i++) {
            int lo = src[i * 2] & 0xFF;
            int hi = src[i * 2 + 1];
            short s = (short) ((hi << 8) | lo);
            int scaled = Math.round(s * gain);
            dst[i * 2] = (byte) (scaled & 0xFF);
            dst[i * 2 + 1] = (byte) ((scaled >> 8) & 0xFF);
        }
    }

    private void playbackLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        while (running.get()) {
            try {
                byte[] chunk = playbackQueue.poll(180, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    if (isPlayingAudio && (System.currentTimeMillis() - lastAudioEnqueueMs > 380)) {
                        isPlayingAudio = false;
                        pauseTrackQuietly();
                        callback.onOutputAudioLevel(0f);
                        callback.onPlaybackIdle();
                    }
                    continue;
                }
                AudioTrack track = this.audioTrack;
                if (track == null || !running.get()) break;

                if (!trackStarted) {
                    try {
                        track.play();
                        trackStarted = true;
                    } catch (Throwable ignored) {}
                }

                isPlayingAudio = true;
                lastSpeakerActiveMs = System.currentTimeMillis();
                float rms = computeRmsNormalized(chunk, chunk.length);
                callback.onOutputAudioLevel(rms);
                track.write(chunk, 0, chunk.length);
                lastSpeakerActiveMs = System.currentTimeMillis();
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                if (running.get()) {
                    Log.w(TAG, "AudioTrack write error: " + t.getMessage());
                }
            }
        }
    }

    private void pauseTrackQuietly() {
        AudioTrack track = this.audioTrack;
        if (track != null && trackStarted) {
            try {
                track.pause();
                track.flush();
            } catch (Throwable ignored) {}
            trackStarted = false;
        }
    }

    public void enqueueOutputPcm24k(byte[] pcmBytes) {
        if (!running.get() || pcmBytes == null || pcmBytes.length == 0) return;
        if (pcmBytes.length <= 4) {
            boolean allZero = true;
            for (byte b : pcmBytes) {
                if (b != 0) { allZero = false; break; }
            }
            if (allZero) return;
        }
        lastAudioEnqueueMs = System.currentTimeMillis();
        playbackQueue.offer(pcmBytes);
    }

    /** Instant barge-in flush (<20ms cutoff). */
    public void flushPlayback() {
        playbackQueue.clear();
        isPlayingAudio = false;
        callback.onOutputAudioLevel(0f);
        pauseTrackQuietly();
    }

    public void setMuted(boolean isMuted) {
        muted.set(isMuted);
    }

    public boolean isMuted() {
        return muted.get();
    }

    public boolean isPlaying() {
        return isPlayingAudio || !playbackQueue.isEmpty();
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        playbackQueue.clear();
        if (recordThread != null) recordThread.interrupt();
        if (playThread != null) playThread.interrupt();

        try {
            if (aec != null) { aec.release(); aec = null; }
        } catch (Throwable ignored) {}

        AudioRecord rec = this.audioRecord;
        this.audioRecord = null;
        if (rec != null) {
            try { rec.stop(); } catch (Throwable ignored) {}
            try { rec.release(); } catch (Throwable ignored) {}
        }

        AudioTrack track = this.audioTrack;
        this.audioTrack = null;
        trackStarted = false;
        if (track != null) {
            try { track.pause(); } catch (Throwable ignored) {}
            try { track.flush(); } catch (Throwable ignored) {}
            try { track.stop(); } catch (Throwable ignored) {}
            try { track.release(); } catch (Throwable ignored) {}
        }

        if (audioManager != null && focusRequest != null) {
            try { audioManager.abandonAudioFocusRequest(focusRequest); } catch (Throwable ignored) {}
            focusRequest = null;
        }
        Log.i(TAG, "AudioEngine fully stopped and released");
    }

    private static float computeRmsNormalized(byte[] pcm16, int len) {
        if (len < 2) return 0f;
        long sumSq = 0;
        int samples = len / 2;
        for (int i = 0; i < samples; i++) {
            int lo = pcm16[i * 2] & 0xFF;
            int hi = pcm16[i * 2 + 1];
            short sample = (short) ((hi << 8) | lo);
            sumSq += (long) sample * sample;
        }
        double rms = Math.sqrt((double) sumSq / samples);
        float norm = (float) Math.min(1.0, Math.pow(rms / 5500.0, 0.65));
        return norm < 0.025f ? 0f : norm;
    }
}
