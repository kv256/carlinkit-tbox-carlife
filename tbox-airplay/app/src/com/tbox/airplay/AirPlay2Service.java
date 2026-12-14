package com.tbox.airplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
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
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Standalone AirPlay 2 foreground service powered by statically linked nqptp + shairport-sync.
 *
 * - Keeps Android's native mdnsd alive via an NsdManager keepalive handle
 * - Launches libnqptp.so (via su for UDP 319/320 PTP clock sync)
 * - Launches libshairport_sync.so (AirPlay 2, 48 kHz S16_LE stdout, SoXR, native AP2 remote control)
 * - Feeds stdout PCM into PcmAudioEngine (USAGE_MEDIA AudioTrack with clock-drift servo)
 * - Bridges XML metadata FIFO into Android MediaSession + AudioFocus for TboxCarLauncher Music Card
 */
public final class AirPlay2Service extends Service implements MetadataPipeReader.Listener, PcmAudioEngine.AudioActivityListener {
    private static final String TAG = "TboxAirPlay2";

    public static final String ACTION_START = "com.tbox.airplay.START";
    public static final String ACTION_STOP = "com.tbox.airplay.STOP";
    public static final String ACTION_RESTART = "com.tbox.airplay.RESTART";
    public static final String ACTION_REMOTE = "com.tbox.airplay.REMOTE";
    public static final String EXTRA_CMD = "cmd";

    public static final String PREFS = "tbox_airplay_prefs";
    public static final String KEY_AUTOSTART = "autostart";
    public static final String KEY_SPEAKER_NAME = "speaker_name";
    public static final String KEY_FIXED_VOLUME = "fixed_volume";
    public static final String KEY_SAVED_VOLUME = "saved_volume";
    public static final String DEFAULT_SPEAKER_NAME = "Tbox-AirPlay";

    private static final String CHANNEL_ID = "tbox_airplay2";
    private static final int NOTIF_ID = 7201;

    public interface UiStateListener {
        void onStateChanged(UiSnapshot snap);
    }

    public static final class UiSnapshot {
        public final boolean running;
        public final boolean rootMissing;
        public final boolean connected;
        public final boolean playing;
        public final String speakerName;
        public final String clientName;
        public final String title;
        public final String artist;
        public final String album;
        public final Bitmap artwork;
        public final String statusMessage;

        UiSnapshot(boolean running, boolean rootMissing, boolean connected, boolean playing,
                   String speakerName, String clientName, String title, String artist, String album,
                   Bitmap artwork, String statusMessage) {
            this.running = running;
            this.rootMissing = rootMissing;
            this.connected = connected;
            this.playing = playing;
            this.speakerName = speakerName;
            this.clientName = clientName;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.artwork = artwork;
            this.statusMessage = statusMessage;
        }
    }

    private static volatile boolean sRunning = false;
    private static volatile UiStateListener sUiListener = null;
    private static volatile AirPlay2Service sInstance = null;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService ctrlExec = Executors.newSingleThreadExecutor();
    private final PcmAudioEngine audioEngine = new PcmAudioEngine();

    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicastLock;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback wifiNetworkCallback;
    private volatile String lastWifiIpv4 = "";
    private volatile String launchedWifiIpv4 = "";
    private volatile int engineGen = 0;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener mdnsKeepAliveListener;
    private boolean mdnsKeepAliveRegistered = false;

    private AudioManager audioManager;
    private AudioDeviceCallback audioDeviceCallback;
    private AudioFocusRequest audioFocusRequest;
    private boolean hasAudioFocus = false;
    private MediaSession mediaSession;

    private Process nqptpProc;
    private Process spsProc;
    private OutputStream spsStdin;
    private MetadataPipeReader metaReader;
    private Thread nqptpLogThread;
    private Thread stderrThread;
    private Thread watchdogThread;

    private volatile boolean stopping = false;
    private volatile boolean rootMissing = false;
    private volatile boolean usedRootForEngine = false;
    private volatile boolean engineLaunching = false;
    private volatile String speakerName = DEFAULT_SPEAKER_NAME;
    private volatile boolean clientConnected = false;
    private volatile String clientName = "";
    private volatile boolean isPlaying = false;
    private volatile String metaTitle = "";
    private volatile String metaArtist = "";
    private volatile String metaAlbum = "";
    private volatile Bitmap metaArt = null;
    private volatile long metaPosMs = 0L;
    private volatile long metaPosAnchorMs = 0L;
    private volatile long metaDurMs = 0L;
    private volatile String statusMessage = "正在启动 AirPlay 2 引擎...";
    private volatile long userPauseHoldUntilMs = 0L;

