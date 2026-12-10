package com.tbox.usbswitch.airplay;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Process;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AirPlay 1 (RAOP) UDP RTP audio receiver, retransmit controller, NTP timing responder,
 * sequence-indexed jitter buffer, and Android AudioTrack (USAGE_MEDIA) playback engine.
 */
public final class AirPlayAudioSession {
    private static final String TAG = "TboxAirPlayAudio";

    private static final int RING_BITS = 9;
    private static final int RING_SIZE = 1 << RING_BITS; // 512 packets (~4.09 s at 352 frames/pkt)
    private static final int RING_MASK = RING_SIZE - 1;
    // Target pre-buffer: ~50 packets (~400 ms) gives smooth Wi-Fi jitter immunity while staying responsive
    private static final int PREBUFFER_PACKETS = 50;
    private static final int MAX_LATE_WAIT_MS = 120;

    private static final class Slot {
        boolean ready;
        int seq;
        byte[] pcm;
        int pcmLen;
    }

    public interface PlaybackListener {
        void onPlaybackRunning(boolean running);
    }

    private final InetAddress clientAddr;
    private final int clientControlPort;
    private final int clientTimingPort;
    private final byte[] aesKey;
    private final byte[] aesIv;
    private final Cipher aesCipher;
    private final SecretKeySpec aesKeySpec;
    private final IvParameterSpec aesIvSpec;
    private final byte[] decodeScratch;
    private final AlacDecoder decoder;
    private final PlaybackListener playbackListener;
    private long statRxPkts;
    private long statResentPkts;
    private long statLateSilences;
    private long statLastLogMs;

    private final DatagramSocket audioSocket;
    private final DatagramSocket controlSocket;
    private final DatagramSocket timingSocket;

    private final Slot[] ring = new Slot[RING_SIZE];
    private final Object ringLock = new Object();
    private boolean hasSeq;
    private int readSeq;
    private int writeSeq;
    private boolean buffering = true;
    private boolean flushed;
    private int flushMinSeq = -1;
    private volatile boolean running = true;
    private volatile float currentGain = 1.0f;

    private AudioTrack audioTrack;
    private Thread audioRxThread;
    private Thread controlRxThread;
    private Thread timingRxThread;
    private Thread playbackThread;

    public AirPlayAudioSession(InetAddress clientAddr, int clientControlPort, int clientTimingPort,
                               byte[] aesKey, byte[] aesIv, AlacDecoder decoder,
                               PlaybackListener playbackListener) throws Exception {
        this.clientAddr = clientAddr;
        this.clientControlPort = clientControlPort;
        this.clientTimingPort = clientTimingPort;
        this.aesKey = AirPlayCrypto.cloneKeyOrNull(aesKey);
        this.aesIv = AirPlayCrypto.cloneKeyOrNull(aesIv);
        if (this.aesKey != null && this.aesIv != null) {
            this.aesCipher = Cipher.getInstance("AES/CBC/NoPadding");
            this.aesKeySpec = new SecretKeySpec(this.aesKey, "AES");
            this.aesIvSpec = new IvParameterSpec(this.aesIv);
        } else {
            this.aesCipher = null;
            this.aesKeySpec = null;
            this.aesIvSpec = null;
        }
        this.decodeScratch = new byte[Math.max(4096, decoder.getFrameLength() * 4 + 64)];
        this.decoder = decoder;
        this.playbackListener = playbackListener;

        for (int i = 0; i < RING_SIZE; i++) {
            Slot s = new Slot();
            s.pcm = new byte[Math.max(4096, decoder.getFrameLength() * 4 + 64)];
            ring[i] = s;
        }

        this.audioSocket = new DatagramSocket(0);
        this.controlSocket = new DatagramSocket(0);
        this.timingSocket = new DatagramSocket(0);
        this.audioSocket.setReceiveBufferSize(256 * 1024);
        this.audioSocket.setSoTimeout(500);
        this.controlSocket.setSoTimeout(500);
        this.timingSocket.setSoTimeout(500);
    }

