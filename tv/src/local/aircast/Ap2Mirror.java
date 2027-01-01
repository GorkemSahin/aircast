package local.aircast;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Mirroring inside an AirPlay 2 session: the picture over TCP, the sound over UDP, both sealed with keys from the pairing. */
final class Ap2Mirror implements Closeable {
    /** Where picture and sound go. Times are the sender's, in microseconds. */
    interface Sink {
        void mirror(boolean on, Runnable hangUp);
        void size(int sourceW, int sourceH, int w, int h);
        void video(byte[] annexB, long senderUs, long arrivedUs);
        void audio(byte[] b, long senderUs, long arrivedUs, int kind);
        void alive();
        /** The sender is connected, but sends an empty picture. Comes again with false when there is something to see. */
        void blank(boolean on);
        /** From -30, almost silent, to 0, full. -144 is muted. */
        void volume(float db);
    }

    private final Sink sink;
    private final Ap2Server.Log log;
    private final byte[] secret;
    private final Runnable hangUp;
    private final List<Closeable> open = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean closed;
    private boolean on;
    /** The streams of pictures that the sender has not ended. The last one is shown. */
    private final List<Picture> pictures = new ArrayList<>();
    /** Held while a picture goes to the sink, so that two streams cannot mix. */
    private final Object feed = new Object();
    /** The sink was told that the picture is empty. Used with feed held. */
    private boolean blank;

    Ap2Mirror(Sink sink, Ap2Server.Log log, byte[] secret, Runnable hangUp) { this.sink = sink; this.log = log; this.secret = secret; this.hangUp = hangUp; }

    private static long now() { return System.nanoTime() / 1000; }
    private static final long FROM_1900 = 2_208_988_800L;
    /** Seconds and their 2^32nd parts. The sound's count of seconds has the years from 1900 to 1970 added, the picture's has not. */
    private static long micros(long ntp) { return ((ntp >>> 32) - ((ntp >>> 32) >= FROM_1900 ? FROM_1900 : 0)) * 1_000_000 + ((ntp & 0xffffffffL) * 1_000_000 >>> 32); }

