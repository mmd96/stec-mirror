package com.stec.mirror;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.github.serezhka.airplay.server.AirPlayConfig;
import com.github.serezhka.airplay.server.AirPlayServer;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Locale;

public class MainActivity extends Activity implements MirrorPlayer.Listener {

    private static final String TAG = "StecMirror";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private SurfaceView surfaceView;
    private LinearLayout idlePanel;
    private TextView statusText;
    private TextView nameText;

    private MirrorPlayer player;
    private AirPlayServer server;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;
    private int videoW = 16, videoH = 9;
    private String receiverName;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemBars();
        receiverName = buildReceiverName();
        buildUi();

        player = new MirrorPlayer(this);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { player.setSurface(h.getSurface()); }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
            @Override public void surfaceDestroyed(SurfaceHolder h) { player.setSurface(null); }
        });
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> layoutVideo());

        startServer();
    }

    // ------------------------------------------------------------------ server

    private void startServer() {
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            multicastLock = wifi.createMulticastLock("stec-mirror-mdns");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "stec:mirror");
            wakeLock.acquire();
        }
        System.setProperty("airplay.deviceid", deviceId());

        new Thread(() -> {
            try {
                AirPlayConfig cfg = new AirPlayConfig();
                cfg.setServerName(receiverName);
                cfg.setWidth(1920);
                cfg.setHeight(1080);
                cfg.setFps(60);
                cfg.setHlsEnabled(false);
                cfg.setMdnsLoopback(false);
                cfg.setTrayEnabled(false);
                server = new AirPlayServer(cfg, player);
                server.start();
                ui.post(() -> setStatus("جاهز للاتصال  •  " + localIp(), "#7EE08A"));
            } catch (Throwable e) {
                Log.e(TAG, "server start failed", e);
                ui.post(() -> setStatus("تعذّر التشغيل: " + e.getMessage(), "#FF7A7A"));
            }
        }, "airplay-start").start();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (server != null) {
            try { server.stop(); } catch (Throwable ignored) { }
        }
        if (player != null) player.release();
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // ------------------------------------------------------------------ player callbacks

    @Override
    public void onMirrorStarted() {
        ui.post(() -> idlePanel.setVisibility(View.GONE));
    }

    @Override
    public void onVideoSize(int width, int height) {
        ui.post(() -> {
            videoW = width;
            videoH = height;
            layoutVideo();
        });
    }

    @Override
    public void onMirrorStopped() {
        ui.post(() -> {
            idlePanel.setVisibility(View.VISIBLE);
            setStatus("جاهز للاتصال  •  " + localIp(), "#7EE08A");
        });
    }

    // ------------------------------------------------------------------ UI

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        idlePanel = new LinearLayout(this);
        idlePanel.setOrientation(LinearLayout.VERTICAL);
        idlePanel.setGravity(Gravity.CENTER);
        idlePanel.setPadding(dp(32), dp(24), dp(32), dp(24));
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#0B2A5B"), Color.parseColor("#061633")});
        idlePanel.setBackground(bg);

        TextView title = text("STEC Mirror", 40, Color.WHITE, true);
        TextView sub = text("اعرض شاشة الآيفون على التلفاز", 22, Color.parseColor("#FFD23F"), true);
        sub.setPadding(0, dp(4), 0, dp(24));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(28), dp(20), dp(28), dp(20));
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(Color.parseColor("#1A3F7A"));
        cbg.setCornerRadius(dp(18));
        card.setBackground(cbg);
        card.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        card.addView(step("١", "اربط الآيفون والتلفاز بنفس شبكة الواي فاي"));
        card.addView(step("٢", "افتح مركز التحكم في الآيفون (اسحب من أعلى اليمين)"));
        card.addView(step("٣", "اضغط «انعكاس الشاشة» واختر:"));

        nameText = text(receiverName, 30, Color.WHITE, true);
        nameText.setPadding(0, dp(10), 0, 0);
        card.addView(nameText);

        statusText = text("جارٍ التشغيل…", 18, Color.parseColor("#B8C7E6"), false);
        statusText.setPadding(0, dp(22), 0, 0);

        idlePanel.addView(title);
        idlePanel.addView(sub);
        idlePanel.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        idlePanel.addView(statusText);

        root.addView(idlePanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    private View step(String n, String s) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        TextView num = text(n, 20, Color.parseColor("#0B2A5B"), true);
        GradientDrawable c = new GradientDrawable();
        c.setShape(GradientDrawable.OVAL);
        c.setColor(Color.parseColor("#FFD23F"));
        num.setBackground(c);
        num.setGravity(Gravity.CENTER);
        row.addView(num, new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView t = text(s, 20, Color.WHITE, false);
        t.setGravity(Gravity.START);
        t.setPadding(dp(14), 0, 0, 0);
        row.addView(t);
        return row;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private void setStatus(String s, String color) {
        statusText.setText(s);
        statusText.setTextColor(Color.parseColor(color));
    }

    /** Fit the video inside the screen keeping its aspect ratio (portrait iPhone gets side bars). */
    private void layoutVideo() {
        int W = root.getWidth(), H = root.getHeight();
        if (W == 0 || H == 0 || videoW <= 0 || videoH <= 0) return;
        float scale = Math.min((float) W / videoW, (float) H / videoH);
        int w = Math.round(videoW * scale), h = Math.round(videoH * scale);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (lp.width != w || lp.height != h) {
            lp.width = w;
            lp.height = h;
            lp.gravity = Gravity.CENTER;
            surfaceView.setLayoutParams(lp);
        }
    }

    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------------------ identity

    private String buildReceiverName() {
        String dev = null;
        try { dev = Settings.Global.getString(getContentResolver(), "device_name"); } catch (Exception ignored) { }
        if (dev == null || dev.trim().isEmpty()) dev = Build.MODEL;
        String name = "STEC TV - " + dev;
        return name.length() > 40 ? name.substring(0, 40) : name;
    }

    /** Stable fake MAC used as AirPlay device id (Android hides the real one). */
    private String deviceId() {
        SharedPreferences p = getSharedPreferences("mirror", MODE_PRIVATE);
        String id = p.getString("deviceid", null);
        if (id == null) {
            byte[] b = new byte[6];
            new SecureRandom().nextBytes(b);
            b[0] = (byte) ((b[0] & 0xFC) | 0x02);   // locally administered, unicast
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format(Locale.US, "%02X", b[i]));
            }
            id = sb.toString();
            p.edit().putString("deviceid", id).apply();
        }
        return id;
    }

    private static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return "لا توجد شبكة";
    }
}
