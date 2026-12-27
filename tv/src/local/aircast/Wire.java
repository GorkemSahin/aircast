package local.aircast;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** One connection that carries HTTP or RTSP messages, first in the clear and, after pairing, in sealed blocks of up to 1024 bytes. */
final class Wire {
    static final class Message {
        String first;
        final Map<String, String> head = new LinkedHashMap<>();
        byte[] body = new byte[0];
        String header(String k) { return head.get(k.toLowerCase(Locale.ROOT)); }
    }
    private static final int MOST = 16 << 20;
    private final InputStream in;
    private final OutputStream out;
    private byte[] readKey, writeKey, plain = new byte[0];
    private int at;
    private long reads, writes;

    Wire(InputStream in, OutputStream out) { this.in = in; this.out = out; }

    synchronized void seal(byte[] read, byte[] write) { readKey = read; writeKey = write; }

    private int next() throws IOException {
        if (readKey == null) return in.read();
        while (at == plain.length) {
            int lo = in.read(), hi = in.read();
            if (hi < 0) return -1;
            byte[] b = exactly((lo | hi << 8) + 16);
            try { plain = Hap.chacha(false, readKey, Hap.nonce(reads++), new byte[] {(byte) lo, (byte) hi}, b, 0, b.length); }
            catch (GeneralSecurityException e) { throw new IOException("cannot open a sealed block", e); }
            at = 0;
        }
        return plain[at++] & 0xff;
    }

    private byte[] exactly(int n) throws IOException {
        byte[] b = new byte[n];
        for (int i = 0; i < n; ) {
            int r = in.read(b, i, n - i);
            if (r < 0) throw new EOFException();
            i += r;
        }
        return b;
    }

    private String line() throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int c; (c = next()) != '\n'; ) {
            if (c < 0) { if (o.size() == 0) return null; throw new EOFException(); }
            if (o.size() > 65536) throw new IOException("line too long");
            if (c != '\r') o.write(c);
        }
        return new String(o.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Null at the end. */
    Message read() throws IOException {
        Message m = new Message();
        do { m.first = line(); if (m.first == null) return null; } while (m.first.isEmpty());
        for (String s; (s = line()) != null && !s.isEmpty(); ) {
            int c = s.indexOf(':');
            if (c > 0) m.head.put(s.substring(0, c).trim().toLowerCase(Locale.ROOT), s.substring(c + 1).trim());
        }
        String n = m.header("content-length");
        if (n != null) {
            int len;
            try { len = Integer.parseInt(n); } catch (NumberFormatException e) { throw new IOException("bad length"); }
            if (len < 0 || len > MOST) throw new IOException("bad length");
            m.body = new byte[len];
            for (int i = 0; i < len; i++) {
                int c = next();
                if (c < 0) throw new EOFException();
                m.body[i] = (byte) c;
            }
        }
        return m;
    }

    synchronized void write(String first, Map<String, String> head, byte[] body) throws IOException {
        StringBuilder s = new StringBuilder(first).append("\r\n");
        for (Map.Entry<String, String> e : head.entrySet()) s.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        s.append("Content-Length: ").append(body.length).append("\r\n\r\n");
        byte[] b = Hap.join(s.toString().getBytes(StandardCharsets.UTF_8), body);
        if (writeKey == null) out.write(b);
        else {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            for (int i = 0; i < b.length; i += 1024) {
                int n = Math.min(1024, b.length - i);
                byte[] len = {(byte) n, (byte) (n >> 8)};
                o.write(len, 0, 2);
                try { byte[] c = Hap.chacha(true, writeKey, Hap.nonce(writes++), len, b, i, n); o.write(c, 0, c.length); }
                catch (GeneralSecurityException e) { throw new IOException(e); }
            }
            out.write(o.toByteArray());
        }
        out.flush();
    }
}
