package local.aircast;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Visible to phones only while this screen is open. Nothing runs in the background. */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, UrlPlayer.Screen {
    private FrameLayout root;
    private SurfaceView view;
    private TextureView turned;
    private Surface turnedSurface;
    private TextView label;
    private View idle;
    private Pulse pulse;
    private WifiManager.WifiLock wifi;
    private final Object lock = new Object();
    private boolean surfaceReady;
    private int made;   // counts the surfaces of view
    private Ap2Server ap2;
    private Receiver receiver;
    private Replay replay;
    /** The screen belongs to a mirroring session now, not to a video. */
    private volatile boolean mirrors;
    private UrlPlayer player;
    private NsdManager.RegistrationListener announced;
    /** The TV's screensaver hides this screen, and with it the TV from phones. Hold it off for a while. */
    private static final long WAIT_MS = 30 * 60_000;
    /** A paused video may be forgotten. */
    private static final long PAUSED_MS = 10 * 60_000;
    private final Runnable letSleep = () -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

    // What the screen says while nothing plays. Used on the main thread only.
    private static final long NOTICE_MS = 12_000, ANNOUNCE_MS = 10_000, HINT_MS = 2_000;
    private boolean resting;
    private String notice;
    private final Runnable noticeOver = () -> { notice = null; say(); };
    /** The name that phones see. It has a number added if something else on the network has the same one. */
    private String shownName;
    private boolean unseen;   // the TV could not be announced
    private final Set<Network> networks = new HashSet<>();
    private ConnectivityManager.NetworkCallback watcher;
    private final Runnable announceAgain = this::announceAgain;

    /** A few words over the video. */
    private TextView pill;
    private boolean busy;
    private final Runnable hintOver = () -> { if (busy) pill.setText(words("Loading", "Yükleniyor")); else pill.setVisibility(View.GONE); };

    /** Quiets the music of other apps while something plays here. */
    private AudioFocusRequest focus;

    private static String words(String english, String turkish) { return Locale.getDefault().getLanguage().equals("tr") ? turkish : english; }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        view = new SurfaceView(this);
        view.getHolder().addCallback(this);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        turned = new TextureView(this);
        turned.setVisibility(View.GONE);
        turned.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) { synchronized (lock) { turnedSurface = new Surface(t); lock.notifyAll(); } }
            public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) { }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture t) { synchronized (lock) { turnedSurface = null; } return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture t) { }
        });
        root.addView(turned, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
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
        name.setText("AirCast");
        box.addView(name);
        idle = box;
        root.addView(idle, new FrameLayout.LayoutParams(-1, -1));
        pill = text(20, 0xF2FFFFFF, 0);
        int side = (int) (20 * dp), top = (int) (10 * dp);
        pill.setPadding(side, top, side, top);
        GradientDrawable back = new GradientDrawable();
        back.setColor(0xB0000000);
        back.setCornerRadius(24 * dp);
        pill.setBackground(back);
        pill.setVisibility(View.GONE);
        FrameLayout.LayoutParams low = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        low.bottomMargin = (int) (48 * dp);
        root.addView(pill, low);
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
        watchNetwork();
        idle();
        openAp2();
        openMirror(trace);
        String file = getIntent().getStringExtra("replay");   // tools/replay.sh
        if (file == null) return;
        getIntent().removeExtra("replay");
        Receiver.rawHeader = getIntent().getBooleanExtra("raw", false);
        replay = new Replay(receiver, file);
        root.postDelayed(replay::start, getIntent().getIntExtra("wait", 0) * 1000L);
    }

    /** Mirroring comes in through the AirPlay 2 server; the receiver shows it. */
    private void openMirror(boolean trace) {
        UrlPlayer videos = player;
        byte[] a = address();
        a[5] ^= 1;
        receiver = new Receiver(new Receiver.Screen() {
            public Surface surface() { mirrors = true; if (videos != null) videos.free(); return MainActivity.this.surface(); }
            public void playing(int w, int h) { MainActivity.this.playing(w, h); }
            public void idle() { if (mirrors) { mirrors = false; MainActivity.this.idle(); } }
            public void problem(String text) { MainActivity.this.problem(text); }
            public void notice(String english, String turkish) { MainActivity.this.notice(english, turkish); }
            public void blank(boolean on) { MainActivity.this.blank(on); }
        }, (NsdManager) getSystemService(NSD_SERVICE), deviceName(), a, new File(getFilesDir(), "airplay.pem"), trace, false);
        receiver.open();
        if (ap2 != null) ap2.mirrors = receiver.ap2;
    }

    /** Videos come from here. The last one to start gets the screen. */
    private Ap2Server.Player videos(UrlPlayer p) {
        return new Ap2Server.Player() {
            public void load(String uuid, String url, double start, Ap2Server.Listener l) { Receiver r = receiver; if (r != null) r.free(); p.load(uuid, url, start, l); }
            public void rate(double r) { p.rate(r); }
            public void seek(double s) { p.seek(s); }
            public double position() { return p.position(); }
            public double duration() { return p.duration(); }
            public String state() { return p.state(); }
            public void volume(float db) { p.volume(db); }
            public void stop() { p.stop(); }
            public void refused() { p.refused(); }
        };
    }

    private void openAp2() {
        try {
            player = new UrlPlayer(this, getCacheDir());
            String name = deviceName();
            ap2 = new Ap2Server(name, address(), seed(), videos(player), FairPlay::answer, s -> {
                for (int i = 0; i < s.length(); i += 3500) Log.i("AirPlay2", s.substring(i, Math.min(s.length(), i + 3500)));
            });
            announce();
        } catch (Exception e) {
            Log.e("AirPlay2", "could not start", e);
            problem(words("AirCast could not start", "AirCast başlatılamadı"));
        }
    }

    private void announce() {
        Ap2Server a = ap2;
        String name = deviceName();
        NsdServiceInfo i = new NsdServiceInfo();
        // Android 14 refuses a name that any other service of this device has, even of another kind, and says so
        // only in its log. The remote control service has the device's name. A space at the end, which is not seen, helps.
        i.setServiceName(Build.VERSION.SDK_INT >= 34 ? name + "\u00a0" : name);
        i.setServiceType("_airplay._tcp");
        i.setPort(a.port());
        for (Map.Entry<String, String> e : a.txt().entrySet()) i.setAttribute(e.getKey(), e.getValue());
        announced = new NsdManager.RegistrationListener() {
            public void onRegistrationFailed(NsdServiceInfo x, int e) { Log.w("AirPlay2", "announce failed " + e); }   // see announceAgain
            public void onUnregistrationFailed(NsdServiceInfo x, int e) { }
            public void onServiceRegistered(NsdServiceInfo x) {
                Log.i("AirPlay2", "announced " + x.getServiceName() + " on " + a.port());
                runOnUiThread(() -> {
                    if (announced != this) return;
                    root.removeCallbacks(announceAgain);
                    unseen = false;
                    shownName = x.getServiceName().replace('\u00a0', ' ').trim();
                    say();
                });
            }
            public void onServiceUnregistered(NsdServiceInfo x) { }
        };
        root.postDelayed(announceAgain, ANNOUNCE_MS);   // Android does not always say that it failed
        ((NsdManager) getSystemService(NSD_SERVICE)).registerService(i, NsdManager.PROTOCOL_DNS_SD, announced);
    }

    private void announceAgain() {
        if (ap2 == null) return;
        Log.w("AirPlay2", "not announced, trying again");
        unseen = true;
        say();
        hide();
        announce();
    }

    private void hide() {
        root.removeCallbacks(announceAgain);
        if (announced != null) try { ((NsdManager) getSystemService(NSD_SERVICE)).unregisterService(announced); } catch (IllegalArgumentException ignored) { }
        announced = null;
    }

    private void watchNetwork() {
        ConnectivityManager c = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        networks.clear();
        for (Network n : c.getAllNetworks()) {
            NetworkCapabilities k = c.getNetworkCapabilities(n);
            if (k != null && (k.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || k.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) networks.add(n);
        }
        watcher = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { runOnUiThread(() -> { if (watcher == this) { networks.add(n); say(); } }); }
            @Override public void onLost(Network n) { runOnUiThread(() -> { if (watcher == this) { networks.remove(n); say(); } }); }
        };
        c.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build(), watcher);
    }

    private void closeAp2() {
        hide();
        shownName = null;
        unseen = false;
        Ap2Server a = ap2;
        if (a != null) new Thread(a::close).start();   // closing a connection is network work
        ap2 = null;
        if (player != null) player.close();
        player = null;
    }

    private byte[] seed() {
        SharedPreferences p = getPreferences(MODE_PRIVATE);
        String s = p.getString("seed", null);
        if (s != null) return Base64.decode(s, Base64.DEFAULT);
        byte[] a = Hap.random(32);
        p.edit().putString("seed", Base64.encodeToString(a, Base64.NO_WRAP)).apply();
        return a;
    }

    @Override protected void onStop() {
        super.onStop();
        for (Runnable r : new Runnable[] {letSleep, noticeOver, hintOver}) root.removeCallbacks(r);
        notice = null;
        ((ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).unregisterNetworkCallback(watcher);
        watcher = null;
        listen(false);
        if (replay != null) replay.end();
        replay = null;
        receiver.close();
        receiver = null;
        mirrors = false;
        closeAp2();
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
        runOnUiThread(() -> turned.setVisibility(View.GONE));
        return clean();
    }

    /** The surface of the video layer, without the end of the video before: that would show first. */
    private Surface clean() {
        // The display service of an Android 14 projector crashed, and all of Android's screen with it, while it cleared away
        // the pictures of an earlier video from a layer that was in use again. There every video gets a new layer.
        boolean renew = Build.VERSION.SDK_INT >= 34;
        int before;
        synchronized (lock) { before = made; }
        if (renew) runOnUiThread(() -> {
            root.removeView(view);
            root.addView(view, 0);
        });
        synchronized (lock) {
            try { for (int i = 0; i < 30 && !(surfaceReady && (!renew || made > before)); i++) lock.wait(100); } catch (InterruptedException ignored) { }
            if (!surfaceReady) return null;
            Surface s = view.getHolder().getSurface();
            if (!renew) SoftVideo.wipe(s);
            return s;
        }
    }

    /** A new surface for each video, or the last picture of the one before would show until the first new one. */
    @Override public Surface turning() {
        synchronized (lock) { turnedSurface = null; }
        clean();   // it can be seen through the new one until that has a picture
        runOnUiThread(() -> {
            ViewGroup parent = (ViewGroup) turned.getParent();
            int at = parent.indexOfChild(turned);
            parent.removeViewAt(at);
            turned.setVisibility(View.VISIBLE);
            parent.addView(turned, at);
        });
        synchronized (lock) {
            try { for (int i = 0; i < 30 && turnedSurface == null; i++) lock.wait(100); } catch (InterruptedException ignored) { }
            return turnedSurface;
        }
    }

    @Override public void playing(int w, int h) {
        runOnUiThread(() -> {
            root.removeCallbacks(letSleep);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            wifi.acquire();
            pulse.run(true);
            listen(true);
            awake();
            float k = Math.min(root.getWidth() / (float) w, root.getHeight() / (float) h);
            for (View v : new View[] {view, turned}) v.setLayoutParams(new FrameLayout.LayoutParams(Math.round(w * k), Math.round(h * k), Gravity.CENTER));
            idle.setVisibility(View.GONE);
        });
    }

    @Override public void quiet() {
        runOnUiThread(() -> {
            pulse.run(false);
            awake();
            label.setText(words("Getting the video ready", "Video hazırlanıyor"));
            idle.setVisibility(View.VISIBLE);
        });
    }
    @Override public android.view.Display display() { return getWindowManager().getDefaultDisplay(); }
    @Override public void reveal() { runOnUiThread(() -> idle.setVisibility(View.GONE)); }

    @Override public void idle() {
        if (mirrors) return;   // a video ended behind it
        runOnUiThread(() -> {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            root.removeCallbacks(letSleep);
            listen(false);
            pill.setVisibility(View.GONE);
            resting = true;
            root.postDelayed(letSleep, Trace.on != null ? 12 * WAIT_MS : WAIT_MS);   // measuring needs a person, who may come late
            if (wifi.isHeld()) wifi.release();
            pulse.run(false);
            turned.setVisibility(View.GONE);
            say();
            idle.setVisibility(View.VISIBLE);
        });
    }

    /** The words of the idle screen, if it shows. */
    private void say() {
        if (!resting) return;
        String name = shownName != null ? shownName : deviceName();
        label.setText(notice != null ? notice
                : networks.isEmpty() ? words("The TV is not connected to a network. Check its Wi-Fi.", "TV ağa bağlı değil. Wi-Fi bağlantısını kontrol et.")
                : unseen ? words("Phones cannot see this TV right now. Trying again.", "Telefonlar bu TV'yi şu an göremiyor. Yeniden deneniyor.")
                : words("Choose “" + name + "” in Screen Mirroring, or with the AirPlay button of a video.",
                    "Ekran Yansıtma'dan ya da bir videonun AirPlay düğmesinden “" + name + "” seçeneğini seç."));
    }

    /** Something else than the idle screen shows now. */
    private void awake() {
        resting = false;
        notice = null;
        root.removeCallbacks(noticeOver);
    }

    @Override public void notice(String english, String turkish) {
        runOnUiThread(() -> {
            if (!resting) return;   // something plays again by now
            notice = words(english, turkish);
            root.removeCallbacks(noticeOver);
            root.postDelayed(noticeOver, NOTICE_MS);
            say();
        });
    }

    @Override public void problem(String text) { runOnUiThread(() -> { awake(); label.setText(text); idle.setVisibility(View.VISIBLE); }); }

    /** A black screen looks like a failed connection. A Mac sends one until a window is chosen, and for protected videos. */
    @Override public void blank(boolean on) {
        runOnUiThread(() -> {
            if (!mirrors || resting) return;   // it ended by now
            if (on) label.setText(words("Connected, but the picture is empty. On a Mac, choose a window or Entire Screen. Protected videos cannot be shown.",
                    "Bağlandı ama görüntü boş geliyor. Mac'te bir pencere ya da tüm ekranı seç. Korumalı videolar gösterilemez."));
            idle.setVisibility(on ? View.VISIBLE : View.GONE);
        });
    }

    @Override public void busy(boolean on) {
        runOnUiThread(() -> {
            if (busy == on) return;
            busy = on;
            root.removeCallbacks(hintOver);
            hintOver.run();
            if (on) pill.setVisibility(View.VISIBLE);
        });
    }

    @Override public void hint(String text) {
        runOnUiThread(() -> {
            if (resting) return;
            pill.setText(text);
            pill.setVisibility(View.VISIBLE);
            root.removeCallbacks(hintOver);
            root.postDelayed(hintOver, HINT_MS);
        });
    }

    @Override public void still(boolean on) {
        runOnUiThread(() -> {
            if (mirrors || resting) return;
            root.removeCallbacks(letSleep);
            if (on) root.postDelayed(letSleep, PAUSED_MS); else getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    private void listen(boolean on) {
        if (on == (focus != null)) return;
        AudioManager m = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (on) {
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setOnAudioFocusChangeListener(x -> Log.i("AirCast", "sound focus " + x)).build();
            m.requestAudioFocus(focus);
        } else { m.abandonAudioFocusRequest(focus); focus = null; }
    }

    // ---- the TV's remote control ----

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        UrlPlayer p = player;
        if (p == null || mirrors || !p.open()) return super.onKeyDown(code, e);
        boolean first = e.getRepeatCount() == 0, jump = e.getRepeatCount() % 5 == 0;   // while a key is held, a few times a second
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: if (first) p.press(-1); return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY: if (first) p.press(1); return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE: if (first) p.press(0); return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_MEDIA_REWIND: if (jump) p.jump(-10); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: if (jump) p.jump(10); return true;
            case KeyEvent.KEYCODE_MEDIA_STOP: if (first) leave(); return true;
            default: return super.onKeyDown(code, e);
        }
    }

    /** Back ends what is shown. Without that it closes AirCast. */
    @Override public void onBackPressed() { if (!leave()) super.onBackPressed(); }

    private boolean leave() {
        UrlPlayer p = player;
        Ap2Server a = ap2;
        boolean video = p != null && p.open();
        if (a == null || !video && !mirrors) return false;
        a.hangUp();
        if (video) p.stop();
        return true;
    }

    @Override public void surfaceCreated(SurfaceHolder h) { synchronized (lock) { surfaceReady = true; made++; lock.notifyAll(); } }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
    @Override public void surfaceDestroyed(SurfaceHolder h) { synchronized (lock) { surfaceReady = false; } }
}
