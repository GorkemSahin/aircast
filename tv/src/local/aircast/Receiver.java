package local.aircast;

import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** The AirPlay server. The protocol is UxPlay's (native/), playback is done here. The on... methods are called from native threads. */
final class Receiver {
    interface Screen {
        /** Waits until there is a surface to draw on. Null if there is none. */
        Surface surface();
        void playing(int w, int h);
        void idle();
        void problem(String text);
        /** Like problem(), but only for some seconds, and not over a picture. */
        void notice(String english, String turkish);
        /** The sender's picture is empty: say so instead of showing black. */
        void blank(boolean on);
    }
    private static final int VIDEO_BUFFER_MS = 200, SILENT_MS = 15_000;
    /** An iPhone repeats a still 1080p picture in 138 to 140 bytes. */
    private static final int STILL_BYTES = 200;

    private final Screen screen;
    private final NsdManager nsd;
    private final byte[] name, hw;
    private final File key;
    private final boolean debug;
    /** Also announce the older kind of mirroring under this name. AirPlay 2 has its own way in: see ap2. */
    private final boolean older;
    /** One for the whole app. The native side holds one server, so an old one must be gone before a new one starts. */
    private static final HandlerThread THREAD = new HandlerThread("server");
    private final Handler server;
    private final List<NsdManager.RegistrationListener> announced = new ArrayList<>();
    private boolean started;
    private volatile long lastAlive;
    /** For testing: see what the TV does with the header as the phone sends it. */
    static boolean rawHeader;

    // One mirroring session
    private volatile boolean mirroring;
    private volatile Clock clock = new Clock();
    private VideoOut video;
    private int width, height, videoW, videoH;
    private final Object soundLock = new Object();
    private AacDecoder aac;
    private AudioOut audio;
    private float volume = 1;

    static { System.loadLibrary("aircast"); THREAD.start(); }
    private native int start(byte[] name, byte[] hw, String keyFile, int w, int h, int fps, boolean debug);
    private native void stop();

    Receiver(Screen screen, NsdManager nsd, String name, byte[] hw, File key, boolean debug, boolean older) {
        this.screen = screen;
        this.nsd = nsd;
        this.name = name.getBytes(StandardCharsets.UTF_8);
        this.hw = hw;
        this.key = key;
        this.debug = debug;
        this.older = older;
        server = new Handler(THREAD.getLooper());
    }

    void open() { server.post(this::begin); }
    void close() { server.post(this::end); }
    /** The picture broke, and the phone cannot be asked to begin it again. */
    private void broken() { server.post(() -> {
        if (!started) return;
        end();
        begin();
        screen.notice("The picture stopped. Please connect again.", "Görüntü durdu. Lütfen yeniden bağlan.");
    }); }
    private void restart() { server.post(() -> { if (started) { end(); begin(); } }); }

    private void begin() {
        started = true;
        int port = older ? start(name, hw, key.getPath(), 1920, 1080, 60, debug) : 1;
        if (older) Log.i("AirCast", "listening on " + port);
        if (port <= 0) screen.problem("AirCast could not start (" + port + ")");
        server.postDelayed(this::watch, 5000);
    }

    private void end() {
        server.removeCallbacksAndMessages(null);
        if (!started) return;
        started = false;
        Runnable r = hangUp;
        hangUp = null;
        if (r != null) r.run();
        for (NsdManager.RegistrationListener l : announced) try { nsd.unregisterService(l); } catch (IllegalArgumentException ignored) { }
        announced.clear();
        if (older) stop();
    }

