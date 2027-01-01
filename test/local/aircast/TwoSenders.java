package local.aircast;

import static local.aircast.BPlist.map;
import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.util.*;

/** Checks who has the screen when several phones come, with a receiver that has no screen. Needs 127.0.0.1 and ::1, which stand for two phones. */
public final class TwoSenders {
    static final List<String> calls = Collections.synchronizedList(new ArrayList<>());

    static final class Phone {
        final Socket s;
        final Wire w;
        int seq;
        Phone(String from, int port) throws Exception {
            s = new Socket(from, port);
            s.setSoTimeout(8000);
            w = new Wire(new BufferedInputStream(s.getInputStream()), s.getOutputStream());
            BigInteger x = new BigInteger(1, Hap.random(32)), g = BigInteger.valueOf(5), A = g.modPow(x, Hap.N);
            Map<Integer, byte[]> t = Hap.tlv(ask("POST /pair-setup RTSP/1.0", Hap.tlv(Hap.STATE, new byte[] {1})).body);
            byte[] salt = t.get(Hap.SALT);
            BigInteger B = new BigInteger(1, t.get(Hap.PUBLIC_KEY)), k = new BigInteger(1, Hap.sha(Ap2Client.pad(Hap.N), Ap2Client.pad(g))),
                u = new BigInteger(1, Hap.sha(Ap2Client.pad(A), Ap2Client.pad(B))), px = new BigInteger(1, Hap.sha(salt, Hap.sha("Pair-Setup:3939".getBytes())));
            byte[] K = Hap.sha(Ap2Client.raw(B.subtract(k.multiply(g.modPow(px, Hap.N))).mod(Hap.N).modPow(x.add(u.multiply(px)), Hap.N))), hn = Hap.sha(Ap2Client.raw(Hap.N)), hg = Hap.sha(Ap2Client.raw(g));
            for (int i = 0; i < 64; i++) hn[i] ^= hg[i];
            ask("POST /pair-setup RTSP/1.0", Hap.tlv(Hap.STATE, new byte[] {3}, Hap.PUBLIC_KEY, Ap2Client.pad(A), Hap.PROOF, Hap.sha(hn, Hap.sha("Pair-Setup".getBytes()), salt, Ap2Client.raw(A), Ap2Client.raw(B), K)));
            w.seal(Hap.derive(K, "Control-Salt", "Control-Read-Encryption-Key"), Hap.derive(K, "Control-Salt", "Control-Write-Encryption-Key"));
        }
        Wire.Message ask(String first, byte[] b) throws IOException {
            w.write(first, new LinkedHashMap<>(Collections.singletonMap("CSeq", "" + ++seq)), b);
            Wire.Message m = w.read();
            if (m == null) throw new EOFException("hung up");
            return m;
        }
        void tell(Object... kv) throws IOException { ask("POST /command HTTP/1.1", BPlist.write(map("params", map("data", BPlist.write(map(kv)))))); }
        void video(String id) throws IOException { tell("type", "insertPlayQueueItem", "item", map("uuid", id, "Content-Location", "http://h/" + id)); }
        void mirror(long id) throws IOException {
            ask("SETUP rtsp://x/1 RTSP/1.0", BPlist.write(map("isScreenMirroringSession", true, "osName", "iPhone OS")));
            ask("SETUP rtsp://x/1 RTSP/1.0", BPlist.write(map("streams", new ArrayList<Object>(Arrays.asList(map("type", 110L, "streamConnectionID", id))))));
        }
        void volume(double db) throws IOException { ask("SET_PARAMETER rtsp://x/1 RTSP/1.0", ("volume: " + db + "\r\n").getBytes()); }
        boolean there() { try { ask("POST /feedback RTSP/1.0", new byte[0]); return true; } catch (IOException e) { return false; } }
    }

    static int wrong;
    static void check(String what, String want) throws Exception {
        Thread.sleep(300);
        String got = String.join(", ", new ArrayList<>(calls));
        calls.clear();
        boolean ok = got.equals(want);
        if (!ok) wrong++;
        System.out.println((ok ? "ok     " : "WRONG  ") + what + ": " + got + (ok ? "" : "   wanted: " + want));
    }
    static void there(Phone p, boolean want, String who) { boolean is = p.there(); if (is != want) wrong++; System.out.println((is == want ? "ok     " : "WRONG  ") + who + (is ? " is connected" : " is hung up")); }

