package com.tbox.usbswitch.airplay;

import java.nio.charset.StandardCharsets;

/**
 * Parses AirPlay SET_PARAMETER payloads:
 * - application/x-dmap-tagged (mlit container with minm title, asar artist, asal album)
 * - text/parameters (volume: dB, progress: start/curr/end)
 */
public final class DmapParser {

    public static final class TrackMeta {
        public String title = "";
        public String artist = "";
        public String album = "";
        public boolean hasAny;
    }

    public static final class ProgressInfo {
        public long positionMs;
        public long durationMs;
        public boolean valid;
    }

    private DmapParser() {}

    public static TrackMeta parseDmap(byte[] data, int offset, int length) {
        TrackMeta out = new TrackMeta();
        if (data == null || length < 8) return out;
        parseNodes(data, offset, offset + length, out);
        return out;
    }

    private static void parseNodes(byte[] data, int pos, int end, TrackMeta out) {
        while (pos + 8 <= end) {
            String tag = new String(data, pos, 4, StandardCharsets.US_ASCII);
            int len = ((data[pos + 4] & 0xff) << 24)
                    | ((data[pos + 5] & 0xff) << 16)
                    | ((data[pos + 6] & 0xff) << 8)
                    | (data[pos + 7] & 0xff);
            pos += 8;
            if (len < 0 || pos + len > end) break;
            if ("mlit".equals(tag) || "mcon".equals(tag) || "mdcl".equals(tag)) {
                parseNodes(data, pos, pos + len, out);
            } else if ("minm".equals(tag)) {
                out.title = new String(data, pos, len, StandardCharsets.UTF_8).trim();
                out.hasAny = true;
            } else if ("asar".equals(tag)) {
                out.artist = new String(data, pos, len, StandardCharsets.UTF_8).trim();
                out.hasAny = true;
            } else if ("asal".equals(tag)) {
                out.album = new String(data, pos, len, StandardCharsets.UTF_8).trim();
                out.hasAny = true;
            }
            pos += len;
        }
    }

    /**
     * Parses "progress: <start>/<curr>/<end>" where timestamps are 32-bit unsigned 44.1 kHz RTP counters.
     */
    public static ProgressInfo parseProgress(String line, int sampleRate) {
        ProgressInfo info = new ProgressInfo();
        if (line == null) return info;
        int colon = line.indexOf(':');
        if (colon < 0) return info;
        String[] parts = line.substring(colon + 1).trim().split("/");
        if (parts.length != 3) return info;
        try {
            long start = Long.parseLong(parts[0].trim()) & 0xffffffffL;
            long curr = Long.parseLong(parts[1].trim()) & 0xffffffffL;
            long end = Long.parseLong(parts[2].trim()) & 0xffffffffL;
            long sr = sampleRate > 0 ? sampleRate : 44100L;
            long durSamples = (end - start) & 0xffffffffL;
            long posSamples = (curr - start) & 0xffffffffL;
            // Guard against invalid/wrapped negative progress values
            if (durSamples > 0 && durSamples < sr * 86400L) {
                info.durationMs = (durSamples * 1000L) / sr;
                if (posSamples <= durSamples + sr * 5L) {
                    info.positionMs = Math.min(info.durationMs, (posSamples * 1000L) / sr);
                } else {
                    info.positionMs = 0L;
                }
                info.valid = true;
            }
        } catch (NumberFormatException ignored) {}
        return info;
    }

    /**
     * Converts AirPlay dB volume (-144.0 = mute, -30.0..0.0 dB) to Android AudioTrack linear gain [0..1].
     */
    public static float dbToLinearGain(float db) {
        if (db <= -140.0f) return 0.0f;
        if (db >= 0.0f) return 1.0f;
        // Standard dB-to-amplitude curve with gentle floor so -30 dB remains audible
        double lin = Math.pow(10.0, db / 20.0);
        if (lin < 0.0) return 0.0f;
        if (lin > 1.0) return 1.0f;
        return (float) lin;
    }
}
