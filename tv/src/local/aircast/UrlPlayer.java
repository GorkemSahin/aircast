package local.aircast;

import android.media.MediaCodecInfo.CodecProfileLevel;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Plays a video from its address with Android's own player. */
final class UrlPlayer implements Ap2Server.Player {
    interface Screen extends Receiver.Screen {
        /** Like surface(), but it can turn the picture. The TV's own video layer cannot. */
        Surface turning();
        /** No drawing besides the video: the processor has no time to spare. Covers the screen until reveal(). */
        void quiet();
        void reveal();
        android.view.Display display();
    }
    private final Screen screen;
    private final File dir;
    private CachedSource source;
    private final HandlerThread thread = new HandlerThread("player");
    private final Handler h;
    private MediaPlayer p;
    private Ap2Server.Listener listener;
    private volatile String state = "stopped";
    private volatile double duration;
    private boolean ready, play;
    private volatile double lastPosition;

    UrlPlayer(Screen screen, File dir) { this.screen = screen; this.dir = dir; thread.start(); h = new Handler(thread.getLooper()); }

    @Override public void load(String uuid, String url, double start, Ap2Server.Listener l) { h.post(() -> {
        end();
        listener = l;
        ready = play = false;
        duration = 0;
        lastPosition = start;
        set("loading");
        source = CachedSource.open(url, dir);
        Picture pic = source == null ? new Picture() : look(source);
        // The video layer does not turn pictures. Some take the wish without an error and show them lying and squeezed,
        // and a screenshot does not show that. So the graphics chip turns them. It cannot be given
        // 10-bit pictures by every decoder: the processor decodes those, up to the size it can manage. Larger ones are
        // shown lying on their side on Android 9: better than no picture.
        boolean turned10 = pic.turn != 0 && pic.deep, own = turned10 && pic.hevc && pic.duration > 0 && pic.pixels <= SoftVideo.MOST_PIXELS;
        boolean asStored = turned10 && !own && Build.VERSION.SDK_INT < 29;
        Log.i("AirCast", "turn " + pic.turn + (pic.deep ? ", 10 bits" : "") + (own ? ", decoded by the processor" : asStored ? ", cannot be turned here" : ""));
        Surface s = pic.turn == 0 || own || asStored ? screen.surface() : screen.turning();
        boolean swap = asStored && pic.turn % 180 != 0;
        if (s == null) { l.failed(-1); return; }
        // MediaPlayer's clock jumps 2 to 3 seconds ahead at every start of some videos, and it plays sound and picture of a
        // trimmed one apart. So it only gets what the others cannot play.
        Edits edits = source == null || pic.w == 0 || pic.duration == 0 ? null : Edits.read(source);
        if (edits != null) {
            duration = edits.duration > 0 ? edits.duration : pic.duration;
            ready = true;
            CachedSource from = source;
            Log.i("AirCast", "video ready, " + pic.w + "x" + pic.h + ", " + duration + " s");
            show(pic.w, pic.h, pic.turn % 180 != 0 && !asStored);
            if (own) screen.quiet();   // the processor needs some seconds first
            soft = new SoftPlayer(h, screen.display(), (clock, begin) -> own ? new SoftVideo(from, edits, s, pic.turn, start, clock, begin)
                    : new HardVideo(from, edits, s, !asStored, pic.turn != 0 && !asStored, start, clock, begin, () -> h.post(() -> {
                        if (source != from || soft == null) return;   // another video by now
                        soft.release();
                        soft = null;
                        ready = false;
                        plain(url, start, l, s, swap);
                    })), from, edits, start, duration, pic.sound, this::set, screen::reveal, () -> { state = "stopped"; l.ended(); });
            tick();
            return;
        }
        plain(url, start, l, s, swap);
    }); }

