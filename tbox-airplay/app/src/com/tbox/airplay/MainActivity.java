package com.tbox.airplay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Car-friendly standalone AirPlay 2 receiver control UI.
 * Displays live connection/playback state, album artwork, AirPlay 2 transport controls,
 * service toggle, boot auto-start toggle, and speaker name customization.
 */
public final class MainActivity extends Activity implements AirPlay2Service.UiStateListener {

    private TextView badgeView;
    private TextView statusSubView;
    private ImageView artView;
    private TextView trackTitleView;
    private TextView trackArtistView;
    private TextView playPauseBtn;

    private TextView svcOffBtn, svcOnBtn;
    private TextView bootOffBtn, bootOnBtn;
    private TextView volPhoneBtn, volFixedBtn;
    private TextView nameValueView;
    private LinearLayout rootBanner;
    private boolean recheckRootOnStart = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        if (AirPlay2Service.isAutoStartEnabled(this) && !AirPlay2Service.isRunning()) {
            AirPlay2Service.startService(this);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        // Keep listener attached across onPause() because when embedded inside TboxCarLauncher's
        // VirtualDisplay, the Activity remains visible even while Display 0 holds window focus.
        AirPlay2Service.setUiListener(this);
        if (recheckRootOnStart && AirPlay2Service.isRootMissing()) {
            recheckRootOnStart = false;
            AirPlay2Service.restartService(this);
        }
        refreshStaticControls();
    }

    @Override
    protected void onStop() {
        super.onStop();
        AirPlay2Service.setUiListener(null);
        if (AirPlay2Service.isRootMissing()) {
            recheckRootOnStart = true;
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable roundRect(int fill, int radiusDp, int stroke, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) d.setStroke(dp(strokeDp), stroke);
        return d;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(Color.parseColor("#0F172A"));
        root.setPadding(dp(18), dp(14), dp(18), dp(14));

        // ===== LEFT: Now Playing + Artwork Card =====
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER_HORIZONTAL);
        left.setBackground(roundRect(Color.parseColor("#1E293B"), 16, Color.parseColor("#334155"), 1));
        left.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.44f);
        leftLp.setMargins(0, 0, dp(14), 0);
        left.setLayoutParams(leftLp);

        badgeView = new TextView(this);
        badgeView.setText("AirPlay 2 · 初始化中");
        badgeView.setTextColor(Color.WHITE);
        badgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        badgeView.setTypeface(Typeface.DEFAULT_BOLD);
        badgeView.setGravity(Gravity.CENTER);
        badgeView.setPadding(dp(14), dp(6), dp(14), dp(6));
        badgeView.setBackground(roundRect(Color.parseColor("#6D28D9"), 18, 0, 0));
        left.addView(badgeView);

        artView = new ImageView(this);
        artView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        artView.setBackground(roundRect(Color.parseColor("#0F172A"), 14, Color.parseColor("#475569"), 1));
        artView.setClipToOutline(true);
        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(dp(160), dp(160));
        artLp.setMargins(0, dp(16), 0, dp(12));
        artView.setLayoutParams(artLp);
        left.addView(artView);

        trackTitleView = new TextView(this);
        trackTitleView.setText("等待 iPhone 连接");
        trackTitleView.setTextColor(Color.WHITE);
        trackTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        trackTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        trackTitleView.setSingleLine(true);
        trackTitleView.setEllipsize(TextUtils.TruncateAt.END);
        trackTitleView.setGravity(Gravity.CENTER);
        left.addView(trackTitleView);

