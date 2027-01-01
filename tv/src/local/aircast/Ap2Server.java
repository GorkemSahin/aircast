package local.aircast;

import static local.aircast.BPlist.map;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * An AirPlay 2 receiver for videos that an app hands over: pairing without a PIN, a session, and a play queue.
 * Nothing in here needs Android, so it can be tested on a computer. Sound streams are accepted but not played.
 */
final class Ap2Server implements Closeable {
    interface Log { void line(String s); }
    interface Player {
        /** Reports go to the listener from any thread. */
        void load(String uuid, String url, double start, Listener l);
        void rate(double r);
        void seek(double seconds);
        /** Seconds; duration is 0 while it is not known. */
        double position();
        double duration();
        /** "loading", "playing", "paused" or "stopped" */
        String state();
        /** From -30, almost silent, to 0, full. -144 is muted. */
        void volume(float db);
        void stop();
        /** A video that cannot even be tried, because only the sender can open its address. */
        void refused();
    }
    interface Listener { void state(String s); void waiting(boolean on); void ended(); void failed(int code); }
    interface FairPlay { byte[] answer(byte[] request); }

    /** The PIN of pairings that need none. The same in every receiver. */
    private static final String NO_PIN = "3939";
    /** 7 mirroring, 9 sound, 14 FairPlay (a Mac hangs up after pairing if no way to authenticate is named), 11 and 15 to 22 sound formats and song details, 30 one announcement for both services, 33 play queue, 34 play from the
     *  internet, 38 sealed connection, 40 buffered sound, 41 PTP clock, 46 to 48 HomeKit pairing and without a PIN, 49 video links. */
    static final int[] FEATURES = {7, 9, 11, 14, 15, 16, 17, 18, 19, 20, 21, 22, 30, 33, 34, 38, 40, 41, 46, 47, 48, 49};
    static long features() { long f = 0; for (int b : FEATURES) f |= 1L << b; return f; }
    /** While it mirrors, an iPhone hands over the video of an app if the TV says it can play videos. YouTube's have an address
     *  that only the phone can open (mlhls://), so they fail. Without these the phone should leave the video in the mirrored picture.
     *  A Mac is told the same as ever. */
    private static final long VIDEOS = 1L << 33 | 1L << 34 | 1L << 49;

    private final String name, id, pi, psi;
    private final byte[] pk;
    private final Log log;
    private final Player player;
    private final FairPlay fairPlay;
    /** Gets mirroring; null if there is none. */
    volatile Ap2Mirror.Sink mirrors;
    private final ServerSocket server;
    private final List<Session> open = Collections.synchronizedList(new ArrayList<Session>());
    /** Held while a session takes the screen, so that two cannot do it at once. */
    private final Object stage = new Object();
    /** Whose video the player has. Nobody else may stop or steer it. */
    private volatile Session plays;
    private volatile boolean closed;

    /** seed: 32 random bytes that stay the same for this device. */
    Ap2Server(String name, byte[] address, byte[] seed, Player player, FairPlay fairPlay, Log log) throws IOException {
        this.name = name;
        this.player = player;
        this.fairPlay = fairPlay;
        this.log = x -> log.line(x.replaceAll("(https?://[^/ ,}]+)[^ ,}]*", "$1/..."));
        StringBuilder s = new StringBuilder();
        for (byte b : address) s.append(s.length() > 0 ? ":" : "").append(String.format("%02X", b));
        id = s.toString();
        pk = Hap.ed25519Public(seed);
        pi = UUID.nameUUIDFromBytes(Hap.join(seed, new byte[] {1})).toString();
        psi = UUID.nameUUIDFromBytes(Hap.join(seed, new byte[] {2})).toString().toUpperCase();
        server = new ServerSocket(0);
        new Thread(this::accept, "airplay2").start();
    }

    int port() { return server.getLocalPort(); }

