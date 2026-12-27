package local.aircast;

import android.media.MediaDataSource;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Reads a video file ahead over several connections and keeps it in a temporary file.
 * Android's own reader starts again at every seek, and a film whose index is at the end needs at least two.
 */
final class CachedSource extends MediaDataSource {
    private static final int BLOCK = 1 << 20, THREADS = 3, AHEAD = 96, TIMEOUT = 15_000;
    private static final long MOST = 3L << 30, KEEP_FREE = 300L << 20;
    private final URL url;
    private final File file;
    private final RandomAccessFile store;
    private final long size;
    private final int[] filled;
    private final boolean[] busy;
    private long at;
    private int errors;
    private boolean closed;
    private final long began = System.nanoTime();

    /** Null if the server cannot send parts of the file, or the file does not fit here. Waits for the server. */
    static CachedSource open(String address, File dir) {
        try {
            URL u = new URL(address);
            HttpURLConnection c = ask(u, 0, 1);
            String r = c.getHeaderField("Content-Range"), type = c.getContentType();
            int code = c.getResponseCode();
            c.disconnect();
            if (code != 206 || r == null || r.indexOf('/') < 0 || type != null && type.toLowerCase().contains("mpegurl")) return null;
            long n = Long.parseLong(r.substring(r.indexOf('/') + 1).trim());
            if (n <= 0 || n > MOST || n > dir.getUsableSpace() - KEEP_FREE) return null;
            return new CachedSource(u, n, dir);
        } catch (IOException | RuntimeException e) {
            Log.i("AirCast", "no read-ahead: " + e.getClass().getSimpleName());   // the text of the error could hold the address
            return null;
        }
    }

    private static HttpURLConnection ask(URL u, long from, long to) throws IOException {
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setConnectTimeout(TIMEOUT);
        c.setReadTimeout(TIMEOUT);
        c.setRequestProperty("Range", "bytes=" + from + "-" + to);
        c.setRequestProperty("Accept-Encoding", "identity");
        return c;
    }

    private CachedSource(URL u, long n, File dir) throws IOException {
        url = u;
        size = n;
        file = File.createTempFile("video", null, dir);
        store = new RandomAccessFile(file, "rw");
        if (!file.delete()) Log.w("AirCast", "the temporary file stays");   // it lives on until it is closed
        filled = new int[(int) ((n + BLOCK - 1) / BLOCK)];
        busy = new boolean[filled.length];
        for (int i = 0; i < THREADS; i++) new Thread(this::fetch, "read ahead").start();
        Log.i("AirCast", "reads ahead, " + n / 1000 + " kB");
    }

    private int length(int block) { return (int) Math.min(BLOCK, size - (long) block * BLOCK); }

    /** The first missing block from the place that is being read. */
    private int next() {
        int from = (int) (at / BLOCK);
        for (int i = from; i < Math.min(filled.length, from + AHEAD); i++) if (!busy[i] && filled[i] < length(i)) return i;
        return -1;
    }

    private void fetch() {
        byte[] b = new byte[65536];
        while (true) {
            int k;
            long from;
            synchronized (this) {
                while (!closed && (k = next()) < 0) try { wait(); } catch (InterruptedException e) { return; }
                if (closed) return;
                k = next();
                busy[k] = true;
                from = (long) k * BLOCK + filled[k];
            }
            HttpURLConnection c = null;
            boolean ok = false;
            try {
                c = ask(url, from, (long) k * BLOCK + length(k) - 1);
                if (c.getResponseCode() != 206) throw new IOException("answer " + c.getResponseCode());
                try (InputStream in = c.getInputStream()) {
                    for (int n; (n = in.read(b)) > 0; ) synchronized (this) {
                        if (closed) return;
                        n = Math.min(n, length(k) - filled[k]);
                        store.seek((long) k * BLOCK + filled[k]);
                        store.write(b, 0, n);
                        filled[k] += n;
                        notifyAll();
                    }
                }
                ok = true;
            } catch (IOException | RuntimeException e) {
                Log.w("AirCast", "read ahead: " + e.getClass().getSimpleName());
                if (c != null) c.disconnect();
            } finally {
                synchronized (this) {
                    busy[k] = false;
                    errors = ok ? 0 : errors + 1;
                    notifyAll();
                }
            }
            if (!ok) try { Thread.sleep(300); } catch (InterruptedException e) { return; }
            else done();
        }
    }

    private synchronized void done() {
        long sum = 0;
        for (int f : filled) sum += f;
        if (sum == size && !closed) Log.i("AirCast", "whole video is here after " + (System.nanoTime() - began) / 1_000_000 + " ms");
    }

    @Override public synchronized int readAt(long position, byte[] buffer, int offset, int n) throws IOException {
        if (position >= size) return -1;
        if (n == 0) return 0;
        int k = (int) (position / BLOCK), in = (int) (position % BLOCK);
        at = position;
        notifyAll();
        while (!closed && filled[k] <= in) {
            if (errors > 12) throw new IOException("the server does not answer");
            try { wait(1000); } catch (InterruptedException e) { throw new IOException("interrupted"); }
        }
        if (closed) throw new IOException("closed");
        store.seek(position);
        int got = store.read(buffer, offset, Math.min(n, filled[k] - in));
        return got;
    }
    @Override public long getSize() { return size; }
    /** The readers call this when they are done. There are several, one after the other, so it does nothing. */
    @Override public void close() { }
    synchronized void end() {
        if (closed) return;
        closed = true;
        notifyAll();
        try { store.close(); } catch (IOException ignored) { }
    }
}
