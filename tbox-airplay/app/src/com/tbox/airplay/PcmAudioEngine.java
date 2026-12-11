package com.tbox.airplay;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.InputStream;

/**
 * Zero-underrun 48 kHz 16-bit LE stereo AudioTrack consumer for shairport-sync's stdout PCM stream.
 *
 * Uses a dedicated producer/consumer ring buffer with:
 * - 160 ms pre-buffer before starting AudioTrack (prevents initial starvation)
 * - Automatic AudioTrack pause/flush when input goes idle >250 ms (prevents pause underruns)
 * - Gentle AudioTrack.setPlaybackRate() servo (+/- 6 Hz = +/- 125 ppm, imperceptible) to match
 *   shairport-sync's PTP-paced output clock against Android AudioFlinger's hardware crystal clock.
 */
public final class PcmAudioEngine {
    private static final String TAG = "TboxAirPlay2Audio";

    public static final int SAMPLE_RATE = 48000;
    private static final int BYTES_PER_FRAME = 4; // 16-bit stereo
    private static final int BYTES_PER_SEC = SAMPLE_RATE * BYTES_PER_FRAME; // 192,000 B/s

    // Ring buffer: 524,288 bytes = 2.73 s at 48 kHz stereo S16_LE
    private static final int RING_CAP = 524288;
    private static final int RING_MASK = RING_CAP - 1;

    // Pre-buffer ~150 ms before calling AudioTrack.play() for snappy start without starving AudioTrack fill
    private static final int PREBUFFER_BYTES = (BYTES_PER_SEC * 150 / 1000) & ~3;
    // Target steady-state fill band for subtle clock drift servo: 35 ms .. 140 ms (on top of AudioTrack's ~160 ms)
    private static final int SERVO_LOW_BYTES = (BYTES_PER_SEC * 35 / 1000) & ~3;
    private static final int SERVO_URGENT_LOW_BYTES = (BYTES_PER_SEC * 15 / 1000) & ~3;
    private static final int SERVO_HIGH_BYTES = (BYTES_PER_SEC * 140 / 1000) & ~3;
    // If AirPlay 2 initial burst exceeds 300 ms, gently catch up at +24 Hz (+0.05%, imperceptible)
    private static final int SERVO_CATCHUP_BYTES = (BYTES_PER_SEC * 300 / 1000) & ~3;
    // Wait 600 ms before treating input silence as a stream pause (explicit pause/flush already calls softFlush())
    private static final long IDLE_PAUSE_MS = 600L;
    // De-click ramps: 15 ms fade-in (720 frames) & 12 ms fade-out (576 frames) + 25 ms zero tail
    private static final int FADE_IN_FRAMES = 720;
    private static final int FADE_OUT_FRAMES = 576;
    private static final int SILENCE_TAIL_FRAMES = 1200;

    public interface AudioActivityListener {
        void onAudioActiveChanged(boolean active);
    }

    private final byte[] ring = new byte[RING_CAP];
    private final Object lock = new Object();
    private int readPos = 0;
    private int writePos = 0;
    private int buffered = 0;
    private long lastRxMs = 0L;
    private boolean playingState = false;

    private volatile boolean running = false;
    private volatile boolean reopenRequested = false;
    private volatile boolean softStopRequested = false;
    private volatile long muteInputUntilMs = 0L;
    private int trackBufBytes = 24576;
    private AudioTrack audioTrack;
    private Thread readerThread;
    private Thread writerThread;
    private AudioActivityListener activityListener;

    public void start(final InputStream pcmIn, final AudioActivityListener listener) {
        stop();
        this.activityListener = listener;
        this.running = true;
        this.reopenRequested = false;
        this.softStopRequested = false;
        this.muteInputUntilMs = 0L;
        synchronized (lock) {
            readPos = 0;
            writePos = 0;
            buffered = 0;
            lastRxMs = 0L;
            playingState = false;
        }

        int minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        trackBufBytes = Math.max(minBuf * 2, 24576); // ~128 ms inside AudioFlinger

        readerThread = new Thread(() -> readLoop(pcmIn), "ap2-pcm-rx");
        writerThread = new Thread(this::writeLoop, "ap2-pcm-tx");
        readerThread.setDaemon(true);
        writerThread.setDaemon(true);
        readerThread.start();
        writerThread.start();
        Log.i(TAG, "PcmAudioEngine started sr=" + SAMPLE_RATE + " trackBuf=" + trackBufBytes);
    }

