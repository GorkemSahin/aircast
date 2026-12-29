package local.aircast;

import android.os.Handler;
import android.view.Choreographer;
import android.view.Display;
import java.util.function.Consumer;

/** Plays a video with its own clock: SoftSound for the sound, and SoftVideo or HardVideo for the picture. Keeps the two together. Used on one thread, except for now(). */
final class SoftPlayer {
    private final Handler h;
    private final Pictures video;
    private final SoftSound sound;   // null for a silent video
    private final double duration;
    private final Consumer<String> state;
    private final Runnable begins, ended;
    private final Display screen;
    private int ticks;
    private boolean play, over, gone;
    /** The picture is not ready yet after the start or a seek; the sound waits for it. */
    private boolean waits = true;
    /** The network is too slow: everything stands still until there is enough again. */
    private boolean starved;
    private long stuckAt;   // when a reader was last seen waiting
    /** Begin again with this many seconds in store. */
    private static final double STORE = 3;
    private final CachedSource source;
    private final Consumer<Boolean> starves;

    // the clock: runs on its own and is led by the sound, whose answers jump a little
    private double base;
    private long baseAt, asked, began;
    private boolean running, heard;

    /** Makes the picture's part. The first runs whenever it is ready to begin. */
    interface Maker { Pictures make(Pictures.Clock clock, Runnable ready); }

    SoftPlayer(Handler h, Display screen, Maker maker, CachedSource source, Edits edits, double start, double duration, boolean hasSound, Consumer<String> state, Consumer<Boolean> starves, Runnable begins, Runnable ended) {
        this.h = h; this.screen = screen; this.begins = begins; this.duration = duration; this.state = state; this.ended = ended; this.source = source; this.starves = starves; base = start;
        sound = hasSound ? new SoftSound(source, edits, start) : null;
        video = maker.make(this::now, () -> h.post(this::ready));
        h.post(this::tick);
    }

    void play(boolean yes) {
        play = yes;
        if (over || gone) return;
        if (yes && !waits && !starved) begin();
        else if (!yes) { hold(); state.accept("paused"); }
    }

    void seek(double s) {
        hold();
        waits = true;
        over = false;
        video.seek(s);   // before the clock jumps, or the old pictures would count as late
        synchronized (this) { base = s; }
        if (sound != null) sound.seek(s);
    }

    void volume(float v) { if (sound != null) sound.volume(v); }

    void release() { gone = true; hold(); if (sound != null) sound.stop(); video.stop(); }

    private void ready() { if (!waits || gone) return; waits = false; begins.run(); if (play && !starved) begin(); }

    private void begin() {
        synchronized (this) {
            if (running) return;
            running = true;
            heard = false;
            baseAt = asked = began = System.nanoTime();
        }
        if (sound != null) sound.play();
        state.accept("playing");
    }

    private void hold() {
        double t = now();
        synchronized (this) { base = t; running = false; }
        if (sound != null) sound.pause();
    }

    /** The moment that is heard now, in seconds. */
    synchronized double now() {
        if (!running) return base;
        long n = System.nanoTime();
        boolean silent = sound == null || !heard && n - began > 1_000_000_000L;
        double t = !heard && !silent ? base : base + (n - baseAt) / 1e9;
        if (silent && !heard) heard = true;
        if (sound != null && (n - asked > 100_000_000 || !heard)) {
            asked = n;
            double p = sound.position();
            if (!Double.isNaN(p)) { t = heard && Math.abs(p - t) < .2 ? t + (p - t) * .3 : p; heard = true; }
        }
        base = t;
        baseAt = n;
        return Math.min(t, duration);
    }

    private void tick() {
        if (gone) return;
        double stuck = source.stuck();
        if (stuck > 0) stuckAt = System.nanoTime();
        if (!starved && !over && stuck > (waits ? 1 : .4)) {
            starved = true;
            hold();
            starves.accept(true);
        } else if (starved && (source.ahead((long) (source.getSize() / Math.max(1, duration) * STORE)) || System.nanoTime() - stuckAt > 15_000_000_000L)) {
            starved = false;
            starves.accept(false);
            if (play && !waits && !over) begin();
        }
        if (!over && now() >= duration - .001 && !waits && play) { over = true; hold(); ended.run(); }
        if (ticks++ % 10 == 0) Choreographer.getInstance().postFrameCallback(n -> video.refreshes((n - screen.getAppVsyncOffsetNanos()) / 1e9, 1 / (double) screen.getRefreshRate()));
        h.postDelayed(this::tick, 100);
    }
}
