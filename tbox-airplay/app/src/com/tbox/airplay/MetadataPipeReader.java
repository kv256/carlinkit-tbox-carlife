package com.tbox.airplay;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Reads shairport-sync's XML metadata FIFO pipe in real time:
 * <item><type>636f7265</type><code>6d696e6d</code><length>...</length>
 * <data encoding="base64">...</data></item>
 *
 * Extracts track title/artist/album, cover artwork, progress/duration, and exact AirPlay 2
 * active/play/pause/flush lifecycle events.
 */
public final class MetadataPipeReader {
    private static final String TAG = "TboxAirPlay2Meta";

    // Hex-encoded 4CC constants used by shairport-sync metadata pipe
    private static final String TYPE_CORE = "636f7265"; // 'core'
    private static final String TYPE_SSNC = "73736e63"; // 'ssnc'

    private static final String CODE_MINM = "6d696e6d"; // title
    private static final String CODE_ASAR = "61736172"; // artist
    private static final String CODE_ASAL = "6173616c"; // album
    private static final String CODE_ASTM = "6173746d"; // song duration in ms (big-endian uint32, AirPlay 2)
    private static final String CODE_PICT = "50494354"; // cover art
    private static final String CODE_PRGR = "70726772"; // progress "start/cur/end" (Classic AirPlay 1)
    private static final String CODE_ELAP = "656c6170"; // elapsed time in ms (big-endian uint32, AirPlay 2)
    private static final String CODE_PBEG = "70626567"; // play stream begin
    private static final String CODE_PEND = "70656e64"; // play stream end (pause/stop)
    private static final String CODE_PRSM = "7072736d"; // play resume
    private static final String CODE_PFLS = "70666c73"; // play flush
    private static final String CODE_ABEG = "61626567"; // active session begin (connected)
    private static final String CODE_AEND = "61656e64"; // active session end (disconnected)
    private static final String CODE_SNAM = "736e616d"; // client device name
    private static final String CODE_PVOL = "70766f6c"; // play volume
    private static final String CODE_MDST = "6d647374"; // metadata bundle start
    private static final String CODE_MDEN = "6d64656e"; // metadata bundle end

    public interface Listener {
        void onClientActiveChanged(boolean active, String clientName);
        void onPlaybackChanged(boolean playing);
        void onFlush();
        void onVolumeChanged(float airPlayVolume);
        void onMetadataUpdated(String title, String artist, String album);
        void onArtworkUpdated(Bitmap artwork);
        void onProgressUpdated(long positionMs, long durationMs);
    }

    private final File pipeFile;
    private final Listener listener;
    private volatile boolean running = false;
    private Thread thread;

    private String curTitle = "";
    private String curArtist = "";
    private String curAlbum = "";
    private String curClient = "";
    private long curPosMs = 0L;
    private long curDurMs = 0L;
    private boolean metaDirty = false;
    private boolean progressDirty = false;

    public MetadataPipeReader(File pipeFile, Listener listener) {
        this.pipeFile = pipeFile;
        this.listener = listener;
    }

    public void start() {
        stop();
        running = true;
        thread = new Thread(this::runLoop, "ap2-meta-rx");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
    }