    public static void main(String[] a) throws Exception {
        Ap2Server.Player p = new Ap2Server.Player() {
            String st = "stopped";
            public void load(String u, String url, double s, Ap2Server.Listener l) { calls.add("load " + u); st = "playing"; }
            public void rate(double r) { calls.add("rate " + r); }
            public void seek(double s) { calls.add("seek"); }
            public double position() { return 1; }
            public double duration() { return 30; }
            public String state() { return st; }
            public void volume(float db) { calls.add("volume " + db); }
            public void stop() { calls.add("stop"); st = "stopped"; }
            public void refused() { calls.add("refused"); }
        };
        Ap2Server v = new Ap2Server("T", new byte[] {2, 3, 4, 5, 6, 7}, new byte[32], p, null, s -> { if (a.length > 0) System.out.println("    " + s); });
        v.mirrors = new Ap2Mirror.Sink() {
            public void mirror(boolean on, Runnable hangUp) { calls.add("mirror " + on); }
            public void size(int sw, int sh, int w, int h) { }
            public void video(byte[] b, long at, long arrived) { }
            public void audio(byte[] b, long at, long arrived, int kind) { }
            public void alive() { }
            public void blank(boolean on) { }
            public void volume(float db) { calls.add("mirror volume " + db); }
        };
        String one = "127.0.0.1", two = "::1";

        Phone x = new Phone(one, v.port()), y = new Phone(two, v.port());
        x.video("x1");
        check("a video", "volume 0.0, load x1");
        y.video("y1");
        check("another phone's video", "stop, volume 0.0, load y1");
        there(x, false, "the first phone");
        x.s.close();
        check("the first phone leaves", "");

        Phone z = new Phone(two, v.port());
        z.video("z1");
        check("the same phone's next video, on a new connection", "volume 0.0, load z1");
        y.tell("type", "setRate", "rate", 0.0);
        y.s.close();
        check("the old connection pauses, then ends", "");

        z.video("z2");
        z.tell("type", "removePlayQueueItem", "item", map("uuid", "z1"));
        check("the next video comes, then the old one is removed", "volume 0.0, load z2");
        z.tell("type", "removePlayQueueItem", "item", map("uuid", "z2"));
        check("the one that plays is removed", "stop");
        z.volume(-20);
        z.volume(-26);
        z.volume(-144);
        check("volume", "volume 0.0, volume -6.0, volume -144.0");
        z.tell("type", "insertPlayQueueItem", "item", map("uuid", "z3", "Content-Location", "mlhls://localhost/x"));
        check("an address that only the phone can open", "refused");

        Phone m = new Phone(one, v.port()), n = new Phone(two, v.port()), o = new Phone(two, v.port());
        m.mirror(77);
        check("mirroring while another phone has a video", "stop, mirror true");
        there(z, false, "the phone with the video");
        n.mirror(78);
        check("another phone mirrors", "mirror false, mirror true");
        there(m, false, "the first that mirrored");
        m.s.close();
        check("it leaves", "");
        o.mirror(79);
        check("the same phone mirrors again on a new connection", "mirror false, mirror true");
        there(n, false, "the old connection");
        v.hangUp();
        check("Back on the remote control", "mirror false");
        there(o, false, "the phone");

        for (int i = 0; i < 15; i++) {   // both at the same moment: one must win, and nothing may be left over
            Phone q = new Phone(one, v.port()), r = new Phone(two, v.port());
            Thread s = new Thread(() -> { try { q.mirror(80); } catch (IOException ignored) { } }), t = new Thread(() -> { try { r.mirror(81); } catch (IOException ignored) { } });
            s.start(); t.start(); s.join(); t.join();
            Thread.sleep(30);
            int left = (q.there() ? 1 : 0) + (r.there() ? 1 : 0), on = 0;
            for (String c : new ArrayList<>(calls)) { on += c.equals("mirror true") ? 1 : c.equals("mirror false") ? -1 : 0; if (on < 0 || on > 1) left = 9; }
            if (left != 1 || on != 1) { wrong++; System.out.println("WRONG  at once: " + left + " left, " + calls); }
            q.s.close(); r.s.close();
            Thread.sleep(60);
            calls.clear();
        }
        System.out.println(wrong == 0 ? "ALL RIGHT" : wrong + " WRONG");
        System.exit(wrong == 0 ? 0 : 1);
    }
}