    /** Request seamless AudioTrack recreation when audio output routing changes (e.g. r_submix added). */
    public void reopenTrack() {
        reopenRequested = true;
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    private AudioTrack createTrack() {
        return new AudioTrack(
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                new AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                trackBufBytes,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE);
    }

    private void releaseTrack() {
        AudioTrack at = audioTrack;
        audioTrack = null;
        if (at != null) {
            try { at.pause(); } catch (Throwable ignored) {}
            try { at.flush(); } catch (Throwable ignored) {}
            try { at.release(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Smoothly ramps audio to zero (12 ms fade-out + 25 ms silence tail) before releasing AudioTrack,
     * avoiding mid-waveform pause/stop clicks, and optionally discards trailing PCM for muteHoldMs.
     */
    public void softFlush(long muteHoldMs) {
        if (muteHoldMs > 0L) {
            muteInputUntilMs = SystemClock.elapsedRealtime() + muteHoldMs;
        }
        synchronized (lock) {
            readPos = 0;
            writePos = 0;
            buffered = 0;
            lastRxMs = 0L;
            if (playingState) {
                softStopRequested = true;
            }
            lock.notifyAll();
        }
    }

    public void clearMute() {
        muteInputUntilMs = 0L;
    }

    public void flush() {
        softFlush(0L);
    }

    public void stop() {
        running = false;
        muteInputUntilMs = 0L;
        softStopRequested = false;
        synchronized (lock) {
            playingState = false;
            lock.notifyAll();
        }
        releaseTrack();
    }

    private void readLoop(InputStream in) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        byte[] tmp = new byte[8192];
        int carry = 0;
        try {
            while (running) {
                int n = in.read(tmp, carry, tmp.length - carry);
                if (n <= 0) break;
                int total = carry + n;
                int aligned = total & ~3;
                carry = total - aligned;
                if (aligned > 0) {
                    pushRing(tmp, aligned);
                }
                if (carry > 0) {
                    System.arraycopy(tmp, aligned, tmp, 0, carry);
                }
            }
        } catch (Throwable t) {
            if (running) Log.w(TAG, "PCM read loop ended: " + t.getMessage());
        } finally {
            synchronized (lock) {
                lock.notifyAll();
            }
        }
    }

    private void pushRing(byte[] src, int len) {
        long muteUntil = muteInputUntilMs;
        if (muteUntil > 0L) {
            if (SystemClock.elapsedRealtime() < muteUntil) {
                return;
            }
            muteInputUntilMs = 0L;
        }
        int off = 0;
        while (running && off < len) {
            synchronized (lock) {
                int free = RING_CAP - buffered;
                if (free < BYTES_PER_FRAME) {
                    // Drop oldest frames rather than stalling shairport-sync
                    int drop = Math.min(buffered, Math.max(len - off, 3840)) & ~3;
                    readPos = (readPos + drop) & RING_MASK;
                    buffered -= drop;
                    free = RING_CAP - buffered;
                }
                int chunk = Math.min(len - off, free) & ~3;
                if (chunk <= 0) {
                    try { lock.wait(10); } catch (InterruptedException ignored) {}
                    continue;
                }
                int first = Math.min(chunk, RING_CAP - writePos);
                System.arraycopy(src, off, ring, writePos, first);
                int rem = chunk - first;
                if (rem > 0) {
                    System.arraycopy(src, off + first, ring, 0, rem);
                }
                writePos = (writePos + chunk) & RING_MASK;
                buffered += chunk;
                off += chunk;
                lastRxMs = System.currentTimeMillis();
                lock.notifyAll();
            }
        }
    }

    private static void writeFadeOutAndRelease(AudioTrack at, short lastL, short lastR) {
        if (at == null) return;
        try {
            byte[] tail = new byte[(FADE_OUT_FRAMES + SILENCE_TAIL_FRAMES) * BYTES_PER_FRAME];
            for (int f = 0; f < FADE_OUT_FRAMES; f++) {
                float g = 1.0f - ((float) (f + 1) / (float) FADE_OUT_FRAMES);
                short sl = (short) Math.round(lastL * g);
                short sr = (short) Math.round(lastR * g);
                int idx = f * 4;
                tail[idx] = (byte) (sl & 0xff);
                tail[idx + 1] = (byte) ((sl >>> 8) & 0xff);
                tail[idx + 2] = (byte) (sr & 0xff);
                tail[idx + 3] = (byte) ((sr >>> 8) & 0xff);
            }
            // Remaining SILENCE_TAIL_FRAMES bytes are already 0
            at.write(tail, 0, tail.length);
            try { at.setVolume(0.0f); } catch (Throwable ignored) {}
            try { Thread.sleep(20L); } catch (InterruptedException ignored) {}
        } catch (Throwable ignored) {}
    }

    private void writeLoop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        byte[] out = new byte[3840]; // 20 ms at 48 kHz stereo S16_LE
        int currentRate = SAMPLE_RATE;
        long lastServoLogMs = 0L;
        long lastActiveNotifyMs = 0L;
        int fadeInFrame = FADE_IN_FRAMES;
        short lastL = 0;
        short lastR = 0;

        while (running) {
            int toWrite = 0;
            int snapBuffered = 0;
            boolean needStart = false;
            boolean doSoftStop = false;
            boolean idleStopped = false;
            synchronized (lock) {
                if (softStopRequested) {
                    softStopRequested = false;
                    readPos = 0;
                    writePos = 0;
                    buffered = 0;
                    lastRxMs = 0L;
                    if (playingState) {
                        playingState = false;
                        doSoftStop = true;
                    }
                } else if (!playingState) {
                    while (running && !playingState && !softStopRequested && buffered < PREBUFFER_BYTES) {
                        // Also start if producer paused after a smaller burst (<150ms)
                        if (buffered >= 3840 && lastRxMs > 0L
                                && System.currentTimeMillis() - lastRxMs >= 80L) {
                            break;
                        }
                        try { lock.wait(30); } catch (InterruptedException ignored) {}
                    }
                    if (!running) break;
                    if (softStopRequested) continue;
                    needStart = true;
                } else {
                    while (running && playingState && !softStopRequested && buffered < 1920) {
                        long now = System.currentTimeMillis();
                        if (lastRxMs > 0L && now - lastRxMs >= IDLE_PAUSE_MS) {
                            playingState = false;
                            doSoftStop = true;
                            idleStopped = true;
                            break;
                        }
                        try { lock.wait(20); } catch (InterruptedException ignored) {}
                    }
                    if (!running) break;
                    if (softStopRequested) {
                        softStopRequested = false;
                        readPos = 0;
                        writePos = 0;
                        buffered = 0;
                        lastRxMs = 0L;
                        playingState = false;
                        doSoftStop = true;
                    }
                }

                if (!doSoftStop) {
                    toWrite = Math.min(out.length, buffered) & ~3;
                    if (toWrite > 0) {
                        int first = Math.min(toWrite, RING_CAP - readPos);
                        System.arraycopy(ring, readPos, out, 0, first);
                        int rem = toWrite - first;
                        if (rem > 0) {
                            System.arraycopy(ring, 0, out, first, rem);
                        }
                        readPos = (readPos + toWrite) & RING_MASK;
                        buffered -= toWrite;
                        snapBuffered = buffered;
                        if (needStart) {
                            playingState = true;
                        }
                    }
                }
            }

            if (doSoftStop) {
                currentRate = SAMPLE_RATE;
                writeFadeOutAndRelease(audioTrack, lastL, lastR);
                lastL = 0;
                lastR = 0;
                releaseTrack();
                if (idleStopped) {
                    if (activityListener != null) activityListener.onAudioActiveChanged(false);
                    Log.i(TAG, "AudioTrack paused (stream idle)");
                }
                continue;
            }

            if (!running || toWrite <= 0) continue;

            try {
                if (reopenRequested) {
                    reopenRequested = false;
                    writeFadeOutAndRelease(audioTrack, lastL, lastR);
                    lastL = 0;
                    lastR = 0;
                    releaseTrack();
                    needStart = true;
                    Log.i(TAG, "AudioTrack reopened for audio route change");
                }
                AudioTrack at = audioTrack;
                if (at == null) {
                    at = createTrack();
                    audioTrack = at;
                    needStart = true;
                }
                if (needStart) {
                    at.setPlaybackRate(SAMPLE_RATE);
                    currentRate = SAMPLE_RATE;
                    try { at.setVolume(1.0f); } catch (Throwable ignored) {}
                    at.play();
                    fadeInFrame = 0;
                    if (activityListener != null) activityListener.onAudioActiveChanged(true);
                    Log.i(TAG, "AudioTrack playing (prebuffered=" + (snapBuffered + toWrite) + "B)");
                }

                // Apply 15 ms linear fade-in on start/resume to eliminate turn-on click/pop
                if (fadeInFrame < FADE_IN_FRAMES) {
                    int frames = toWrite / BYTES_PER_FRAME;
                    for (int f = 0; f < frames && fadeInFrame < FADE_IN_FRAMES; f++, fadeInFrame++) {
                        float g = (float) fadeInFrame / (float) FADE_IN_FRAMES;
                        int idx = f * 4;
                        short sl = (short) ((out[idx] & 0xff) | (out[idx + 1] << 8));
                        short sr = (short) ((out[idx + 2] & 0xff) | (out[idx + 3] << 8));
                        sl = (short) Math.round(sl * g);
                        sr = (short) Math.round(sr * g);
                        out[idx] = (byte) (sl & 0xff);
                        out[idx + 1] = (byte) ((sl >>> 8) & 0xff);
                        out[idx + 2] = (byte) (sr & 0xff);
                        out[idx + 3] = (byte) ((sr >>> 8) & 0xff);
                    }
                }
                if (toWrite >= 4) {
                    lastL = (short) ((out[toWrite - 4] & 0xff) | (out[toWrite - 3] << 8));
                    lastR = (short) ((out[toWrite - 2] & 0xff) | (out[toWrite - 1] << 8));
                }

                // Gentle playback rate servo to keep ring buffer low-latency (90..180 ms) and absorb clock drift
                int desiredRate = SAMPLE_RATE;
                if (snapBuffered < SERVO_URGENT_LOW_BYTES) {
                    desiredRate = SAMPLE_RATE - 18;
                } else if (snapBuffered < SERVO_LOW_BYTES) {
                    desiredRate = SAMPLE_RATE - 6;
                } else if (snapBuffered > SERVO_CATCHUP_BYTES) {
                    desiredRate = SAMPLE_RATE + 24;
                } else if (snapBuffered > SERVO_HIGH_BYTES) {
                    desiredRate = SAMPLE_RATE + 6;
                }
                if (desiredRate != currentRate) {
                    at.setPlaybackRate(desiredRate);
                    currentRate = desiredRate;
                }

                int peak = 0;
                for (int i = 0; i + 1 < toWrite; i += 16) {
                    int s = (short) ((out[i] & 0xff) | (out[i + 1] << 8));
                    int a = s < 0 ? -s : s;
                    if (a > peak) peak = a;
                }
                int written = at.write(out, 0, toWrite);
                if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                    Log.w(TAG, "AudioTrack dead object -> recreating");
                    releaseTrack();
                }

                long now = System.currentTimeMillis();
                if (now - lastActiveNotifyMs >= 1000L && playingState) {
                    lastActiveNotifyMs = now;
                    if (activityListener != null) activityListener.onAudioActiveChanged(true);
                }
                if (now - lastServoLogMs >= 10000L) {
                    lastServoLogMs = now;
                    Log.i(TAG, "AudioEngine steady: ringBufMs=" + (snapBuffered * 1000 / BYTES_PER_SEC)
                            + " rate=" + currentRate + " peak=" + peak);
                }
            } catch (Throwable t) {
                if (running) Log.w(TAG, "AudioTrack write error: " + t.getMessage());
            }
        }
    }
}
