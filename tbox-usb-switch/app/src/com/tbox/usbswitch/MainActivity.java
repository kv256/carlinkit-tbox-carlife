package com.tbox.usbswitch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.tbox.usbswitch.airplay.AirPlayService;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int MODE_CARPLAY = 0;
    private static final int MODE_CARLIFE = 1;
    private static final int MODE_USB_ADB = 2;

    private static final String PROP_AUDIO_MEDIA = "persist.tbox.carlife.audio.media";
    private static final String PROP_AUDIO_NAVI = "persist.tbox.carlife.audio.navi";
    private static final String PROP_AUDIO_CALL = "persist.tbox.carlife.audio.call";
    private static final String PROP_AEC = "persist.tbox.carlife.aec";
    private static final String[] AEC_VALUES = {"off", "1", "2", "3"};
    private static final String[] AEC_LABELS = {"关", "弱", "中", "强"};
    // Phone <-> box Bluetooth (sdsdk816 "AutoKit-TBox"): calls + music, or music only so the
    // phone's calls stay on the head unit's own Bluetooth. Applied by carlife-daemon.sh.
    private static final String PROP_BT_PHONE = "persist.tbox.carlife.bt.phone";
    // One "电话" choice drives both properties; only two combinations work:
    //   HU   = bt.phone media + audio.call bt  (phone calls on the head unit's own Bluetooth)
    //   BOX  = bt.phone all   + audio.call usb (calls via the box, CarLife USB audio + AEC)
    // (all + bt: the call reaches the box but its audio goes nowhere; media + usb: no effect.)
    private static final String PHONE_HU = "hu";
    private static final String PHONE_BOX = "box";
    private static final String[] PHONE_VALUES = {PHONE_HU, PHONE_BOX};
    private static final String[] PHONE_LABELS = {"车机蓝牙", "盒子 USB"};
    private static final String PROP_AIRPLAY = "persist.tbox.carlife.airplay";
    private static final String[] AIRPLAY_VALUES = {"0", "1"};
    private static final String[] AIRPLAY_LABELS = {"关", "开"};

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView modeBadge;
    private TextView statusDetails;
    private TextView rootStatusView;
    private TextView wifiBtnTitle;
    private TextView wifiBtnSub;
    private LinearLayout wifiCard;

    private final TextView[] phoneBtns = new TextView[2];
    private final TextView[] aecBtns = new TextView[4];
    private final TextView[] airplayBtns = new TextView[2];
    private LinearLayout aecRow;
    private TextView aecHintView;
    private TextView advRouteBtn;

    private volatile int currentMode = MODE_CARPLAY;
    private volatile boolean currentWifiAdbOn = false;
    private volatile boolean hasRoot = false;
    private volatile boolean carlifeInstalled = false;
    private volatile String currentWifiIp = "";
    private volatile boolean mediaIsUsb = true;
    private volatile boolean naviIsUsb = true;
    private volatile boolean callIsUsb = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable roundRect(int fillColor, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) {
            d.setStroke(dp(strokeDp), strokeColor);
        }
        return d;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(Color.parseColor("#0F172A"));
        root.setPadding(dp(16), dp(12), dp(16), dp(12));

        // ===== LEFT PANEL: Live Status Card =====
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setBackground(roundRect(Color.parseColor("#1E293B"), 16, Color.parseColor("#334155"), 1));
        left.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.33f);
        leftLp.setMargins(0, 0, dp(12), 0);
        left.setLayoutParams(leftLp);

        TextView title = new TextView(this);
        title.setText("USB 模式切换");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        left.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Carlinkit Tbox 三模式与音频路由 · v" + appVersion());
        sub.setTextColor(Color.parseColor("#94A3B8"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setPadding(0, dp(2), 0, dp(10));
        left.addView(sub);

        modeBadge = new TextView(this);
        modeBadge.setText("读取状态中...");
        modeBadge.setTextColor(Color.WHITE);
        modeBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        modeBadge.setTypeface(Typeface.DEFAULT_BOLD);
        modeBadge.setGravity(Gravity.CENTER);
        modeBadge.setPadding(dp(10), dp(8), dp(10), dp(8));
        modeBadge.setBackground(roundRect(Color.parseColor("#334155"), 10, 0, 0));
        left.addView(modeBadge);

        statusDetails = new TextView(this);
        statusDetails.setText("正在读取系统属性...");
        statusDetails.setTextColor(Color.parseColor("#E2E8F0"));
        statusDetails.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        statusDetails.setLineSpacing(dp(3), 1.0f);
        statusDetails.setPadding(0, dp(10), 0, dp(6));
        left.addView(statusDetails);

        rootStatusView = new TextView(this);
        rootStatusView.setText("Root 权限：检测中...");
        rootStatusView.setTextColor(Color.parseColor("#FBBF24"));
        rootStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        rootStatusView.setLineSpacing(dp(2), 1.0f);
        rootStatusView.setPadding(0, dp(2), 0, dp(8));
        left.addView(rootStatusView);

        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1.0f));
        left.addView(spacer);

        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        left.addView(bottomRow);

        TextView refreshBtn = makeSmallButton("刷新状态", Color.parseColor("#334155"));
        refreshBtn.setOnClickListener(v -> refreshStatus());
        LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        b1Lp.setMargins(0, 0, dp(6), 0);
        refreshBtn.setLayoutParams(b1Lp);
        bottomRow.addView(refreshBtn);

        TextView magiskBtn = makeSmallButton("打开 Magisk", Color.parseColor("#0F766E"));
        magiskBtn.setOnClickListener(v -> openMagiskApp());
        LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        b2Lp.setMargins(dp(6), 0, 0, 0);
        magiskBtn.setLayoutParams(b2Lp);
        bottomRow.addView(magiskBtn);

        root.addView(left);

        // ===== RIGHT PANEL: 3 Rows =====
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.67f));

        // Row 1: 3 USB Mode Cards
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams row1Lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 0.72f);
        row1Lp.setMargins(0, 0, 0, dp(8));
        row1.setLayoutParams(row1Lp);

        LinearLayout carplayCard = makeActionCard(
                "CarPlay 模式",
                "原厂协议 · 切换并重启",
                Color.parseColor("#1D4ED8"),
                Color.parseColor("#3B82F6")
        );
        carplayCard.setOnClickListener(v -> confirmAndSwitchMode(MODE_CARPLAY));
        LinearLayout.LayoutParams c1Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        c1Lp.setMargins(0, 0, dp(8), 0);
        carplayCard.setLayoutParams(c1Lp);
        row1.addView(carplayCard);

        LinearLayout carlifeCard = makeActionCard(
                "CarLife 模式",
                "百度 USB 投屏 · 切换并重启",
                Color.parseColor("#6D28D9"),
                Color.parseColor("#8B5CF6")
        );
        carlifeCard.setOnClickListener(v -> confirmAndSwitchMode(MODE_CARLIFE));
        LinearLayout.LayoutParams c2Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        c2Lp.setMargins(0, 0, dp(8), 0);
        carlifeCard.setLayoutParams(c2Lp);
        row1.addView(carlifeCard);

        LinearLayout adbCard = makeActionCard(
                "USB ADB 模式",
                "电脑有线调试 · 切换并重启",
                Color.parseColor("#15803D"),
                Color.parseColor("#22C55E")
        );
        adbCard.setOnClickListener(v -> confirmAndSwitchMode(MODE_USB_ADB));
        LinearLayout.LayoutParams c3Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        adbCard.setLayoutParams(c3Lp);
        row1.addView(adbCard);

        right.addView(row1);

        // Row 2: CarLife Audio Settings (clean full-width single-column rows, zero clipping)
        LinearLayout audioPanel = new LinearLayout(this);
        audioPanel.setOrientation(LinearLayout.VERTICAL);
        audioPanel.setPadding(dp(12), dp(10), dp(12), dp(6));
        audioPanel.setBackground(roundRect(Color.parseColor("#1E293B"), 14, Color.parseColor("#7C3AED"), 1));
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.85f);
        row2Lp.setMargins(0, 0, 0, dp(8));
        audioPanel.setLayoutParams(row2Lp);

        LinearLayout audioHeader = new LinearLayout(this);
        audioHeader.setOrientation(LinearLayout.HORIZONTAL);
        audioHeader.setGravity(Gravity.CENTER_VERTICAL);
        audioHeader.setPadding(dp(2), 0, dp(2), dp(8));

        TextView audioTitle = new TextView(this);
        audioTitle.setText("CarLife 音频设置");
        audioTitle.setTextColor(Color.parseColor("#DDD6FE"));
        audioTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        audioTitle.setTypeface(Typeface.DEFAULT_BOLD);
        audioHeader.addView(audioTitle);

        TextView audioSub = new TextView(this);
        audioSub.setText("  免重启实时生效");
        audioSub.setTextColor(Color.parseColor("#94A3B8"));
        audioSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        audioSub.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        audioHeader.addView(audioSub);

        advRouteBtn = new TextView(this);
        advRouteBtn.setText("高级通道 ▸");
        advRouteBtn.setTextColor(Color.parseColor("#CBD5E1"));
        advRouteBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        advRouteBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        advRouteBtn.setBackground(roundRect(Color.parseColor("#0F172A"), 8, Color.parseColor("#475569"), 1));
        advRouteBtn.setOnClickListener(v -> showAdvancedAudioDialog());
        audioHeader.addView(advRouteBtn);

        audioPanel.addView(audioHeader);

        View.OnClickListener[] airplayClicks = {
                v -> setAirPlayEnabled(false),
                v -> setAirPlayEnabled(true)
        };
        audioPanel.addView(makeSettingRow(
                "Wi-Fi 音响（AirPlay）",
                "iPhone 经 Wi-Fi 隔空播放至 " + AirPlayService.SPEAKER_NAME + "，无损免蓝牙",
                AIRPLAY_LABELS, airplayClicks, airplayBtns, null));

        View.OnClickListener[] phoneClicks = {
                v -> setPhoneRoute(PHONE_HU),
                v -> setPhoneRoute(PHONE_BOX)
        };
        audioPanel.addView(makeSettingRow(
                "通话通道",
                "推荐车机蓝牙（原车接打电话，盒子专注音频）",
                PHONE_LABELS, phoneClicks, phoneBtns, null));

        TextView[] aecHintOut = new TextView[1];
        aecRow = makeChoiceRow("通话回声消除", "仅经盒子 USB 通话时生效（下一通生效）", PROP_AEC,
                AEC_VALUES, AEC_LABELS, aecBtns, "（下一通电话生效）", aecHintOut);
        aecHintView = aecHintOut[0];
        audioPanel.addView(aecRow);

        right.addView(audioPanel);

        // Row 3: Compact maintenance bar (Wi-Fi ADB toggle | Reboot Fastboot)
        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams row3Lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        row3.setLayoutParams(row3Lp);

        wifiCard = new LinearLayout(this);
        wifiCard.setOrientation(LinearLayout.VERTICAL);
        wifiCard.setGravity(Gravity.CENTER_VERTICAL);
        wifiCard.setPadding(dp(12), dp(8), dp(12), dp(8));
        wifiCard.setBackground(roundRect(Color.parseColor("#0F766E"), 12, Color.parseColor("#14B8A6"), 1));
        wifiBtnTitle = new TextView(this);
        wifiBtnTitle.setText("开启 Wi-Fi ADB (:5555)");
        wifiBtnTitle.setTextColor(Color.WHITE);
        wifiBtnTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        wifiBtnTitle.setTypeface(Typeface.DEFAULT_BOLD);
        wifiBtnTitle.setSingleLine(true);
        wifiCard.addView(wifiBtnTitle);
        wifiBtnSub = new TextView(this);
        wifiBtnSub.setText("无线调试开关");
        wifiBtnSub.setTextColor(Color.parseColor("#CCFBF1"));
        wifiBtnSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        wifiBtnSub.setSingleLine(true);
        wifiBtnSub.setPadding(0, dp(2), 0, 0);
        wifiCard.addView(wifiBtnSub);
        wifiCard.setOnClickListener(v -> toggleWifiAdbNow());
        LinearLayout.LayoutParams c4Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        c4Lp.setMargins(0, 0, dp(8), 0);
        wifiCard.setLayoutParams(c4Lp);
        row3.addView(wifiCard);

        LinearLayout fbCard = makeCompactActionCard(
                "重启到 Fastboot",
                "线刷 / 恢复原版 boot（二次确认）",
                Color.parseColor("#7C2D12"),
                Color.parseColor("#EA580C")
        );
        fbCard.setOnClickListener(v -> confirmAndRebootFastboot());
        LinearLayout.LayoutParams c5Lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        fbCard.setLayoutParams(c5Lp);
        row3.addView(fbCard);

        right.addView(row3);
        root.addView(right);

        setContentView(root);
    }

    /** One full-width setting row: title + hint on the left, segmented button group on the right. */
    private LinearLayout makeSettingRow(String title, String hint, String[] labels,
            View.OnClickListener[] clicks, TextView[] outBtns, TextView[] outHint) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(6), dp(10), dp(6));
        row.setBackground(roundRect(Color.parseColor("#0F172A"), 10, Color.parseColor("#334155"), 1));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        rowLp.setMargins(0, 0, 0, dp(6));
        row.setLayoutParams(rowLp);

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f);
        textLp.setMargins(0, 0, dp(10), 0);
        text.setLayoutParams(textLp);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        text.addView(t);
        TextView h = new TextView(this);
        h.setText(hint);
        h.setTextColor(Color.parseColor("#94A3B8"));
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        h.setSingleLine(true);
        h.setEllipsize(android.text.TextUtils.TruncateAt.END);
        h.setPadding(0, dp(2), 0, 0);
        text.addView(h);
        if (outHint != null && outHint.length > 0) outHint[0] = h;
        row.addView(text);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.CENTER_VERTICAL);
        btns.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.95f));
        for (int i = 0; i < labels.length; i++) {
            TextView b = makeToggleBtn(labels[i]);
            b.setSingleLine(true);
            b.setOnClickListener(clicks[i]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i < labels.length - 1) lp.setMargins(0, 0, dp(6), 0);
            b.setLayoutParams(lp);
            btns.addView(b);
            outBtns[i] = b;
        }
        row.addView(btns);
        return row;
    }

    /** A row of mutually exclusive buttons that sets one root property. */
    private LinearLayout makeChoiceRow(final String title, String hint, final String prop,
            final String[] values, final String[] labels, TextView[] outBtns, final String toastSuffix,
            TextView[] outHint) {
        View.OnClickListener[] clicks = new View.OnClickListener[values.length];
        for (int i = 0; i < values.length; i++) {
            final String value = values[i];
            final String label = labels[i];
            clicks[i] = v -> {
                if (!ensureRootOrPrompt()) return;
                runRootCommand("setprop " + prop + " " + value, title + " → " + label + toastSuffix);
            };
        }
        return makeSettingRow(title, hint, labels, clicks, outBtns, outHint);
    }

    private LinearLayout makeCompactActionCard(String titleText, String subText, int bgColor, int strokeColor) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(12), dp(8), dp(12), dp(8));
        card.setBackground(roundRect(bgColor, 12, strokeColor, 1));

        TextView t = new TextView(this);
        t.setText(titleText);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        card.addView(t);

        TextView s = new TextView(this);
        s.setText(subText);
        s.setTextColor(Color.parseColor("#E2E8F0"));
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        s.setSingleLine(true);
        s.setPadding(0, dp(2), 0, 0);
        card.addView(s);

        return card;
    }

    private void showAdvancedAudioDialog() {
        if (!ensureRootOrPrompt()) return;
        final String[] items = {
                "媒体音频输出：" + (mediaIsUsb ? "CarLife USB（当前）" : "蓝牙 QCOM-BTD（当前）") + "  → 点此切换",
                "导航音频输出：" + (naviIsUsb ? "CarLife USB（当前）" : "蓝牙 QCOM-BTD（当前）") + "  → 点此切换"
        };
        new AlertDialog.Builder(this)
                .setTitle("高级音频通道（默认全走 CarLife USB）")
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        boolean nextUsb = !mediaIsUsb;
                        setAudioRoute(PROP_AUDIO_MEDIA, nextUsb ? "usb" : "bt",
                                "媒体音频 → " + (nextUsb ? "CarLife USB" : "蓝牙 (QCOM-BTD)"));
                    } else if (which == 1) {
                        boolean nextUsb = !naviIsUsb;
                        setAudioRoute(PROP_AUDIO_NAVI, nextUsb ? "usb" : "bt",
                                "导航音频 → " + (nextUsb ? "CarLife USB" : "蓝牙 (QCOM-BTD)"));
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private void styleAec(String value) {
        String v = value == null || value.trim().isEmpty() ? "2" : value.trim().toLowerCase(Locale.US);
        if (v.equals("0") || v.equals("false")) v = "off";
        styleChoice(AEC_VALUES, aecBtns, v, "2");
    }

    /** bt.phone decides where calls actually go, so it defines the current choice. */
    private static String phoneRouteOf(String btPhone) {
        return "media".equalsIgnoreCase(btPhone == null ? "" : btPhone.trim()) ? PHONE_HU : PHONE_BOX;
    }

    private void stylePhone(String route) {
        styleChoice(PHONE_VALUES, phoneBtns, route, PHONE_BOX);
        boolean box = PHONE_BOX.equals(route);
        if (aecRow != null) {
            aecRow.setAlpha(box ? 1f : 0.45f);
            for (TextView b : aecBtns) if (b != null) b.setEnabled(box);
        }
        if (aecHintView != null) {
            aecHintView.setText(box
                    ? "仅经盒子 USB 通话时生效（下一通生效）"
                    : "当前走车机蓝牙通话，无需设置回声消除");
        }
    }

    private void setPhoneRoute(String route) {
        if (!ensureRootOrPrompt()) return;
        boolean hu = PHONE_HU.equals(route);
        runRootCommand("setprop " + PROP_BT_PHONE + " " + (hu ? "media" : "all")
                        + "; setprop " + PROP_AUDIO_CALL + " " + (hu ? "bt" : "usb"),
                hu ? "电话 → 车机蓝牙（立即重连手机：盒子只连音乐）"
                   : "电话 → 经盒子 USB（立即重连手机：音乐+电话）");
    }

    private boolean hasStandaloneAirPlay2() {
        try {
            getPackageManager().getPackageInfo("com.tbox.airplay", 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void setAirPlayEnabled(boolean enable) {
        if (!ensureRootOrPrompt()) return;
        boolean standalone = hasStandaloneAirPlay2();
        if (standalone) {
            AirPlayService.stopService(this);
            String svcCmd = enable
                    ? "am start-foreground-service -n com.tbox.airplay/.AirPlay2Service -a com.tbox.airplay.START"
                    : "am start-foreground-service -n com.tbox.airplay/.AirPlay2Service -a com.tbox.airplay.STOP";
            runRootCommand("setprop " + PROP_AIRPLAY + " " + (enable ? "1" : "0") + "; " + svcCmd,
                    enable ? "AirPlay 2 音响已开启" : "AirPlay 2 音响已关闭");
        } else {
            if (enable) {
                AirPlayService.startService(this);
            } else {
                AirPlayService.stopService(this);
            }
            runRootCommand("setprop " + PROP_AIRPLAY + " " + (enable ? "1" : "0"),
                    enable ? ("Wi-Fi 音响已开启：" + AirPlayService.SPEAKER_NAME)
                           : "Wi-Fi 音响已关闭");
        }
    }

    private void styleChoice(String[] values, TextView[] btns, String v, String def) {
        boolean known = false;
        for (String a : values) if (a.equals(v)) known = true;
        if (!known) v = def;
        for (int i = 0; i < values.length; i++) {
            TextView b = btns[i];
            if (b == null) continue;
            if (values[i].equals(v)) {
                b.setBackground(roundRect(Color.parseColor("#7C3AED"), 8, Color.parseColor("#A78BFA"), 1));
                b.setTextColor(Color.WHITE);
            } else {
                b.setBackground(roundRect(Color.parseColor("#1E293B"), 8, Color.parseColor("#334155"), 1));
                b.setTextColor(Color.parseColor("#94A3B8"));
            }
        }
    }

    private TextView makeToggleBtn(String text) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(6), dp(7), dp(6), dp(7));
        b.setBackground(roundRect(Color.parseColor("#334155"), 8, Color.parseColor("#475569"), 1));
        return b;
    }

    private void setAudioRoute(String propKey, String value, String toastMsg) {
        if (!ensureRootOrPrompt()) return;
        runRootCommand("setprop " + propKey + " " + value, toastMsg + "（实时生效）");
    }

    private LinearLayout makeActionCard(String titleText, String subText, int bgColor, int strokeColor) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(10), dp(14), dp(10));
        card.setBackground(roundRect(bgColor, 14, strokeColor, 1));

        TextView t = new TextView(this);
        t.setText(titleText);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(t);

        TextView s = new TextView(this);
        s.setText(subText);
        s.setTextColor(Color.parseColor("#E2E8F0"));
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        s.setPadding(0, dp(5), 0, 0);
        s.setLineSpacing(dp(2), 1.0f);
        card.addView(s);

        return card;
    }

    private TextView makeSmallButton(String text, int bgColor) {
        TextView btn = new TextView(this);
        btn.setText(text);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(10), dp(8), dp(10), dp(8));
        btn.setBackground(roundRect(bgColor, 10, Color.parseColor("#475569"), 1));
        return btn;
    }

    private static class ExecResult {
        final int rc;
        final String out;
        ExecResult(int rc, String out) {
            this.rc = rc;
            this.out = out;
        }
    }

    private ExecResult execCmd(String[] cmd) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }
            int rc = p.waitFor();
            return new ExecResult(rc, sb.toString().trim());
        } catch (Exception e) {
            return new ExecResult(-1, e.getMessage() != null ? e.getMessage() : e.toString());
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Exception ignored) {}
            }
        }
    }

    private String getProp(String key) {
        ExecResult r = execCmd(new String[]{"/system/bin/getprop", key});
        return r.rc == 0 ? r.out.trim() : "";
    }

    private String getWlanIpv4() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    int ip = info.getIpAddress();
                    if (ip != 0) {
                        return String.format(Locale.US, "%d.%d.%d.%d",
                                (ip & 0xff), (ip >> 8 & 0xff), (ip >> 16 & 0xff), (ip >> 24 & 0xff));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                if (name == null || !name.startsWith("wlan")) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        ExecResult r = execCmd(new String[]{"/system/bin/sh", "-c",
                "ip -4 addr show wlan0 2>/dev/null | sed -n 's/.*inet \\([0-9.]*\\)\\/.*/\\1/p' | head -n 1"});
        return r.rc == 0 ? r.out.trim() : "";
    }

    private void refreshStatus() {
        executor.execute(() -> {
            String revDisable = getProp("persist.sdcarplay.reverse.disable");
            String carlifeProp = getProp("persist.tbox.carlife");
            String pMedia = getProp(PROP_AUDIO_MEDIA);
            String pNavi = getProp(PROP_AUDIO_NAVI);
            String pCall = getProp(PROP_AUDIO_CALL);
            String pAec = getProp(PROP_AEC);
            String pBtPhone = getProp(PROP_BT_PHONE);
            String pAirPlay = getProp(PROP_AIRPLAY);
            boolean airPlayWanted = "1".equals(pAirPlay) || "true".equalsIgnoreCase(pAirPlay);
            boolean standaloneAp2 = hasStandaloneAirPlay2();
            if (standaloneAp2 && AirPlayService.isRunning()) {
                mainHandler.post(() -> AirPlayService.stopService(MainActivity.this));
            } else if (!standaloneAp2 && airPlayWanted && !AirPlayService.isRunning()) {
                mainHandler.post(() -> AirPlayService.startService(MainActivity.this));
            }
            String usbState = getProp("sys.usb.state");
            String usbConfig = getProp("sys.usb.config");
            String tcpPort = getProp("service.adb.tcp.port");
            String adbdSvc = getProp("init.svc.adbd");
            String ip = getWlanIpv4();
            ExecResult idRes = execCmd(new String[]{"su", "-c", "id"});
            boolean rootOk = idRes.rc == 0 && idRes.out.contains("uid=0");

            String clPhase = "";
            boolean clAvail = false;
            if (rootOk) {
                ExecResult clRes = execCmd(new String[]{"su", "-c",
                        "[ -x /data/adb/carlife/carlife-daemon.sh ] && echo INSTALLED; sed -n 's/^phase=//p' /cache/carlife/status 2>/dev/null | head -n 1"});
                if (clRes.rc == 0) {
                    for (String line : clRes.out.split("\n")) {
                        String t = line.trim();
                        if ("INSTALLED".equals(t)) {
                            clAvail = true;
                        } else if (!t.isEmpty()) {
                            clPhase = t;
                        }
                    }
                }
            }

            // Repair a combination that cannot work (left over from v1.6's two separate settings):
            // keep where calls really go (bt.phone) and align audio.call with it.
            String phoneRoute = phoneRouteOf(pBtPhone);
            String wantCall = PHONE_HU.equals(phoneRoute) ? "bt" : "usb";
            boolean callFixed = false;
            if (rootOk && !wantCall.equalsIgnoreCase(pCall.isEmpty() ? "usb" : pCall)) {
                ExecResult fix = execCmd(new String[]{"su", "-c", "setprop " + PROP_AUDIO_CALL + " " + wantCall});
                if (fix.rc == 0) {
                    pCall = wantCall;
                    callFixed = true;
                }
            }
            final boolean finalCallFixed = callFixed;

            int mode;
            if ("1".equals(revDisable)) {
                mode = MODE_USB_ADB;
            } else if ("1".equals(carlifeProp)) {
                mode = MODE_CARLIFE;
            } else {
                mode = MODE_CARPLAY;
            }
            boolean wifiOn = "5555".equals(tcpPort) && "running".equals(adbdSvc);
            boolean mUsb = !"bt".equalsIgnoreCase(pMedia);
            boolean nUsb = !"bt".equalsIgnoreCase(pNavi);
            boolean cUsb = !"bt".equalsIgnoreCase(pCall);

            currentMode = mode;
            currentWifiAdbOn = wifiOn;
            hasRoot = rootOk;
            carlifeInstalled = clAvail;
            currentWifiIp = ip;
            mediaIsUsb = mUsb;
            naviIsUsb = nUsb;
            callIsUsb = cUsb;

            final String finalClPhase = clPhase;
            final boolean finalClAvail = clAvail;

            mainHandler.post(() -> {
                if (mode == MODE_USB_ADB) {
                    modeBadge.setText("当前：USB ADB 模式");
                    modeBadge.setBackground(roundRect(Color.parseColor("#15803D"), 10, 0, 0));
                } else if (mode == MODE_CARLIFE) {
                    modeBadge.setText("当前：CarLife 模式 (AOA)");
                    modeBadge.setBackground(roundRect(Color.parseColor("#6D28D9"), 10, 0, 0));
                } else {
                    modeBadge.setText("当前：CarPlay 模式 (原厂)");
                    modeBadge.setBackground(roundRect(Color.parseColor("#1D4ED8"), 10, 0, 0));
                }

                styleAec(pAec);
                stylePhone(phoneRoute);
                styleChoice(AIRPLAY_VALUES, airplayBtns, airPlayWanted ? "1" : "0", "0");
                if (advRouteBtn != null) {
                    advRouteBtn.setText((mUsb && nUsb) ? "高级通道 ▸" : "高级通道 (蓝牙) ▸");
                }

                String ipText = ip.isEmpty() ? "未连接 Wi-Fi" : ip;
                String wifiAdbText = wifiOn
                        ? ("已开启 (" + (ip.isEmpty() ? ":5555" : ip + ":5555") + ")")
                        : ("未开启（adbd=" + (adbdSvc.isEmpty() ? "unknown" : adbdSvc) + "）");
                String usbSummary = !usbState.isEmpty() ? usbState : (usbConfig.isEmpty() ? "-" : usbConfig);

                StringBuilder sb = new StringBuilder();
                sb.append("reverse.disable：").append(revDisable.isEmpty() ? "0" : revDisable)
                  .append("  |  carlife：").append(carlifeProp.isEmpty() ? "0" : carlifeProp).append('\n');
                if (mode == MODE_CARLIFE) {
                    sb.append("CarLife 状态：").append(finalClPhase.isEmpty() ? "未启动" : finalClPhase).append('\n');
                }
                sb.append("音频：媒体 ").append(mUsb ? "USB" : "蓝牙")
                  .append(" · 导航 ").append(nUsb ? "USB" : "蓝牙")
                  .append(" · 电话 ").append(PHONE_HU.equals(phoneRoute) ? "车机蓝牙" : "经盒子 USB")
                  .append(finalCallFixed ? "（已自动修正）" : "").append('\n');
                String airPlayText = AirPlayService.isRunning()
                        ? (AirPlayService.isStreaming()
                            ? ("播放中 (" + AirPlayService.SPEAKER_NAME + ")")
                            : ("运行中 (" + AirPlayService.SPEAKER_NAME + ":" + AirPlayService.getListenPort() + ")"))
                        : (airPlayWanted ? "启动中..." : "已关闭");
                sb.append("Wi-Fi 音响：").append(airPlayText).append('\n');
                sb.append("USB 状态：").append(usbSummary).append('\n');
                sb.append("Wi-Fi IP：").append(ipText).append('\n');
                sb.append("Wi-Fi ADB：").append(wifiAdbText);
                statusDetails.setText(sb.toString());

                if (rootOk) {
                    rootStatusView.setText("Root 已授权 (Magisk)" + (finalClAvail ? " · 模块就绪" : " · 缺少模块"));
                    rootStatusView.setTextColor(Color.parseColor("#4ADE80"));
                } else {
                    rootStatusView.setText("Root 权限：未授权（点下方“打开 Magisk” → 超级用户 → 勾选“USB模式切换”）");
                    rootStatusView.setTextColor(Color.parseColor("#FBBF24"));
                }

                if (wifiOn) {
                    wifiBtnTitle.setText("关闭 Wi-Fi ADB (:5555)");
                    wifiBtnSub.setText(ip.isEmpty() ? "5555 已监听" : "adb connect " + ip + ":5555");
                    wifiCard.setBackground(roundRect(Color.parseColor("#B45309"), 12, Color.parseColor("#F59E0B"), 1));
                } else {
                    wifiBtnTitle.setText("开启 Wi-Fi ADB (:5555)");
                    wifiBtnSub.setText("免重启无线调试");
                    wifiCard.setBackground(roundRect(Color.parseColor("#0F766E"), 12, Color.parseColor("#14B8A6"), 1));
                }
            });
        });
    }

    private boolean ensureRootOrPrompt() {
        if (!hasRoot) {
            new AlertDialog.Builder(this)
                    .setTitle("需要先授予 Root 权限")
                    .setMessage("Magisk v31.1 需要在超级用户列表中提前授权：\n\n1. 点击“打开 Magisk”\n2. 进入底部“超级用户”标签\n3. 点击右上角/列表勾选“USB模式切换”\n4. 返回本应用即可生效")
                    .setPositiveButton("打开 Magisk", (d, w) -> openMagiskApp())
                    .setNegativeButton("取消", null)
                    .show();
            return false;
        }
        return true;
    }

    // MainAiBox (CarPlay middleware) must be hidden before a boot into CarLife and visible before any
    // other boot: system_server starts it early, before tbox_vd_input.sh (the fallback) can act.
    // Same stamp as tbox_vd_input.sh: only a package we hid ourselves is unhidden.
    private static final String HIDE_MAINAIBOX =
            "if pm list packages com.carsyso.main | grep -qx package:com.carsyso.main; then"
            + " mkdir -p /cache/carlife; : > /cache/carlife/.mainaibox_hidden;"
            + " pm hide com.carsyso.main | grep -q 'state: true' || rm -f /cache/carlife/.mainaibox_hidden; fi; ";
    private static final String SHOW_MAINAIBOX =
            "if [ -f /cache/carlife/.mainaibox_hidden ]; then pm unhide com.carsyso.main | grep -q 'state: false'"
            + " && rm -f /cache/carlife/.mainaibox_hidden; fi; ";

    private void confirmAndSwitchMode(int targetMode) {
        if (!ensureRootOrPrompt()) return;
        if (targetMode == MODE_CARLIFE && !carlifeInstalled) {
            new AlertDialog.Builder(this)
                    .setTitle("未检测到 CarLife 运行组件")
                    .setMessage("缺少 /data/adb/carlife/carlife-daemon.sh，请先安装 tbox_carlife Magisk 模块。")
                    .setPositiveButton("确定", null)
                    .show();
            return;
        }

        final String targetName;
        final String desc;
        final String cmd;
        if (targetMode == MODE_CARPLAY) {
            targetName = "CarPlay 模式（原厂协议）";
            desc = "重启后 USB 恢复原厂 CarPlay 互联，且开机自动开启 Wi-Fi ADB (5555)。";
            cmd = SHOW_MAINAIBOX + "setprop persist.sdcarplay.reverse.disable 0; setprop persist.tbox.carlife 0; sync; sleep 1; (svc power reboot || reboot)";
        } else if (targetMode == MODE_CARLIFE) {
            targetName = "CarLife 模式（百度 USB AOA）";
            desc = "重启后 USB 以百度 CarLife AOA 协议连接车机：\n• 1920×720@30fps 原生画面 + 触控\n• 媒体 / 导航音频可选 USB 或蓝牙，电话可选车机蓝牙或经盒子 USB\n• 不关闭车机原生蓝牙，Wi-Fi ADB (5555) 照常开启";
            cmd = HIDE_MAINAIBOX + "setprop persist.sdcarplay.reverse.disable 0; setprop persist.tbox.carlife 1; sync; sleep 1; (svc power reboot || reboot)";
        } else {
            targetName = "USB ADB 模式（电脑调试）";
            desc = "重启后请将盒子接入电脑使用 USB ADB / scrcpy（此模式下暂停车机互联）。";
            cmd = SHOW_MAINAIBOX + "setprop persist.sdcarplay.reverse.disable 1; setprop persist.tbox.carlife 0; sync; sleep 1; (svc power reboot || reboot)";
        }

        new AlertDialog.Builder(this)
                .setTitle("确认切换到 " + targetName + "？")
                .setMessage(desc + "\n\n点击确定后将立即重启盒子。")
                .setPositiveButton("确定切换并重启", (d, w) -> runRootCommand(
                        cmd,
                        "正在切换为" + targetName + "并重启..."
                ))
                .setNegativeButton("取消", null)
                .show();
    }

    private void toggleWifiAdbNow() {
        if (!ensureRootOrPrompt()) return;
        if (currentWifiAdbOn) {
            runRootCommand(
                    "setprop service.adb.tcp.port -1; stop adbd; sleep 1; start adbd",
                    "已关闭 Wi-Fi ADB (:5555)"
            );
        } else {
            String msg = currentWifiIp.isEmpty()
                    ? "已开启 Wi-Fi ADB (:5555)"
                    : "已开启 Wi-Fi ADB：" + currentWifiIp + ":5555";
            runRootCommand(
                    "setprop service.adb.tcp.port 5555; stop adbd; sleep 1; start adbd",
                    msg
            );
        }
    }

    private void confirmAndRebootFastboot() {
        if (!ensureRootOrPrompt()) return;
        new AlertDialog.Builder(this)
                .setTitle("确认重启到 Fastboot？")
                .setMessage("盒子将重启进入 Bootloader (Fastboot) 模式，屏幕无画面，需通过电脑 fastboot 操作或重新拔插供电退出。")
                .setPositiveButton("进入 Fastboot", (d, w) -> runRootCommand(
                        "reboot bootloader",
                        "正在重启进入 Fastboot..."
                ))
                .setNegativeButton("取消", null)
                .show();
    }

    private void runRootCommand(String shellCmd, String successToast) {
        Toast.makeText(this, successToast, Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            ExecResult r = execCmd(new String[]{"su", "-c", shellCmd});
            mainHandler.post(() -> {
                if (r.rc != 0) {
                    new AlertDialog.Builder(this)
                            .setTitle("执行失败 (rc=" + r.rc + ")")
                            .setMessage(r.out.isEmpty() ? "未获得 Root 权限或命令失败" : r.out)
                            .setPositiveButton("确定", null)
                            .show();
                }
                refreshStatus();
            });
        });
    }

    private void openMagiskApp() {
        Intent intent = getPackageManager().getLaunchIntentForPackage("com.topjohnwu.magisk");
        if (intent != null) {
            startActivity(intent);
        } else {
            Toast.makeText(this, "未找到 Magisk App", Toast.LENGTH_SHORT).show();
        }
    }
}