    /** What is announced for _airplay._tcp. */
    Map<String, String> txt() { return txt(features()); }
    private Map<String, String> txt(long f) {
        Map<String, String> t = new LinkedHashMap<>();
        t.put("acl", "0");
        t.put("deviceid", id);
        t.put("features", String.format("0x%X,0x%X", f & 0xffffffffL, f >>> 32));
        t.put("rsf", "0x0");
        t.put("at", "1");   // a TV: without it phones show a loudspeaker
        t.put("flags", "0x4");
        t.put("model", "AirCast");
        t.put("manufacturer", "AirCast");
        t.put("protovers", "1.1");
        t.put("srcvers", "377.40.00");
        t.put("pi", pi);
        t.put("psi", psi);
        t.put("gid", pi);
        t.put("gcgl", "0");
        t.put("pk", Hap.hex(pk, 32));
        return t;
    }

    private Map<String, Object> info(long features) {
        return map("deviceID", id, "macAddress", id, "features", features, "statusFlags", 4L, "model", "AirCast", "manufacturer", "AirCast", "name", name,
            "pi", pi, "psi", psi, "pk", pk, "protocolVersion", "1.1", "sourceVersion", "377.40.00", "sdk", "AirPlay;2.0.2", "firmwareRevision", "1",
            "vv", 2L, "keepAliveLowPower", true, "keepAliveSendStatsAsBody", true, "initialVolume", 0.0,
            "playbackCapabilities", map("supportsInterstitials", false, "supportsFPSSecureStop", false, "supportsUIForAudioOnlyContent", false),
            "displays", list(map("uuid", "e0ff8a27-6738-3d56-8a16-cc53aacee925", "widthPhysical", 0L, "heightPhysical", 0L, "width", 1920L, "height", 1080L,
                "widthPixels", 1920L, "heightPixels", 1080L, "rotation", false, "refreshRate", 1 / 60., "maxFPS", 60L, "overscanned", false, "features", 14L)),
            "audioFormats", list(map("type", 100L, "audioInputFormats", 0x3fffffcL, "audioOutputFormats", 0x3fffffcL), map("type", 101L, "audioInputFormats", 0x3fffffcL, "audioOutputFormats", 0x3fffffcL)),
            "audioLatencies", list(map("type", 100L, "audioType", "default", "inputLatencyMicros", 0L, "outputLatencyMicros", 0L), map("type", 101L, "audioType", "default", "inputLatencyMicros", 0L, "outputLatencyMicros", 0L)));
    }

    private static List<Object> list(Object... o) { return new ArrayList<>(Arrays.asList(o)); }

    private void accept() {
        while (!closed) try {
            Socket s = server.accept();
            s.setTcpNoDelay(true);
            Session x = new Session(s);
            open.add(x);
            new Thread(x::run, "airplay2 session").start();
        } catch (IOException e) { if (!closed) log.line("accept: " + e); }
    }

    @Override public void close() {
        closed = true;
        quietly(server);
        for (Session s : new ArrayList<>(open)) s.close();
    }

    /** The person at the TV ends what is shown. Returns at once. */
    void hangUp() {
        new Thread(() -> {
            for (Session s : new ArrayList<>(open)) {
                if (!s.video && !s.mirrored) continue;
                if (s == plays) {
                    s.state("stopped");
                    try { Thread.sleep(500); } catch (InterruptedException ignored) { }   // for the report to get out
                }
                s.close();
            }
        }, "hang up").start();
    }

    private static void quietly(Closeable c) { if (c != null) try { c.close(); } catch (IOException ignored) { } }

