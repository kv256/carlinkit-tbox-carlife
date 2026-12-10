package com.tbox.airplay;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Process;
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
    // Wait 600 ms before treating input silence as a stream pause (explicit pause/flush already calls flush())
    private static final long IDLE_PAUSE_MS = 600L;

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

    public void flush() {
        synchronized (lock) {
            readPos = 0;
            writePos = 0;
            buffered = 0;
            lastRxMs = 0L;
            playingState = false;
            lock.notifyAll();
        }
        releaseTrack();
    }

    public void stop() {
        running = false;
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

    private void writeLoop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        byte[] out = new byte[3840]; // 20 ms at 48 kHz stereo S16_LE
        int currentRate = SAMPLE_RATE;
        long lastServoLogMs = 0L;
        long lastActiveNotifyMs = 0L;

        while (running) {
            int toWrite = 0;
            int snapBuffered = 0;
            boolean needStart = false;
            synchronized (lock) {
                if (!playingState) {
                    while (running && !playingState && buffered < PREBUFFER_BYTES) {
                        // Also start if producer paused after a smaller burst (<100ms)
                        if (buffered >= 3840 && lastRxMs > 0L
                                && System.currentTimeMillis() - lastRxMs >= 80L) {
                            break;
                        }
                        try { lock.wait(30); } catch (InterruptedException ignored) {}
                    }
                    if (!running) break;
                    needStart = true;
                } else {
                    while (running && playingState && buffered < 1920) {
                        long now = System.currentTimeMillis();
                        if (lastRxMs > 0L && now - lastRxMs >= IDLE_PAUSE_MS) {
                            // Stream paused/stopped: cleanly release AudioTrack so next play picks up fresh audio routing
                            playingState = false;
                            currentRate = SAMPLE_RATE;
                            releaseTrack();
                            if (activityListener != null) activityListener.onAudioActiveChanged(false);
                            Log.i(TAG, "AudioTrack paused (stream idle)");
                            break;
                        }
                        try { lock.wait(20); } catch (InterruptedException ignored) {}
                    }
                    if (!running || !playingState) continue;
                }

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

            if (!running || toWrite <= 0) continue;

            try {
                if (reopenRequested) {
                    reopenRequested = false;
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
                    at.play();
                    if (activityListener != null) activityListener.onAudioActiveChanged(true);
                    Log.i(TAG, "AudioTrack playing (prebuffered=" + (snapBuffered + toWrite) + "B)");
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
