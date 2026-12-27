package local.aircast;

import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Process;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * The picture of a 10-bit HEVC video that must be turned. The TV's decoder cannot give such pictures to an app,
 * so the processor decodes them. Sound and time stay with MediaPlayer; the pictures follow its clock.
 */
final class SoftVideo extends Pictures {
    static { System.loadLibrary("softvideo"); }
    /** What the processor of this TV manages with some room left: 1280x720 at 30 pictures a second. Measured: about 44. */
    static final long MOST_PIXELS = 1280L * 720 * 31;
    private static final int QUEUE = 60;   // 2 seconds, about 85 MB

    /** A picture is drawn this many seconds early and handed over with its time. Drawing and the TV's screen take about 0.05. */
    private static final double EARLY = 0.065;

    private final MediaDataSource source;
    private final Edits edits;
    private final Surface surface;
    private final int turn;
    private final Clock clock;
    private final Runnable ready;
    private final ArrayDeque<Long> queue = new ArrayDeque<>();
    private final Thread decoder = new Thread(this::decode, "soft decoder"), drawer = new Thread(this::draw, "soft drawer");
    private double target;
    private int wanted = 1;      // counts the seeks asked for
    private boolean fresh, stopped;
    private int drawn, dropped, worstLevel;
    private long busy;
    private final int[] count = new int[4];
    private int all;

    /** ready runs once after the start and after every seek, when enough pictures wait for the sound to begin. */
    SoftVideo(MediaDataSource source, Edits edits, Surface surface, int turn, double start, Clock clock, Runnable ready) {
        this.source = source; this.edits = edits; this.surface = surface; this.turn = turn; this.target = start; this.clock = clock; this.ready = ready;
        decoder.start();
        drawer.start();
    }

    @Override synchronized void seek(double s) { target = s; wanted++; fresh = false; clear(); notifyAll(); }