    private final class Session implements Closeable, Listener {
        final Socket socket;
        final Wire wire;
        final List<Closeable> parts = new ArrayList<>();
        final ExecutorService events = Executors.newSingleThreadExecutor();
        Hap hap;
        byte[] secret;
        boolean sealNext, phoneMirrors;
        /** It has shown a video, or mirrored. */
        volatile boolean video, mirrored;
        volatile Ap2Mirror mirror;
        /** Counted down when nothing of this session is on the screen any more. */
        final CountDownLatch gone = new CountDownLatch(1);
        /** The sender starts at its own level, often low. That counts as full, because the TV has its own volume control. */
        float full = Float.NaN, level;
        volatile Wire eventWire;
        int eventSeq;
        long nextStream = 1;
        /** The number of the stream our reports belong to. A Mac answers reports without it with 200, but drops them. */
        volatile String reports = "1";
        String item;

        Session(Socket s) throws IOException {
            socket = s;
            wire = new Wire(new BufferedInputStream(s.getInputStream(), 65536), s.getOutputStream());
            log.line("CONNECTED " + s.getRemoteSocketAddress());
        }

        void run() {
            try {
                for (Wire.Message m; (m = wire.read()) != null; ) serve(m);
                log.line("CLOSED by the sender");
            } catch (IOException | RuntimeException e) { if (!closed) log.line("SESSION ENDS " + e + (e.getCause() != null ? " / " + e.getCause() : "")); }
            close();
        }

        @Override public void close() {
            if (!open.remove(this)) return;
            try {
                quietly(socket);
                synchronized (parts) { for (Closeable c : parts) quietly(c); }
                events.shutdownNow();
                if (plays == this) player.stop();
                Ap2Mirror m = mirror;
                if (m != null) m.close();
            } finally { gone.countDown(); }
        }

