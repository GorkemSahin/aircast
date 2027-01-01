package local.aircast;

import static local.aircast.BPlist.map;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Plays the sender's part, to test the receiver without a Mac's or iPhone's own AirPlay.
 *  Ap2Client HOST PORT video.mp4 [seconds]     HOST "self" starts a receiver without a screen here.
 *  Ap2Client self 0 modes                      checks a Mac that shows a window, starts black, and changes what it shows.
 *  Ap2Client self 0 resume                     checks that the picture comes back after a phone stopped mirroring to play a video. */
public final class Ap2Client {
    static int seq;
    static Wire wire;
    static byte[] pad(BigInteger i) { byte[] a = i.toByteArray(), p = new byte[384]; int s = a.length > 384 ? 1 : 0; System.arraycopy(a, s, p, 384 - (a.length - s), a.length - s); return p; }
    static byte[] raw(BigInteger i) { byte[] a = i.toByteArray(); return a[0] == 0 ? Arrays.copyOfRange(a, 1, a.length) : a; }

    static Wire.Message ask(String first, byte[] body, String... head) throws IOException {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("CSeq", "" + ++seq);
        for (int i = 0; i < head.length; i += 2) h.put(head[i], head[i + 1]);
        wire.write(first, h, body);
        Wire.Message m = wire.read();
        if (m == null) throw new EOFException("closed after " + first);
        System.out.println(first + " -> " + m.first + (m.body.length > 0 && m.body[0] == 'b' ? " " + BPlist.text(BPlist.read(m.body)) : ""));
        return m;
    }
    static void command(Map<String, Object> c) throws IOException {
        ask("POST /command HTTP/1.1", BPlist.write(map("params", map("data", BPlist.write(c)))), "X-Apple-StreamID", "1");
    }

