package local.aircast;

/** Converts phone times to TV times, using the frame that recently came over the fastest. */
final class Clock {
    private static final int WINDOW = 300;
    private long best = Long.MAX_VALUE, next = Long.MAX_VALUE;
    private int count;
    /** No frame is meant to be on screen later than this after its fastest arrival. */
    volatile long limit = Long.MAX_VALUE;
    /** How long after its fastest arrival a frame is on screen, in microseconds. Sound is held back by the same amount. */
    volatile long videoDelay;

    static long now() { return System.nanoTime() / 1000; }

    synchronized void sample(long phoneUs, long arrivedUs) {
        long d = arrivedUs - phoneUs;
        next = Math.min(next, d);
        best = Math.min(best, d);
        if (++count % WINDOW == 0) { best = next; next = Long.MAX_VALUE; }
    }

    synchronized boolean ready() { return best != Long.MAX_VALUE; }
    synchronized long toTv(long phoneUs) { return phoneUs + best; }

    void shown(long phoneUs, long tvUs) {
        if (!ready()) return;
        long d = tvUs - toTv(phoneUs);
        if (d > limit + 100_000) return;   // a frame that the decoder kept back
        videoDelay = videoDelay == 0 ? d : videoDelay + (d - videoDelay) / 32;
    }
}
