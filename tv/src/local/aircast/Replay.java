package local.aircast;

import android.os.Process;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FileInputStream;

/** For testing without a phone: plays a stream made by tools/make_replay.swift as if a phone sent it, with the same delays. */
final class Replay extends Thread {
    private final Receiver to;
    private final String file;
    private volatile boolean running = true;

    Replay(Receiver to, String file) { super("replay"); this.to = to; this.file = file; }

    @Override public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 1 << 20))) {
            Thread.sleep(2000);
            Log.i("AirCast", "replay begins");
            to.onMirror(true);
            to.onSize(1920, 1080, 1920, 1080);
            long shift = 0;
            while (running) {
                int kind;
                try { kind = in.readUnsignedByte(); } catch (EOFException e) { break; }
                long pts = in.readLong(), at = in.readLong();
                byte[] b = new byte[in.readInt()];
                in.readFully(b);
                if (shift == 0) shift = Clock.now() - at;
                long ms = (at + shift - Clock.now()) / 1000;
                if (ms > 0) Thread.sleep(ms);
                to.onAlive();
                if (kind == 'V') to.onVideo(b, pts, Clock.now(), false); else to.onAudio(b, pts, Clock.now(), 8);
            }
            Thread.sleep(1000);
        } catch (Exception e) { Log.w("AirCast", "replay", e); }
        to.onMirror(false);
        Log.i("AirCast", "replay ended");
    }

    void end() {
        running = false;
        interrupt();
        try { join(2000); } catch (InterruptedException ignored) { }
    }
}