    public int getServerAudioPort() { return audioSocket.getLocalPort(); }
    public int getServerControlPort() { return controlSocket.getLocalPort(); }
    public int getServerTimingPort() { return timingSocket.getLocalPort(); }

    public synchronized void start() {
        if (audioTrack != null) return;
        int sr = decoder.getSampleRate();
        int minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 4, 32768);
        audioTrack = new AudioTrack(
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                new AudioFormat.Builder()
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                bufSize,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE);
        audioTrack.setVolume(currentGain);

        audioRxThread = new Thread(this::audioRxLoop, "airplay-audio-rx");
        controlRxThread = new Thread(this::controlRxLoop, "airplay-ctrl-rx");
        timingRxThread = new Thread(this::timingRxLoop, "airplay-time-rx");
        playbackThread = new Thread(this::playbackLoop, "airplay-play");
        audioRxThread.setDaemon(true);
        controlRxThread.setDaemon(true);
        timingRxThread.setDaemon(true);
        playbackThread.setDaemon(true);
        audioRxThread.start();
        controlRxThread.start();
        timingRxThread.start();
        playbackThread.start();
        Log.i(TAG, "AirPlay audio session started ports=" + getServerAudioPort() + "/"
                + getServerControlPort() + "/" + getServerTimingPort() + " sr=" + sr);
    }

    public void setVolumeDb(float db) {
        float gain = DmapParser.dbToLinearGain(db);
        currentGain = gain;
        AudioTrack at = audioTrack;
        if (at != null) {
            try { at.setVolume(gain); } catch (Throwable ignored) {}
        }
    }

    public void flush(int flushSeq) {
        synchronized (ringLock) {
            for (Slot s : ring) s.ready = false;
            hasSeq = false;
            buffering = true;
            flushed = true;
            flushMinSeq = flushSeq >= 0 ? (flushSeq & 0xffff) : -1;
            if (flushSeq >= 0) {
                readSeq = flushSeq & 0xffff;
                writeSeq = readSeq;
            }
            ringLock.notifyAll();
        }
        AudioTrack at = audioTrack;
        if (at != null) {
            try {
                at.pause();
                at.flush();
            } catch (Throwable ignored) {}
        }
        Log.i(TAG, "AirPlay audio flushed seq=" + flushSeq);
    }

    public void close() {
        running = false;
        synchronized (ringLock) {
            ringLock.notifyAll();
        }
        try { audioSocket.close(); } catch (Throwable ignored) {}
        try { controlSocket.close(); } catch (Throwable ignored) {}
        try { timingSocket.close(); } catch (Throwable ignored) {}
        AudioTrack at = audioTrack;
        audioTrack = null;
        if (at != null) {
            try { at.pause(); } catch (Throwable ignored) {}
            try { at.flush(); } catch (Throwable ignored) {}
            try { at.release(); } catch (Throwable ignored) {}
        }
        Log.i(TAG, "AirPlay audio session closed");
    }

    private void audioRxLoop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        byte[] buf = new byte[8192];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        while (running) {
            try {
                audioSocket.receive(pkt);
                handleRtpAudio(buf, pkt.getOffset(), pkt.getLength(), false);
            } catch (SocketTimeoutException ignored) {
            } catch (Throwable t) {
                if (running) Log.w(TAG, "audioRxLoop error: " + t);
            }
        }
    }

    private void controlRxLoop() {
        byte[] buf = new byte[8192];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        while (running) {
            try {
                controlSocket.receive(pkt);
                int len = pkt.getLength();
                int off = pkt.getOffset();
                if (len < 4) continue;
                int ptype = buf[off + 1] & 0x7f;
                if (ptype == 0x56 && len > 16) {
                    // Resent audio packet wraps original RTP packet after 4-byte resend header
                    handleRtpAudio(buf, off + 4, len - 4, true);
                }
            } catch (SocketTimeoutException ignored) {
            } catch (Throwable t) {
                if (running) Log.w(TAG, "controlRxLoop error: " + t);
            }
        }
    }

    private void timingRxLoop() {
        byte[] buf = new byte[64];
        byte[] resp = new byte[32];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        while (running) {
            try {
                timingSocket.receive(pkt);
                if (pkt.getLength() < 32) continue;
                int ptype = buf[1] & 0x7f;
                if (ptype != 0x52) continue;
                // Timing response (0x53): echo client send timestamp at [8..15], insert local NTP at [16..31]
                Arrays.fill(resp, (byte) 0);
                resp[0] = (byte) 0x80;
                resp[1] = (byte) 0xd3;
                resp[2] = 0x00;
                resp[3] = 0x07;
                // Reference timestamp = client's transmit timestamp (bytes 24..31 of request)
                System.arraycopy(buf, 24, resp, 8, 8);
                writeNtpNow(resp, 16);
                writeNtpNow(resp, 24);
                int dstPort = clientTimingPort > 0 ? clientTimingPort : pkt.getPort();
                DatagramPacket out = new DatagramPacket(resp, 32, pkt.getAddress(), dstPort);
                timingSocket.send(out);
            } catch (SocketTimeoutException ignored) {
            } catch (Throwable t) {
                if (running) Log.w(TAG, "timingRxLoop error: " + t);
            }
        }
    }

    private static void writeNtpNow(byte[] out, int off) {
        long ms = System.currentTimeMillis();
        long secs = (ms / 1000L) + 2208988800L; // Unix epoch -> NTP epoch (1900)
        long frac = ((ms % 1000L) << 32) / 1000L;
        out[off]     = (byte) ((secs >>> 24) & 0xff);
        out[off + 1] = (byte) ((secs >>> 16) & 0xff);
        out[off + 2] = (byte) ((secs >>> 8) & 0xff);
        out[off + 3] = (byte) (secs & 0xff);
        out[off + 4] = (byte) ((frac >>> 24) & 0xff);
        out[off + 5] = (byte) ((frac >>> 16) & 0xff);
        out[off + 6] = (byte) ((frac >>> 8) & 0xff);
        out[off + 7] = (byte) (frac & 0xff);
    }

    private void handleRtpAudio(byte[] data, int off, int len, boolean isResent) {
        if (len <= 12) return;
        int ptype = data[off + 1] & 0x7f;
        if (ptype != 0x60) return;
        int seq = ((data[off + 2] & 0xff) << 8) | (data[off + 3] & 0xff);

        int payloadOff = off + 12;
        int payloadLen = len - 12;
        if (payloadLen <= 0) return;

        // Decrypt and decode in-place under decoder lock (zero per-packet heap allocation)
        int pcmLen;
        synchronized (decoder) {
            try {
                if (aesCipher != null) {
                    int blocksLen = payloadLen & ~15;
                    if (blocksLen > 0) {
                        aesCipher.init(Cipher.DECRYPT_MODE, aesKeySpec, aesIvSpec);
                        aesCipher.doFinal(data, payloadOff, blocksLen, data, payloadOff);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "decryptAudioPacket failed seq=" + seq + ": " + t);
                return;
            }
            pcmLen = decoder.decode(data, payloadOff, payloadLen, decodeScratch);
            if (pcmLen <= 0) return;

            int resendStart = -1;
            int resendCount = 0;

            synchronized (ringLock) {
                statRxPkts++;
                if (isResent) statResentPkts++;
                if (!hasSeq) {
                    if (flushMinSeq >= 0 && seqDiff(seq, flushMinSeq) < 0) {
                        return; // drop stale in-flight packet older than FLUSH seq
                    }
                    flushMinSeq = -1;
                    hasSeq = true;
                    readSeq = seq;
                    writeSeq = seq;
                    buffering = true;
                    flushed = false;
                } else {
                    int diffFromRead = seqDiff(seq, readSeq);
                    if (diffFromRead < 0) {
                        // Too old (already played)
                        return;
                    }
                    if (diffFromRead >= RING_SIZE - 4) {
                        // Huge jump (e.g. seek without FLUSH): reset ring around new seq
                        for (Slot s : ring) s.ready = false;
                        readSeq = seq;
                        writeSeq = seq;
                        buffering = true;
                    } else {
                        int gap = seqDiff(seq, writeSeq);
                        if (gap > 1 && gap <= 32 && !isResent) {
                            resendStart = (writeSeq + 1) & 0xffff;
                            resendCount = gap - 1;
                        }
                        if (gap > 0) {
                            writeSeq = seq;
                        }
                    }
                }

                Slot slot = ring[seq & RING_MASK];
                if (slot.pcm.length < pcmLen) {
                    slot.pcm = new byte[pcmLen];
                }
                System.arraycopy(decodeScratch, 0, slot.pcm, 0, pcmLen);
                slot.pcmLen = pcmLen;
                slot.seq = seq;
                slot.ready = true;

                if (buffering && seqDiff(writeSeq, readSeq) >= PREBUFFER_PACKETS) {
                    buffering = false;
                }
                ringLock.notifyAll();
            }

            if (resendStart >= 0 && resendCount > 0) {
                sendResendRequest(resendStart, resendCount);
            }
        }
    }

    private void sendResendRequest(int firstSeq, int count) {
        if (clientAddr == null || clientControlPort <= 0) return;
        try {
            byte[] req = new byte[8];
            req[0] = (byte) 0x80;
            req[1] = (byte) (0x80 | 0x55);
            req[2] = 0x00;
            req[3] = 0x01;
            req[4] = (byte) ((firstSeq >>> 8) & 0xff);
            req[5] = (byte) (firstSeq & 0xff);
            req[6] = (byte) ((count >>> 8) & 0xff);
            req[7] = (byte) (count & 0xff);
            DatagramPacket pkt = new DatagramPacket(req, req.length, clientAddr, clientControlPort);
            controlSocket.send(pkt);
        } catch (Throwable ignored) {}
    }

    private void playbackLoop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}
        byte[] outBuf = new byte[Math.max(4096, decoder.getFrameLength() * 4 + 64)];
        byte[] silence = new byte[decoder.getFrameLength() * 4];
        boolean trackPlaying = false;
        boolean audioActive = false;
        int silentFrames = 0;
        long waitingSinceMs = 0L;
        final int SILENCE_IDLE_FRAMES = 100; // ~800ms of exact digital zero at 352 samples / 44.1kHz
        final long RTP_IDLE_MS = 600L;

        while (running) {
            int pcmLen = 0;
            int missingSeq = -1;
            boolean fromPacket = false;
            synchronized (ringLock) {
                while (running && (!hasSeq || buffering)) {
                    if (trackPlaying && flushed) {
                        trackPlaying = false;
                        audioActive = false;
                        silentFrames = 0;
                    }
                    if (audioActive) {
                        long now = System.currentTimeMillis();
                        if (waitingSinceMs == 0L) waitingSinceMs = now;
                        if (now - waitingSinceMs >= RTP_IDLE_MS) {
                            audioActive = false;
                            silentFrames = 0;
                            waitingSinceMs = 0L;
                            AudioTrack atPause = audioTrack;
                            if (atPause != null && trackPlaying) {
                                try { atPause.pause(); } catch (Throwable ignored) {}
                                trackPlaying = false;
                            }
                            Log.i(TAG, "AirPlay audio idle (rtp stopped)");
                            if (playbackListener != null) playbackListener.onPlaybackRunning(false);
                        }
                    }
                    try { ringLock.wait(50); } catch (InterruptedException ignored) {}
                }
                if (!running) break;
                waitingSinceMs = 0L;

                Slot slot = ring[readSeq & RING_MASK];
                if (!slot.ready || slot.seq != readSeq) {
                    // Wait briefly for a missing/resent packet before skipping with silence
                    long deadline = System.currentTimeMillis() + MAX_LATE_WAIT_MS;
                    missingSeq = readSeq;
                    while (running && !buffering && (!slot.ready || slot.seq != readSeq)) {
                        long rem = deadline - System.currentTimeMillis();
                        if (rem <= 0) break;
                        try { ringLock.wait(Math.min(20, rem)); } catch (InterruptedException ignored) {}
                        slot = ring[readSeq & RING_MASK];
                    }
                    if (!running || buffering) continue;
                }

                if (slot.ready && slot.seq == readSeq) {
                    if (outBuf.length < slot.pcmLen) outBuf = new byte[slot.pcmLen];
                    System.arraycopy(slot.pcm, 0, outBuf, 0, slot.pcmLen);
                    pcmLen = slot.pcmLen;
                    fromPacket = true;
                    slot.ready = false;
                    readSeq = (readSeq + 1) & 0xffff;
                } else {
                    // Packet still missing after wait: emit one frame of silence and advance
                    statLateSilences++;
                    pcmLen = silence.length;
                    System.arraycopy(silence, 0, outBuf, 0, pcmLen);
                    readSeq = (readSeq + 1) & 0xffff;
                    // If we caught up to writeSeq, pause and re-prebuffer
                    if (seqDiff(writeSeq, readSeq) < 0) {
                        hasSeq = false;
                        buffering = true;
                    }
                }
            }

            if (missingSeq >= 0 && !fromPacket && audioActive) {
                sendResendRequest(missingSeq, 1);
            }

            boolean frameSilent = !fromPacket || isDigitalSilence(outBuf, pcmLen);
            if (frameSilent) {
                silentFrames++;
                if (audioActive && silentFrames >= SILENCE_IDLE_FRAMES) {
                    audioActive = false;
                    AudioTrack atPause = audioTrack;
                    if (atPause != null && trackPlaying) {
                        try { atPause.pause(); } catch (Throwable ignored) {}
                        trackPlaying = false;
                    }
                    Log.i(TAG, "AirPlay audio idle (digital silence)");
                    if (playbackListener != null) playbackListener.onPlaybackRunning(false);
                }
            } else {
                silentFrames = 0;
                if (!audioActive) {
                    audioActive = true;
                    if (playbackListener != null) playbackListener.onPlaybackRunning(true);
                }
            }

            AudioTrack at = audioTrack;
            if (at != null && running && pcmLen > 0) {
                if (!audioActive && frameSilent) {
                    // Already paused on silence; avoid holding AudioFlinger focus with zero frames
                    continue;
                }
                try {
                    if (!trackPlaying) {
                        at.setVolume(currentGain);
                        at.play();
                        trackPlaying = true;
                    }
                    at.write(outBuf, 0, pcmLen);
                    long nowMs = System.currentTimeMillis();
                    if (statLastLogMs == 0L) {
                        statLastLogMs = nowMs;
                    } else if (nowMs - statLastLogMs >= 10000L) {
                        int depth;
                        long rx, res, late;
                        synchronized (ringLock) {
                            depth = hasSeq ? seqDiff(writeSeq, readSeq) : 0;
                            rx = statRxPkts;
                            res = statResentPkts;
                            late = statLateSilences;
                        }
                        statLastLogMs = nowMs;
                        Log.i(TAG, "AirPlay stats: rx=" + rx + " resent=" + res
                                + " late=" + late + " buf=" + depth);
                    }
                } catch (Throwable t) {
                    if (running) Log.w(TAG, "AudioTrack write error: " + t);
                }
            }
        }
    }

    private static boolean isDigitalSilence(byte[] pcm, int len) {
        for (int i = 0; i < len; i++) {
            if (pcm[i] != 0) return false;
        }
        return true;
    }

    /** Signed 16-bit sequence number difference (a - b). */
    private static int seqDiff(int a, int b) {
        return (short) ((a & 0xffff) - (b & 0xffff));
    }
}
