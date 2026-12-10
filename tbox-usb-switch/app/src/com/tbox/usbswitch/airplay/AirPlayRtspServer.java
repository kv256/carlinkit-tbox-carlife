package com.tbox.usbswitch.airplay;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AirPlay 1 (RAOP) RTSP/1.0 server.
 * Handles OPTIONS, ANNOUNCE, SETUP, RECORD, GET_PARAMETER, SET_PARAMETER, FLUSH, TEARDOWN,
 * plus metadata (DMAP), album artwork (JPEG/PNG), volume, progress, and DACP header capture.
 */
public final class AirPlayRtspServer {
    private static final String TAG = "TboxAirPlayRtsp";

    public interface Listener {
        void onSessionConnected(String clientHost, String dacpId, String activeRemote);
        void onPlaybackStateChanged(boolean playing);
        void onMetadataChanged(String title, String artist, String album);
        void onArtworkChanged(Bitmap artwork);
        void onProgressChanged(long positionMs, long durationMs);
        void onSessionDisconnected();
    }

    private final byte[] hwAddr;
    private final Listener listener;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;

    private final Object sessionLock = new Object();
    private AirPlayAudioSession activeAudio;
    private Socket activeClient;
    private volatile float lastVolumeDb = 0.0f;

    public AirPlayRtspServer(byte[] hwAddr, Listener listener) {
        this.hwAddr = hwAddr;
        this.listener = listener;
    }

    public int start(int preferredPort) throws IOException {
        try {
            serverSocket = new ServerSocket(preferredPort);
        } catch (IOException busy) {
            serverSocket = new ServerSocket(0);
        }
        serverSocket.setReuseAddress(true);
        running = true;
        acceptThread = new Thread(this::acceptLoop, "airplay-rtsp-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        int port = serverSocket.getLocalPort();
        Log.i(TAG, "AirPlay RTSP server listening on port " + port);
        return port;
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Throwable ignored) {}
        closeActiveSession();
    }

    private void closeActiveSession() {
        AirPlayAudioSession oldAudio;
        Socket oldClient;
        synchronized (sessionLock) {
            oldAudio = activeAudio;
            activeAudio = null;
            oldClient = activeClient;
            activeClient = null;
        }
        if (oldAudio != null) oldAudio.close();
        if (oldClient != null) {
            try { oldClient.close(); } catch (Throwable ignored) {}
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                Thread t = new Thread(() -> handleClient(client), "airplay-rtsp-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) Log.w(TAG, "RTSP accept error: " + e);
            }
        }
    }

