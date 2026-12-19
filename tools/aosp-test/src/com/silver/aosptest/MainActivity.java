package com.silver.aosptest;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {
    private TextView status;
    private AnimView anim;
    private WebView webView;
    private String clipCheck = "(not run)";

    private final Handler main = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(246, 248, 252));
        int pad = dp(12);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("AOSP Test");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTextColor(Color.rgb(20, 30, 50));
        root.addView(title);

        anim = new AnimView(this);
        root.addView(anim, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300)));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        addBtn(buttons, "Run all", v -> runAllTests());
        addBtn(buttons, "Second act", v -> startSecond());
        addBtn(buttons, "WebView", v -> loadWeb());
        root.addView(buttons);

        LinearLayout buttons2 = new LinearLayout(this);
        buttons2.setOrientation(LinearLayout.HORIZONTAL);
        addBtn(buttons2, "Clipboard", v -> testClipboard());
        addBtn(buttons2, "Network", v -> testNetwork());
        addBtn(buttons2, "Sound", v -> testSound());
        root.addView(buttons2);

        status = new TextView(this);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        status.setTypeface(android.graphics.Typeface.MONOSPACE);
        status.setTextColor(Color.rgb(20, 30, 40));
        status.setTextIsSelectable(true);
        status.setText("ready\n");
        root.addView(status, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);

        log("info: " + Build.MANUFACTURER + " " + Build.MODEL + " Android " + Build.VERSION.RELEASE + " SDK " + Build.VERSION.SDK_INT);
        log("pid=" + android.os.Process.myPid() + " uid=" + android.os.Process.myUid()
                + " pkg=" + getPackageName() + " " + getResources().getDisplayMetrics().widthPixels + "x" + getResources().getDisplayMetrics().heightPixels);
        Configuration cfg = getResources().getConfiguration();
        log("density=" + cfg.densityDpi + " fontScale=" + cfg.fontScale + " night=" + (cfg.uiMode & Configuration.UI_MODE_NIGHT_MASK) + " locale=" + Locale.getDefault());
        log("provisioned=" + safeSetting("global", "device_provisioned") + " setupComplete=" + safeSetting("secure", "user_setup_complete")
                + " wifi_on=" + safeSetting("global", "wifi_on") + " bluetooth_on=" + safeSetting("global", "bluetooth_on"));

        // Start the animation/FPS meter right away.
        anim.start();
        main.postDelayed(this::runAllTests, 600);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private String safeSetting(String ns, String key) {
        try {
            String v = "global".equals(ns) ? Settings.Global.getString(getContentResolver(), key)
                    : Settings.Secure.getString(getContentResolver(), key);
            return String.valueOf(v);
        } catch (Throwable t) { return "ERR:" + t.getClass().getSimpleName(); }
    }

    private void addBtn(LinearLayout row, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setOnClickListener(l);
        row.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    }

    private void log(String line) {
        String ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
        status.append(ts + "  " + line + "\n");
    }

    private void runAllTests() {
        log("--- run all ---");
        testClipboard();
        testStorage();
        testPackageVisibility();
        testSound();
        testVibrate();
        testNotification();
        testConnectivity();
        testNetwork();
        loadWeb();
    }

    private void testClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            String val = "aosptest-" + System.currentTimeMillis();
            cm.setPrimaryClip(ClipData.newPlainText("aosptest", val));
            ClipData got = cm.getPrimaryClip();
            String read = got != null && got.getItemCount() > 0 ? String.valueOf(got.getItemAt(0).getText()) : "null";
            clipCheck = val.equals(read) ? "OK" : ("MISMATCH read=" + read);
            log("clipboard: " + clipCheck);
        } catch (Throwable t) { log("clipboard: FAIL " + t); }
    }

    private void testStorage() {
        try {
            File f = new File(getFilesDir(), "aosptest.txt");
            String val = "hello-" + System.currentTimeMillis();
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            fos.write(val.getBytes("UTF-8"));
            fos.close();
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            int n = fis.read(b);
            fis.close();
            String read = new String(b, 0, n, "UTF-8");
            log("file: " + (val.equals(read) ? "OK " : "FAIL ") + "dir=" + getFilesDir().getAbsolutePath());
            getSharedPreferences("aosptest", MODE_PRIVATE).edit().putString("k", val).commit();
            String pv = getSharedPreferences("aosptest", MODE_PRIVATE).getString("k", null);
            log("prefs: " + (val.equals(pv) ? "OK" : "FAIL"));
        } catch (Throwable t) { log("storage: FAIL " + t); }
    }

    private void testPackageVisibility() {
        try {
            for (String p : new String[]{"com.android.webview", "com.android.settings", "com.android.launcher3", "org.lineageos.jelly"}) {
                try {
                    android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(p, 0);
                    log("pkg " + p + ": " + pi.versionName);
                } catch (Throwable t) { log("pkg " + p + ": " + t.getClass().getSimpleName()); }
            }
        } catch (Throwable t) { log("pkg check FAIL " + t); }
    }

    private void testSound() {
        try {
            ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 80);
            tg.startTone(ToneGenerator.TONE_DTMF_5, 300);
            log("sound: ToneGenerator started");
        } catch (Throwable t) { log("sound: FAIL " + t); }
    }

    private void testVibrate() {
        try {
            VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            Vibrator v = vm != null ? vm.getDefaultVibrator() : (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                v.vibrate(VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE));
                log("vibrate: requested");
            } else log("vibrate: no vibrator");
        } catch (Throwable t) { log("vibrate: FAIL " + t); }
    }

    private void testNotification() {
        try {
            android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
            android.app.NotificationChannel ch = new android.app.NotificationChannel("aosptest", "AOSP Test", android.app.NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(ch);
            android.app.Notification n = new android.app.Notification.Builder(this, "aosptest")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("AOSP Test")
                    .setContentText("notification ok")
                    .build();
            nm.notify(7001, n);
            log("notify: posted");
        } catch (Throwable t) { log("notify: FAIL " + t); }
    }

    private void testConnectivity() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            Network n = cm.getActiveNetwork();
            NetworkCapabilities caps = n != null ? cm.getNetworkCapabilities(n) : null;
            boolean inet = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            boolean val = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            LinkProperties lp = n != null ? cm.getLinkProperties(n) : null;
            log("connectivity: net=" + (n != null ? "present" : "null") + " caps=" + (caps != null) + " internet=" + inet + " validated=" + val + " iface=" + (lp != null ? lp.getInterfaceName() : "null"));
        } catch (Throwable t) { log("connectivity: FAIL " + t); }
    }

    private void testNetwork() {
        new Thread(() -> {
            String res;
            long t0 = System.currentTimeMillis();
            try {
                InetAddress[] addrs = InetAddress.getAllByName("example.com");
                long tDns = System.currentTimeMillis() - t0;
                Socket s = new Socket();
                s.connect(new InetSocketAddress(addrs[0], 443), 5000);
                s.close();
                res = "OK dns=" + tDns + "ms ip=" + addrs[0].getHostAddress() + " total=" + (System.currentTimeMillis() - t0) + "ms";
            } catch (Throwable t) {
                res = "FAIL " + t;
            }
            final String out = res;
            main.post(() -> log("network: " + out));
        }, "aosptest-net").start();
    }

    private void loadWeb() {
        try {
            if (webView == null) {
                webView = new WebView(this);
                webView.setWebViewClient(new WebViewClient() {
                    @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) { log("web: started " + url); }
                    @Override public void onPageFinished(WebView view, String url) { log("web: finished " + url); }
                    @Override public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                        log("web: error " + err.getErrorCode() + " " + err.getDescription());
                    }
                });
                LinearLayout root = (LinearLayout) ((ViewGroup) ((ScrollView) findViewById(android.R.id.content)).getChildAt(0));
                ViewGroup parent = (ViewGroup) status.getParent();
                parent.addView(webView, parent.indexOfChild(status), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)));
            }
            webView.loadUrl("https://example.com/");
            log("web: loadUrl requested");
        } catch (Throwable t) { log("web: FAIL " + t); }
    }

    private void startSecond() {
        try {
            Intent i = new Intent(this, SecondActivity.class);
            i.putExtra("from", "MainActivity");
            startActivityForResult(i, 42);
            log("second: started");
        } catch (Throwable t) { log("second: FAIL " + t); }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        try { super.onActivityResult(requestCode, resultCode, data); } catch (Throwable ig) {}
        log("onActivityResult req=" + requestCode + " res=" + resultCode + " data=" + (data == null ? "null" : data.getStringExtra("result")));
    }

    static class AnimView extends View implements Choreographer.FrameCallback {
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint box = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ball = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint txtBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private long startNs = -1, lastFrameNs = -1, fpsWindowStart = 0;
        private int framesInWindow = 0;
        private float fps = 0f, minMs = 999f, maxMs = 0f;
        private float ballX, ballY, downX, downY, startX, startY;
        private boolean dragging = false;
        private int taps = 0, drags = 0;
        private boolean running = false;

        AnimView(Context c) {
            super(c);
            bg.setColor(Color.rgb(228, 236, 250));
            ball.setColor(Color.rgb(230, 70, 90));
            txt.setColor(Color.WHITE);
            txt.setTextSize(28f);
            txtBg.setColor(Color.argb(170, 0, 0, 0));
            setClickable(true);
        }

        void start() {
            if (running) return;
            running = true;
            startNs = System.nanoTime();
            Choreographer.getInstance().postFrameCallback(this);
        }

        @Override public void doFrame(long frameTimeNanos) {
            if (!running) return;
            if (lastFrameNs > 0) {
                float ms = (frameTimeNanos - lastFrameNs) / 1_000_000f;
                if (fpsWindowStart == 0) { fpsWindowStart = frameTimeNanos; minMs = 999f; maxMs = 0f; framesInWindow = 0; }
                if (ms > 0 && ms < 200) { if (ms < minMs) minMs = ms; if (ms > maxMs) maxMs = ms; }
                framesInWindow++;
                long elapsed = frameTimeNanos - fpsWindowStart;
                if (elapsed >= 1_000_000_000L) {
                    fps = framesInWindow * 1_000_000_000f / elapsed;
                    fpsWindowStart = frameTimeNanos;
                    framesInWindow = 0;
                }
            }
            lastFrameNs = frameTimeNanos;
            invalidate();
            Choreographer.getInstance().postFrameCallback(this);
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (ballX == 0f) { ballX = w / 2f; ballY = h / 2f; }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = x; downY = y; startX = ballX; startY = ballY; dragging = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (dragging) {
                        ballX = Math.max(30f, Math.min(getWidth() - 30f, startX + (x - downX)));
                        ballY = Math.max(30f, Math.min(getHeight() - 30f, startY + (y - downY)));
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    getParent().requestDisallowInterceptTouchEvent(false);
                    if (Math.hypot(x - downX, y - downY) < 12f) taps++;
                    else drags++;
                    return true;
            }
            return super.onTouchEvent(e);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            c.drawRect(0, 0, w, h, bg);
            float t = startNs < 0 ? 0 : (System.nanoTime() - startNs) / 1_000_000_000f;
            // moving/rotating boxes across the width
            float cx = w / 2f, cy = h / 2f;
            for (int i = 0; i < 7; i++) {
                double phase = t * (0.6 + i * 0.13) + i * 0.7;
                float x = (float) (cx + Math.cos(phase) * (w * 0.36f));
                float y = (float) (cy + Math.sin(phase * 1.3) * (h * 0.34f));
                float size = 22f + i * 6f;
                box.setColor(Color.HSVToColor(new float[]{(i * 47 + (t * 40f) % 360f) % 360f, 0.65f, 0.9f}));
                c.save();
                c.rotate((float) Math.toDegrees(phase), x, y);
                c.drawRoundRect(new RectF(x - size / 2, y - size / 2, x + size / 2, y + size / 2), 8f, 8f, box);
                c.restore();
            }
            c.drawCircle(ballX, ballY, 34f, ball);
            c.drawCircle(ballX, ballY, 12f, txt);
            String line1 = String.format(Locale.US, "FPS %.1f  frame %.1f/%.1f ms", fps, minMs, maxMs);
            String line2 = String.format(Locale.US, "taps=%d drags=%d %s", taps, drags, dragging ? "DRAG" : "");
            c.drawRect(8f, 8f, 8f + Math.max(txt.measureText(line1), txt.measureText(line2)) + 24f, 92f, txtBg);
            c.drawText(line1, 20f, 44f, txt);
            c.drawText(line2, 20f, 80f, txt);
        }
    }
}