    private void runLoop() {
        while (running) {
            if (!pipeFile.exists()) {
                try { Thread.sleep(200); } catch (InterruptedException ignored) {}
                continue;
            }
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(pipeFile), StandardCharsets.UTF_8), 16384)) {
                StringBuilder itemBuf = new StringBuilder(512);
                boolean inItem = false;
                String line;
                while (running && (line = br.readLine()) != null) {
                    if (line.contains("<item>")) {
                        itemBuf.setLength(0);
                        inItem = true;
                    }
                    if (inItem) {
                        itemBuf.append(line);
                        if (line.contains("</item>")) {
                            inItem = false;
                            handleItem(itemBuf.toString());
                            itemBuf.setLength(0);
                        }
                    }
                }
            } catch (Throwable t) {
                if (running) Log.w(TAG, "Metadata pipe read error: " + t.getMessage());
            }
            if (running) {
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            }
        }
    }

    private void handleItem(String xml) {
        String type = extractTag(xml, "type");
        String code = extractTag(xml, "code");
        if (type == null || code == null) return;

        byte[] payload = extractBase64Data(xml);

        if (TYPE_CORE.equals(type)) {
            if (CODE_ASTM.equals(code)) {
                long dur = decodeBeUint32(payload);
                if (dur > 0 && dur < 24L * 3600L * 1000L) {
                    curDurMs = dur;
                    if (curPosMs > curDurMs) curPosMs = 0L;
                    progressDirty = true;
                    Log.i(TAG, "meta event: astm durMs=" + curDurMs);
                    if (listener != null) listener.onProgressUpdated(curPosMs, curDurMs);
                }
                return;
            }
            String text = payload != null ? new String(payload, StandardCharsets.UTF_8).trim() : "";
            if (CODE_MINM.equals(code)) {
                if (!text.equals(curTitle)) {
                    curPosMs = 0L;
                    curDurMs = 0L;
                }
                curTitle = text;
                metaDirty = true;
                if (listener != null) listener.onMetadataUpdated(curTitle, curArtist, curAlbum);
            } else if (CODE_ASAR.equals(code)) {
                curArtist = text;
                metaDirty = true;
                if (listener != null) listener.onMetadataUpdated(curTitle, curArtist, curAlbum);
            } else if (CODE_ASAL.equals(code)) {
                curAlbum = text;
                metaDirty = true;
                if (listener != null) listener.onMetadataUpdated(curTitle, curArtist, curAlbum);
            }
        } else if (TYPE_SSNC.equals(type)) {
            if (CODE_PBEG.equals(code) || CODE_PRSM.equals(code)) {
                Log.i(TAG, "meta event: " + (CODE_PBEG.equals(code) ? "pbeg" : "prsm"));
                if (listener != null) listener.onPlaybackChanged(true);
            } else if (CODE_PEND.equals(code)) {
                Log.i(TAG, "meta event: pend");
                if (listener != null) listener.onPlaybackChanged(false);
            } else if (CODE_PFLS.equals(code)) {
                // FLUSH fires on pause, seek, and track switch: drop stale PCM immediately for snappy response
                // while letting pend / 400 ms audio-idle confirm true pause without MediaSession flicker.
                Log.i(TAG, "meta event: pfls");
                if (listener != null) listener.onFlush();
            } else if (CODE_ABEG.equals(code)) {
                Log.i(TAG, "meta event: abeg");
                if (listener != null) listener.onClientActiveChanged(true, curClient);
            } else if (CODE_AEND.equals(code)) {
                Log.i(TAG, "meta event: aend");
                curClient = "";
                if (listener != null) listener.onClientActiveChanged(false, "");
            } else if (CODE_SNAM.equals(code)) {
                curClient = payload != null ? new String(payload, StandardCharsets.UTF_8).trim() : "";
                if (listener != null) listener.onClientActiveChanged(true, curClient);
            } else if (CODE_PVOL.equals(code) && payload != null) {
                String pvol = new String(payload, StandardCharsets.US_ASCII).trim();
                Log.i(TAG, "meta event: pvol=" + pvol);
                int comma = pvol.indexOf(',');
                String first = comma > 0 ? pvol.substring(0, comma).trim() : pvol;
                try {
                    float v = Float.parseFloat(first);
                    if (listener != null) listener.onVolumeChanged(v);
                } catch (NumberFormatException ignored) {}
            } else if (CODE_MDST.equals(code)) {
                metaDirty = false;
                progressDirty = false;
            } else if (CODE_MDEN.equals(code)) {
                if (metaDirty && listener != null) {
                    listener.onMetadataUpdated(curTitle, curArtist, curAlbum);
                    metaDirty = false;
                }
                if (progressDirty && listener != null) {
                    listener.onProgressUpdated(curPosMs, curDurMs);
                    progressDirty = false;
                }
            } else if (CODE_ELAP.equals(code)) {
                long elap = decodeBeUint32(payload);
                if (elap >= 0 && elap < 24L * 3600L * 1000L) {
                    curPosMs = (curDurMs > 0 && elap > curDurMs) ? curDurMs : elap;
                    progressDirty = true;
                    Log.i(TAG, "meta event: elap posMs=" + curPosMs + " durMs=" + curDurMs);
                    if (listener != null) listener.onProgressUpdated(curPosMs, curDurMs);
                }
            } else if (CODE_PICT.equals(code)) {
                if (listener != null) {
                    if (payload == null || payload.length == 0) {
                        listener.onArtworkUpdated(null);
                    } else {
                        try {
                            Bitmap bmp = BitmapFactory.decodeByteArray(payload, 0, payload.length);
                            listener.onArtworkUpdated(bmp);
                        } catch (Throwable ignored) {}
                    }
                }
            } else if (CODE_PRGR.equals(code) && payload != null) {
                parseProgress(new String(payload, StandardCharsets.US_ASCII).trim());
            }
        }
    }

    private void parseProgress(String s) {
        // Format: "start/current/end" in 44100 Hz RTP timestamps
        String[] p = s.split("/");
        if (p.length != 3) return;
        try {
            long start = Long.parseLong(p[0].trim());
            long cur = Long.parseLong(p[1].trim());
            long end = Long.parseLong(p[2].trim());
            long durSamples = (end - start) & 0xffffffffL;
            long posSamples = (cur - start) & 0xffffffffL;
            if (posSamples > durSamples && durSamples > 0) posSamples = durSamples;
            long durMs = (durSamples * 1000L) / 44100L;
            long posMs = (posSamples * 1000L) / 44100L;
            if (durMs > 0 && durMs < 24L * 3600L * 1000L && listener != null) {
                curPosMs = posMs;
                curDurMs = durMs;
                listener.onProgressUpdated(posMs, durMs);
            }
        } catch (NumberFormatException ignored) {}
    }

    private static long decodeBeUint32(byte[] data) {
        if (data == null || data.length < 4) return -1L;
        return ((long) (data[0] & 0xff) << 24)
                | ((long) (data[1] & 0xff) << 16)
                | ((long) (data[2] & 0xff) << 8)
                | (long) (data[3] & 0xff);
    }

    private static String extractTag(String xml, String tag) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int a = xml.indexOf(open);
        if (a < 0) return null;
        int b = xml.indexOf(close, a + open.length());
        if (b < 0) return null;
        return xml.substring(a + open.length(), b).trim();
    }

    private static byte[] extractBase64Data(String xml) {
        int dataStart = xml.indexOf("<data");
        if (dataStart < 0) return null;
        int gt = xml.indexOf('>', dataStart);
        if (gt < 0) return null;
        int end = xml.indexOf("</data>", gt + 1);
        if (end < 0) return null;
        String b64 = xml.substring(gt + 1, end).trim();
        if (b64.isEmpty()) return new byte[0];
        try {
            return Base64.decode(b64, Base64.DEFAULT);
        } catch (Throwable t) {
            return null;
        }
    }
}
