package local.aircast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Apple's binary property list. Values are Map, List, String, byte[], Boolean, Long, Double and Uid (read only). */
final class BPlist {
    private final byte[] d;
    private final int refSize, offSize, table;
    private int depth;

    static Object read(byte[] b) throws IOException {
        if (b.length < 40 || !new String(b, 0, 6, StandardCharsets.US_ASCII).equals("bplist")) throw new IOException("not a binary plist");
        try {
            BPlist p = new BPlist(b);
            return p.object((int) p.number(b.length - 16, 8));
        } catch (RuntimeException e) { throw new IOException("bad plist", e); }
    }

    private BPlist(byte[] b) {
        d = b;
        offSize = b[b.length - 26];
        refSize = b[b.length - 25];
        table = (int) number(b.length - 8, 8);
    }

    private long number(int at, int n) {
        long v = 0;
        for (int i = 0; i < n; i++) v = v << 8 | d[at + i] & 0xff;
        return v;
    }

    private Object object(int ref) {
        if (++depth > 64) throw new IllegalArgumentException("too deep");
        try {
            int at = (int) number(table + ref * offSize, offSize), kind = d[at] >> 4 & 15, n = d[at] & 15;
            at++;
            switch (kind) {
                case 0: return n == 8 ? Boolean.FALSE : n == 9 ? Boolean.TRUE : null;
                case 1: return number(n == 4 ? at + 8 : at, Math.min(8, 1 << n));
                case 2: return n == 2 ? (double) Float.intBitsToFloat((int) number(at, 4)) : Double.longBitsToDouble(number(at, 8));
                case 3: return Double.longBitsToDouble(number(at, 8));
                case 8: return number(at, n + 1);
            }
            if (n == 15) {
                int size = 1 << (d[at] & 15);
                n = (int) number(at + 1, size);
                at += 1 + size;
            }
            if (n < 0 || n > d.length) throw new IllegalArgumentException("length");
            switch (kind) {
                case 4: { byte[] b = new byte[n]; System.arraycopy(d, at, b, 0, n); return b; }
                case 5: return new String(d, at, n, StandardCharsets.US_ASCII);
                case 6: return new String(d, at, n * 2, StandardCharsets.UTF_16BE);
                case 10: case 12: {
                    List<Object> l = new ArrayList<>();
                    for (int i = 0; i < n; i++) l.add(object((int) number(at + i * refSize, refSize)));
                    return l;
                }
                case 13: {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 0; i < n; i++)
                        m.put(String.valueOf(object((int) number(at + i * refSize, refSize))), object((int) number(at + (n + i) * refSize, refSize)));
                    return m;
                }
            }
            throw new IllegalArgumentException("kind " + kind);
        } finally { depth--; }
    }

    static byte[] write(Object root) {
        List<Object> all = new ArrayList<>();
        List<int[]> refs = new ArrayList<>();
        flatten(root, all, refs);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        put(o, "bplist00".getBytes(StandardCharsets.US_ASCII));
        int[] at = new int[all.size()];
        for (int i = 0; i < at.length; i++) {
            at[i] = o.size();
            Object v = all.get(i);
            if (v instanceof Boolean) o.write((Boolean) v ? 9 : 8);
            else if (v instanceof Double || v instanceof Float) { o.write(0x23); put(o, Double.doubleToLongBits(((Number) v).doubleValue()), 8); }
            else if (v instanceof Number) { o.write(0x13); put(o, ((Number) v).longValue(), 8); }
            else if (v instanceof byte[]) { head(o, 4, ((byte[]) v).length); put(o, (byte[]) v); }
            else if (v instanceof String) {
                String s = (String) v;
                boolean ascii = StandardCharsets.US_ASCII.newEncoder().canEncode(s);
                head(o, ascii ? 5 : 6, s.length());
                put(o, s.getBytes(ascii ? StandardCharsets.US_ASCII : StandardCharsets.UTF_16BE));
            } else {
                int[] r = refs.get(i);
                head(o, v instanceof Map ? 13 : 10, v instanceof Map ? r.length / 2 : r.length);
                for (int x : r) put(o, x, 4);
            }
        }
        int table = o.size();
        for (int x : at) put(o, x, 4);
        put(o, new byte[] {0, 0, 0, 0, 0, 0, 4, 4});
        put(o, at.length, 8);
        put(o, 0, 8);
        put(o, table, 8);
        return o.toByteArray();
    }

    private static int flatten(Object v, List<Object> all, List<int[]> refs) {
        if (v == null) throw new IllegalArgumentException("null in plist");
        int me = all.size();
        all.add(v);
        refs.add(null);
        if (v instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) v;
            int[] r = new int[m.size() * 2];
            int i = 0;
            for (Object k : m.keySet()) r[i++] = flatten(k, all, refs);
            for (Object x : m.values()) r[i++] = flatten(x, all, refs);
            refs.set(me, r);
        } else if (v instanceof List) {
            List<?> l = (List<?>) v;
            int[] r = new int[l.size()];
            for (int i = 0; i < r.length; i++) r[i] = flatten(l.get(i), all, refs);
            refs.set(me, r);
        }
        return me;
    }

    private static void head(ByteArrayOutputStream o, int kind, int n) {
        if (n < 15) { o.write(kind << 4 | n); return; }
        o.write(kind << 4 | 15);
        o.write(0x12);
        put(o, n, 4);
    }
    private static void put(ByteArrayOutputStream o, byte[] b) { o.write(b, 0, b.length); }
    private static void put(ByteArrayOutputStream o, long v, int n) { for (int i = n - 1; i >= 0; i--) o.write((int) (v >> i * 8)); }

    /** map("a", 1, "b", "x") */
    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /** For the log. */
    static String text(Object v) {
        if (v instanceof Map) {
            StringBuilder s = new StringBuilder("{");
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) s.append(s.length() > 1 ? ", " : "").append(e.getKey()).append(": ").append(text(e.getValue()));
            return s.append("}").toString();
        }
        if (v instanceof List) {
            StringBuilder s = new StringBuilder("[");
            for (Object x : (List<?>) v) s.append(s.length() > 1 ? ", " : "").append(text(x));
            return s.append("]").toString();
        }
        if (v instanceof byte[]) {
            byte[] b = (byte[]) v;
            try { if (b.length > 40) return "plist" + text(read(b)); } catch (IOException ignored) { }
            return "<" + b.length + ": " + Hap.hex(b, 48) + ">";
        }
        return String.valueOf(v);
    }
}