    private void handleClient(Socket sock) {
        String remoteHost = sock.getInetAddress() != null ? sock.getInetAddress().getHostAddress() : "";
        Log.i(TAG, "RTSP client connected: " + remoteHost);
        byte[] aesKey = null;
        byte[] aesIv = null;
        AlacDecoder decoder = new AlacDecoder(AlacDecoder.CODEC_ALAC, 352, 16, 40, 10, 14, 2, 44100);
        AirPlayAudioSession myAudio = null;
        String dacpId = "";
        String activeRemote = "";

        try {
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            while (running && !sock.isClosed()) {
                RtspRequest req = readRequest(in);
                if (req == null) break;

                String cseq = req.headers.get("cseq");
                if (cseq == null) cseq = "0";

                if (req.headers.containsKey("dacp-id")) {
                    dacpId = req.headers.get("dacp-id");
                }
                if (req.headers.containsKey("active-remote")) {
                    activeRemote = req.headers.get("active-remote");
                }

                StringBuilder respHeaders = new StringBuilder();
                respHeaders.append("CSeq: ").append(cseq).append("\r\n");
                respHeaders.append("Server: AirTunes/130.14\r\n");

                String challenge = req.headers.get("apple-challenge");
                if (challenge != null && !challenge.isEmpty()) {
                    try {
                        InetAddress localIp = sock.getLocalAddress();
                        String sig = AirPlayCrypto.signChallenge(challenge, localIp, hwAddr);
                        respHeaders.append("Apple-Response: ").append(sig).append("\r\n");
                    } catch (Throwable t) {
                        Log.w(TAG, "signChallenge failed: " + t);
                    }
                }

                String m = req.method;
                if ("OPTIONS".equals(m)) {
                    respHeaders.append("Public: ANNOUNCE, SETUP, RECORD, PAUSE, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER, POST, GET\r\n");
                    writeResponse(out, 200, "OK", respHeaders.toString(), null);
                } else if ("ANNOUNCE".equals(m)) {
                    String sdp = new String(req.body, StandardCharsets.UTF_8);
                    SdpInfo info = parseSdp(sdp);
                    try {
                        aesKey = info.rsaAesKey != null ? AirPlayCrypto.decryptRsaAesKey(info.rsaAesKey) : null;
                        aesIv = info.aesIv != null ? AirPlayCrypto.decodeBase64Flexible(info.aesIv) : null;
                    } catch (Throwable t) {
                        Log.e(TAG, "ANNOUNCE key decrypt failed: " + t);
                        writeResponse(out, 400, "Bad Request", respHeaders.toString(), null);
                        break;
                    }
                    decoder = AlacDecoder.fromFmtp(info.codec, info.fmtp);
                    Log.i(TAG, "ANNOUNCE codec=" + info.codec + " encrypted=" + (aesKey != null)
                            + " sr=" + decoder.getSampleRate() + " frameLen=" + decoder.getFrameLength());
                    if (listener != null) {
                        listener.onSessionConnected(remoteHost, dacpId, activeRemote);
                    }
                    writeResponse(out, 200, "OK", respHeaders.toString(), null);
                } else if ("SETUP".equals(m)) {
                    String transport = req.headers.get("transport");
                    int cCtrl = extractIntParam(transport, "control_port");
                    int cTime = extractIntParam(transport, "timing_port");

                    // Replace any previous active audio session cleanly
                    AirPlayAudioSession prevAudio;
                    Socket prevClient;
                    synchronized (sessionLock) {
                        prevAudio = activeAudio;
                        prevClient = activeClient != sock ? activeClient : null;
                        activeAudio = null;
                        activeClient = sock;
                    }
                    if (prevAudio != null) prevAudio.close();
                    if (prevClient != null) {
                        try { prevClient.close(); } catch (Throwable ignored) {}
                    }

                    myAudio = new AirPlayAudioSession(sock.getInetAddress(), cCtrl, cTime, aesKey, aesIv, decoder,
                            isPlayingNow -> {
                                if (listener != null) listener.onPlaybackStateChanged(isPlayingNow);
                            });
                    myAudio.setVolumeDb(lastVolumeDb);
                    synchronized (sessionLock) {
                        activeAudio = myAudio;
                        activeClient = sock;
                    }

                    respHeaders.append("Transport: RTP/AVP/UDP;unicast;mode=record;server_port=")
                            .append(myAudio.getServerAudioPort())
                            .append(";control_port=").append(myAudio.getServerControlPort())
                            .append(";timing_port=").append(myAudio.getServerTimingPort())
                            .append("\r\n");
                    respHeaders.append("Session: 1\r\n");
                    respHeaders.append("Audio-Jack-Status: connected; type=analog\r\n");
                    writeResponse(out, 200, "OK", respHeaders.toString(), null);
                } else if ("RECORD".equals(m)) {
                    if (myAudio != null) {
                        myAudio.start();
                    }
                    respHeaders.append("Audio-Latency: 11025\r\n");
                    writeResponse(out, 200, "OK", respHeaders.toString(), null);
                    if (listener != null) {
                        listener.onSessionConnected(remoteHost, dacpId, activeRemote);
                        listener.onPlaybackStateChanged(true);
                    }
                } else if ("GET_PARAMETER".equals(m)) {
                    byte[] body = String.format(Locale.US, "volume: %.6f\r\n", lastVolumeDb).getBytes(StandardCharsets.US_ASCII);
                    respHeaders.append("Content-Type: text/parameters\r\n");
                    writeResponse(out, 200, "OK", respHeaders.toString(), body);
                } else if ("SET_PARAMETER".equals(m)) {
                    String ct = req.headers.get("content-type");
                    if (ct == null) ct = "";
                    String ctLow = ct.toLowerCase(Locale.US);
                    if (ctLow.startsWith("text/parameters")) {
                        String text = new String(req.body, StandardCharsets.UTF_8);
                        for (String line : text.split("\r?\n")) {
                            String trimmed = line.trim();
                            if (trimmed.startsWith("volume:")) {
                                try {
                                    float db = Float.parseFloat(trimmed.substring(7).trim());
                                    lastVolumeDb = db;
                                    if (myAudio != null) myAudio.setVolumeDb(db);
                                } catch (NumberFormatException ignored) {}
                            } else if (trimmed.startsWith("progress:")) {
                                DmapParser.ProgressInfo pi = DmapParser.parseProgress(trimmed, decoder.getSampleRate());
                                if (pi.valid && listener != null) {
                                    listener.onProgressChanged(pi.positionMs, pi.durationMs);
                                }
                            }
                        }
                    } else if (ctLow.startsWith("application/x-dmap-tagged")) {
                        DmapParser.TrackMeta meta = DmapParser.parseDmap(req.body, 0, req.body.length);
                        if (meta.hasAny && listener != null) {
                            listener.onMetadataChanged(meta.title, meta.artist, meta.album);
                        }
                    } else if (ctLow.startsWith("image/")) {
                        if (listener != null) {
                            if (ctLow.contains("none") || req.body.length == 0) {
                                listener.onArtworkChanged(null);
                            } else {
                                Bitmap bmp = BitmapFactory.decodeByteArray(req.body, 0, req.body.length);
                                listener.onArtworkChanged(bmp);
                            }
                        }
                    }
                    writeResponse(out, 200, "OK", respHeaders.toString(), null);
                } else if ("FLUSH".equals(m)) {
                    int flushSeq = extractIntParam(req.headers.get("rtp-info"), "seq");
                    if (myAudio != null) myAudio.flush(flushSeq);
                    writeResponse(out, 200, "OK", respHeaders.toString(), null);
                    if (listener != null) listener.onPlaybackStateChanged(false);
                } else if ("TEARDOWN".equals(m)) {
                    writeResponse(out, 200, "OK", respHeaders.toString(), null);
                    break;
                } else {
                    Log.i(TAG, "Unhandled RTSP method: " + m + " " + req.uri);
                    writeResponse(out, 200, "OK", respHeaders.toString(), null);
                }
            }
        } catch (Throwable t) {
            if (running) Log.i(TAG, "RTSP client loop ended (" + remoteHost + "): " + t.getMessage());
        } finally {
            boolean wasActive = false;
            synchronized (sessionLock) {
                if (activeAudio == myAudio && myAudio != null) {
                    activeAudio = null;
                    wasActive = true;
                }
                if (activeClient == sock) {
                    activeClient = null;
                }
            }
            if (myAudio != null) myAudio.close();
            try { sock.close(); } catch (Throwable ignored) {}
            if (wasActive && listener != null) {
                listener.onPlaybackStateChanged(false);
                listener.onSessionDisconnected();
            }
            Log.i(TAG, "RTSP client disconnected: " + remoteHost);
        }
    }