    public static void main(String[] a) throws Exception {
        String host = a[0];
        int port = Integer.parseInt(a[1]);
        Ap2Server self = null;
        if (host.equals("self")) {
            self = new Ap2Server("Test", new byte[] {2, 3, 4, 5, 6, 7}, new byte[32], new Fake(), null, s -> System.out.println("    " + s));
            host = "127.0.0.1";
            port = self.port();
        }
        Socket s = new Socket(host, port);
        s.setSoTimeout(8000);
        wire = new Wire(new BufferedInputStream(s.getInputStream()), s.getOutputStream());
        if (ask("SETUP rtsp://x/1 RTSP/1.0", BPlist.write(map("a", 1L))).first.contains("200")) throw new IllegalStateException("set up without pairing");
        ask("GET /info RTSP/1.0", new byte[0]);

        BigInteger x = new BigInteger(1, Hap.random(32)), g = BigInteger.valueOf(5), A = g.modPow(x, Hap.N);
        Map<Integer, byte[]> t = Hap.tlv(ask("POST /pair-setup RTSP/1.0", Hap.tlv(Hap.METHOD, new byte[1], Hap.STATE, new byte[] {1}, Hap.FLAGS, new byte[] {Hap.TRANSIENT}), "X-Apple-HKP", "4").body);
        byte[] salt = t.get(Hap.SALT), user = "Pair-Setup".getBytes();
        BigInteger B = new BigInteger(1, t.get(Hap.PUBLIC_KEY)), k = new BigInteger(1, Hap.sha(pad(Hap.N), pad(g))), u = new BigInteger(1, Hap.sha(pad(A), pad(B))),
            px = new BigInteger(1, Hap.sha(salt, Hap.sha("Pair-Setup:3939".getBytes())));
        byte[] K = Hap.sha(raw(B.subtract(k.multiply(g.modPow(px, Hap.N))).mod(Hap.N).modPow(x.add(u.multiply(px)), Hap.N))), hn = Hap.sha(raw(Hap.N)), hg = Hap.sha(raw(g));
        for (int i = 0; i < 64; i++) hn[i] ^= hg[i];
        byte[] m1 = Hap.sha(hn, Hap.sha(user), salt, raw(A), raw(B), K);
        t = Hap.tlv(ask("POST /pair-setup RTSP/1.0", Hap.tlv(Hap.STATE, new byte[] {3}, Hap.PUBLIC_KEY, pad(A), Hap.PROOF, m1), "X-Apple-HKP", "4").body);
        if (!Arrays.equals(t.get(Hap.PROOF), Hap.sha(raw(A), m1, K))) throw new IllegalStateException("the receiver's proof is wrong");
        wire.seal(Hap.derive(K, "Control-Salt", "Control-Read-Encryption-Key"), Hap.derive(K, "Control-Salt", "Control-Write-Encryption-Key"));
        System.out.println("PAIRED");

        for (int kind = 0; kind < 4; kind++) {
            byte[] fp = {0x46, 0x50, 0x4c, 0x59, 3, 1, 1, 0, 0, 0, 0, 4, 2, 0, (byte) kind, (byte) 0xbb};
            System.out.println("fp-setup " + ask("POST /fp-setup RTSP/1.0", fp).body.length + " bytes, 142 wanted");
        }
        byte[] fp = new byte[164];
        byte[] start = {0x46, 0x50, 0x4c, 0x59, 3, 1, 3, 0, 0, 0, 0, (byte) 0x98};
        System.arraycopy(start, 0, fp, 0, 12);
        System.out.println("fp-setup " + ask("POST /fp-setup RTSP/1.0", fp).body.length + " bytes, 32 wanted");
        Map<?, ?> r = (Map<?, ?>) BPlist.read(ask("SETUP rtsp://x/1 RTSP/1.0", BPlist.write(map("timingProtocol", "PTP", "deviceID", "AA:BB:CC:DD:EE:FF", "name", "test"))).body);
        Socket es = new Socket(host, ((Long) r.get("eventPort")).intValue());
        Wire ev = new Wire(new BufferedInputStream(es.getInputStream()), es.getOutputStream());
        ev.seal(Hap.derive(K, "Events-Salt", "Events-Write-Encryption-Key"), Hap.derive(K, "Events-Salt", "Events-Read-Encryption-Key"));
        Thread et = new Thread(() -> { try {
            for (Wire.Message m; (m = ev.read()) != null; ) {
                Object o = BPlist.read((byte[]) ((Map<?, ?>) ((Map<?, ?>) BPlist.read(m.body)).get("params")).get("data"));
                String to = m.header("x-apple-streamid");   // a Mac drops reports without the number of the play queue's stream
                System.out.println((to == null ? "  EVENT WITHOUT A STREAM " : "  EVENT for " + to + " ") + BPlist.text(o));
                ev.write("RTSP/1.0 200 OK", map2("CSeq", m.header("cseq")), new byte[0]);
            }
        } catch (IOException e) { System.out.println("  events end " + e); } });
        et.setDaemon(true);
        et.start();
        if (a[2].equals("resume")) { try { resume(self, host, K); System.exit(0); } catch (Exception e) { e.printStackTrace(); System.exit(1); } }
        if (a[2].equals("modes")) { try { modes(self, host, K); System.exit(0); } catch (Exception e) { e.printStackTrace(); System.exit(1); } }
        if (a[2].endsWith(".bin")) { mirror(host, a[2], a.length > 3 ? Integer.parseInt(a[3]) : 15, K); System.exit(0); }
        ask("RECORD rtsp://x/1 RTSP/1.0", new byte[0]);
        ask("SETUP rtsp://x/1 RTSP/1.0", BPlist.write(map("streams", new ArrayList<>(Arrays.asList(map("type", 130L, "controlType", 1L, "clientTypeUUID", "A6B27562-B43A-4F2D-B75F-82391E250194"))))));

        HttpServer hs = HttpServer.create(new InetSocketAddress(0), 0);
        boolean web = a[2].startsWith("http");
        byte[] file = web ? new byte[1] : Files.readAllBytes(Paths.get(a[2]));
        hs.createContext("/v.mp4", e -> {
            String rg = e.getRequestHeaders().getFirst("Range");
            int from = 0, to = file.length - 1;
            if (rg != null) { String[] p = rg.substring(6).split("-"); from = Integer.parseInt(p[0]); if (p.length > 1) to = Math.min(to, Integer.parseInt(p[1])); }
            System.out.println("  video asked " + rg);
            e.getResponseHeaders().set("Content-Type", "video/mp4");
            e.getResponseHeaders().set("Accept-Ranges", "bytes");
            if (rg != null) e.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + to + "/" + file.length);
            e.sendResponseHeaders(rg == null ? 200 : 206, to - from + 1);
            try (OutputStream o = e.getResponseBody()) { o.write(file, from, to - from + 1); } catch (IOException ignored) { }
        });
        hs.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(z -> { Thread q = new Thread(z); q.setDaemon(true); return q; }));
        hs.start();
        String url = web ? a[2] : "http://" + s.getLocalAddress().getHostAddress() + ":" + hs.getAddress().getPort() + "/v.mp4";
        command(map("type", "insertPlayQueueItem", "item", map("uuid", "ITEM-1", "Content-Location", url, "mediaType", "file", "Start-Position", map("value", a.length > 5 ? Long.parseLong(a[5]) : 0L, "timescale", 1000L, "flags", 1L, "epoch", 0L))));
        if (System.getenv("PAUSED") == null) command(map("type", "setRate", "rate", 1.0));
        int secs = a.length > 3 ? Integer.parseInt(a[3]) : 3;
        boolean only = a.length > 4;   // any fifth word: just play
        for (int i = 0; i < secs; i++) {
            Thread.sleep(1000);
            if (only) { command(map("type", "playbackInfo", "kind", "request", "messageID", (long) i)); continue; }
            if (i % 3 == 1) command(map("type", "playbackInfo", "kind", "request", "messageID", (long) i));
            if (i == secs / 3) command(map("type", "setRate", "rate", 0.0));
            if (i == secs / 3 + 2) command(map("type", "setRate", "rate", 1.0));
            if (i == secs / 2 + 1) command(map("type", "seek", "kind", "request", "messageID", 99L, "time", map("value", 20000L, "timescale", 1000L, "flags", 1L, "epoch", 0L)));
        }
        ask("TEARDOWN rtsp://x/1 RTSP/1.0", new byte[0]);
        s.close();
        System.out.println("DONE");
        System.exit(0);
    }
    static Map<String, String> map2(String k, String v) { Map<String, String> m = new LinkedHashMap<>(); m.put(k, v); return m; }

    static final class Fake implements Ap2Server.Player {
        String st = "stopped"; Ap2Server.Listener l;
        public void load(String u, String url, double s, Ap2Server.Listener x) { l = x; st = "loading"; }
        public void rate(double r) { st = r > 0 ? "playing" : "paused"; l.state(st); }
        public void seek(double s) { }
        public double position() { return 1; }
        public double duration() { return 30; }
        public String state() { return st; }
        public void volume(float db) { }
        public void stop() { st = "stopped"; }
        public void refused() { }
    }

    static long features() throws IOException { return (Long) ((Map<?, ?>) BPlist.read(ask("GET /info RTSP/1.0", new byte[0]).body)).get("features"); }

    /** An iPhone ends the picture when an app plays a video, and starts it again in the same session with another number, so with another key. */
    static void resume(Ap2Server self, String host, byte[] K) throws Exception {
        java.util.concurrent.BlockingQueue<Integer> got = new java.util.concurrent.LinkedBlockingQueue<>();
        self.mirrors = new Ap2Mirror.Sink() {
            public void mirror(boolean on, Runnable hangUp) { }
            public void size(int sw, int sh, int w, int h) { }
            public void video(byte[] b, long at, long arrived) { got.add((int) b[5]); }
            public void audio(byte[] b, long at, long arrived, int kind) { }
            public void alive() { }
            public void blank(boolean on) { }
            public void volume(float db) { }
        };
        long videos = 1L << 33 | 1L << 34 | 1L << 49, all = features();
        if ((all & videos) != videos) throw new IllegalStateException("must be able to play videos");
        for (String os : new String[] {"macOS", "iPhone OS"}) {
            ask("SETUP rtsp://x/1 RTSP/1.0", BPlist.write(map("isScreenMirroringSession", true, "timingProtocol", "NTP", "osName", os)));
            if (features() != (os.equals("macOS") ? all : all & ~videos)) throw new IllegalStateException("wrong features while " + os + " mirrors");
        }
        for (int i = 1; i <= 3; i++) {
            long id = 0xF234567890ABCDEFL + i;
            byte[] key = Hap.derive(K, "DataStream-Salt" + Long.toUnsignedString(id), "DataStream-Output-Encryption-Key"), picture = {0, 0, 0, 2, 0x65, (byte) i};
            try (Socket t = new Socket(host, ((Long) stream(map("type", 110L, "streamConnectionID", id)).get("dataPort")).intValue())) {
                byte[] head = java.nio.ByteBuffer.allocate(128).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(picture.length + 16).array();
                t.getOutputStream().write(Hap.join(head, Hap.chacha(true, key, Hap.nonce(0), head, picture, 0, picture.length)));
                Integer n = got.poll(3, java.util.concurrent.TimeUnit.SECONDS);
                if (n == null || n != i) throw new IllegalStateException("picture stream " + i + " does not open");
            }
        }
        System.out.println("RESUMED");
    }

    static final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    static void expect(String what, String want) throws Exception {
        for (int i = 0; i < 20 && !String.join(", ", new ArrayList<>(calls)).equals(want); i++) Thread.sleep(50);
        Thread.sleep(150);   // nothing may follow
        String got = String.join(", ", new ArrayList<>(calls));
        calls.clear();
        if (!got.equals(want)) throw new IllegalStateException(what + ": " + got + "   wanted: " + want);
        System.out.println("ok     " + what + ": " + got);
    }
    /** One stream of pictures, as a Mac sends it. */
    static final class Stream {
        final Socket t; final byte[] key; final long number; long n;
        Stream(String host, long id, byte[] K) throws Exception {
            key = Hap.derive(K, "DataStream-Salt" + Long.toUnsignedString(id), "DataStream-Output-Encryption-Key");
            Map<?, ?> r = stream(map("type", 110L, "streamConnectionID", id));
            number = (Long) r.get("streamID");
            t = new Socket(host, ((Long) r.get("dataPort")).intValue());
        }
        void size(int w, int h) throws IOException {
            byte[] sps = {0x27, 0x64, 0, 0x2a}, pps = {0x28, 1}, c = Hap.join(new byte[] {1, 0x64, 0, 0x2a, -1, -31, 0, 4}, sps, new byte[] {1, 0, 2}, pps);
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(128).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0, c.length).put(4, (byte) 1);
            for (int i : new int[] {16, 40, 56}) b.putFloat(i, w).putFloat(i + 4, h);
            t.getOutputStream().write(Hap.join(b.array(), c));
        }
        /** bytes: of the whole picture as it is sent */
        void picture(int bytes, boolean first) throws Exception {
            byte[] p = new byte[bytes - 16];
            java.nio.ByteBuffer.wrap(p).putInt(p.length - 4).put((byte) (first ? 0x25 : 0x21));
            byte[] head = java.nio.ByteBuffer.allocate(128).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0, bytes).put(5, (byte) (first ? 0x10 : 0)).array();
            t.getOutputStream().write(Hap.join(head, Hap.chacha(true, key, Hap.nonce(n++), head, p, 0, p.length)));
        }
        void end() throws IOException { ask("TEARDOWN rtsp://x/1 RTSP/1.0", BPlist.write(map("streams", new ArrayList<Object>(Collections.singletonList(map("type", 110L, "streamID", number)))))); }
    }
    static void feedback() throws IOException { ask("POST /feedback RTSP/1.0", new byte[0]); }

    /** What a Mac does when it shows a window, and when it changes between a window, an extra screen and its whole screen. */
    static void modes(Ap2Server self, String host, byte[] K) throws Exception {
        self.mirrors = new Ap2Mirror.Sink() {
            public void mirror(boolean on, Runnable hangUp) { calls.add("mirror " + on); }
            public void size(int sw, int sh, int w, int h) { calls.add("size " + w + "x" + h); }
            public void video(byte[] b, long at, long arrived) { calls.add("" + b.length); }
            public void audio(byte[] b, long at, long arrived, int kind) { }
            public void alive() { }
            public void blank(boolean on) { calls.add("blank " + on); }
            public void volume(float db) { }
        };
        DatagramSocket clock = new DatagramSocket();
        clock.setSoTimeout(5000);
        ask("SETUP rtsp://x/1 RTSP/1.0", BPlist.write(map("isScreenMirroringSession", true, "timingProtocol", "NTP", "osName", "macOS", "timingPort", (long) clock.getLocalPort())));

        Stream a = new Stream(host, 11, K);
        a.size(1920, 1080);
        a.picture(484, true);   // the sizes that a Mac sent to the TV on 2027-01-01
        a.picture(97, false);
        feedback();
        expect("starts black", "mirror true, size 1920x1080, 482, 81");   // 14 bytes of header are added to the first, 16 of the seal taken off
        Thread.sleep(4200);
        feedback();
        feedback();
        expect("stays black", "blank true");
        a.picture(9000, false);
        expect("a window is chosen", "8984, blank false");
        a.picture(484, true);
        a.size(1280, 720);
        a.picture(6000, true);
        Thread.sleep(4200);
        feedback();
        expect("the window changes its size", "468, size 1280x720, 5998");

        Stream b = new Stream(host, 12, K);   // the new stream comes before the old one is ended
        b.size(1920, 1080);
        b.picture(5000, true);
        expect("the whole screen instead", "size 1920x1080, 4998");
        a.picture(7000, false);
        expect("the old stream is not shown", "");
        a.end();
        b.picture(5016, false);
        expect("the new stream outlives the old one", "5000");

        b.end();   // and here the other way round
        expect("nothing is shown", "mirror false");
        DatagramPacket p = new DatagramPacket(new byte[64], 64);
        clock.setSoTimeout(1);
        try { while (true) clock.receive(p); } catch (SocketTimeoutException ignored) { }
        clock.setSoTimeout(5000);
        clock.receive(p);
        System.out.println("ok     the clock goes on");
        Stream c = new Stream(host, 13, K);
        c.size(1920, 1080);
        c.picture(484, true);
        Thread.sleep(4200);
        feedback();
        expect("a third stream, black", "mirror true, size 1920x1080, 482, blank true");
        c.end();
        expect("nothing is shown again", "mirror false");
        c = new Stream(host, 15, K);
        c.size(1920, 1080);
        c.picture(484, true);
        Thread.sleep(4200);
        feedback();
        expect("black again after an end", "mirror true, size 1920x1080, 482, blank true");
        Stream d = new Stream(host, 14, K);
        d.size(1920, 1080);
        d.picture(5000, true);
        expect("a fourth one is not", "size 1920x1080, 4998, blank false");
        ask("TEARDOWN rtsp://x/1 RTSP/1.0", BPlist.write(map("a", 1L)));
        expect("the end", "mirror false");
        System.out.println("ALL RIGHT");
    }

    /** Sends a recording made by tools/make_replay.swift as a mirroring session. */
    static void mirror(String host, String file, int secs, byte[] K) throws Exception {
        long id = 0xF234567890ABCDEFL;
        byte[] shk = Hap.derive(K, "DataStream-Salt" + Long.toUnsignedString(id + 1), "DataStream-Output-Encryption-Key"), key = Hap.derive(K, "DataStream-Salt" + Long.toUnsignedString(id), "DataStream-Output-Encryption-Key");
        Map<?, ?> v = stream(map("type", 110L, "streamConnectionID", id)), s = stream(map("type", 96L, "ct", 8L, "spf", 480L, "sr", 44100L, "streamConnectionID", id + 1));
        ask("RECORD rtsp://x/1 RTSP/1.0", new byte[0]);
        ask("SET_PARAMETER rtsp://x/1 RTSP/1.0", "volume: -20.000000\r\n".getBytes(), "Content-Type", "text/parameters");
        Socket t = new Socket(host, ((Long) v.get("dataPort")).intValue());
        t.setTcpNoDelay(true);
        DatagramSocket u = new DatagramSocket();
        InetAddress to = InetAddress.getByName(host);
        int data = ((Long) s.get("dataPort")).intValue(), control = ((Long) s.get("controlPort")).intValue(), seq = 0;
        long n = 0, sound = 0, shift = 0, end = System.nanoTime() + secs * 1_000_000_000L, zero = 0, synced = 0;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 1 << 20))) {
            while (System.nanoTime() < end) {
                int kind = in.readUnsignedByte();
                long pts = in.readLong(), at = in.readLong();
                byte[] b = new byte[in.readInt()];
                in.readFully(b);
                if (shift == 0) { shift = System.nanoTime() / 1000 - at; zero = pts; }
                long ms = (at + shift) / 1000 - System.nanoTime() / 1_000_000;
                if (ms > 0) Thread.sleep(ms);
                long ntp = pts / 1_000_000 << 32 | (pts % 1_000_000 << 32) / 1_000_000;
                java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(128).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                if (kind == 'V') {
                    List<byte[]> parts = new ArrayList<>();
                    for (int i = 0, from = 4; i <= b.length; i++) if (i == b.length || i > 3 && i + 3 < b.length && b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 0 && b[i + 3] == 1) { parts.add(Arrays.copyOfRange(b, from, i)); from = i + 4; }
                    if ((parts.get(0)[0] & 31) == 7) {
                        byte[] sps = parts.remove(0), pps = parts.remove(0), c = Hap.join(new byte[] {1, sps[1], sps[2], sps[3], -1, -31, (byte) (sps.length >> 8), (byte) sps.length}, sps, new byte[] {1, (byte) (pps.length >> 8), (byte) pps.length}, pps);
                        h.putInt(0, c.length).put(4, (byte) 1).putLong(8, ntp);
                        for (int i : new int[] {16, 40, 56}) h.putFloat(i, 1920).putFloat(i + 4, 1080);
                        t.getOutputStream().write(Hap.join(h.array(), c));
                        h = java.nio.ByteBuffer.allocate(128).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    }
                    byte[] all = new byte[0];
                    for (byte[] p : parts) all = Hap.join(all, java.nio.ByteBuffer.allocate(4).putInt(p.length).array(), p);
                    h.putInt(0, all.length + 16).putLong(8, ntp);
                    byte[] sealed = Hap.chacha(true, key, Hap.nonce(n++), h.array(), all, 0, all.length);
                    t.getOutputStream().write(Hap.join(h.array(), sealed));
                } else {
                    int rtp = (int) ((pts - zero) * 441 / 10000);
                    if (System.nanoTime() - synced > 1_000_000_000L) {
                        synced = System.nanoTime();
                        u.send(new DatagramPacket(java.nio.ByteBuffer.allocate(20).putInt(0x90d40007).putInt(rtp).putLong(ntp + (2_208_988_800L << 32)).putInt(rtp + 7497).array(), 20, to, control));
                    }
                    byte[] head = java.nio.ByteBuffer.allocate(12).put((byte) 0x80).put((byte) 96).putShort((short) seq++).putInt(rtp).putInt(7).array(), nonce = Hap.nonce(sound++);
                    byte[] p = Hap.join(head, Hap.chacha(true, shk, nonce, Arrays.copyOfRange(head, 4, 12), b, 0, b.length), Arrays.copyOfRange(nonce, 4, 12));
                    u.send(new DatagramPacket(p, p.length, to, data));
                }
            }
        } catch (EOFException e) { System.out.println("the recording ended"); }
        ask("TEARDOWN rtsp://x/1 RTSP/1.0", BPlist.write(map("a", 1L)));
        System.out.println("MIRRORED " + n + " pictures, " + sound + " sounds");
    }
    static Map<?, ?> stream(Map<String, Object> m) throws IOException {
        return (Map<?, ?>) ((List<?>) ((Map<?, ?>) BPlist.read(ask("SETUP rtsp://x/1 RTSP/1.0", BPlist.write(map("streams", new ArrayList<Object>(Collections.singletonList(m))))).body)).get("streams")).get(0);
    }
}