    @Override void stop() {
        synchronized (this) { stopped = true; notifyAll(); }
        try { decoder.join(); drawer.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        synchronized (this) { clear(); }
        tidy();
        Log.i("AirCast", "soft video: " + drawn + " drawn, " + dropped + " dropped, worst level " + worstLevel + ", " + (drawn > 0 ? busy / drawn / 1000 : 0) + " us per drawing");
    }

    private void clear() { for (long f : queue) free(f); queue.clear(); }

    private void decode() {
        MediaExtractor e = new MediaExtractor();
        long d = 0;
        try {
            e.setDataSource(source);
            MediaFormat f = null;
            for (int i = 0; i < e.getTrackCount() && f == null; i++)
                if (MediaFormat.MIMETYPE_VIDEO_HEVC.equals(plain(e.getTrackFormat(i)).getString(MediaFormat.KEY_MIME))) { f = plain(e.getTrackFormat(i)); e.selectTrack(i); }
            if (f == null) throw new IllegalStateException("no HEVC");
            long shift = Math.round(edits.skip(f.containsKey("track-id") ? f.getInteger("track-id") : 0) * 1e6);
            ByteBuffer csd = f.getByteBuffer("csd-0");
            byte[] head = new byte[csd.remaining()];
            csd.get(head);
            d = open(head, 6);   // more than the four cores, because they wait for each other at times
            if (d == 0) throw new IllegalStateException("no decoder");
            ByteBuffer data = ByteBuffer.allocateDirect(Math.max(4 << 20, f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) ? f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : 0));
            int have = 0, level = 0;
            long from = 0;
            boolean catching = false, end = false, told = true;
            while (true) {
                synchronized (this) {
                    while (!stopped && have == wanted && (queue.size() >= QUEUE || end)) wait();
                    if (stopped) return;
                    if (have != wanted) {
                        have = wanted;
                        from = (long) (target * 1e6);
                        catching = true;
                        end = told = false;
                        level = 0;
                        flush(d);
                        e.seekTo(Math.max(0, from + shift), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    }
                }
                long pic = receive(d);
                if (pic == -1) { end = true; if (!told) ready.run(); told = true; catching = false; continue; }
                if (pic == -2) throw new IllegalStateException("not 4:2:0 in 10 bits");
                if (pic != 0) {
                    long at = pts(pic);
                    boolean enough;
                    synchronized (this) {
                        if (have != wanted || catching && at < from - 10_000) { free(pic); continue; }
                        if (catching) fresh = have > 1;   // after a jump at once; at the start the pictures wait for the sound
                        catching = false;
                        queue.add(pic);
                        enough = queue.size() >= (have == 1 ? 36 : 28);
                        notifyAll();
                    }
                    if (enough && !told) { told = true; ready.run(); }
                    // the lead gets small: first leave out the smoothing; when late also the pictures no other picture needs
                    double late = clock.now() - at / 1e6;
                    level = late > 0.03 || level == 3 && late > -0.2 ? 3 : late > -0.8 ? 2 : late > -1.2 ? 1 : 0;
                    worstLevel = Math.max(worstLevel, level);
                    count[level]++;
                    if (++all % 60 == 0) { Log.i("AirCast", String.format(java.util.Locale.ROOT, "soft: at %.2f, late %.2f, waiting %d, levels %d/%d/%d/%d, drawn %d, dropped %d", at / 1e6, late, queue.size(), count[0], count[1], count[2], count[3], drawn, dropped)); java.util.Arrays.fill(count, 0); }
                    continue;
                }
                int n = e.readSampleData(data, 0);
                long at = n < 0 ? 0 : e.getSampleTime() - shift;
                send(d, data, n, at, catching && at < from - 10_000 ? 3 : level);
                if (n >= 0) e.advance();
            }
        } catch (InterruptedException ignored) {
        } catch (Exception x) {
            Log.w("AirCast", "soft decoder: " + x);
            ready.run();
        } finally {
            if (d != 0) close(d);
            e.release();
        }
    }

    private void draw() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        long g = glOpen(surface, turn);
        if (g == 0) { Log.w("AirCast", "soft drawer: no surface"); ready.run(); return; }
        try {
            double zero = 0;   // System.nanoTime() in seconds when the video was at 0; kept still, so that pictures come evenly
            while (true) {
                long pic, when;
                synchronized (this) {
                    while (!stopped && queue.isEmpty()) wait();
                    if (stopped) return;
                    double sys = System.nanoTime() / 1e9, exact = sys - clock.now();
                    if (Math.abs(exact - zero) > 0.015) zero = exact;
                    if (!fresh) {
                        double now = sys - zero + EARLY, wait = pts(queue.peek()) / 1e6 - now;
                        if (wait > 0.004) { wait(Math.min(20, Math.max(1, (long) (wait * 1000)))); continue; }
                        // a picture a little late is still shown, but not when the one after it is late too
                        while (queue.size() > 1) {
                            Long old = queue.poll();
                            if (pts(queue.peek()) / 1e6 > now - 0.02) { queue.addFirst(old); break; }
                            free(old);
                            dropped++;
                        }
                    }
                    pic = queue.poll();
                    when = fresh ? 0 : refresh(pts(pic) / 1e6 + zero, pts(pic) / 1e6);
                    fresh = false;
                    notifyAll();
                }
                long t = System.nanoTime();
                boolean ok = draw(g, pic, when);
                busy += System.nanoTime() - t;
                drawn++;
                free(pic);
                if (!ok) {
                    ready.run();
                    Log.w("AirCast", "soft drawer: cannot draw");
                    return;
                }
            }
        } catch (InterruptedException ignored) {
        } finally { glClose(g); }
    }

    private static native long open(byte[] csd, int threads);
    private static native int send(long d, ByteBuffer data, int size, long pts, int level);
    private static native long receive(long d);
    private static native long pts(long f);
    private static native void free(long f);
    private static native void tidy();
    private static native void flush(long d);
    private static native void close(long d);
    private static native long glOpen(Surface s, int turn);
    private static native boolean draw(long g, long f, long when);
    private static native void glClose(long g);
    /** Makes a surface black that nobody uses now. */
    static native void wipe(Surface s);
}