    private static final class RtspRequest {
        String method;
        String uri;
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
    }

    private static RtspRequest readRequest(InputStream in) throws IOException {
        String firstLine = readLine(in);
        if (firstLine == null) return null;
        while (firstLine.isEmpty()) {
            firstLine = readLine(in);
            if (firstLine == null) return null;
        }
        String[] parts = firstLine.split(" ");
        if (parts.length < 2) throw new IOException("Malformed RTSP request line: " + firstLine);
        RtspRequest req = new RtspRequest();
        req.method = parts[0].trim().toUpperCase(Locale.US);
        req.uri = parts[1].trim();

        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int idx = line.indexOf(':');
            if (idx > 0) {
                String k = line.substring(0, idx).trim().toLowerCase(Locale.US);
                String v = line.substring(idx + 1).trim();
                req.headers.put(k, v);
            }
        }

        String cl = req.headers.get("content-length");
        if (cl != null) {
            int len = Integer.parseInt(cl.trim());
            if (len < 0 || len > 8 * 1024 * 1024) throw new IOException("Invalid content-length: " + len);
            byte[] body = new byte[len];
            int got = 0;
            while (got < len) {
                int n = in.read(body, got, len - got);
                if (n < 0) throw new IOException("EOF reading RTSP body");
                got += n;
            }
            req.body = body;
        }
        return req;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int b;
        boolean gotAny = false;
        while ((b = in.read()) >= 0) {
            gotAny = true;
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        if (!gotAny) return null;
        return new String(bos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static void writeResponse(OutputStream out, int code, String reason, String headers, byte[] body) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("RTSP/1.0 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append(headers);
        if (body != null && body.length > 0) {
            sb.append("Content-Length: ").append(body.length).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        if (body != null && body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static final class SdpInfo {
        int codec = AlacDecoder.CODEC_ALAC;
        String fmtp;
        String rsaAesKey;
        String aesIv;
    }

    private static SdpInfo parseSdp(String sdp) {
        SdpInfo info = new SdpInfo();
        for (String raw : sdp.split("\r?\n")) {
            String line = raw.trim();
            if (line.startsWith("a=rtpmap:")) {
                String low = line.toLowerCase(Locale.US);
                if (low.contains("l16/")) info.codec = AlacDecoder.CODEC_L16;
                else if (low.contains("applelossless")) info.codec = AlacDecoder.CODEC_ALAC;
            } else if (line.startsWith("a=fmtp:")) {
                info.fmtp = line.substring(7).trim();
            } else if (line.startsWith("a=rsaaeskey:")) {
                info.rsaAesKey = line.substring(12).trim();
            } else if (line.startsWith("a=aesiv:")) {
                info.aesIv = line.substring(8).trim();
            }
        }
        return info;
    }

    private static int extractIntParam(String header, String key) {
        if (header == null) return -1;
        Matcher m = Pattern.compile(Pattern.quote(key) + "=([0-9]+)").matcher(header);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
        }
        return -1;
    }
}
