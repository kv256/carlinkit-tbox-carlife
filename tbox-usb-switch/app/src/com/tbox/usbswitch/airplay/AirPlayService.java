package com.tbox.usbswitch.airplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Persistent foreground service turning the Tbox into an AirPlay Wi-Fi audio receiver ("Tbox-AirPlay"):
 * - Advertises _raop._tcp via Android NsdManager (system mdnsd) with automatic re-registration on Wi-Fi changes
 * - Receives lossless ALAC / L16 PCM audio via AirPlayRtspServer -> Android AudioTrack (USAGE_MEDIA -> CarLife USB)
 * - Publishes song metadata, album art, progress, and playback state to a standard Android MediaSession
 *   (automatically picked up by TboxCarLauncher's Music Card and HU media keys!)
 * - Sends Play/Pause/Next/Prev back to the iPhone via AirPlay DACP (_dacp._tcp)
 */
public final class AirPlayService extends Service implements AirPlayRtspServer.Listener {
    private static final String TAG = "TboxAirPlayService";
    public static final String ACTION_START = "com.tbox.usbswitch.airplay.START";
    public static final String ACTION_STOP = "com.tbox.usbswitch.airplay.STOP";
    public static final String SPEAKER_NAME = "Tbox-AirPlay";
    private static final String CHANNEL_ID = "tbox_airplay";
    private static final int NOTIF_ID = 7101;
    private static final int RTSP_PORT = 5000;

    private static volatile boolean sRunning = false;
    private static volatile boolean sStreaming = false;
    private static volatile int sListenPort = 0;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor();

    private AirPlayRtspServer rtspServer;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener regListener;
    private boolean nsdRegistered = false;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;

    private MediaSession mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private boolean hasAudioFocus = false;
    private String metaTitle = "";
    private String metaArtist = "";
    private String metaAlbum = "";
    private Bitmap metaArt = null;
    private long metaDurationMs = 0L;
    private long metaPosMs = 0L;
    private volatile boolean isPlaying = false;
    private volatile long userPauseHoldUntilMs = 0L;

    // DACP remote control target (resolved from iPhone's _dacp._tcp service)
    private volatile String dacpClientHost = "";
    private volatile String dacpId = "";
    private volatile String activeRemote = "";
    private volatile String dacpResolvedHost = "";
    private volatile int dacpResolvedPort = 0;
    private NsdManager.DiscoveryListener dacpDiscoveryListener;

    private byte[] hwAddr;
    private String lastWifiIp = "";

    private final BroadcastReceiver netReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String ip = getWlanIpv4();
            if (ip != null && !ip.isEmpty() && !ip.equals(lastWifiIp)) {
                lastWifiIp = ip;
                Log.i(TAG, "Network IP changed -> " + ip + "; re-registering AirPlay mDNS");
                handler.removeCallbacks(reregisterRunnable);
                handler.postDelayed(reregisterRunnable, 1200L);
            }
        }
    };

    private final Runnable reregisterRunnable = new Runnable() {
        @Override
        public void run() {
            if (!sRunning || sListenPort <= 0) return;
            unregisterNsd();
            registerNsd(sListenPort);
        }
    };

    public static boolean isRunning() {
        return sRunning;
    }

    public static boolean isStreaming() {
        return sStreaming;
    }

    public static int getListenPort() {
        return sListenPort;
    }

    public static void startService(Context ctx) {
        Intent i = new Intent(ctx, AirPlayService.class);
        i.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public static void stopService(Context ctx) {
        Intent i = new Intent(ctx, AirPlayService.class);
        i.setAction(ACTION_STOP);
        ctx.stopService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundNotification("等待连接 (" + SPEAKER_NAME + ")");
        hwAddr = resolveHwAddr();
        nsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
        acquireWifiLocks();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        setupMediaSession();

        try {
            rtspServer = new AirPlayRtspServer(hwAddr, this);
            sListenPort = rtspServer.start(RTSP_PORT);
            sRunning = true;
            lastWifiIp = getWlanIpv4();
            registerNsd(sListenPort);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start AirPlay RTSP server", t);
            stopSelf();
            return;
        }

        IntentFilter f = new IntentFilter();
        f.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
        f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        registerReceiver(netReceiver, f);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        sStreaming = false;
        sListenPort = 0;
        handler.removeCallbacksAndMessages(null);
        abandonAirPlayAudioFocus();
        try { unregisterReceiver(netReceiver); } catch (Throwable ignored) {}
        stopDacpDiscovery();
        unregisterNsd();
        if (rtspServer != null) {
            rtspServer.stop();
            rtspServer = null;
        }
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Throwable ignored) {}
            mediaSession = null;
        }
        releaseWifiLocks();
        ioExec.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startForegroundNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Wi-Fi 音响 (AirPlay)", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = nb.setContentTitle("Wi-Fi 音响 (" + SPEAKER_NAME + ")")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setOngoing(true)
                .build();
        startForeground(NOTIF_ID, n);
    }

    private void updateNotification(String text) {
        handler.post(() -> {
            if (!sRunning) return;
            try { startForegroundNotification(text); } catch (Throwable ignored) {}
        });
    }

    private void acquireWifiLocks() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TboxAirPlayWifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
                multicastLock = wm.createMulticastLock("TboxAirPlayMdns");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "acquireWifiLocks failed: " + t);
        }
    }

    private void releaseWifiLocks() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
        try { if (multicastLock != null && multicastLock.isHeld()) multicastLock.release(); } catch (Throwable ignored) {}
    }

    private final Runnable playConfirmTimeout = new Runnable() {
        @Override
        public void run() {
            if (!sStreaming && isPlaying) {
                isPlaying = false;
                publishPlaybackState(false);
                updateNotification("已暂停 · " + SPEAKER_NAME);
                Log.i(TAG, "DACP 'play' did not resume stream within 3s; reverting UI to PAUSED");
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener audioFocusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override
        public void onAudioFocusChange(int focusChange) {
            if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                hasAudioFocus = false;
                if (isPlaying || sStreaming) {
                    Log.i(TAG, "AudioFocus lost to another box app -> pausing AirPlay via DACP");
                    userPauseHoldUntilMs = SystemClock.elapsedRealtime() + 2000L;
                    handler.removeCallbacks(playConfirmTimeout);
                    sStreaming = false;
                    isPlaying = false;
                    publishPlaybackState(false);
                    updateNotification("已暂停 · " + SPEAKER_NAME);
                    sendDacpCommand("pause", false);
                }
            }
        }
    };

    private void requestAirPlayAudioFocus() {
        if (audioManager == null || hasAudioFocus) return;
        try {
            int res;
            if (Build.VERSION.SDK_INT >= 26) {
                if (audioFocusRequest == null) {
                    audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build())
                            .setOnAudioFocusChangeListener(audioFocusListener, handler)
                            .build();
                }
                res = audioManager.requestAudioFocus(audioFocusRequest);
            } else {
                res = audioManager.requestAudioFocus(audioFocusListener,
                        AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
            hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
            Log.i(TAG, "AirPlay AudioFocus requested -> granted=" + hasAudioFocus);
        } catch (Throwable t) {
            Log.w(TAG, "requestAirPlayAudioFocus failed: " + t);
        }
    }

    private void abandonAirPlayAudioFocus() {
        if (audioManager == null || !hasAudioFocus) return;
        hasAudioFocus = false;
        try {
            if (Build.VERSION.SDK_INT >= 26 && audioFocusRequest != null) {
                audioManager.abandonAudioFocusRequest(audioFocusRequest);
            } else {
                audioManager.abandonAudioFocus(audioFocusListener);
            }
        } catch (Throwable ignored) {}
    }

    private void setupMediaSession() {
        mediaSession = new MediaSession(this, "TboxAirPlay");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                userPauseHoldUntilMs = 0L;
                isPlaying = true;
                publishPlaybackState(true);
                handler.removeCallbacks(playConfirmTimeout);
                handler.postDelayed(playConfirmTimeout, 3000L);
                sendDacpCommand("play", true);
            }

            @Override
            public void onPause() {
                userPauseHoldUntilMs = SystemClock.elapsedRealtime() + 2000L;
                handler.removeCallbacks(playConfirmTimeout);
                sStreaming = false;
                isPlaying = false;
                abandonAirPlayAudioFocus();
                publishPlaybackState(false);
                updateNotification("已暂停 · " + SPEAKER_NAME);
                sendDacpCommand("pause", false);
            }

            @Override
            public void onSkipToNext() {
                userPauseHoldUntilMs = 0L;
                sendDacpCommand("nextitem", false);
            }

            @Override
            public void onSkipToPrevious() {
                userPauseHoldUntilMs = 0L;
                sendDacpCommand("previtem", false);
            }

            @Override
            public void onStop() {
                onPause();
            }
        });
        publishPlaybackState(false);
    }

    private void registerNsd(int port) {
        if (nsdManager == null) return;
        String macHex = formatMacHex(hwAddr);
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(macHex + "@" + SPEAKER_NAME);
        info.setServiceType("_raop._tcp.");
        info.setPort(port);
        info.setAttribute("sf", "0x4");
        info.setAttribute("fv", "4.3.7");
        info.setAttribute("am", "ShairportSync");
        info.setAttribute("vs", "105.1");
        info.setAttribute("tp", "TCP,UDP");
        info.setAttribute("vn", "65537");
        info.setAttribute("md", "0,1,2");
        info.setAttribute("ss", "16");
        info.setAttribute("sr", "44100");
        info.setAttribute("da", "true");
        info.setAttribute("sv", "false");
        info.setAttribute("et", "0,1");
        info.setAttribute("ek", "1");
        info.setAttribute("cn", "0,1");
        info.setAttribute("ch", "2");
        info.setAttribute("txtvers", "1");
        info.setAttribute("pw", "false");

        regListener = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                nsdRegistered = true;
                Log.i(TAG, "AirPlay mDNS registered: " + serviceInfo.getServiceName() + " port=" + port);
            }
            @Override
            public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                nsdRegistered = false;
                Log.w(TAG, "AirPlay mDNS registration failed: err=" + errorCode);
            }
            @Override
            public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
                nsdRegistered = false;
                Log.i(TAG, "AirPlay mDNS unregistered");
            }
            @Override
            public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                Log.w(TAG, "AirPlay mDNS unregistration failed: err=" + errorCode);
            }
        };
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener);
        } catch (Throwable t) {
            Log.w(TAG, "NsdManager.registerService threw: " + t);
        }
    }

    private void unregisterNsd() {
        if (nsdManager != null && regListener != null) {
            try {
                if (nsdRegistered) nsdManager.unregisterService(regListener);
            } catch (Throwable ignored) {}
            regListener = null;
            nsdRegistered = false;
        }
    }

    // ===== AirPlayRtspServer.Listener =====

    @Override
    public void onSessionConnected(String clientHost, String newDacpId, String newActiveRemote) {
        userPauseHoldUntilMs = 0L;
        dacpClientHost = clientHost != null ? clientHost : "";
        if (newDacpId != null && !newDacpId.isEmpty() && !newDacpId.equals(dacpId)) {
            dacpId = newDacpId;
            dacpResolvedHost = "";
            dacpResolvedPort = 0;
            startDacpDiscovery(newDacpId);
        }
        if (newActiveRemote != null && !newActiveRemote.isEmpty()) {
            activeRemote = newActiveRemote;
        }
        updateNotification("已连接 · " + SPEAKER_NAME);
    }

    @Override
    public void onPlaybackStateChanged(boolean playing) {
        if (playing && SystemClock.elapsedRealtime() < userPauseHoldUntilMs) {
            return;
        }
        if (playing) {
            handler.removeCallbacks(playConfirmTimeout);
        }
        boolean changed = (isPlaying != playing) || (sStreaming != playing);
        sStreaming = playing;
        isPlaying = playing;
        handler.post(() -> {
            if (playing) {
                requestAirPlayAudioFocus();
            } else {
                abandonAirPlayAudioFocus();
            }
            if (mediaSession == null) return;
            mediaSession.setActive(playing || !metaTitle.isEmpty());
            publishMetadata();
            publishPlaybackState(playing);
        });
        if (changed) {
            updateNotification(playing ? ("正在播放 · " + (metaTitle.isEmpty() ? SPEAKER_NAME : metaTitle)) : ("已暂停 · " + SPEAKER_NAME));
        }
    }

    @Override
    public void onMetadataChanged(String title, String artist, String album) {
        metaTitle = title != null ? title : "";
        metaArtist = artist != null ? artist : "";
        metaAlbum = album != null ? album : "";
        handler.post(() -> {
            if (mediaSession == null) return;
            mediaSession.setActive(true);
            publishMetadata();
        });
        if (isPlaying && !metaTitle.isEmpty()) {
            updateNotification("正在播放 · " + metaTitle);
        }
    }

    @Override
    public void onArtworkChanged(Bitmap artwork) {
        metaArt = artwork;
        handler.post(() -> {
            if (mediaSession == null) return;
            publishMetadata();
        });
    }

    @Override
    public void onProgressChanged(long positionMs, long durationMs) {
        metaPosMs = Math.max(0L, positionMs);
        metaDurationMs = Math.max(0L, durationMs);
        handler.post(() -> {
            if (mediaSession == null) return;
            publishMetadata();
            publishPlaybackState(isPlaying);
        });
    }

    @Override
    public void onSessionDisconnected() {
        sStreaming = false;
        isPlaying = false;
        // iOS tears down the RTSP socket ~5s after pausing even though AirPlay stays selected
        // and DACP remains reachable. Keep MediaSession active in PAUSED state with last metadata
        // & DACP target so the Music Card stays on "Wi-Fi 音响" and Play resumes via DACP.
        boolean keepPausedSession = !dacpResolvedHost.isEmpty() && dacpResolvedPort > 0 && !activeRemote.isEmpty();
        if (!keepPausedSession) {
            metaTitle = "";
            metaArtist = "";
            metaAlbum = "";
            metaArt = null;
            metaDurationMs = 0L;
            metaPosMs = 0L;
            stopDacpDiscovery();
        }
        handler.post(() -> {
            abandonAirPlayAudioFocus();
            if (mediaSession == null) return;
            publishPlaybackState(false);
            if (!keepPausedSession) {
                mediaSession.setActive(false);
            }
        });
        updateNotification(keepPausedSession ? ("已暂停 · " + SPEAKER_NAME) : ("等待连接 (" + SPEAKER_NAME + ")"));
    }

    private void publishMetadata() {
        if (mediaSession == null) return;
        MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, metaTitle.isEmpty() ? "AirPlay 播放中" : metaTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, !metaArtist.isEmpty() ? metaArtist : (!metaAlbum.isEmpty() ? metaAlbum : "Wi-Fi 音响"))
                .putString(MediaMetadata.METADATA_KEY_ALBUM, metaAlbum)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, metaDurationMs);
        if (metaArt != null) {
            mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, metaArt);
        }
        mediaSession.setMetadata(mb.build());
    }

    private void publishPlaybackState(boolean playing) {
        if (mediaSession == null) return;
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        PlaybackState state = new PlaybackState.Builder()
                .setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        metaPosMs,
                        playing ? 1.0f : 0.0f,
                        SystemClock.elapsedRealtime())
                .build();
        mediaSession.setPlaybackState(state);
    }

    // ===== DACP Remote Control =====

    private void startDacpDiscovery(final String targetDacpId) {
        stopDacpDiscovery();
        if (nsdManager == null || targetDacpId == null || targetDacpId.isEmpty()) return;
        final String expectedName = "iTunes_Ctrl_" + targetDacpId;
        dacpDiscoveryListener = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String regType) {}
            @Override public void onDiscoveryStopped(String serviceType) {}
            @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) { stopDacpDiscovery(); }
            @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            @Override public void onServiceLost(NsdServiceInfo service) {}
            @Override
            public void onServiceFound(NsdServiceInfo service) {
                String name = service.getServiceName();
                if (name != null && name.equalsIgnoreCase(expectedName)) {
                    try {
                        nsdManager.resolveService(service, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {}
                            @Override
                            public void onServiceResolved(NsdServiceInfo serviceInfo) {
                                InetAddress host = serviceInfo.getHost();
                                if (host != null && serviceInfo.getPort() > 0) {
                                    dacpResolvedHost = host.getHostAddress();
                                    dacpResolvedPort = serviceInfo.getPort();
                                    Log.i(TAG, "DACP resolved: " + dacpResolvedHost + ":" + dacpResolvedPort);
                                }
                            }
                        });
                    } catch (Throwable ignored) {}
                }
            }
        };
        try {
            nsdManager.discoverServices("_dacp._tcp.", NsdManager.PROTOCOL_DNS_SD, dacpDiscoveryListener);
        } catch (Throwable ignored) {}
    }

    private void stopDacpDiscovery() {
        if (nsdManager != null && dacpDiscoveryListener != null) {
            try { nsdManager.stopServiceDiscovery(dacpDiscoveryListener); } catch (Throwable ignored) {}
            dacpDiscoveryListener = null;
        }
    }

    private void sendDacpCommand(final String cmd, final boolean retryOnFail) {
        final String host = !dacpResolvedHost.isEmpty() ? dacpResolvedHost : dacpClientHost;
        final int port = dacpResolvedPort;
        final String remote = activeRemote;
        if (host.isEmpty() || port <= 0 || remote.isEmpty()) {
            Log.i(TAG, "DACP command '" + cmd + "' skipped (target not resolved yet)");
            if (retryOnFail && !dacpId.isEmpty()) {
                startDacpDiscovery(dacpId);
                handler.postDelayed(() -> sendDacpCommand(cmd, false), 700L);
            } else if ("play".equals(cmd) && !sStreaming) {
                handler.post(() -> {
                    isPlaying = false;
                    publishPlaybackState(false);
                });
            }
            return;
        }
        ioExec.execute(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL("http://" + host + ":" + port + "/ctrl-int/1/" + cmd);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(1500);
                conn.setReadTimeout(1500);
                conn.setRequestProperty("Active-Remote", remote);
                int rc = conn.getResponseCode();
                Log.i(TAG, "DACP '" + cmd + "' -> HTTP " + rc);
                if (rc >= 400 && "play".equals(cmd) && !sStreaming) {
                    handler.post(() -> {
                        isPlaying = false;
                        publishPlaybackState(false);
                    });
                }
            } catch (Throwable t) {
                Log.w(TAG, "DACP '" + cmd + "' failed: " + t.getMessage());
                if (retryOnFail && !dacpId.isEmpty()) {
                    // iOS may have rotated its _dacp._tcp port after idle; re-discover and retry once
                    startDacpDiscovery(dacpId);
                    handler.postDelayed(() -> sendDacpCommand(cmd, false), 700L);
                } else if ("play".equals(cmd) && !sStreaming) {
                    handler.post(() -> {
                        isPlaying = false;
                        publishPlaybackState(false);
                    });
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    // ===== Helpers =====

    private static byte[] resolveHwAddr() {
        try {
            NetworkInterface nif = NetworkInterface.getByName("wlan0");
            if (nif != null) {
                byte[] mac = nif.getHardwareAddress();
                if (mac != null && mac.length == 6) return mac;
            }
        } catch (Throwable ignored) {}
        return new byte[]{0x02, 0x54, 0x42, 0x4F, 0x58, 0x01};
    }

    private static String formatMacHex(byte[] mac) {
        StringBuilder sb = new StringBuilder(12);
        for (byte b : mac) {
            sb.append(String.format(Locale.US, "%02X", b & 0xff));
        }
        return sb.toString();
    }

    private static String getWlanIpv4() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                if (name == null || (!name.startsWith("wlan") && !name.startsWith("ap"))) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    /** Utility to read a system property via getprop without requiring root. */
    public static boolean isPropEnabled() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"/system/bin/getprop", "persist.tbox.carlife.airplay"});
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line = br.readLine();
            br.close();
            p.waitFor();
            return line != null && ("1".equals(line.trim()) || "true".equalsIgnoreCase(line.trim()));
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (p != null) try { p.destroy(); } catch (Throwable ignored) {}
        }
    }
}