    public static boolean isRunning() {
        return sRunning;
    }

    public static boolean isRootMissing() {
        AirPlay2Service inst = sInstance;
        return inst != null && inst.rootMissing;
    }

    public static void setUiListener(UiStateListener listener) {
        sUiListener = listener;
        AirPlay2Service inst = sInstance;
        if (listener != null && inst != null) {
            inst.notifyUi();
        }
    }

    public static String getSpeakerName(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String n = sp.getString(KEY_SPEAKER_NAME, DEFAULT_SPEAKER_NAME);
        return (n == null || n.trim().isEmpty()) ? DEFAULT_SPEAKER_NAME : n.trim();
    }

    public static boolean isAutoStartEnabled(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getBoolean(KEY_AUTOSTART, true);
    }

    public static boolean isFixedVolume(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getBoolean(KEY_FIXED_VOLUME, true);
    }

    public static float getSavedVolume(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        float v = sp.getFloat(KEY_SAVED_VOLUME, 0.0f);
        if (Float.isNaN(v) || v < -30.0f || v > 0.0f) return 0.0f;
        return v;
    }

    public static void startService(Context ctx) {
        Intent i = new Intent(ctx, AirPlay2Service.class);
        i.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stopService(Context ctx) {
        Intent i = new Intent(ctx, AirPlay2Service.class);
        i.setAction(ACTION_STOP);
        ctx.startService(i);
    }

    public static void restartService(Context ctx) {
        Intent i = new Intent(ctx, AirPlay2Service.class);
        i.setAction(ACTION_RESTART);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void sendRemote(Context ctx, String cmd) {
        AirPlay2Service inst = sInstance;
        if (inst != null) {
            inst.handleRemoteCommand(cmd);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        sRunning = true;
        stopping = false;
        speakerName = getSpeakerName(this);

        startForegroundNotification("正在启动 AirPlay 2 · " + speakerName);
        acquireWifiLocks();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        registerAudioRouteCallback();
        registerWifiNetworkCallback();
        setupMediaSession();
        startMdnsKeepAlive();

        ctrlExec.execute(this::launchEngine);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(act)) {
            stopSelf();
            return START_NOT_STICKY;
        } else if (ACTION_START.equals(act)) {
            if (spsProc == null && rootMissing && !engineLaunching) {
                speakerName = getSpeakerName(this);
                ctrlExec.execute(() -> {
                    stopEngineOnly();
                    launchEngine();
                });
            }
        } else if (ACTION_RESTART.equals(act)) {
            if (!engineLaunching) {
                speakerName = getSpeakerName(this);
                ctrlExec.execute(() -> {
                    stopEngineOnly();
                    launchEngine();
                });
            }
        } else if (ACTION_REMOTE.equals(act) && intent != null) {
            String cmd = intent.getStringExtra(EXTRA_CMD);
            if (cmd != null) handleRemoteCommand(cmd);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        sRunning = false;
        sInstance = null;
        handler.removeCallbacksAndMessages(null);
        unregisterWifiNetworkCallback();
        unregisterAudioRouteCallback();
        abandonAirPlayAudioFocus();
        boolean hadRoot = usedRootForEngine;
        stopEngineOnly();
        if (hadRoot) {
            // Restore background Wi-Fi scan appops & power save only if this process applied them via root
            runSuSync("iw dev wlan0 set power_save on 2>/dev/null || true; "
                    + "for pkg in com.autonavi.amapauto com.aispeech.lyra.daemon; do "
                    + "  appops set \"$pkg\" COARSE_LOCATION allow 2>/dev/null || true; "
                    + "  appops set \"$pkg\" CHANGE_WIFI_STATE allow 2>/dev/null || true; "
                    + "done");
        }
        stopMdnsKeepAlive();
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Throwable ignored) {}
            mediaSession = null;
        }
        releaseWifiLocks();
        ctrlExec.shutdownNow();
        notifyUi();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ===== Engine lifecycle (nqptp + shairport-sync) =====

    private void launchEngine() {
        engineLaunching = true;
        final int myGen = ++engineGen;
        if (lastWifiIpv4.isEmpty()) {
            seedWifiIpv4();
        }
        launchedWifiIpv4 = lastWifiIpv4;
        boolean ap2Ntp = shouldUseAp2Ntp(launchedWifiIpv4);
        String vFlag = getVerboseFlag();
        try {
            rootMissing = false;
            statusMessage = ap2Ntp
                    ? "正在启动 AirPlay 2 服务..."
                    : "正在初始化时钟同步 (nqptp)...";
            notifyUi();

            String nativeDir = getApplicationInfo().nativeLibraryDir;
            File nqptpBin = new File(nativeDir, "libnqptp.so");
            File spsBin = new File(nativeDir, "libshairport_sync.so");
            if (!nqptpBin.exists() || !spsBin.exists()) {
                statusMessage = "缺少原生 AirPlay 2 引擎二进制 (" + nativeDir + ")";
                Log.e(TAG, statusMessage);
                notifyUi();
                return;
            }

            File runDir = new File(getFilesDir(), "ap2");
            File shmDir = new File(runDir, "shm");
            File artDir = new File(runDir, "coverart");
            File metaPipe = new File(runDir, "metadata");
            File confFile = new File(runDir, "sps.conf");
            shmDir.mkdirs();
            artDir.mkdirs();

            // Write shairport-sync AirPlay 2 config
            String safeName = speakerName.replace("\"", "").replace("\\", "");
            boolean fixedVol = isFixedVolume(this);
            String volConf = fixedVol
                    ? "  ignore_volume_control = \"yes\";\n  volume_control_type = 0;\n  default_airplay_volume = 0.0;\n"
                    : String.format(java.util.Locale.US,
                            "  ignore_volume_control = \"no\";\n  default_airplay_volume = %.2f;\n",
                            getSavedVolume(this));
            String conf = "general = {\n"
                    + "  name = \"" + safeName + "\";\n"
                    + "  mdns_backend = \"dns-sd\";\n"
                    + "  output_backend = \"stdout\";\n"
                    + "  interpolation = \"soxr\";\n"
                    + volConf
                    + "  audio_backend_buffer_desired_length_in_seconds = 0.2;\n"
                    // Use distinct deviceIDs for AP2-NTP (default, offset 1) vs legacy AP2-PTP (offset 2)
                    // so iOS does not cache capabilities/volume UI across mode overrides.
                    + "  airplay_device_id_offset = " + (ap2Ntp ? 1 : 2) + ";\n"
                    + "};\n"
                    + "stdout = {\n"
                    + "  output_rate = 48000;\n"
                    + "  output_format = \"S16_LE\";\n"
                    + "};\n"
                    + "metadata = {\n"
                    + "  enabled = \"yes\";\n"
                    + "  include_cover_art = \"yes\";\n"
                    + "  pipe_name = \"" + metaPipe.getAbsolutePath() + "\";\n"
                    + "  cover_art_cache_directory = \"" + artDir.getAbsolutePath() + "\";\n"
                    + "};\n";
            try (FileOutputStream fos = new FileOutputStream(confFile)) {
                fos.write(conf.getBytes(StandardCharsets.UTF_8));
            }

            if (!ap2Ntp) {
                // Legacy AirPlay 2 PTP mode (explicit persist.tbox.airplay.ntp=0 override):
                // requires root for nqptp (UDP 319/320) and shared memory setup.
                String prepCmd = "setprop ctl.start mdnsd; "
                        + "iw dev wlan0 set power_save off 2>/dev/null || true; "
                        + "for pkg in com.autonavi.amapauto com.aispeech.lyra.daemon; do "
                        + "  appops set \"$pkg\" COARSE_LOCATION allow 2>/dev/null || true; "
                        + "  appops set \"$pkg\" CHANGE_WIFI_STATE ignore 2>/dev/null || true; "
                        + "done; "
                        + "chmod 755 " + q(runDir.getAbsolutePath()) + "; "
                        + "chmod 777 " + q(shmDir.getAbsolutePath()) + " " + q(artDir.getAbsolutePath()) + "; "
                        + "killall libshairport_sync.so libnqptp.so 2>/dev/null || true; "
                        + "rm -f " + q(shmDir.getAbsolutePath()) + "/*";
                int rc = runSuSync(prepCmd);
                if (rc != 0) {
                    rootMissing = true;
                    statusMessage = "未获取 Root 权限（PTP 模式需要 Root；默认 NTP 模式免 Root）";
                    Log.w(TAG, "Root prep failed rc=" + rc);
                    updateNotification("等待 Magisk Root 授权");
                    notifyUi();
                    return;
                }
                usedRootForEngine = true;

                if (stopping || engineGen != myGen) return;

                // Launch nqptp as a dedicated managed root process (UDP 319/320/9000)
                String nqptpCmd = "TBOX_SHM_DIR=" + q(shmDir.getAbsolutePath())
                        + " exec " + q(nqptpBin.getAbsolutePath()) + " -v";
                Process np = new ProcessBuilder("su", "-c", nqptpCmd).redirectErrorStream(true).start();
                nqptpProc = np;
                nqptpLogThread = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(np.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            Log.i(TAG, "[nqptp] " + line);
                        }
                    } catch (Throwable ignored) {}
                }, "ap2-nqptp-log");
                nqptpLogThread.setDaemon(true);
                nqptpLogThread.start();

                try { Thread.sleep(450L); } catch (InterruptedException ignored) {}
                if (stopping || engineGen != myGen) return;
            } else {
                // Default AirPlay 2 NTP mode: completely root-free.
                // Java NsdManager (startMdnsKeepAlive) starts & keeps /dev/socket/mdnsd (gid inet) alive,
                // and shairport-sync binds only unprivileged ports (TCP 7000 + ephemeral UDP/TCP).
                usedRootForEngine = false;
                Log.i(TAG, "Starting AirPlay 2 in root-free NTP timing mode (ip=" + launchedWifiIpv4 + ")");
                // Wait briefly for Android NsdService to bring up /dev/socket/mdnsd on cold boot
                File mdnsSock = new File("/dev/socket/mdnsd");
                for (int i = 0; i < 25 && !mdnsSock.exists() && !stopping && engineGen == myGen; i++) {
                    try { Thread.sleep(100L); } catch (InterruptedException ignored) { break; }
                }
                if (stopping || engineGen != myGen) return;
                // Remove any stale root-owned FIFO from earlier upgrades so shairport-sync recreates it as app UID
                if (metaPipe.exists()) {
                    metaPipe.delete();
                }
            }

            statusMessage = "正在启动 AirPlay 2 服务...";
            notifyUi();

            Process p;
            if (ap2Ntp) {
                ProcessBuilder pb = new ProcessBuilder(
                        spsBin.getAbsolutePath(), "-c", confFile.getAbsolutePath(), vFlag);
                pb.environment().put("TBOX_STDIN_REMOTE", "1");
                pb.environment().put("TBOX_AP2_NTP", "1");
                p = pb.start();
            } else {
                String spsCmd = "TBOX_SHM_DIR=" + q(shmDir.getAbsolutePath())
                        + " TBOX_STDIN_REMOTE=1"
                        + " exec " + q(spsBin.getAbsolutePath())
                        + " -c " + q(confFile.getAbsolutePath())
                        + " " + vFlag;
                p = new ProcessBuilder("su", "-c", spsCmd).start();
            }
            spsProc = p;
            spsStdin = p.getOutputStream();

            // Start PCM AudioTrack engine reading shairport-sync stdout
            audioEngine.start(p.getInputStream(), this);

            // Log shairport-sync stderr to logcat
            stderrThread = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        Log.i(TAG, "[sps] " + line);
                    }
                } catch (Throwable ignored) {}
            }, "ap2-sps-err");
            stderrThread.setDaemon(true);
            stderrThread.start();

            // Start XML metadata pipe reader
            metaReader = new MetadataPipeReader(metaPipe, this);
            metaReader.start();

            statusMessage = "等待连接 · " + speakerName + " (AirPlay 2)";
            updateNotification(statusMessage);
            notifyUi();

            // Watchdog: restart engine cleanly if shairport-sync exits unexpectedly.
            // Guard with engineGen + process identity so intentional restarts (Wi-Fi IP change / ACTION_RESTART)
            // never cause a stale watchdog to SIGTERM-loop the newly launched generation.
            watchdogThread = new Thread(() -> {
                try {
                    int exitCode = p.waitFor();
                    boolean expected = stopping || !sRunning || engineGen != myGen || spsProc != p;
                    Log.w(TAG, "shairport-sync exited with code=" + exitCode
                            + " expected=" + expected + " gen=" + myGen + "/" + engineGen);
                    if (!expected) {
                        handler.postDelayed(() -> {
                            if (!stopping && sRunning && engineGen == myGen) {
                                ctrlExec.execute(() -> {
                                    if (!stopping && sRunning && engineGen == myGen) {
                                        stopEngineOnly();
                                        launchEngine();
                                    }
                                });
                            }
                        }, 2000L);
                    }
                } catch (InterruptedException ignored) {}
            }, "ap2-watchdog-" + myGen);
            watchdogThread.setDaemon(true);
            watchdogThread.start();

        } catch (Throwable t) {
            Log.e(TAG, "launchEngine failed", t);
            statusMessage = "启动失败：" + t.getMessage();
            notifyUi();
        } finally {
            engineLaunching = false;
        }
    }

    private void stopEngineOnly() {
        // Bump generation before killing processes so old watchdog exits quietly
        engineGen++;
        Thread wt = watchdogThread;
        watchdogThread = null;
        if (wt != null) {
            wt.interrupt();
        }
        audioEngine.stop();
        if (metaReader != null) {
            metaReader.stop();
            metaReader = null;
        }
        spsStdin = null;
        Process p = spsProc;
        spsProc = null;
        if (p != null) {
            try {
                p.destroy();
                if (!p.waitFor(500L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly();
                }
            } catch (Throwable ignored) {}
        }
        Process np = nqptpProc;
        nqptpProc = null;
        if (np != null) {
            try { np.destroy(); } catch (Throwable ignored) {}
        }
        if (usedRootForEngine) {
            runSuSync("killall libshairport_sync.so libnqptp.so 2>/dev/null || true");
            usedRootForEngine = false;
        }
        clientConnected = false;
        clientName = "";
        isPlaying = false;
    }

    private void sendStdinCommand(final String cmd) {
        ctrlExec.execute(() -> {
            OutputStream os = spsStdin;
            if (os == null) return;
            try {
                os.write((cmd + "\n").getBytes(StandardCharsets.US_ASCII));
                os.flush();
                Log.i(TAG, "Sent AirPlay 2 remote command: " + cmd);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to send remote command '" + cmd + "': " + t.getMessage());
            }
        });
    }

    private void handleRemoteCommand(String cmd) {
        if ("pause".equals(cmd) || "stop".equals(cmd)) {
            userPauseHoldUntilMs = SystemClock.elapsedRealtime() + 1500L;
            isPlaying = false;
            abandonAirPlayAudioFocus();
            // Smooth 12 ms fade-out + discard trailing PCM for 1.2 s so tail packets never reopen AudioTrack
            audioEngine.softFlush(1200L);
            publishPlaybackState(false);
            updateNotification("已暂停 · " + speakerName);
            notifyUi();
            sendStdinCommand("pause");
        } else if ("play".equals(cmd)) {
            userPauseHoldUntilMs = 0L;
            audioEngine.clearMute();
            isPlaying = true;
            requestAirPlayAudioFocus();
            publishPlaybackState(true);
            notifyUi();
            sendStdinCommand("play");
        } else if ("playpause".equals(cmd)) {
            handleRemoteCommand(isPlaying ? "pause" : "play");
        } else if ("next".equals(cmd) || "nextitem".equals(cmd)) {
            userPauseHoldUntilMs = 0L;
            audioEngine.clearMute();
            sendStdinCommand("next");
        } else if ("prev".equals(cmd) || "previtem".equals(cmd)) {
            userPauseHoldUntilMs = 0L;
            audioEngine.clearMute();
            sendStdinCommand("prev");
        }
    }

    // ===== MetadataPipeReader.Listener =====

    @Override
    public void onClientActiveChanged(boolean active, String name) {
        clientConnected = active;
        if (name != null && !name.isEmpty()) clientName = name;
        if (!active) {
            isPlaying = false;
            audioEngine.softFlush(0L);
            abandonAirPlayAudioFocus();
            statusMessage = "等待连接 · " + speakerName + " (AirPlay 2)";
        } else {
            statusMessage = (clientName.isEmpty() ? "已连接" : ("已连接 · " + clientName)) + " (AirPlay 2)";
        }
        handler.post(() -> {
            if (mediaSession != null) {
                if (active) {
                    mediaSession.setActive(true);
                    publishMetadata();
                } else {
                    publishPlaybackState(false);
                    if (metaTitle.isEmpty()) mediaSession.setActive(false);
                }
            }
            updateNotification(statusMessage);
            notifyUi();
        });
    }

    @Override
    public void onPlaybackChanged(boolean playing) {
        if (playing && SystemClock.elapsedRealtime() < userPauseHoldUntilMs) {
            return;
        }
        if (playing) {
            audioEngine.clearMute();
        } else {
            // Smooth fade-out so pause / stop / track-switch has no pop and <50 ms latency
            audioEngine.softFlush(0L);
        }
        if (isPlaying != playing) {
            Log.i(TAG, "Playback state -> " + (playing ? "PLAYING" : "PAUSED") + " title=" + metaTitle);
            long now = SystemClock.elapsedRealtime();
            if (!playing && metaPosAnchorMs > 0L) {
                // Freeze estimated position at pause moment so Music Card shows accurate paused time
                long advanced = metaPosMs + Math.max(0L, now - metaPosAnchorMs);
                metaPosMs = (metaDurMs > 0L) ? Math.min(advanced, metaDurMs) : advanced;
            }
            metaPosAnchorMs = now;
        }
        isPlaying = playing;
        if (playing) clientConnected = true;
        handler.post(() -> {
            if (playing) {
                requestAirPlayAudioFocus();
            } else {
                abandonAirPlayAudioFocus();
            }
            if (mediaSession != null) {
                mediaSession.setActive(playing || clientConnected || !metaTitle.isEmpty());
                publishMetadata();
                publishPlaybackState(playing);
            }
            String sub = playing
                    ? ("正在播放 · " + (metaTitle.isEmpty() ? speakerName : metaTitle))
                    : (clientConnected ? ("已暂停 · " + speakerName) : ("等待连接 · " + speakerName));
            statusMessage = sub;
            updateNotification(sub);
            notifyUi();
        });
    }

    @Override
    public void onFlush() {
        audioEngine.softFlush(0L);
    }

    @Override
    public void onVolumeChanged(float airPlayVolume) {
        // Persist non-mute AirPlay volume (-30.0 .. 0.0) for "follow phone" mode
        if (!Float.isNaN(airPlayVolume) && airPlayVolume >= -30.0f && airPlayVolume <= 0.0f) {
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putFloat(KEY_SAVED_VOLUME, airPlayVolume).apply();
        }
    }

    @Override
    public void onMetadataUpdated(String title, String artist, String album) {
        metaTitle = title != null ? title : "";
        metaArtist = artist != null ? artist : "";
        metaAlbum = album != null ? album : "";
        handler.post(() -> {
            if (mediaSession != null) {
                mediaSession.setActive(true);
                publishMetadata();
            }
            if (isPlaying && !metaTitle.isEmpty()) {
                statusMessage = "正在播放 · " + metaTitle;
                updateNotification(statusMessage);
            }
            notifyUi();
        });
    }

    @Override
    public void onArtworkUpdated(Bitmap artwork) {
        metaArt = artwork;
        handler.post(() -> {
            if (mediaSession != null) publishMetadata();
            notifyUi();
        });
    }

    @Override
    public void onProgressUpdated(long positionMs, long durationMs) {
        metaPosMs = Math.max(0L, positionMs);
        metaDurMs = Math.max(0L, durationMs);
        metaPosAnchorMs = SystemClock.elapsedRealtime();
        handler.post(() -> {
            if (mediaSession != null) {
                publishMetadata();
                publishPlaybackState(isPlaying);
            }
        });
    }

    // ===== PcmAudioEngine.AudioActivityListener =====

    @Override
    public void onAudioActiveChanged(boolean active) {
        if (active && !isPlaying && SystemClock.elapsedRealtime() >= userPauseHoldUntilMs) {
            onPlaybackChanged(true);
        } else if (!active && isPlaying) {
            onPlaybackChanged(false);
        }
    }

    // ===== MediaSession & AudioFocus =====

    private void setupMediaSession() {
        mediaSession = new MediaSession(this, "TboxAirPlay2");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { handleRemoteCommand("play"); }
            @Override public void onPause() { handleRemoteCommand("pause"); }
            @Override public void onSkipToNext() { handleRemoteCommand("next"); }
            @Override public void onSkipToPrevious() { handleRemoteCommand("prev"); }
            @Override public void onStop() { handleRemoteCommand("pause"); }
        });
        publishPlaybackState(false);
    }

    private void publishMetadata() {
        if (mediaSession == null) return;
        MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, metaTitle.isEmpty() ? speakerName : metaTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST,
                        !metaArtist.isEmpty() ? metaArtist : (!metaAlbum.isEmpty() ? metaAlbum : "AirPlay 2"))
                .putString(MediaMetadata.METADATA_KEY_ALBUM, metaAlbum)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, metaDurMs);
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
        long anchor = metaPosAnchorMs > 0L ? metaPosAnchorMs : SystemClock.elapsedRealtime();
        PlaybackState state = new PlaybackState.Builder()
                .setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        metaPosMs,
                        playing ? 1.0f : 0.0f,
                        anchor)
                .build();
        mediaSession.setPlaybackState(state);
    }

    private final AudioManager.OnAudioFocusChangeListener audioFocusListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            hasAudioFocus = false;
            if (isPlaying) {
                Log.i(TAG, "AudioFocus lost to another box app -> pausing AirPlay 2");
                handleRemoteCommand("pause");
            }
        }
    };

    private final Runnable wifiChangedRestartTask = () -> {
        if (stopping || !sRunning) return;
        ctrlExec.execute(() -> {
            if (stopping || !sRunning) return;
            String curIp = lastWifiIpv4;
            if (!curIp.isEmpty() && curIp.equals(launchedWifiIpv4) && spsProc != null) {
                return;
            }
            Log.i(TAG, "Restarting AirPlay 2 engine after Wi-Fi IP change (" + curIp + ")");
            handler.post(() -> {
                if (!stopping && sRunning) {
                    stopMdnsKeepAlive();
                    startMdnsKeepAlive();
                }
            });
            stopEngineOnly();
            launchEngine();
        });
    };

    private void seedWifiIpv4() {
        try {
            ConnectivityManager cm = connectivityManager != null
                    ? connectivityManager
                    : (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            // Scan all networks so Wi-Fi IPv4 is found even when 4G cellular is the active default route
            for (Network net : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    String ip = extractIpv4(cm.getLinkProperties(net));
                    if (!ip.isEmpty()) {
                        lastWifiIpv4 = ip;
                        return;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private void registerWifiNetworkCallback() {
        try {
            connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null) return;
            // Seed current Wi-Fi IP so starting the service on an already-connected network doesn't double-launch
            seedWifiIpv4();
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            wifiNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                    String ip = extractIpv4(lp);
                    if (ip.isEmpty()) return;
                    String prev = lastWifiIpv4;
                    if (!ip.equals(prev)) {
                        lastWifiIpv4 = ip;
                        Log.i(TAG, "Wi-Fi IPv4 changed: " + (prev.isEmpty() ? "<none>" : prev) + " -> " + ip);
                        // Wait 2.5 s so iPhone Personal Hotspot IPv6 RA/RDNSS settles before re-announcing mDNS
                        handler.removeCallbacks(wifiChangedRestartTask);
                        handler.postDelayed(wifiChangedRestartTask, 2500L);
                    }
                }
            };
            connectivityManager.registerNetworkCallback(req, wifiNetworkCallback);
        } catch (Throwable t) {
            Log.w(TAG, "registerWifiNetworkCallback failed: " + t.getMessage());
        }
    }

    private void unregisterWifiNetworkCallback() {
        handler.removeCallbacks(wifiChangedRestartTask);
        if (connectivityManager != null && wifiNetworkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(wifiNetworkCallback); } catch (Throwable ignored) {}
            wifiNetworkCallback = null;
        }
    }

    private static String extractIpv4(LinkProperties lp) {
        if (lp == null) return "";
        for (LinkAddress la : lp.getLinkAddresses()) {
            InetAddress addr = la != null ? la.getAddress() : null;
            if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                return addr.getHostAddress();
            }
        }
        return "";
    }

    private void registerAudioRouteCallback() {
        if (audioManager == null) return;
        audioDeviceCallback = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                if (hasSubmixDevice(addedDevices)) {
                    Log.i(TAG, "r_submix output device added -> reopening AudioTrack");
                    audioEngine.reopenTrack();
                }
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                if (hasSubmixDevice(removedDevices)) {
                    Log.i(TAG, "r_submix output device removed -> reopening AudioTrack");
                    audioEngine.reopenTrack();
                }
            }
        };
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, handler);
    }

    private void unregisterAudioRouteCallback() {
        if (audioManager != null && audioDeviceCallback != null) {
            try { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback); } catch (Throwable ignored) {}
            audioDeviceCallback = null;
        }
    }

    private static boolean hasSubmixDevice(AudioDeviceInfo[] devices) {
        if (devices == null) return false;
        for (AudioDeviceInfo d : devices) {
            // Re-route on any output sink device change (includes TYPE_REMOTE_SUBMIX=25, USB, BT)
            if (d != null && d.isSink()) {
                return true;
            }
        }
        return false;
    }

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
            Log.i(TAG, "AudioFocus requested -> granted=" + hasAudioFocus);
        } catch (Throwable t) {
            Log.w(TAG, "requestAirPlayAudioFocus failed: " + t.getMessage());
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

    // ===== Android mdnsd keepalive & Wi-Fi locks =====

    private void startMdnsKeepAlive() {
        try {
            nsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName("TboxAP2KeepAlive");
            info.setServiceType("_tboxap2._tcp.");
            info.setPort(7000);
            mdnsKeepAliveListener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo si) { mdnsKeepAliveRegistered = true; }
                @Override public void onRegistrationFailed(NsdServiceInfo si, int err) { mdnsKeepAliveRegistered = false; }
                @Override public void onServiceUnregistered(NsdServiceInfo si) { mdnsKeepAliveRegistered = false; }
                @Override public void onUnregistrationFailed(NsdServiceInfo si, int err) {}
            };
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, mdnsKeepAliveListener);
        } catch (Throwable t) {
            Log.w(TAG, "mdns keepalive register failed: " + t.getMessage());
        }
    }

    private void stopMdnsKeepAlive() {
        if (nsdManager != null && mdnsKeepAliveListener != null) {
            try {
                if (mdnsKeepAliveRegistered) nsdManager.unregisterService(mdnsKeepAliveListener);
            } catch (Throwable ignored) {}
            mdnsKeepAliveListener = null;
            mdnsKeepAliveRegistered = false;
        }
    }

    private void acquireWifiLocks() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TboxAirPlay2Wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
                multicastLock = wm.createMulticastLock("TboxAirPlay2Mdns");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private void releaseWifiLocks() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
        try { if (multicastLock != null && multicastLock.isHeld()) multicastLock.release(); } catch (Throwable ignored) {}
    }

    private void startForegroundNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "AirPlay 2 音响", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = nb.setContentTitle("AirPlay 2 音响 (" + speakerName + ")")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentIntent(pi)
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

    private void notifyUi() {
        UiStateListener l = sUiListener;
        if (l == null) return;
        UiSnapshot snap = new UiSnapshot(
                sRunning, rootMissing, clientConnected, isPlaying, speakerName,
                clientName, metaTitle, metaArtist, metaAlbum, metaArt, statusMessage);
        handler.post(() -> {
            UiStateListener cur = sUiListener;
            if (cur != null) cur.onStateChanged(snap);
        });
    }

    private static int runSuSync(String cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                while (br.readLine() != null) {}
            }
            return p.waitFor();
        } catch (Throwable t) {
            Log.w(TAG, "su cmd failed: " + t.getMessage());
            return -1;
        } finally {
            if (p != null) try { p.destroy(); } catch (Throwable ignored) {}
        }
    }

    private static boolean shouldUseAp2Ntp(String wifiIp) {
        String mode = getSysProp("persist.tbox.airplay.ntp", "1");
        if ("0".equals(mode) || "false".equalsIgnoreCase(mode)) return false;
        if ("auto".equalsIgnoreCase(mode)) {
            return wifiIp != null && wifiIp.startsWith("172.20.10.");
        }
        // Default ("1"): run AirPlay 2 in NTP timing mode everywhere (supports both Buffered
        // type 103 and Realtime type 96 without nqptp/PTP, working on LAN and iPhone Personal Hotspot).
        return true;
    }

    private static String getVerboseFlag() {
        String v = getSysProp("persist.tbox.airplay.verbose", "-v");
        if ("-v".equals(v) || "-vv".equals(v) || "-vvv".equals(v)) return v;
        return "-v";
    }

    private static String getSysProp(String key, String defVal) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) sp.getMethod("get", String.class, String.class).invoke(null, key, defVal);
            return (v != null && !v.isEmpty()) ? v : defVal;
        } catch (Throwable ignored) {
            return defVal;
        }
    }

    private static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