        /** The last one to start gets the screen; the one before is hung up first. Call it with stage held. */
        private void take(boolean mirrors) throws IOException {
            if (!open.contains(this)) throw new IOException("somebody else has the screen");
            for (Session s : new ArrayList<>(open)) {
                // One phone may use a connection for videos and another for mirroring. Those get along: see MainActivity.
                boolean same = s.socket.getInetAddress().equals(socket.getInetAddress());
                if (s == this || !(s.mirrored && (mirrors || !same) || s.video && !same)) continue;
                log.line("HANGS UP " + s.socket.getRemoteSocketAddress() + ", " + socket.getRemoteSocketAddress() + " takes the screen");
                s.close();
                try { s.gone.await(6, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IOException(e); }
            }
            if (mirrors) mirrored = true; else video = true;
        }

        /** A part that ends with the session. */
        private <T extends Closeable> T keep(T c) throws IOException {
            synchronized (parts) { parts.add(c); }
            if (!open.contains(this)) { c.close(); throw new IOException("the session is over"); }
            return c;
        }

        void serve(Wire.Message m) throws IOException {
            String[] f = m.first.split(" ");
            if (f.length < 3) throw new IOException("bad request " + m.first);
            String path = f[1].contains("://") ? "" : f[1].split("\\?")[0], what = f[0] + " " + path;
            boolean plist = m.body.length > 8 && new String(m.body, 0, 6, StandardCharsets.US_ASCII).equals("bplist");
            Object in = plist ? BPlist.read(m.body) : null;
            boolean quiet = path.equals("/feedback");
            Ap2Mirror shown = mirror;
            if (quiet && shown != null) { mirrors.alive(); shown.check(); }
            if (!quiet) log.line("> " + m.first + " " + m.head + (m.body.length == 0 ? "" : " " + (plist ? BPlist.text(in) : BPlist.text(m.body))));
            Object out = null;
            int code = 200;
            String type = "application/x-apple-binary-plist";
            Map<?, ?> body = in instanceof Map ? (Map<?, ?>) in : Collections.emptyMap();
            boolean paired = secret != null;
            if (what.equals("GET /info") || what.equals("POST /info")) {
                long can = phoneMirrors ? features() & ~VIDEOS : features();
                Map<String, Object> i = info(can);
                if (body.get("qualifier") instanceof List && ((List<?>) body.get("qualifier")).contains("txtAirPlay")) i.put("txtAirPlay", txtBytes(can));
                out = i;
            } else if (what.equals("POST /pair-setup")) {
                out = pairSetup(m);
                type = "application/octet-stream";
            } else if (what.equals("POST /pair-verify")) {
                out = Hap.tlv(Hap.STATE, new byte[] {2}, Hap.ERROR, new byte[] {2});   // not known here: pair again
                type = "application/octet-stream";
            } else if (what.equals("POST /fp-setup")) {
                byte[] a = fairPlay == null ? null : fairPlay.answer(m.body);
                if (a == null) code = 421;
                out = a;
                type = "application/octet-stream";
            } else if (!paired) code = 470;   // everything else needs the sealed connection
            else if (f[0].equals("SETUP")) out = setup(body);
            else if (f[0].equals("SET_PARAMETER")) {
                String s = new String(m.body, StandardCharsets.UTF_8).trim();
                if (s.startsWith("volume:")) try { volume(Float.parseFloat(s.substring(7).trim())); } catch (NumberFormatException e) { log.line("volume? " + s); }
            }
            else if (f[0].equals("TEARDOWN")) {
                if (plays == this && !(body.get("streams") instanceof List)) player.stop();
                if (shown == null) { }
                else if (!(body.get("streams") instanceof List)) { shown.close(); mirror = null; }
                else for (Object o : (List<?>) body.get("streams")) {
                    Map<?, ?> s = o instanceof Map ? (Map<?, ?>) o : Collections.emptyMap();
                    if (Long.valueOf(110).equals(s.get("type"))) shown.endVideo(s.get("streamID") instanceof Number ? ((Number) s.get("streamID")).longValue() : -1);
                }
            }
            else if (what.equals("POST /command")) { if (m.header("x-apple-streamid") != null) reports = m.header("x-apple-streamid"); command(body); }
            else if (what.equals("GET_PARAMETER ") || f[0].equals("GET_PARAMETER")) {
                if (new String(m.body, StandardCharsets.UTF_8).startsWith("volume")) { out = "volume: 0.000000\r\n".getBytes(StandardCharsets.US_ASCII); type = "text/parameters"; }
            } else if (f[0].equals("RECORD") || f[0].startsWith("SET") || f[0].equals("FLUSH") || f[0].equals("FLUSHBUFFERED") || f[0].equals("POST") || f[0].equals("PUT") || f[0].equals("OPTIONS")) { }
            else code = 404;
            Map<String, String> h = new LinkedHashMap<>();
            if (m.header("cseq") != null) h.put("CSeq", m.header("cseq"));
            h.put("Server", "AirTunes/377.40.00");
            if (f[0].equals("RECORD")) h.put("Audio-Latency", "0");
            byte[] b = out == null ? new byte[0] : out instanceof byte[] ? (byte[]) out : BPlist.write(out);
            if (out != null) h.put("Content-Type", type);
            if (!quiet) log.line("< " + code + (out == null ? "" : " " + BPlist.text(out)));
            wire.write(f[2] + " " + code + (code == 200 ? " OK" : " Refused"), h, b);
            if (sealNext) {
                sealNext = false;
                wire.seal(Hap.derive(secret, "Control-Salt", "Control-Write-Encryption-Key"), Hap.derive(secret, "Control-Salt", "Control-Read-Encryption-Key"));
                log.line("PAIRED, the connection is sealed");
            }
        }

        void volume(float db) {
            if (Float.isNaN(full) && db > -100) full = db;
            level = db <= -100 ? db : Math.min(0, db - (Float.isNaN(full) ? 0 : full));
            if (mirror != null) mirrors.volume(level);
            if (plays == this) player.volume(level);
        }

        byte[] txtBytes(long features) {
            byte[] all = new byte[0];
            for (Map.Entry<String, String> e : txt(features).entrySet()) {
                byte[] s = (e.getKey() + "=" + e.getValue()).getBytes(StandardCharsets.UTF_8);
                all = Hap.join(all, new byte[] {(byte) s.length}, s);
            }
            return all;
        }

        byte[] pairSetup(Wire.Message m) {
            Map<Integer, byte[]> t = Hap.tlv(m.body);
            byte[] state = t.get(Hap.STATE);
            log.line("pair-setup step " + (state == null ? "?" : state[0]) + ", kind " + m.header("x-apple-hkp") + ", flags " + (t.get(Hap.FLAGS) == null ? "none" : Hap.hex(t.get(Hap.FLAGS), 8)));
            if (state != null && state.length == 1 && state[0] == 1) {
                hap = new Hap(NO_PIN);
                return Hap.tlv(Hap.STATE, new byte[] {2}, Hap.SALT, hap.salt, Hap.PUBLIC_KEY, hap.publicKey);
            }
            if (state != null && state.length == 1 && state[0] == 3 && hap != null && t.get(Hap.PUBLIC_KEY) != null && t.get(Hap.PROOF) != null) {
                byte[] p = hap.proof(t.get(Hap.PUBLIC_KEY), t.get(Hap.PROOF));
                if (p != null) {
                    secret = hap.key;
                    sealNext = true;
                    return Hap.tlv(Hap.STATE, new byte[] {4}, Hap.PROOF, p);
                }
                return Hap.tlv(Hap.STATE, new byte[] {4}, Hap.ERROR, new byte[] {2});
            }
            return Hap.tlv(Hap.STATE, new byte[] {(byte) (state == null || state.length == 0 ? 2 : state[0] + 1)}, Hap.ERROR, new byte[] {1});
        }

        Map<String, Object> setup(Map<?, ?> body) throws IOException {
            InetAddress me = socket.getLocalAddress();
            if (!(body.get("streams") instanceof List)) {
                if (Boolean.TRUE.equals(body.get("isScreenMirroringSession"))) { mirror(); phoneMirrors = "iPhone OS".equals(body.get("osName")); }
                long time = body.get("timingPort") instanceof Number && mirror != null ? mirror.time(socket.getInetAddress(), ((Number) body.get("timingPort")).intValue()) : 0;
                Map<String, Object> r = map("eventPort", (long) eventPort(), "timingPort", time);
                if ("PTP".equals(body.get("timingProtocol"))) r.put("timingPeerInfo", map("Addresses", new ArrayList<>(Arrays.asList(me.getHostAddress().split("%")[0])), "ID", id));
                return r;
            }
            List<Object> streams = new ArrayList<>();
            for (Object o : (List<?>) body.get("streams")) {
                Map<?, ?> s = (Map<?, ?>) o;
                long type = s.get("type") instanceof Number ? ((Number) s.get("type")).longValue() : 0;
                Map<String, Object> r = map("type", type, "streamID", nextStream++);
                if (type == 130) { reports = String.valueOf(r.get("streamID")); if (Boolean.TRUE.equals(s.get("wantsDedicatedSocket"))) r.put("dataPort", (long) drainTcp("data channel")); }
                else if (type == 110 && mirror() != null) r.put("dataPort", (long) mirror.video(s, (Long) r.get("streamID")));
                else if (type == 96 && mirror != null) mirror.audio(s, r);
                else if (type == 103) { r.put("dataPort", (long) drainTcp("buffered sound")); r.put("controlPort", (long) drainUdp("sound control")); r.put("audioBufferSize", 8388608L); }
                else { r.put("dataPort", (long) drainUdp("sound")); r.put("controlPort", (long) drainUdp("sound control")); }
                streams.add(r);
            }
            return map("streams", streams);
        }

        Ap2Mirror mirror() throws IOException {
            synchronized (stage) {
                if (mirrors == null) return null;
                if (mirror == null || !mirror.showing()) take(true);   // something else may have the screen since the last stream ended
                if (mirror == null) mirror = new Ap2Mirror(mirrors, log, secret, this::close);
                return mirror;
            }
        }

        /** The sender connects here, and gets our reports as requests. */
        int eventPort() throws IOException {
            ServerSocket s = keep(new ServerSocket(0));
            new Thread(() -> {
                try {
                    Socket c = keep(s.accept());
                    c.setTcpNoDelay(true);
                    Wire w = new Wire(new BufferedInputStream(c.getInputStream()), c.getOutputStream());
                    w.seal(Hap.derive(secret, "Events-Salt", "Events-Read-Encryption-Key"), Hap.derive(secret, "Events-Salt", "Events-Write-Encryption-Key"));
                    log.line("EVENTS connected");
                    eventWire = w;
                    for (Wire.Message m; (m = w.read()) != null; ) if (!m.first.contains(" 200")) log.line("event answer: " + m.first + (m.body.length > 0 ? " " + BPlist.text(m.body) : ""));
                    log.line("EVENTS closed");
                } catch (IOException e) { if (open.contains(this)) log.line("EVENTS end " + e + " / " + e.getCause()); }
            }, "airplay2 events").start();
            return s.getLocalPort();
        }

        int drainTcp(String what) throws IOException {
            ServerSocket s = keep(new ServerSocket(0));
            new Thread(() -> {
                try (Socket c = keep(s.accept())) {
                    byte[] b = new byte[65536];
                    long all = 0;
                    log.line(what + " connected");
                    for (int n; (n = c.getInputStream().read(b)) > 0; all += n) if (all == 0) log.line(what + " first " + n + " bytes: " + Hap.hex(Arrays.copyOf(b, Math.min(n, 48)), 48));
                    log.line(what + " closed after " + all + " bytes");
                } catch (IOException ignored) { }
            }, what).start();
            return s.getLocalPort();
        }

        int drainUdp(String what) throws IOException {
            DatagramSocket s = keep(new DatagramSocket(0));
            new Thread(() -> {
                byte[] b = new byte[4096];
                int n = 0;
                try {
                    while (true) {
                        s.receive(new DatagramPacket(b, b.length));
                        if (n++ == 0) log.line(what + ": first packet");
                    }
                } catch (IOException e) { if (n > 0) log.line(what + ": " + n + " packets"); }
            }, what).start();
            return s.getLocalPort();
        }

        // ---- the play queue ----

        void command(Map<?, ?> body) throws IOException {
            Object p = body.get("params"), d = p instanceof Map ? ((Map<?, ?>) p).get("data") : null;
            Object c = d instanceof byte[] ? BPlist.read((byte[]) d) : body;
            if (!(c instanceof Map)) return;
            Map<?, ?> m = (Map<?, ?>) c;
            String type = String.valueOf(m.get("type"));
            Map<?, ?> it = m.get("item") instanceof Map ? (Map<?, ?>) m.get("item") : Collections.emptyMap();
            switch (type) {
                case "insertPlayQueueItem": {
                    String url = String.valueOf(it.get("Content-Location"));
                    synchronized (stage) { take(false); plays = this; }
                    item = String.valueOf(it.get("uuid"));
                    send(map("type", "notification", "name", "currentItemChanged", "reason", "ReasonAddToPlayQueue", "itemCurrent", map("uuid", item)));
                    send(map("type", "playbackState", "name", "loading"));
                    if (!url.startsWith("http://") && !url.startsWith("https://")) { log.line("NOT A WEB ADDRESS " + url); failed(-60009); player.refused(); break; }
                    player.volume(level);
                    player.load(item, url, seconds(it.get("Start-Position")), this);
                    break;
                }
                case "setRate": if (plays == this && m.get("rate") instanceof Number) player.rate(((Number) m.get("rate")).doubleValue()); break;
                case "seek": {
                    if (plays == this) player.seek(seconds(m.get("time")));
                    if (m.get("messageID") != null) send(map("type", "seek", "kind", "response", "messageID", m.get("messageID"), "item", map("uuid", item), "finished", true));
                    break;
                }
                case "playbackInfo": {
                    Map<String, Object> i = playback();
                    if (item != null) i.put("item", map("uuid", item));
                    send(map("info", i, "kind", "response", "type", "playbackInfo", "messageID", m.get("messageID") == null ? 0L : m.get("messageID")));
                    break;
                }
                case "removePlayQueueItem": {   // often the one before, when the next is already here
                    Object which = it.get("uuid") != null ? it.get("uuid") : m.get("uuid");
                    if (plays == this && (which == null || which.equals(item))) player.stop();
                    break;
                }
                case "removeAllPlayQueueItems": case "stop": if (plays == this) player.stop(); break;
                default: break;   // all of them are in the log
            }
        }

        double seconds(Object time) {
            if (!(time instanceof Map)) return time instanceof Number ? ((Number) time).doubleValue() : 0;
            Object v = ((Map<?, ?>) time).get("value"), s = ((Map<?, ?>) time).get("timescale");
            return v instanceof Number && s instanceof Number && ((Number) s).longValue() > 0 ? ((Number) v).doubleValue() / ((Number) s).longValue() : 0;
        }
        Map<String, Object> time(double s) { return map("value", Math.round(s * 1000), "timescale", 1000L, "flags", 1L, "epoch", 0L); }

        Map<String, Object> playback() {
            boolean mine = plays == this;
            String state = mine ? player.state() : "stopped";
            double d = mine ? player.duration() : 0;
            Map<String, Object> whole = map("start", time(0), "duration", time(d));
            List<Object> range = d > 0 ? new ArrayList<Object>(Collections.singletonList(whole)) : new ArrayList<>();
            boolean ready = !state.equals("loading");
            return map("rate", state.equals("playing") ? 1L : 0L, "readyToPlay", ready, "playbackLikelyToKeepUp", ready, "position", time(mine ? player.position() : 0),
                "duration", time(d), "seekableTimeRanges", range, "loadedTimeRanges", new ArrayList<>(), "playbackState", state, "isPlayingAtLive", false, "forInterstitial", false);
        }

        @Override public void state(String s) {
            Map<String, Object> m = map("type", "playbackState", "name", s);
            if (!s.equals("loading") && !s.equals("stopped")) {
                send(map("type", "notification", "name", "playbackLikelyToKeepUp", "value", true, "itemCurrent", map("uuid", item)));
                m.put("item", map("uuid", item));
                m.put("params", playback());
            }
            send(m);
        }
        /** The player ran out of data, or has enough again. */
        @Override public void waiting(boolean on) {
            send(map("type", "notification", "name", "playbackLikelyToKeepUp", "value", !on, "itemCurrent", map("uuid", item)));
            if (on) send(map("type", "playbackState", "name", "loading")); else state(player.state());
        }
        @Override public void ended() {
            send(map("type", "notification", "name", "itemPlayedToEnd", "item", map("uuid", item)));
            send(map("type", "playbackState", "name", "stopped", "reason", "ended"));
        }
        @Override public void failed(int code) { send(map("type", "error", "error", map("domain", "", "code", (long) code), "uuid", String.valueOf(item))); }

        void send(Map<String, Object> event) {
            byte[] b = BPlist.write(map("params", map("data", BPlist.write(event))));
            String text = BPlist.text(event);
            try { events.execute(() -> {
                Wire w = eventWire;
                for (int i = 0; w == null && i < 20; i++) { try { Thread.sleep(50); } catch (InterruptedException e) { return; } w = eventWire; }
                log.line((w == null ? "LOST EVENT " : "event ") + text);
                if (w == null) return;
                Map<String, String> h = new LinkedHashMap<>();
                h.put("CSeq", String.valueOf(++eventSeq));
                h.put("X-Apple-StreamID", reports);
                h.put("Content-Type", "application/x-apple-binary-plist");
                try { w.write("POST /command RTSP/1.0", h, b); } catch (IOException e) { log.line("event not sent " + e); }
            }); } catch (RejectedExecutionException ignored) { }   // the session is over
        }
    }
}
