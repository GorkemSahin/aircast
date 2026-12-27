package local.aircast;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * An iPhone's H.264 header does not say that frames come in the order they are shown. The TV's decoder then holds back
 * the last frames until new ones come, which on a still screen is a second later. This adds that promise, and the frame rate,
 * which a Mac leaves out too: without it the TV keeps switching between 30 and 60.
 * No Android classes here, so that it can run on a computer.
 */
final class Sps {
    private final byte[] in;
    private int at;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private int hold, held;

    private Sps(byte[] b) { in = b; }

    /** @param b a packet that starts with 00 00 00 01 and the header. Comes back unchanged if the header is of an unknown kind. */
    static byte[] fix(byte[] b) {
        int end = 5;
        while (end < b.length && !(end + 3 < b.length && b[end] == 0 && b[end + 1] == 0 && (b[end + 2] == 1 || b[end + 2] == 0 && b[end + 3] == 1))) end++;
        try {
            byte[] sps = new Sps(plain(Arrays.copyOfRange(b, 5, end))).rewrite();
            if (sps == null) return b;
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(b, 0, 5);
            int zeros = 0;
            for (byte x : sps) {   // three bytes like 00 00 01 would look like a new packet
                if (zeros == 2 && (x & 0xff) <= 3) { o.write(3); zeros = 0; }
                o.write(x);
                zeros = x == 0 ? zeros + 1 : 0;
            }
            o.write(b, end, b.length - end);
            return o.toByteArray();
        } catch (ArrayIndexOutOfBoundsException e) { return b; }
    }

    private static byte[] plain(byte[] b) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int zeros = 0;
        for (byte x : b) {
            if (zeros == 2 && x == 3) { zeros = 0; continue; }
            o.write(x);
            zeros = x == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private byte[] rewrite() {
        if (copy(8) != 100) return null;   // High, the only kind that iPhones send
        copy(16);
        copyUe();
        if (copyUe() != 1) return null;
        copyUe(); copyUe(); copy(1);
        if (copy(1) != 0) return null;
        copyUe();
        if (copyUe() != 0) return null;
        copyUe();
        int refs = copyUe();
        copy(1); copyUe(); copyUe();
        if (copy(1) == 0) return null;
        copy(1);
        if (copy(1) == 1) for (int i = 0; i < 4; i++) copyUe();
        if (copy(1) == 0) return null;
        if (copy(1) == 1 && copy(8) == 255) copy(32);
        if (copy(1) == 1) copy(1);
        if (copy(1) == 1) { copy(4); if (copy(1) == 1) copy(24); }
        if (copy(1) == 1) { copyUe(); copyUe(); }
        if (read(1) == 1) { put(1, 1); copy(65); }
        else { put(1, 1); put(1, 32); put(120, 32); put(0, 1); }   // up to 60 frames a second
        if (copy(2) != 0) return null;
        copy(1);
        if (read(1) == 1) { put(1, 1); copy(1); for (int i = 0; i < 6; i++) copyUe(); }   // a Mac promises the order itself
        else {
            put(1, 1);
            put(1, 1); putUe(0); putUe(0); putUe(16); putUe(16);
            putUe(0);                    // frames that are shown later than ones after them
            putUe(Math.max(1, refs));    // frames to keep
        }
        put(1, 1);
        while (held > 0) put(0, 1);
        return out.toByteArray();
    }

    private long read(int n) {
        long v = 0;
        for (; n > 0; n--, at++) v = v << 1 | in[at >> 3] >> (7 - (at & 7)) & 1;
        return v;
    }
    private void put(long v, int n) {
        while (n-- > 0) {
            hold = hold << 1 | (int) (v >> n & 1);
            if (++held == 8) { out.write(hold); hold = held = 0; }
        }
    }
    /** At most 64 bits come back. More than that are copied, but not returned. */
    private long copy(int n) {
        long v = 0;
        for (; n > 0; n--) { long b = read(1); put(b, 1); v = v << 1 | b; }
        return v;
    }
    private int copyUe() {
        int z = 0;
        while (copy(1) == 0) z++;
        return (1 << z) - 1 + (int) copy(z);
    }
    private void putUe(int v) {
        int n = 32 - Integer.numberOfLeadingZeros(v + 1);
        put(0, n - 1);
        put(v + 1, n);
    }
}
