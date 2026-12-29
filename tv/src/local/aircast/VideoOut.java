package local.aircast;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Hardware decoder that draws straight to the screen's surface. Frames wait before it, still compressed, so that a short
 * network stall stays invisible. SlowPacer decides at which refresh each frame is shown.
 * The phone cannot be asked for a new key frame, so no frame is ever left out before the decoder.
 */
final class VideoOut {
    interface Events { void size(int w, int h); void failed(); }

    /** When to hand a frame over, in ms after the start of a refresh. */
    private static final int HAND_OVER = 3;
    private final MediaCodec codec;
    private final Events events;
    private final Clock clock;
    /** Room for the decoder on top of the buffer. It keeps 3 frames, and at 17 Mbps a real iPhone stream needed 300 ms. */
    private static final int DECODER_MS = 400;
    private static final long STUCK_NS = 3_000_000_000L;
    private final int bufferMs;
    private final HandlerThread cb = new HandlerThread("rendered");
    private final HandlerThread present = new HandlerThread("present", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler presenter;
    private final Thread drain, feeder;
    private final SlowPacer pacer = new SlowPacer(2);
    private final ArrayDeque<Out> ready = new ArrayDeque<>();
    private final LinkedBlockingQueue<In> waiting = new LinkedBlockingQueue<>();
    private final ConcurrentHashMap<Long, Boolean> unchanged = new ConcurrentHashMap<>();
    private volatile boolean running = true;
    /** Pictures that went into the decoder since the last one came out, and when that was. */
    private final AtomicInteger unanswered = new AtomicInteger();
    private volatile long answered = System.nanoTime();
    private final AtomicBoolean failed = new AtomicBoolean();

    private static final class In {
        final byte[] data; final long pts; final boolean key, still;
        In(byte[] d, long p, boolean k, boolean s) { data = d; pts = p; key = k; still = s; }
    }
    /** A decoded frame. `still`: looks like the frame before it. `soonest`: see SlowPacer. */
    private static final class Out {
        final int index, soonest; final long pts; final boolean still;
        Out(int i, long p, boolean s, int so) { index = i; pts = p; still = s; soonest = so; }
    }

    VideoOut(String mime, int w, int h, int bufferMs, Clock clock, Surface surface, Events events) throws Exception {
        this.bufferMs = bufferMs;
        this.clock = clock;
        clock.limit = (bufferMs + DECODER_MS) * 1000L;
        this.events = events;
        codec = MediaCodec.createDecoderByType(mime);
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 << 20);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        f.setInteger(MediaFormat.KEY_OPERATING_RATE, 120);
        f.setInteger("low-latency", 1);
        codec.configure(f, surface, null, 0);
        cb.start();
        codec.setOnFrameRenderedListener((c, pts, nano) -> {
            clock.shown(pts, nano / 1000);
            Trace.log('R', pts, nano / 1000, 0, 0);
        }, new Handler(cb.getLooper()));
        codec.start();
        Log.i("AirCast", "decoder " + codec.getName() + " " + mime + " " + w + "x" + h);
        drain = new Thread(this::drainLoop, "drain");
        drain.setPriority(Thread.MAX_PRIORITY);
        drain.start();
        feeder = new Thread(this::feedLoop, "feed");
        feeder.setPriority(Thread.MAX_PRIORITY);
        feeder.start();
        present.start();
        presenter = new Handler(present.getLooper());
        presenter.post(() -> Choreographer.getInstance().postFrameCallback(this::onRefresh));
    }

    void frame(byte[] b, long pts, boolean key, boolean still) { waiting.add(new In(b, pts, key, still)); }

    private void feedLoop() {
        try {
            while (running) {
                In f = waiting.take();
                long us = clock.toTv(f.pts) + bufferMs * 1000L - Clock.now();
                if (us > 0) LockSupport.parkNanos(Math.min(us, bufferMs * 1000L) * 1000);
                int i = -1;
                for (long from = System.nanoTime(); running && i < 0; ) {
                    i = codec.dequeueInputBuffer(50_000);
                    long now = System.nanoTime();
                    if (i < 0 && now - from > STUCK_NS && now - answered > STUCK_NS) throw new IllegalStateException("takes no more pictures");
                }
                if (!running) return;
                ByteBuffer in = codec.getInputBuffer(i);
                if (in.capacity() < f.data.length) throw new IllegalStateException("frame of " + f.data.length + " bytes is too big");
                in.clear();
                in.put(f.data);
                if (f.still) unchanged.put(f.pts, true);
                codec.queueInputBuffer(i, 0, f.data.length, f.pts, f.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                // It can break without an error. It may keep a few pictures while nothing moves, but not this many.
                if (unanswered.incrementAndGet() > 40 && System.nanoTime() - answered > STUCK_NS) throw new IllegalStateException("gives no pictures");
            }
        } catch (InterruptedException ignored) {
        } catch (IllegalStateException e) { fail("feed", e); }
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (running) {
                int i = codec.dequeueOutputBuffer(info, 100_000);
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = codec.getOutputFormat();
                    Log.i("AirCast", "decoded format " + f);
                    boolean crop = f.containsKey("crop-right") && f.containsKey("crop-bottom");
                    int w = crop ? f.getInteger("crop-right") - f.getInteger("crop-left") + 1 : f.getInteger(MediaFormat.KEY_WIDTH);
                    int h = crop ? f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1 : f.getInteger(MediaFormat.KEY_HEIGHT);
                    events.size(w, h);
                }
                if (i < 0) continue;
                answered = System.nanoTime();
                unanswered.set(0);
                Trace.log('D', info.presentationTimeUs, Clock.now(), 0, 0);
                boolean still = unchanged.remove(info.presentationTimeUs) != null;
                synchronized (ready) { ready.add(new Out(i, info.presentationTimeUs, still, pacer.soonest())); }
            }
        } catch (IllegalStateException e) { fail("decoder", e); }
    }

    private void onRefresh(long nanos) {
        if (!running) return;
        Choreographer.getInstance().postFrameCallback(this::onRefresh);
        presenter.postAtTime(this::showNext, nanos / 1_000_000 + HAND_OVER);
    }

    private void showNext() {
        if (!running) return;
        try {
            synchronized (ready) {
                pacer.tick();
                while (!ready.isEmpty()) {
                    Iterator<Out> i = ready.iterator();
                    Out a = i.next();
                    int over = (int) Math.ceil((Clock.now() - clock.toTv(a.pts) - clock.limit) * 60 / 1e6);
                    int what = pacer.next(a.pts, a.soonest, i.hasNext() ? i.next().pts : -1, a.still, over);
                    if (what == SlowPacer.WAIT) return;
                    ready.poll();
                    boolean show = what == SlowPacer.SHOW;
                    Trace.log('P', a.pts, Clock.now(), ready.size(), show ? 1 : 0);
                    if (show) { codec.releaseOutputBuffer(a.index, System.nanoTime()); return; }
                    codec.releaseOutputBuffer(a.index, false);
                }
            }
        } catch (IllegalStateException e) { fail("present", e); }
    }

    private void fail(String where, Exception e) {
        if (!running || failed.getAndSet(true)) return;
        Log.w("AirCast", where + " stopped", e);
        events.failed();
    }

    void close() {
        running = false;
        present.quitSafely();
        feeder.interrupt();
        try { feeder.join(500); drain.join(500); present.join(500); } catch (InterruptedException ignored) { }
        try { codec.stop(); } catch (IllegalStateException ignored) { }
        codec.release();
        cb.quitSafely();
    }
}