    /** Ends mirroring if there is any, and returns when the surface is free. */
    void free() {
        if (!mirroring) return;
        CountDownLatch done = new CountDownLatch(1);
        if (server.post(() -> { if (started) { end(); begin(); } done.countDown(); })) try { done.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    /** The phone reports every two seconds. If it went away without a word, start again, or the TV would stay on the last picture. */
    private void watch() {
        if (mirroring && SystemClock.elapsedRealtime() - lastAlive > SILENT_MS) {
            Log.w("AirCast", "the phone is gone");
            restart();
        } else server.postDelayed(this::watch, 5000);
    }

    // ---- called from native threads ----

    private void onAnnounce(byte[] name, String type, int port, byte[] txt) {
        NsdServiceInfo i = new NsdServiceInfo();
        i.setServiceName(new String(name, StandardCharsets.UTF_8));
        i.setServiceType(type);
        i.setPort(port);
        for (int at = 0; at < txt.length; at += (txt[at] & 0xff) + 1) {
            String s = new String(txt, at + 1, txt[at] & 0xff, StandardCharsets.US_ASCII);
            int eq = s.indexOf('=');
            i.setAttribute(s.substring(0, eq), s.substring(eq + 1));
        }
        NsdManager.RegistrationListener l = new NsdManager.RegistrationListener() {
            public void onRegistrationFailed(NsdServiceInfo x, int e) { Log.w("AirCast", "announce failed " + type + " " + e); }
            public void onUnregistrationFailed(NsdServiceInfo x, int e) { }
            public void onServiceRegistered(NsdServiceInfo x) { Log.i("AirCast", "announced " + type + " " + x.getServiceName()); }
            public void onServiceUnregistered(NsdServiceInfo x) { }
        };
        announced.add(l);
        nsd.registerService(i, NsdManager.PROTOCOL_DNS_SD, l);
    }

    private void onClient(String model) { Log.i("AirCast", "connected: " + model); }
    void onAlive() { lastAlive = SystemClock.elapsedRealtime(); }   // the time of day can jump
    private void onLost() { restart(); }

    /** Ends an AirPlay 2 session that mirrors; null if there is none. The older kind is ended by stop(). */
    private volatile Runnable hangUp;

    /** Mirroring that came over AirPlay 2. */
    final Ap2Mirror.Sink ap2 = new Ap2Mirror.Sink() {
        public void mirror(boolean on, Runnable hangUp) { Receiver.this.hangUp = hangUp; onMirror(on); }
        public void size(int sw, int sh, int w, int h) { onSize(sw, sh, w, h); }
        public void video(byte[] b, long at, long arrived) { onVideo(b, at, arrived, false); }
        public void audio(byte[] b, long at, long arrived, int kind) { onAudio(b, at, arrived, kind); }
        public void alive() { onAlive(); }
        public void blank(boolean on) { if (mirroring) screen.blank(on); }
        public void volume(float db) { onVolume(db); }
    };

    void onMirror(boolean on) {
        Log.i("AirCast", "mirroring " + on);
        lastAlive = SystemClock.elapsedRealtime();
        if (on) { clock = new Clock(); mirroring = true; return; }
        mirroring = false;
        closeVideo();
        synchronized (soundLock) {
            if (aac != null) aac.close();
            if (audio != null) audio.close();
            aac = null;
            audio = null;
        }
        Trace t = Trace.on;
        if (t != null) t.flush();
        screen.idle();
    }

    void onSize(int sourceW, int sourceH, int w, int h) {
        Log.i("AirCast", "phone sends " + w + "x" + h + ", its screen " + sourceW + "x" + sourceH);
        Trace.log('S', sourceW, sourceH, w, h);
        width = w;
        height = h;
    }

    void onVideo(byte[] b, long phoneUs, long arrivedUs, boolean hevc) {
        int kind = b[4] & 0x1f;
        boolean key = kind == 7 || kind == 5;
        Trace.log('V', phoneUs, arrivedUs, b.length, key ? 1 : 0);
        clock.sample(phoneUs, arrivedUs);
        if (kind == 7) {
            StringBuilder s = new StringBuilder();
            for (int i = 4; i < Math.min(b.length, 90) && !(i > 6 && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1); i++) s.append(String.format("%02x", b[i]));
            Log.i("AirCast", "SPS " + s);
            if (!rawHeader) b = Sps.fix(b);
        }
        if (video == null || width != videoW || height != videoH) {
            if (!key) return;
            closeVideo();
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
            Surface s = screen.surface();
            if (s == null) return;
            screen.playing(width, height);
            try {
                video = new VideoOut("video/avc", width, height, VIDEO_BUFFER_MS, clock, s, new VideoOut.Events() {
                    public void size(int w, int h) { screen.playing(w, h); }
                    public void failed() { broken(); }
                });
                videoW = width;
                videoH = height;
            } catch (Exception e) {
                Log.e("AirCast", "no decoder", e);
                broken();
                return;
            }
        }
        video.frame(b, phoneUs, key, b.length < STILL_BYTES);
    }

    private void closeVideo() {
        if (video != null) video.close();
        video = null;
    }

    private void onAudioFormat(int type, int samples, long format) { Log.i("AirCast", "sound type " + type + ", " + samples + " samples, format " + Long.toHexString(format)); }

    void onAudio(byte[] b, long phoneUs, long arrivedUs, int type) {
        Trace.log('A', phoneUs, arrivedUs, b.length, type);
        if (type != 8 || !mirroring) return;   // 8 is AAC-ELD, the only kind sent while mirroring
        synchronized (soundLock) {
            if (!mirroring) return;
            try {
                if (aac == null) {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
                    audio = new AudioOut(clock, VIDEO_BUFFER_MS);
                    audio.volume(volume);
                    aac = new AacDecoder(audio::play);
                }
                aac.decode(b, phoneUs);
            } catch (Exception e) {
                Log.w("AirCast", "sound stopped", e);
                if (aac != null) aac.close();
                if (audio != null) audio.close();
                aac = null;
                audio = null;
            }
        }
    }

    /** From -30, almost silent, to 0, full. -144 is muted. */
    static float gain(float db) { return db <= -100 ? 0 : (float) Math.pow(10, Math.min(0, db) / 20); }
    private void onVolume(float db) {
        synchronized (soundLock) {
            volume = gain(db);
            if (audio != null) audio.volume(volume);
        }
    }
}
