package local.aircast;

import android.media.MediaDataSource;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Where a video really starts. A trimmed video can still hold what was cut off, with a note (an "edit list") that says how
 * much to leave out. Android 9 obeys it for the sound but not for the picture, so the two came apart by seconds.
 */
final class Edits {
    /** Seconds to leave out at the start of a track, by its number in the file. Below 0: the track starts later. */
    final Map<Integer, Double> skip = new HashMap<>();
    /** Length of the video as it should be shown, in seconds; 0 if not known. */
    double duration;

    private long movieScale, trackScale;
    private int track;

    static Edits read(MediaDataSource s) {
        Edits e = new Edits();
        try {
            byte[] h = new byte[16];
            for (long at = 0; s.readAt(at, h, 0, 16) == 16; ) {
                ByteBuffer b = ByteBuffer.wrap(h);
                long n = b.getInt() & 0xffffffffL;
                int type = b.getInt();
                if (n == 1) n = b.getLong();
                if (type == 0x6d6f6f76 && n < 32 << 20) {   // moov
                    byte[] all = new byte[(int) n];
                    for (int got = 0; got < n; ) { int r = s.readAt(at + got, all, got, (int) n - got); if (r <= 0) return e; got += r; }
                    e.walk(ByteBuffer.wrap(all), 8, all.length);
                    break;
                }
                if (n < 8) break;
                at += n;
            }
        } catch (IOException | RuntimeException x) { Log.w("AirCast", "cannot read the edits: " + x); }
        Log.i("AirCast", String.format(Locale.ROOT, "to skip at the start: %s, length %.3f", e.skip, e.duration));
        return e;
    }

    double skip(int track) { Double d = skip.get(track); return d == null ? 0 : d; }

    private void walk(ByteBuffer b, int from, int to) {
        for (int at = from, n; at + 8 <= to; at += n) {
            n = b.getInt(at);
            if (n < 8 || n > to - at) return;
            int type = b.getInt(at + 4), p = at + 8;
            boolean big = n > 8 && b.get(p) == 1;
            switch (type) {
                case 0x7472616b: track = 0; trackScale = 0; edits = null; walk(b, p, at + n); note(); break;   // trak
                case 0x6d646961: case 0x65647473: walk(b, p, at + n); break;   // mdia, edts
                case 0x6d766864: movieScale = b.getInt(p + (big ? 20 : 12)); if (movieScale > 0) duration = (big ? b.getLong(p + 24) : b.getInt(p + 16) & 0xffffffffL) / (double) movieScale; break;   // mvhd
                case 0x746b6864: track = b.getInt(p + (big ? 20 : 12)); break;   // tkhd
                case 0x6d646864: trackScale = b.getInt(p + (big ? 20 : 12)); break;   // mdhd
                case 0x656c7374: {   // elst
                    int count = Math.min(b.getInt(p + 4), 16), q = p + 8;
                    edits = new long[2];
                    for (int i = 0; i < count; i++, q += big ? 20 : 12) {
                        long length = big ? b.getLong(q) : b.getInt(q) & 0xffffffffL, start = big ? b.getLong(q + 8) : b.getInt(q + 4);
                        if (start < 0) { edits[0] += length; continue; }   // nothing for a while
                        edits[1] = start;
                        break;   // later cuts inside the video are not handled
                    }
                }
            }
        }
    }
    private long[] edits;
    private void note() {
        if (edits != null && track > 0 && trackScale > 0 && movieScale > 0) skip.put(track, edits[1] / (double) trackScale - edits[0] / (double) movieScale);
    }
}