        trackArtistView = new TextView(this);
        trackArtistView.setText("iPhone 控制中心选择隔空播放");
        trackArtistView.setTextColor(Color.parseColor("#94A3B8"));
        trackArtistView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        trackArtistView.setSingleLine(true);
        trackArtistView.setEllipsize(TextUtils.TruncateAt.END);
        trackArtistView.setGravity(Gravity.CENTER);
        trackArtistView.setPadding(0, dp(4), 0, dp(14));
        left.addView(trackArtistView);

        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1f));
        left.addView(spacer);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);

        TextView prevBtn = makeCtrlBtn("⏮", Color.parseColor("#334155"), 52);
        prevBtn.setOnClickListener(v -> AirPlay2Service.sendRemote(this, "prev"));
        controls.addView(prevBtn);

        playPauseBtn = makeCtrlBtn("▶", Color.parseColor("#7C3AED"), 64);
        LinearLayout.LayoutParams ppLp = new LinearLayout.LayoutParams(dp(64), dp(52));
        ppLp.setMargins(dp(14), 0, dp(14), 0);
        playPauseBtn.setLayoutParams(ppLp);
        playPauseBtn.setOnClickListener(v -> AirPlay2Service.sendRemote(this, "playpause"));
        controls.addView(playPauseBtn);

        TextView nextBtn = makeCtrlBtn("⏭", Color.parseColor("#334155"), 52);
        nextBtn.setOnClickListener(v -> AirPlay2Service.sendRemote(this, "next"));
        controls.addView(nextBtn);

        left.addView(controls);
        root.addView(left);

        // ===== RIGHT: Settings Panel =====
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackground(roundRect(Color.parseColor("#1E293B"), 16, Color.parseColor("#7C3AED"), 1));
        right.setPadding(dp(18), dp(16), dp(18), dp(16));
        right.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.56f));

        TextView title = new TextView(this);
        title.setText("AirPlay 2 无线音响");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        right.addView(title);

        statusSubView = new TextView(this);
        statusSubView.setText("持久连接 · 48 kHz 高品质音频 · 独立自启服务");
        statusSubView.setTextColor(Color.parseColor("#A78BFA"));
        statusSubView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        statusSubView.setPadding(0, dp(3), 0, dp(12));
        right.addView(statusSubView);

        // Root authorization prompt banner (shown only when Magisk has not granted su yet)
        rootBanner = new LinearLayout(this);
        rootBanner.setOrientation(LinearLayout.HORIZONTAL);
        rootBanner.setGravity(Gravity.CENTER_VERTICAL);
        rootBanner.setPadding(dp(12), dp(10), dp(10), dp(10));
        rootBanner.setBackground(roundRect(Color.parseColor("#451A03"), 12, Color.parseColor("#F59E0B"), 1));
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rbLp.setMargins(0, 0, 0, dp(10));
        rootBanner.setLayoutParams(rbLp);
        rootBanner.setVisibility(View.GONE);

        TextView rootMsg = new TextView(this);
        rootMsg.setText("需要 Root 权限（nqptp 校时需绑定 UDP 319/320）\n请在 Magisk → 超级用户 中开启「AirPlay 音响」");
        rootMsg.setTextColor(Color.parseColor("#FDE68A"));
        rootMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        rootMsg.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        rootBanner.addView(rootMsg);

        TextView openMagiskBtn = new TextView(this);
        openMagiskBtn.setText("打开 Magisk");
        openMagiskBtn.setTextColor(Color.WHITE);
        openMagiskBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        openMagiskBtn.setTypeface(Typeface.DEFAULT_BOLD);
        openMagiskBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        openMagiskBtn.setBackground(roundRect(Color.parseColor("#D97706"), 8, Color.parseColor("#FBBF24"), 1));
        openMagiskBtn.setOnClickListener(v -> openMagisk());
        rootBanner.addView(openMagiskBtn);
        right.addView(rootBanner);

        TextView[] svcBtns = new TextView[2];
        right.addView(makeToggleRow("AirPlay 2 服务", "开启后 iPhone 控制中心可直接投射音频",
                new String[]{"关闭", "开启"},
                new View.OnClickListener[]{
                        v -> {
                            AirPlay2Service.stopService(this);
                            syncAirPlayProp(false);
                            refreshStaticControls();
                        },
                        v -> {
                            if (AirPlay2Service.isRunning()) {
                                AirPlay2Service.restartService(this);
                            } else {
                                AirPlay2Service.startService(this);
                            }
                            syncAirPlayProp(true);
                            refreshStaticControls();
                        }
                }, svcBtns));
        svcOffBtn = svcBtns[0];
        svcOnBtn = svcBtns[1];

        TextView[] bootBtns = new TextView[2];
        right.addView(makeToggleRow("开机自动启动", "盒子开机后后台静默启动，无需手动打开",
                new String[]{"关闭", "开启"},
                new View.OnClickListener[]{
                        v -> setAutoStart(false),
                        v -> setAutoStart(true)
                }, bootBtns));
        bootOffBtn = bootBtns[0];
        bootOnBtn = bootBtns[1];

        TextView[] volBtns = new TextView[2];
        right.addView(makeToggleRow("音量控制", "固定满音量由方向盘/车机旋钮控制，不受蓝牙影响",
                new String[]{"跟随手机", "固定满音量"},
                new View.OnClickListener[]{
                        v -> setFixedVolume(false),
                        v -> setFixedVolume(true)
                }, volBtns));
        volPhoneBtn = volBtns[0];
        volFixedBtn = volBtns[1];

        // Speaker name row
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        nameRow.setPadding(dp(14), dp(10), dp(12), dp(10));
        nameRow.setBackground(roundRect(Color.parseColor("#0F172A"), 12, Color.parseColor("#334155"), 1));
        LinearLayout.LayoutParams nrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nrLp.setMargins(0, 0, 0, dp(8));
        nameRow.setLayoutParams(nrLp);

        LinearLayout nameText = new LinearLayout(this);
        nameText.setOrientation(LinearLayout.VERTICAL);
        nameText.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView nt = new TextView(this);
        nt.setText("音响名称");
        nt.setTextColor(Color.WHITE);
        nt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        nt.setTypeface(Typeface.DEFAULT_BOLD);
        nameText.addView(nt);
        nameValueView = new TextView(this);
        nameValueView.setText(AirPlay2Service.getSpeakerName(this));
        nameValueView.setTextColor(Color.parseColor("#94A3B8"));
        nameValueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        nameValueView.setPadding(0, dp(2), 0, 0);
        nameText.addView(nameValueView);
        nameRow.addView(nameText);

        TextView editBtn = new TextView(this);
        editBtn.setText("修改名称");
        editBtn.setTextColor(Color.WHITE);
        editBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        editBtn.setTypeface(Typeface.DEFAULT_BOLD);
        editBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
        editBtn.setBackground(roundRect(Color.parseColor("#334155"), 8, Color.parseColor("#475569"), 1));
        editBtn.setOnClickListener(v -> showRenameDialog());
        nameRow.addView(editBtn);
        right.addView(nameRow);

        View rSpacer = new View(this);
        rSpacer.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1f));
        right.addView(rSpacer);

        TextView footer = new TextView(this);
        footer.setText("引擎：shairport-sync AirPlay 2 + nqptp · 桌面音乐卡片自动同步");
        footer.setTextColor(Color.parseColor("#64748B"));
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        right.addView(footer);

        root.addView(right);
        setContentView(root);
    }

    private LinearLayout makeToggleRow(String title, String sub, String[] labels,
                                       View.OnClickListener[] clicks, TextView[] outBtns) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(10), dp(10));
        row.setBackground(roundRect(Color.parseColor("#0F172A"), 12, Color.parseColor("#334155"), 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        row.setLayoutParams(lp);

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        text.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(Color.parseColor("#94A3B8"));
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        s.setPadding(0, dp(2), dp(8), 0);
        text.addView(s);
        row.addView(text);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        for (int i = 0; i < 2; i++) {
            TextView b = new TextView(this);
            b.setText(labels[i]);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setSingleLine(true);
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(6), dp(8), dp(6), dp(8));
            b.setOnClickListener(clicks[i]);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i == 0) blp.setMargins(0, 0, dp(6), 0);
            b.setLayoutParams(blp);
            btns.addView(b);
            outBtns[i] = b;
        }
        row.addView(btns);
        return row;
    }

    private TextView makeCtrlBtn(String label, int bg, int widthDp) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        b.setGravity(Gravity.CENTER);
        b.setBackground(roundRect(bg, 14, Color.parseColor("#475569"), 1));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(widthDp), dp(52)));
        return b;
    }

    private void stylePair(TextView offBtn, TextView onBtn, boolean isOn) {
        if (isOn) {
            offBtn.setBackground(roundRect(Color.parseColor("#1E293B"), 8, Color.parseColor("#334155"), 1));
            offBtn.setTextColor(Color.parseColor("#94A3B8"));
            onBtn.setBackground(roundRect(Color.parseColor("#7C3AED"), 8, Color.parseColor("#A78BFA"), 1));
            onBtn.setTextColor(Color.WHITE);
        } else {
            offBtn.setBackground(roundRect(Color.parseColor("#7C3AED"), 8, Color.parseColor("#A78BFA"), 1));
            offBtn.setTextColor(Color.WHITE);
            onBtn.setBackground(roundRect(Color.parseColor("#1E293B"), 8, Color.parseColor("#334155"), 1));
            onBtn.setTextColor(Color.parseColor("#94A3B8"));
        }
    }

    private void refreshStaticControls() {
        boolean running = AirPlay2Service.isRunning();
        boolean boot = AirPlay2Service.isAutoStartEnabled(this);
        boolean fixedVol = AirPlay2Service.isFixedVolume(this);
        stylePair(svcOffBtn, svcOnBtn, running);
        stylePair(bootOffBtn, bootOnBtn, boot);
        stylePair(volPhoneBtn, volFixedBtn, fixedVol);
        nameValueView.setText(AirPlay2Service.getSpeakerName(this));
        if (!running) {
            rootBanner.setVisibility(View.GONE);
            badgeView.setText("AirPlay 2 · 已关闭");
            badgeView.setBackground(roundRect(Color.parseColor("#334155"), 18, 0, 0));
            statusSubView.setText("服务已停止，不占用后台资源");
        }
    }

    private void openMagisk() {
        recheckRootOnStart = true;
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage("com.topjohnwu.magisk");
            if (launch != null) {
                startActivity(launch);
            } else {
                Toast.makeText(this, "未找到 Magisk 应用，请手动打开授权", Toast.LENGTH_LONG).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开 Magisk：" + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void setAutoStart(boolean enabled) {
        SharedPreferences sp = getSharedPreferences(AirPlay2Service.PREFS, MODE_PRIVATE);
        sp.edit().putBoolean(AirPlay2Service.KEY_AUTOSTART, enabled).apply();
        syncAirPlayProp(enabled);
        refreshStaticControls();
        Toast.makeText(this, enabled ? "已开启开机自启" : "已关闭开机自启", Toast.LENGTH_SHORT).show();
    }

    private void setFixedVolume(boolean fixed) {
        SharedPreferences sp = getSharedPreferences(AirPlay2Service.PREFS, MODE_PRIVATE);
        boolean prev = sp.getBoolean(AirPlay2Service.KEY_FIXED_VOLUME, true);
        sp.edit().putBoolean(AirPlay2Service.KEY_FIXED_VOLUME, fixed).apply();
        refreshStaticControls();
        if (prev != fixed && AirPlay2Service.isRunning()) {
            AirPlay2Service.restartService(this);
        }
        Toast.makeText(this, fixed ? "已切换为固定满音量（车机旋钮控制）" : "已切换为跟随手机音量", Toast.LENGTH_SHORT).show();
    }

    private void syncAirPlayProp(boolean enabled) {
        new Thread(() -> {
            try {
                Process p = new ProcessBuilder("su", "-c",
                        "setprop persist.tbox.carlife.airplay " + (enabled ? "1" : "0")).start();
                p.waitFor();
            } catch (Throwable ignored) {}
        }).start();
    }

    private void showRenameDialog() {
        EditText et = new EditText(this);
        et.setText(AirPlay2Service.getSpeakerName(this));
        et.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("修改 AirPlay 音响名称")
                .setView(et)
                .setPositiveButton("保存并重启服务", (d, w) -> {
                    String next = et.getText().toString().trim();
                    if (next.isEmpty()) next = AirPlay2Service.DEFAULT_SPEAKER_NAME;
                    getSharedPreferences(AirPlay2Service.PREFS, MODE_PRIVATE)
                            .edit().putString(AirPlay2Service.KEY_SPEAKER_NAME, next).apply();
                    nameValueView.setText(next);
                    if (AirPlay2Service.isRunning()) {
                        AirPlay2Service.restartService(this);
                    }
                    Toast.makeText(this, "音响名称已改为：" + next, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override
    public void onStateChanged(AirPlay2Service.UiSnapshot snap) {
        refreshStaticControls();
        if (!snap.running) return;
        statusSubView.setText(snap.statusMessage);
        rootBanner.setVisibility(snap.rootMissing ? View.VISIBLE : View.GONE);
        if (snap.rootMissing) {
            badgeView.setText("AirPlay 2 · 等待 Root 授权");
            badgeView.setBackground(roundRect(Color.parseColor("#D97706"), 18, 0, 0));
        } else if (snap.playing) {
            badgeView.setText("AirPlay 2 · 正在播放");
            badgeView.setBackground(roundRect(Color.parseColor("#16A34A"), 18, 0, 0));
        } else if (snap.connected) {
            badgeView.setText("AirPlay 2 · 已连接");
            badgeView.setBackground(roundRect(Color.parseColor("#7C3AED"), 18, 0, 0));
        } else {
            badgeView.setText("AirPlay 2 · 等待连接");
            badgeView.setBackground(roundRect(Color.parseColor("#1D4ED8"), 18, 0, 0));
        }
        trackTitleView.setText(snap.title.isEmpty()
                ? (snap.connected ? snap.speakerName : "等待 iPhone 连接")
                : snap.title);
        trackArtistView.setText(snap.artist.isEmpty()
                ? (snap.connected ? (snap.clientName.isEmpty() ? "AirPlay 2" : snap.clientName)
                                  : ("iPhone 控制中心选择 " + snap.speakerName))
                : snap.artist);
        if (snap.artwork != null) {
            artView.setImageBitmap(snap.artwork);
        } else {
            artView.setImageDrawable(null);
        }
        playPauseBtn.setText(snap.playing ? "⏸" : "▶");
    }
}