    private interface Work { void run() throws Exception; }
    private synchronized Thread start(String name, Work w) {
        Thread t = new Thread(() -> { try { w.run(); } catch (Exception e) { if (!closed) log.line(name + " ends: " + e); } }, name);
        threads.add(t);
        t.start();
        return t;
    }
    private static void join(Thread t) {
        if (t != null && t != Thread.currentThread()) try { t.join(4000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
    private synchronized <T extends Closeable> T keep(T c) throws IOException { if (closed) c.close(); open.add(c); return c; }

    // ---- the picture ----

    /** @param number what we call this stream: see endVideo() */
    int video(Map<?, ?> stream, long number) throws IOException {
        String id = Long.toUnsignedString(((Number) stream.get("streamConnectionID")).longValue());
        ServerSocket s = keep(new ServerSocket(0));
        Picture p = new Picture(id, number, s);
        synchronized (this) {   // or it could begin after close() has ended it
            if (closed) throw new IOException("the session is over");
            pictures.add(p);
            if (!on) { on = true; sink.mirror(true, hangUp); }
            p.thread = start("mirror", p::run);
        }
        return s.getLocalPort();
    }

    /** The sender ends one stream of pictures, or all of them if number is less than 0. The session goes on, with its clock and sound:
     *  a Mac may change from a window to the whole screen, and start the new stream before or after it ends the old one. */
    void endVideo(long number) {
        List<Picture> gone = new ArrayList<>();
        synchronized (this) {
            for (Picture p : pictures) if (number < 0 || p.number == number) gone.add(p);
            pictures.removeAll(gone);
        }
        for (Picture p : gone) p.close();
        for (Picture p : gone) join(p.thread);
        synchronized (this) {
            log.line("stream " + (number < 0 ? "of every number" : "" + number) + " ended, " + pictures.size() + " left");
            if (closed || !on || !pictures.isEmpty()) return;
            on = false;
            sink.mirror(false, null);
        }
        synchronized (feed) { blank = false; }   // what comes next is judged anew
    }

    /** There is a stream of pictures. */
    synchronized boolean showing() { return on; }
    private synchronized boolean last(Picture p) { return !pictures.isEmpty() && pictures.get(pictures.size() - 1) == p; }

    /** Call it now and then. An empty picture is otherwise taken for a failed connection. */
    void check() {
        Picture p;
        synchronized (this) { p = pictures.isEmpty() ? null : pictures.get(pictures.size() - 1); }
        if (p != null) p.check();
    }

    /** One stream of pictures. A phone ends it when an app plays a video, and starts another in the same session: with a new number, so with a new key. */
    private final class Picture {
        /** A black 1080p picture has 484 bytes, and its repetitions about 97. The smallest real one seen is far above this. */
        private static final int EMPTY_BYTES = 4000, EMPTY_US = 4_000_000, REPORT_US = 10_000_000;
        private final String id;
        private final long number;
        private final ServerSocket door;
        private volatile Socket line;
        private volatile Thread thread;
        Picture(String id, long number, ServerSocket door) { this.id = id; this.number = number; this.door = door; }

        void run() throws Exception {
            try (Socket c = keep(door.accept())) {
                line = c;
                log.line("mirror connected");
                read(new DataInputStream(new java.io.BufferedInputStream(c.getInputStream(), 1 << 18)));
            } finally { report(now()); }
        }
        void close() {
            try { door.close(); } catch (IOException ignored) { }
            Socket c = line;
            if (c != null) try { c.close(); } catch (IOException ignored) { }
        }

        // What came, for the log. Without it nobody can tell a black picture from a lost one afterwards.
        private final int[] kinds = new int[256];
        private long from, bytes;
        private int count, biggest, shut;
        private void report(long now) {
            if (count > 0) log.line("stream " + number + ": " + count + " pictures in " + (now - from) / 100_000 / 10.0 + " s, " + bytes / 1000 + " kB, the biggest " + biggest + " bytes" + (shut > 0 ? ", " + shut + " DID NOT OPEN" : ""));
            from = now;
            bytes = count = biggest = shut = 0;
        }

        /** Since when nothing but an empty picture came; 0 if there is something to see, or nothing came yet. Used with feed held. */
        private long emptySince;
        private boolean began;
        private void look(int size, boolean key) {
            if (size >= EMPTY_BYTES) {
                emptySince = 0;
                if (blank) { blank = false; log.line("the picture is not empty any more"); sink.blank(false); }
            } else if ((key || !began) && emptySince == 0) emptySince = now();
            began = true;
        }
        void check() {
            synchronized (feed) {
                if (blank || !last(this) || emptySince == 0 || now() - emptySince < EMPTY_US) return;
                blank = true;
                log.line("THE PICTURE IS EMPTY: the sender is connected, but shows nothing");
                sink.blank(true);
            }
        }

        private byte[] key;
        private boolean headed;   // the header is part of what the seal covers

        private byte[] open(byte[] head, byte[] b, long n) throws GeneralSecurityException {
            if (key != null) return Hap.chacha(false, key, Hap.nonce(n), headed ? head : null, b, 0, b.length);
            for (String dir : new String[] {"Output", "Input"}) for (boolean h : new boolean[] {true, false}) try {
                byte[] k = Hap.derive(secret, "DataStream-Salt" + id, "DataStream-" + dir + "-Encryption-Key"), r = Hap.chacha(false, k, Hap.nonce(n), h ? head : null, b, 0, b.length);
                key = k;
                headed = h;
                log.line("the picture opens with the " + dir + " key" + (h ? ", header covered" : ""));
                return r;
            } catch (GeneralSecurityException ignored) { }
            throw new GeneralSecurityException("no key opens the picture");
        }

        void read(DataInputStream in) throws Exception {
            byte[] head = new byte[128], config = null;
            long sealed = 0;
            int seen = 0;
            while (true) {
                in.readFully(head);
                long at = now();
                ByteBuffer h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
                int n = h.getInt(0), kind = head[4] & 0xff;
                if (n < 0 || n > 16 << 20) throw new IOException("a picture of " + n + " bytes");
                byte[] b = new byte[n];
                in.readFully(b);
                if (kinds[kind]++ == 0 | seen++ < 6 || kind == 1) log.line("mirror: kind " + kind + ", " + n + " bytes, header " + Hap.hex(head, kind == 1 ? 64 : 24) + (kind == 0 ? "" : ", " + Hap.hex(b, 48)));
                sink.alive();
                if (from == 0) from = at;
                if (at - from > REPORT_US) report(at);
                long us = micros(h.getLong(8));
                if (kind == 1) {
                    config = config(b);
                    synchronized (feed) { if (last(this)) sink.size((int) h.getFloat(40), (int) h.getFloat(44), (int) h.getFloat(56), (int) h.getFloat(60)); }
                } else if (kind == 0) {
                    byte[] p;
                    count++;
                    bytes += n;
                    biggest = Math.max(biggest, n);
                    try { p = open(head, b, sealed); }
                    catch (GeneralSecurityException e) { if (shut++ == 0) log.line("picture " + sealed + ": " + e); if (key == null && seen > 60) throw e; sealed++; continue; }
                    sealed++;
                    if (!marks(p)) { log.line("not H.264: " + Hap.hex(p, 24)); continue; }
                    if (config != null) { p = Hap.join(config, p); config = null; }
                    synchronized (feed) {
                        if (!last(this)) continue;   // a newer stream has the screen
                        sink.video(p, us, at);
                        look(n, head[5] == 0x10);
                    }
                }
            }
        }
    }

    /** From "avcC" to the form the TV's decoder takes. */
    private byte[] config(byte[] b) {
        if (b.length < 12 || b[0] != 1) { log.line("no H.264 header: " + Hap.hex(b, 64)); return null; }
        byte[] mark = {0, 0, 0, 1}, all = new byte[0];
        int at = 5;
        for (int set = 0; set < 2; set++) {
            int count = b[at++] & (set == 0 ? 0x1f : 0xff);
            for (int i = 0; i < count; i++) {
                int n = (b[at] & 0xff) << 8 | b[at + 1] & 0xff;
                all = Hap.join(all, mark, Arrays.copyOfRange(b, at + 2, at + 2 + n));
                at += 2 + n;
            }
        }
        return all;
    }

    /** Writes start marks where the lengths of the parts were. */
    private static boolean marks(byte[] b) {
        ByteBuffer w = ByteBuffer.wrap(b);
        int at = 0;
        while (at + 4 < b.length) {
            int n = w.getInt(at);
            if (n <= 0 || n > b.length - at - 4 || b[at + 4] < 0) return false;
            w.putInt(at, 1);
            at += 4 + n;
        }
        return at == b.length;
    }

    // ---- the sound ----

    /** How a sound packet is sealed: found with the first one, by trying what is possible. */
    private static final class Seal {
        final byte[] key;
        final int covered, nonce;   // covered 0: bytes 4 to 11 of the header, 1: all 12, 2: nothing. nonce 0: at the end of the packet, 1: its number
        Seal(byte[] key, int covered, int nonce) { this.key = key; this.covered = covered; this.nonce = nonce; }
        byte[] open(byte[] b, int n) throws GeneralSecurityException {
            byte[] c = new byte[12];
            if (nonce == 0) System.arraycopy(b, n - 8, c, 4, 8); else { c[4] = b[3]; c[5] = b[2]; }
            return Hap.chacha(false, key, c, covered == 2 ? null : Arrays.copyOfRange(b, covered == 0 ? 4 : 0, 12), b, 12, n - (nonce == 0 ? 20 : 12));
        }
        @Override public String toString() { return "covered " + covered + ", nonce " + nonce; }
    }
    private Seal find(byte[] b, int n, byte[] shk, String id) {
        List<byte[]> keys = new ArrayList<>();
        if (shk != null) keys.add(shk);
        if (id != null) for (String dir : new String[] {"Output", "Input"}) keys.add(Hap.derive(secret, "DataStream-Salt" + id, "DataStream-" + dir + "-Encryption-Key"));
        for (int k = 0; k < keys.size(); k++) for (int c = 0; c < 3; c++) for (int m = 0; m < 2; m++) {
            Seal s = new Seal(keys.get(k), c, m);
            try { s.open(b, n); log.line("the sound opens with key " + k + " of " + keys.size() + ", " + s); return s; } catch (GeneralSecurityException ignored) { }
        }
        return null;
    }

    private volatile long syncRtp, syncUs;
    private volatile boolean synced;

    /** Adds the ports to "answer". */
    void audio(Map<?, ?> stream, Map<String, Object> answer) throws IOException {
        byte[] shk = (byte[]) stream.get("shk");
        String id = stream.get("streamConnectionID") instanceof Number ? Long.toUnsignedString(((Number) stream.get("streamConnectionID")).longValue()) : null;
        int ct = stream.get("ct") instanceof Number ? ((Number) stream.get("ct")).intValue() : 0, rate = stream.get("sr") instanceof Number ? ((Number) stream.get("sr")).intValue() : 44100;
        synced = false;   // a phone ends the sound when it is quiet and starts it anew later
        DatagramSocket data = keep(new DatagramSocket(0)), control = keep(new DatagramSocket(0));
        answer.put("dataPort", (long) data.getLocalPort());
        answer.put("controlPort", (long) control.getLocalPort());
        start("mirror sound", () -> {
            byte[] b = new byte[4096];
            int seen = 0, last = -1;
            Seal seal = null;
            while (!closed) {
                DatagramPacket p = new DatagramPacket(b, b.length);
                data.receive(p);
                long at = now();
                int n = p.getLength(), seq = (b[2] & 0xff) << 8 | b[3] & 0xff;
                if (seen++ < 3) log.line("mirror sound: " + n + " bytes, kind " + ct + ", " + Hap.hex(b, 16));
                if (n < 12 + 17 || last >= 0 && (short) (seq - last) <= 0) continue;   // too short, or came twice
                last = seq;
                long rtp = ByteBuffer.wrap(b).getInt(4) & 0xffffffffL;
                if (!synced) continue;
                if (seal == null) seal = find(b, n, shk, id);
                if (seal == null) { if (seen < 10) log.line("no key opens the sound: " + Hap.hex(b, n)); continue; }
                byte[] sound;
                try { sound = seal.open(b, n); }
                catch (GeneralSecurityException e) { if (seen < 10) log.line("sound does not open: " + e); continue; }
                sink.audio(sound, syncUs + (int) (rtp - syncRtp) * 1_000_000L / rate, at, ct);
            }
        });
        start("mirror sound clock", () -> {
            byte[] b = new byte[256];
            int seen = 0;
            while (!closed) {
                DatagramPacket p = new DatagramPacket(b, b.length);
                control.receive(p);
                int kind = b[1] & 0x7f;
                if (seen++ < 4) log.line("sound clock: " + Hap.hex(b, p.getLength()));
                ByteBuffer w = ByteBuffer.wrap(b);
                if (kind == 0x54 && p.getLength() >= 20) { syncRtp = w.getInt(4) & 0xffffffffL; syncUs = micros(w.getLong(8)); synced = true; }
                else if (kind == 0x57 && p.getLength() >= 28) { syncRtp = w.getInt(4) & 0xffffffffL; syncUs = w.getLong(8) / 1000; synced = true; }
            }
        });
    }

    /** Asks the sender for the time now and then, as it expects. The answers are not needed: see Clock. */
    int time(InetAddress sender, int port) throws IOException {
        DatagramSocket s = keep(new DatagramSocket(0));
        start("mirror time", () -> {
            byte[] b = new byte[128];
            s.setSoTimeout(3000);
            SocketAddress to = new InetSocketAddress(sender, port);
            int seen = 0;
            for (long next = 0; !closed; ) {
                if (port > 0 && System.nanoTime() >= next) {
                    ByteBuffer q = ByteBuffer.allocate(32);
                    q.putInt(0x80d20007);
                    long t = System.nanoTime();
                    q.putLong(24, t / 1_000_000_000L << 32 | (t % 1_000_000_000L << 32) / 1_000_000_000L);
                    s.send(new DatagramPacket(q.array(), 32, to));
                    next = System.nanoTime() + 2_900_000_000L;
                }
                DatagramPacket p = new DatagramPacket(b, b.length);
                try { s.receive(p); } catch (java.net.SocketTimeoutException e) { continue; }
                if (seen++ < 2) log.line("time: " + Hap.hex(b, p.getLength()));
            }
        });
        return s.getLocalPort();
    }

    @Override public void close() {
        List<Thread> all;
        synchronized (this) {
            if (closed) return;
            closed = true;
            for (Closeable c : open) try { c.close(); } catch (IOException ignored) { }
            all = new ArrayList<>(threads);
        }
        for (Thread t : all) join(t);
        synchronized (this) {
            if (!on) return;
            on = false;
            sink.mirror(false, null);
        }
    }
}