    /** With Android's own player. */
    private void plain(String url, double start, Ap2Server.Listener l, Surface s, boolean swap) {
        MediaPlayer m = p = new MediaPlayer();
        m.setOnPreparedListener(x -> {
            duration = Math.max(0, x.getDuration()) / 1000.0;
            ready = true;
            Log.i("AirCast", "video ready, " + x.getVideoWidth() + "x" + x.getVideoHeight() + ", " + duration + " s");
            if (x.getVideoWidth() > 0) show(x.getVideoWidth(), x.getVideoHeight(), swap);
            if (start > 0) x.seekTo((long) (start * 1000), MediaPlayer.SEEK_PREVIOUS_SYNC);
            if (play) { x.start(); set("playing"); } else set("paused");
            tick();
        });
        m.setOnVideoSizeChangedListener((x, w, hh) -> { if (w > 0 && hh > 0) show(w, hh, swap); });
        m.setOnInfoListener((x, what, extra) -> { 
            Log.i("AirCast", "player info " + what + " " + extra);
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) l.waiting(true);
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) l.waiting(false);
            return false;
        });
        m.setOnCompletionListener(x -> { state = "stopped"; l.ended(); });
        m.setOnErrorListener((x, what, extra) -> { Log.w("AirCast", "player error " + what + " " + extra); state = "stopped"; l.failed(extra == 0 ? what : extra); return true; });
        try { m.setSurface(s); if (source != null) m.setDataSource(source); else m.setDataSource(url); m.prepareAsync(); }
        catch (Exception e) { Log.w("AirCast", "cannot open the video", e); state = "stopped"; l.failed(-2); }
    }

    /** Set for a video that needs its own clock; then MediaPlayer is not used. */
    private SoftPlayer soft;

    private void show(int w, int hh, boolean swap) { screen.playing(swap ? hh : w, swap ? w : hh); }

    private static final class Picture {
        /** How far it must be turned, in degrees: a phone stores what its sensor saw and notes how it was held. */
        int turn;
        /** More than 8 bits per colour, as in every HDR video. */
        boolean deep;
        boolean hevc, sound;
        /** In seconds. */
        double duration;
        int w, h;
        /** Their numbers in the file. */
        int track, soundTrack;
        /** Pixels a second. */
        long pixels;
    }

    private static Picture look(CachedSource c) {
        Picture r = new Picture();
        MediaExtractor e = new MediaExtractor();
        try {
            e.setDataSource(c);
            for (int i = 0; i < e.getTrackCount(); i++) {
                MediaFormat f = e.getTrackFormat(i);
                String type = f.getString(MediaFormat.KEY_MIME);
                if (type.startsWith("audio/")) {
                    boolean plays = SoftSound.plays(f);
                    if (plays && !r.sound) r.soundTrack = number(f, "track-id");
                    r.sound |= plays;
                    Log.i("AirCast", "sound track " + type + (plays ? "" : ", cannot be played"));
                }
                if (f.containsKey(MediaFormat.KEY_DURATION)) r.duration = Math.max(r.duration, f.getLong(MediaFormat.KEY_DURATION) / 1e6);
                if (!type.startsWith("video/") || r.w > 0) continue;
                boolean dolby = type.equals("video/dolby-vision");   // always 10 bits
                f = Pictures.plain(f);
                type = f.getString(MediaFormat.KEY_MIME);
                int profile = number(f, MediaFormat.KEY_PROFILE), transfer = number(f, MediaFormat.KEY_COLOR_TRANSFER);
                r.track = number(f, "track-id");
                r.turn = number(f, MediaFormat.KEY_ROTATION);
                r.w = number(f, MediaFormat.KEY_WIDTH);
                r.h = number(f, MediaFormat.KEY_HEIGHT);
                r.hevc = type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC);
                int rate = number(f, MediaFormat.KEY_FRAME_RATE);
                r.pixels = (long) r.w * r.h * (rate > 0 ? rate : 60);
                r.deep = dolby || type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC) && profile > CodecProfileLevel.HEVCProfileMain && profile != CodecProfileLevel.HEVCProfileMainStill
                        || transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084;
                Log.i("AirCast", "video track " + type + "  " + r.w + "x" + r.h + " at " + rate + ", profile " + profile + " transfer " + transfer);
            }
        } catch (Exception x) { Log.w("AirCast", "cannot read the tracks: " + x.getClass().getSimpleName()); }
        finally { e.release(); }
        return r;
    }
    private static int number(MediaFormat f, String key) { return f.containsKey(key) ? f.getInteger(key) : 0; }

    private void set(String s) { if (s == null) return; state = s; if (listener != null) listener.state(s); }

    private final Runnable tick = this::tick;
    private void tick() {
        if (p == null && soft == null || !ready) return;
        try { lastPosition = soft != null ? soft.now() : p.getCurrentPosition() / 1000.0; } catch (IllegalStateException ignored) { }
        h.postDelayed(tick, 200);
    }

    @Override public void rate(double r) { h.post(() -> {
        play = r > 0;
        if (soft != null) { soft.play(play); return; }
        if (p == null || !ready || state.equals("stopped")) return;
        if (play && !p.isPlaying()) { p.start(); set("playing"); }
        else if (!play && p.isPlaying()) { p.pause(); set("paused"); }
    }); }
    @Override public void seek(double s) { h.post(() -> {
        if (!ready) return;
        if (soft != null) soft.seek(s); else if (p != null) p.seekTo((long) (s * 1000), MediaPlayer.SEEK_CLOSEST);
        lastPosition = s;
    }); }
    @Override public double position() { return lastPosition; }
    @Override public double duration() { return duration; }
    @Override public String state() { return state; }
    @Override public void stop() { h.post(() -> { end(); screen.idle(); }); }

    /** Ends the video, tells its sender, and returns when the surface is free. */
    void free() {
        CountDownLatch done = new CountDownLatch(1);
        if (h.post(() -> { Ap2Server.Listener l = soft != null || p != null ? listener : null; end(); if (l != null) l.state("stopped"); done.countDown(); }))
            try { done.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    private void end() {
        h.removeCallbacks(tick);
        if (soft != null) soft.release();
        soft = null;
        if (p != null) p.release();
        p = null;
        if (source != null) source.end();
        source = null;
        ready = false;
        state = "stopped";
        listener = null;
    }
    void close() { h.post(() -> { end(); thread.quitSafely(); }); }
}
