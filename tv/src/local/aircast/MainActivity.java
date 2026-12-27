package local.aircast;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.nsd.NsdManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;

/** Visible to phones only while this screen is open. Nothing runs in the background. */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, Receiver.Screen {
    private FrameLayout root;
    private SurfaceView view;
    private TextView label;
    private View idle;
    private Pulse pulse;
    private WifiManager.WifiLock wifi;
    private final Object lock = new Object();
    private boolean surfaceReady;
    private Receiver receiver;
    private Replay replay;
    /** The TV's screensaver hides this screen, and with it the TV from phones. Hold it off for a while. */
    private static final long WAIT_MS = 30 * 60_000;
    private final Runnable letSleep = () -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        view = new SurfaceView(this);
        view.getHolder().addCallback(this);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        pulse = new Pulse(this);
        root.addView(pulse, new FrameLayout.LayoutParams(2, 2, Gravity.BOTTOM | Gravity.END));
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[] {0xFF0D2036, 0xFF0B1422, 0xFF0F2A2C}));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.icon);
        box.addView(logo, new LinearLayout.LayoutParams((int) (120 * dp), (int) (120 * dp)));
        label = text(24, 0xF2FFFFFF, (int) (22 * dp));
        box.addView(label);
        TextView name = text(16, 0x99FFFFFF, (int) (10 * dp));
        name.setText(deviceName());
        box.addView(name);
        idle = box;
        root.addView(idle, new FrameLayout.LayoutParams(-1, -1));
        wifi = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "aircast");
        wifi.setReferenceCounted(false);
        setContentView(root);
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private TextView text(int size, int color, int top) {
        TextView t = new TextView(this);
        t.setTextColor(color);
        t.setTextSize(size);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, top, 0, 0);
        return t;
    }

    /** For measuring: adb shell am start -n local.aircast/.MainActivity --ez trace true. Stays on until it is started with false. */
    @Override protected void onStart() {
        super.onStart();
        SharedPreferences p = getPreferences(MODE_PRIVATE);
        boolean trace = getIntent().getBooleanExtra("trace", p.getBoolean("trace", false));
        p.edit().putBoolean("trace", trace).apply();
        if (trace) try {
            Trace.on = new Trace(new File(getExternalFilesDir(null), "trace-" + System.currentTimeMillis() / 1000 + ".csv"));
        } catch (Exception e) { Log.w("AirCast", "no trace", e); }
        idle();
        receiver = new Receiver(this, (NsdManager) getSystemService(NSD_SERVICE), deviceName(), address(), new File(getFilesDir(), "airplay.pem"), trace);
        receiver.open();
        String file = getIntent().getStringExtra("replay");
        if (file != null) {
            getIntent().removeExtra("replay");
            Receiver.rawHeader = getIntent().getBooleanExtra("raw", false);
            replay = new Replay(receiver, file);
            replay.start();
        }
    }

    @Override protected void onStop() {
        super.onStop();
        root.removeCallbacks(letSleep);
        if (replay != null) replay.end();
        replay = null;
        receiver.close();
        if (Trace.on != null) Trace.on.flush();
    }

    /** A made-up network address that stays the same, so that phones recognise this TV. */
    private byte[] address() {
        SharedPreferences p = getPreferences(MODE_PRIVATE);
        String s = p.getString("address", null);
        if (s != null) return Base64.decode(s, Base64.DEFAULT);
        byte[] a = new byte[6];
        new SecureRandom().nextBytes(a);
        a[0] = (byte) (a[0] & 0xfc | 2);   // marks it as made up
        p.edit().putString("address", Base64.encodeToString(a, Base64.NO_WRAP)).apply();
        return a;
    }

    /** The name the person gave this TV or projector in its settings, or else its model. */
    private String deviceName() {
        String n = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
        if (n == null || n.trim().isEmpty()) n = Build.MODEL;
        n = n.trim();
        // Bonjour allows 63 bytes, and one of the two names starts with 13 more.
        while (n.getBytes(StandardCharsets.UTF_8).length > 45) n = n.substring(0, n.offsetByCodePoints(n.length(), -1));
        return n;
    }

    @Override public Surface surface() {
        synchronized (lock) {
            try { for (int i = 0; i < 30 && !surfaceReady; i++) lock.wait(100); } catch (InterruptedException ignored) { }
            return surfaceReady ? view.getHolder().getSurface() : null;
        }
    }

    @Override public void playing(int w, int h) {
        runOnUiThread(() -> {
            root.removeCallbacks(letSleep);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            wifi.acquire();
            pulse.run(true);
            float k = Math.min(root.getWidth() / (float) w, root.getHeight() / (float) h);
            view.setLayoutParams(new FrameLayout.LayoutParams(Math.round(w * k), Math.round(h * k), Gravity.CENTER));
            idle.setVisibility(View.GONE);
        });
    }

    @Override public void idle() {
        runOnUiThread(() -> {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            root.removeCallbacks(letSleep);
            root.postDelayed(letSleep, Trace.on != null ? 12 * WAIT_MS : WAIT_MS);   // measuring needs a person, who may come late
            if (wifi.isHeld()) wifi.release();
            pulse.run(false);
            label.setText(Locale.getDefault().getLanguage().equals("tr") ? "Hazır. iPhone'unda Ekran Yansıtma'yı aç ve bu TV'yi seç."
                    : "Ready. Open Screen Mirroring on your iPhone and choose this TV.");
            idle.setVisibility(View.VISIBLE);
        });
    }

    @Override public void problem(String text) { runOnUiThread(() -> { label.setText(text); idle.setVisibility(View.VISIBLE); }); }

    @Override public void surfaceCreated(SurfaceHolder h) { synchronized (lock) { surfaceReady = true; lock.notifyAll(); } }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
    @Override public void surfaceDestroyed(SurfaceHolder h) { synchronized (lock) { surfaceReady = false; } }
}
