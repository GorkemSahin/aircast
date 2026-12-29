package local.aircast;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecList;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * The sound of a video whose picture SoftVideo makes. It also says which moment is being heard, counted from the samples
 * themselves: this TV's MediaPlayer was 3.5 seconds wrong about that with videos from an iPhone.
 */
final class SoftSound {
    private final MediaDataSource source;
    private final Edits edits;
    private final Thread thread = new Thread(this::run, "soft sound");
    private double target;
    private int wanted = 1;     // counts the seeks asked for
    private boolean playing, stopped;
    private AudioTrack track;   // a new one after each seek, so that its count of samples starts at 0
    private double from;        // the moment of its first sample
    private long written, soundFrames, playedAt;
    private int rate;
    private boolean told;

    SoftSound(MediaDataSource source, Edits edits, double start) { this.source = source; this.edits = edits; target = start; thread.start(); }

    static boolean plays(MediaFormat f) {
        return f.getString(MediaFormat.KEY_MIME).startsWith("audio/") && new MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(f) != null;
    }

    /** From 0, silent, to 1. */
    synchronized void volume(float v) { volume = v; if (track != null) track.setVolume(v); }
    private float volume = 1;

    synchronized void play() { playing = true; playedAt = System.nanoTime(); told = false; if (track != null) track.play(); }
    synchronized void pause() { playing = false; if (track != null) track.pause(); }
    synchronized void seek(double s) { target = s; wanted++; drop(); notifyAll(); }
    void stop() {
        synchronized (this) { stopped = true; notifyAll(); }
        try { thread.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    private void drop() { if (track != null) track.release(); track = null; }

    /** The moment being heard, or NaN when nothing is heard: not yet, no longer or not at all. */
    synchronized double position() {
        if (track == null || !playing) return Double.NaN;
        long taken = track.getPlaybackHeadPosition() & 0xffffffffL, now = System.nanoTime();
        if (taken == 0) return Double.NaN;
        AudioTimestamp t = new AudioTimestamp();
        double heard = taken - .08 * rate;   // what the mixer took is heard a little later; only for when the exact answer is missing
        boolean exact = track.getTimestamp(t) && t.nanoTime > playedAt;
        double e = t.framePosition + (now - t.nanoTime) / 1e9 * rate;
        if (exact && e <= taken + .02 * rate && e > taken - .7 * rate) heard = e; else exact = false;
        if (!told && now - playedAt > 1_000_000_000L) {
            told = true;
            Log.i("AirCast", String.format(Locale.ROOT, "soft sound: from %.3f, taken %.3f, heard %.3f%s, played for %.3f", from, taken / (double) rate, heard / rate, exact ? "" : " (guess)", (now - playedAt) / 1e9));
        }
        if (heard <= 0 || heard >= soundFrames && soundFrames > 0) return Double.NaN;
        return from + heard / rate;
    }

    private void run() {
        MediaExtractor e = new MediaExtractor();
        MediaCodec c = null;
        try {
            e.setDataSource(source);
            MediaFormat f = null;
            for (int i = 0; i < e.getTrackCount() && f == null; i++) if (plays(e.getTrackFormat(i))) { f = e.getTrackFormat(i); e.selectTrack(i); }
            if (f == null) return;
            Log.i("AirCast", "soft sound: " + f.getString(MediaFormat.KEY_MIME) + " " + f.getInteger(MediaFormat.KEY_SAMPLE_RATE) + " Hz, " + f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) + " channels");
            // The encoder puts some samples before the first real one. Android's decoder can leave them out, but then its times
            // are up to 0.07 s late. So it keeps them, and they are taken off here.
            double early = f.containsKey("encoder-delay") ? f.getInteger("encoder-delay") / (double) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 0;
            Double cut = f.containsKey("track-id") ? edits.skip.get(f.getInteger("track-id")) : null;
            if (cut != null) early = cut;   // the same and exact, with anything else that was cut off
            f.setInteger("encoder-delay", 0);
            f.setInteger("encoder-padding", 0);
            MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
            int have = 0, channels = 0, hz = 0;
            double at = 0;
            boolean fedAll = false, all = false;
            while (true) {
                boolean jump = false;
                synchronized (this) {
                    while (!stopped && have == wanted && all) wait();
                    if (stopped) return;
                    if (have != wanted) { have = wanted; at = target; jump = true; }
                }
                if (jump) {
                    fedAll = all = false;
                    // flushing a decoder that has not given anything yet can lose its settings
                    if (c != null && hz > 0) c.flush();
                    else {
                        if (c != null) c.release();
                        c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
                        c.configure(f, null, null, 0);
                        c.start();
                    }
                    e.seekTo((long) (Math.max(0, at + early - .1) * 1e6),   // the first samples after a jump are not clean yet
                            MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                }
                int i = fedAll ? -1 : c.dequeueInputBuffer(0);
                if (i >= 0) {
                    int n = e.readSampleData(c.getInputBuffer(i), 0);
                    fedAll = n < 0;
                    c.queueInputBuffer(i, 0, Math.max(n, 0), fedAll ? 0 : e.getSampleTime(), fedAll ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    if (!fedAll) e.advance();
                }
                int o = c.dequeueOutputBuffer(b, 5000);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    hz = c.getOutputFormat().getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    channels = c.getOutputFormat().getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                }
                if (o < 0) continue;
                int frame = 2 * channels, n = b.size / frame;
                double pts = b.presentationTimeUs / 1e6 - early;
                int skip = (int) Math.max(0, Math.round((at - pts) * hz));
                if (n > skip) {
                    ByteBuffer d = c.getOutputBuffer(o);
                    d.position(b.offset + skip * frame);
                    d.limit(b.offset + n * frame);
                    double gap = begin(have, pts + (double) skip / hz, hz, channels);
                    if (gap > .03) write(have, ByteBuffer.allocateDirect((int) (Math.min(gap, 10) * hz) * frame), frame);
                    write(have, d, frame);
                }
                c.releaseOutputBuffer(o, false);
                if ((b.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    synchronized (this) { if (have == wanted) soundFrames = written; }
                    // the mixer waits for a full buffer before it begins, so a short rest would never be heard
                    if (hz > 0) write(have, ByteBuffer.allocateDirect(hz * frame), frame);
                    all = true;
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception x) { Log.w("AirCast", "soft sound: " + x);
        } finally {
            if (c != null) c.release();
            e.release();
            synchronized (this) { drop(); }
        }
    }

    /** Opens the output with the first samples; later says how much is missing before these. */
    private synchronized double begin(int have, double pts, int hz, int channels) {
        if (have != wanted) return 0;
        if (track != null) {
            double gap = pts - (from + (double) written / hz);
            if (Math.abs(gap) > .03) Log.w("AirCast", String.format(Locale.ROOT, "soft sound: at %.3f instead of %.3f", pts, pts - gap));
            return gap;
        }
        int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : channels == 4 ? AudioFormat.CHANNEL_OUT_QUAD : AudioFormat.CHANNEL_OUT_5POINT1;
        int least = AudioTrack.getMinBufferSize(hz, mask, AudioFormat.ENCODING_PCM_16BIT);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(hz).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(Math.max(least, hz * 2 * channels * 3 / 10)).build();
        track.setVolume(volume);
        rate = hz;
        from = pts;
        written = soundFrames = 0;
        if (playing) { playedAt = System.nanoTime(); track.play(); }
        return 0;
    }

    private void write(int have, ByteBuffer d, int frame) throws InterruptedException {
        while (d.hasRemaining()) {
            synchronized (this) {
                if (stopped || have != wanted || track == null) return;
                int n = track.write(d, d.remaining(), AudioTrack.WRITE_NON_BLOCKING);
                if (n < 0) throw new IllegalStateException("output " + n);
                written += n / frame;
                if (d.hasRemaining()) wait(10);
            }
        }
    }
}
