package local.aircast;

import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Process;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * The picture of a video, decoded by the TV's own decoder and shown by our clock.
 */
final class HardVideo extends Pictures {
    private static final int AHEAD = 3;   // finished pictures to wait with; the decoder needs the rest of its buffers

    private final MediaDataSource source;
    private final Edits edits;
    private final Surface surface;
    private final boolean turn, late;
    private final Clock clock;
    private final Runnable ready, failed;
    private final Thread thread = new Thread(this::run, "hard video");
    private double target;
    private int wanted = 1;      // counts the seeks asked for
    private boolean stopped;
    private int drawn, dropped;
    private boolean told;        // that the first pictures are here

    /** late: the surface shows a picture as soon as it gets it, and does not look at its time. turn: as the file says. */
    HardVideo(MediaDataSource source, Edits edits, Surface surface, boolean turn, boolean late, double start, Clock clock, Runnable ready, Runnable failed) {
        this.source = source; this.edits = edits; this.surface = surface; this.turn = turn; this.late = late; this.target = start; this.clock = clock; this.ready = ready; this.failed = failed;
        thread.start();
    }

    @Override synchronized void seek(double s) { target = s; wanted++; notifyAll(); }

    @Override void stop() {
        synchronized (this) { stopped = true; notifyAll(); }
        try { thread.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        Log.i("AirCast", "hard video: " + drawn + " shown, " + dropped + " dropped");
    }

    private void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        boolean broken = play();
        for (int i = 0; i < 2 && broken && !told && drawn == 0; i++) {   // some decoders fail now and then, and work the next time
            synchronized (this) { if (stopped) return; }
            Log.i("AirCast", "hard video: once more");
            broken = play();
        }
        if (broken) failed.run();   // after the surface is free
    }

    /** False if it was stopped, true if it broke. */
    private boolean play() {
        MediaExtractor e = new MediaExtractor();
        MediaCodec c = null;
        boolean broken = false;
        try {
            e.setDataSource(source);
            MediaFormat f = null;
            for (int i = 0; i < e.getTrackCount() && f == null; i++)
                if (e.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("video/")) { f = plain(e.getTrackFormat(i)); e.selectTrack(i); }
            if (f == null) throw new IllegalStateException("no picture");
            long shift = Math.round(edits.skip(f.containsKey("track-id") ? f.getInteger("track-id") : 0) * 1e6);
            if (!turn) f.setInteger(MediaFormat.KEY_ROTATION, 0);
            c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
            c.configure(f, surface, null, 0);
            c.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ArrayDeque<long[]> queue = new ArrayDeque<>();   // buffer number, time
            int have = 0;
            long from = 0;
            double zero = 0;   // System.nanoTime() in seconds when the video was at 0; kept still, so that pictures come evenly
            long came = 0;   // when the decoder gave the last picture
            int given = 0, got = 0;   // pictures to and from the decoder
            boolean fed = false, end = false, fresh = false, idle;
            while (true) {
                synchronized (this) {
                    if (stopped) return false;
                    if (have != wanted) {
                        have = wanted;
                        from = (long) (target * 1e6);
                        fed = end = told = false;
                        came = 0;
                        fresh = have > 1;   // after a jump at once; at the start the picture waits for the sound
                        queue.clear();
                        c.flush();
                        e.seekTo(Math.max(0, from + shift), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    }
                }
                idle = true;
                int in = fed ? -1 : c.dequeueInputBuffer(0);
                if (in >= 0) {
                    idle = false;
                    ByteBuffer b = c.getInputBuffer(in);
                    int n = e.readSampleData(b, 0);
                    fed = n < 0;
                    if (!fed) given++;
                    c.queueInputBuffer(in, 0, Math.max(0, n), fed ? 0 : e.getSampleTime() - shift, fed ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    e.advance();
                }
                int out = end || queue.size() >= AHEAD ? -1 : c.dequeueOutputBuffer(info, 0);
                if (out >= 0) {
                    idle = false;
                    came = System.nanoTime();
                    if (info.size > 0) got++;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) end = true;
                    if (info.size == 0 || info.presentationTimeUs < from - 10_000) c.releaseOutputBuffer(out, false);
                    else queue.add(new long[] {out, info.presentationTimeUs});
                }
                // it can also break without an error, and then takes everything and gives nothing
                if (got == 0 && (end || given > 90)) throw new IllegalStateException("no picture from " + given);
                // some decoders have so few buffers that they never get that far ahead
                if (!told && (end || queue.size() >= AHEAD || came != 0 && System.nanoTime() - came > 200_000_000)) { told = true; ready.run(); }
                double wait = .005;
                if (!queue.isEmpty()) {
                    double sys = System.nanoTime() / 1e9, exact = sys - clock.now(), pts = queue.peek()[1] / 1e6;
                    if (Math.abs(exact - zero) > 0.015) zero = exact;
                    // a surface that does not look at the time shows a picture about two refreshes after it got it
                    double early = late ? 2.5 * period : .05, due = zero + pts - early - sys;
                    if (fresh) { fresh = false; c.releaseOutputBuffer((int) queue.poll()[0], System.nanoTime()); drawn++; continue; }
                    if (queue.size() > 1 && due < -.06) { c.releaseOutputBuffer((int) queue.poll()[0], false); dropped++; continue; }
                    if (due < .012) {
                        long when = refresh(zero + pts, pts), at = when - (late ? (long) (2 * period * 1e9) : 0);
                        if (late) while (at - System.nanoTime() > 300_000) Thread.sleep(Math.max(1, (at - System.nanoTime()) / 2_000_000));
                        c.releaseOutputBuffer((int) queue.poll()[0], when);
                        drawn++;
                        continue;
                    }
                    wait = Math.min(wait, due - .01);
                }
                if (idle) synchronized (this) { if (!stopped && have == wanted) wait(Math.max(1, (long) (wait * 1000))); }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception x) {
            Log.w("AirCast", "hard video: " + x);
            broken = true;
        } finally {
            if (c != null) try { c.release(); } catch (RuntimeException ignored) { }
            e.release();
        }
        return broken;
    }
}
