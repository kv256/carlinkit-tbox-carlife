package org.carlife.hulab;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Desk debugging utility: captures the exact CarLife USB MEDIA r_submix lane (48 kHz 16-bit LE stereo)
 * and streams raw PCM to stdout for playback on a host computer (e.g. via adb exec-out | ffplay).
 * Only run when not connected to a head unit (MdMain must not hold the active AudioPolicy).
 */
public final class AudioTap {
    private AudioTap() {}

    public static void main(String[] args) {
        final AudioPolicySources sources = new AudioPolicySources();
        final PcmAudioSession.Source media = sources.factory(CarLifeAudio.Lane.MEDIA).create();
        final boolean[] stop = {false};
        // Decouple AudioRecord reads from Wi-Fi ADB stdout writes (~1.28 s cushion) so transient
        // ADB TCP jitter does not trigger AudioFlinger RecordThread buffer overflows.
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<byte[]>(64);

        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                stop[0] = true;
                try { media.abort(); } catch (Throwable ignored) {}
                try { media.close(); } catch (Throwable ignored) {}
            }
        }, "audio-tap-shutdown"));

        Thread writer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    OutputStream out = new FileOutputStream(FileDescriptor.out);
                    while (!stop[0]) {
                        byte[] chunk = queue.take();
                        if (chunk.length == 0) break;
                        out.write(chunk);
                    }
                } catch (Throwable t) {
                    stop[0] = true;
                    try { media.abort(); } catch (Throwable ignored) {}
                }
            }
        }, "audio-tap-tx");
        writer.setDaemon(true);

        try {
            media.start();
            writer.start();
            System.err.println("AudioTap streaming 48000Hz 16-bit LE stereo PCM (MEDIA lane)...");
            byte[] buf = new byte[3840]; // 20 ms at 48 kHz stereo 16-bit
            while (!stop[0]) {
                int n = media.read(buf, 0, buf.length);
                if (n <= 0) break;
                byte[] copy = Arrays.copyOf(buf, n);
                if (!queue.offer(copy)) {
                    queue.poll();
                    queue.offer(copy);
                }
            }
        } catch (Throwable t) {
            if (!stop[0]) {
                System.err.println("AudioTap stopped: " + t.getMessage());
            }
        } finally {
            stop[0] = true;
            queue.offer(new byte[0]);
            try { media.abort(); } catch (Throwable ignored) {}
            try { media.close(); } catch (Throwable ignored) {}
        }
    }
}
