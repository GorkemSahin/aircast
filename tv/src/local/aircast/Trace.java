package local.aircast;

import android.util.Log;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;

/** Writes times and sizes of packets to a file, for tools/trace.py. It never holds picture or sound. Off unless asked for. */
final class Trace {
    static volatile Trace on;
    private final BufferedWriter out;
    private int lines;

    Trace(File f) throws IOException {
        out = new BufferedWriter(new FileWriter(f), 1 << 16);
        Log.i("AirCast", "trace " + f);
    }

    /**
     * V: video arrived (phone time, TV time, bytes, key). A: sound arrived (phone time, TV time, bytes).
     * D: decoded. P: handed to the screen, last number 1, or dropped, 0. R: on screen. S: size. All times in microseconds.
     */
    static void log(char kind, long a, long b, long c, long d) {
        Trace t = on;
        if (t != null) t.write(kind + "," + a + "," + b + "," + c + "," + d + "\n");
    }

    private synchronized void write(String s) {
        try { out.write(s); if (++lines % 500 == 0) out.flush(); } catch (IOException ignored) { }
    }

    synchronized void flush() { try { out.flush(); } catch (IOException ignored) { } }
}
