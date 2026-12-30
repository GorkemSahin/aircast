package local.aircast;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** The pairing that AirPlay 2 shares with HomeKit: SRP with a PIN, then ChaCha20-Poly1305. Receiver side. */
final class Hap {
    static final int METHOD = 0, IDENTIFIER = 1, SALT = 2, PUBLIC_KEY = 3, PROOF = 4, ENCRYPTED = 5, STATE = 6, ERROR = 7, SIGNATURE = 10, FLAGS = 19;
    static final int TRANSIENT = 0x10;

    static final BigInteger N = new BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437"
      + "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05"
      + "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
      + "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33"
      + "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864"
      + "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16);
    private static final BigInteger G = BigInteger.valueOf(5);
    private static final byte[] USER = "Pair-Setup".getBytes(StandardCharsets.US_ASCII);

    // ---- SRP ----
    final byte[] salt, publicKey;
    private final BigInteger b, v, B;
    /** Known once the sender's proof was right. */
    byte[] key;

    Hap(String pin) { this(pin, random(16), null); }
    /** b: our secret number, or null for a random one. */
    Hap(String pin, byte[] salt, BigInteger b) {
        this.salt = salt;
        BigInteger x = new BigInteger(1, sha(salt, sha(USER, ":".getBytes(StandardCharsets.US_ASCII), pin.getBytes(StandardCharsets.US_ASCII))));
        v = G.modPow(x, N);
        BigInteger k = new BigInteger(1, sha(pad(N), pad(G)));
        // An iPhone's proof did not fit when our public number began with a zero byte, which one in 256 does. So take another then.
        BigInteger mine, open;
        do {
            mine = b != null ? b : new BigInteger(1, random(32));
            open = k.multiply(v).add(G.modPow(mine, N)).mod(N);
        } while (b == null && pad(open)[0] == 0);
        this.b = mine;
        B = open;
        publicKey = pad(B);
    }

    /** The answer to the sender's proof, or null if the proof is wrong. */
    byte[] proof(byte[] theirs, byte[] proof) {
        BigInteger A = new BigInteger(1, theirs);
        if (theirs.length > 384 || A.compareTo(N) >= 0 || A.signum() == 0) return null;
        byte[] hn = sha(bytes(N)), hg = sha(bytes(G));
        for (int i = 0; i < hn.length; i++) hn[i] ^= hg[i];
        // Zero bytes at the start of a number: some senders hash them and some leave them out. Only then the ways differ.
        for (byte[] forU : ways(A)) {
            BigInteger u = new BigInteger(1, sha(forU, publicKey));
            for (byte[] S : ways(A.multiply(v.modPow(u, N)).modPow(b, N))) for (byte[] a : ways(A)) {
                byte[] K = sha(S), want = sha(hn, sha(USER), salt, a, bytes(B), K);
                if (!MessageDigest.isEqual(want, proof)) continue;
                key = K;
                return sha(a, want, K);
            }
        }
        return null;
    }

    /** With the zero bytes at the start and without them; one way if there are none. */
    private static byte[][] ways(BigInteger i) {
        byte[] full = pad(i);
        return full[0] == 0 ? new byte[][] {full, bytes(i)} : new byte[][] {full};
    }

    private static byte[] bytes(BigInteger i) {
        byte[] a = i.toByteArray();
        return a.length > 1 && a[0] == 0 ? Arrays.copyOfRange(a, 1, a.length) : a;
    }
    private static byte[] pad(BigInteger i) {
        byte[] a = bytes(i), p = new byte[384];
        System.arraycopy(a, 0, p, p.length - a.length, a.length);
        return p;
    }

    // ---- keys and sealing ----
    static byte[] sha(byte[]... parts) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-512");
            for (byte[] p : parts) d.update(p);
            return d.digest();
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /** HKDF with SHA-512, 32 bytes. */
    static byte[] derive(byte[] secret, String salt, String info) {
        try {
            Mac m = Mac.getInstance("HmacSHA512");
            m.init(new SecretKeySpec(salt.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            m.init(new SecretKeySpec(m.doFinal(secret), "HmacSHA512"));
            m.update(info.getBytes(StandardCharsets.UTF_8));
            m.update((byte) 1);
            return Arrays.copyOf(m.doFinal(), 32);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    static byte[] chacha(boolean seal, byte[] key, byte[] nonce12, byte[] aad, byte[] b, int off, int len) throws GeneralSecurityException {
        Cipher c;
        try { c = Cipher.getInstance("ChaCha20/Poly1305/NoPadding"); }   // Android's name for it
        catch (GeneralSecurityException e) { c = Cipher.getInstance("ChaCha20-Poly1305"); }
        c.init(seal ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce12));
        if (aad != null) c.updateAAD(aad);
        return c.doFinal(b, off, len);
    }

    static byte[] nonce(long counter) {
        byte[] n = new byte[12];
        for (int i = 0; i < 8; i++) n[4 + i] = (byte) (counter >> i * 8);
        return n;
    }

    static byte[] random(int n) { byte[] b = new byte[n]; new SecureRandom().nextBytes(b); return b; }

    // ---- TLV ----
    static Map<Integer, byte[]> tlv(byte[] b) {
        Map<Integer, byte[]> m = new LinkedHashMap<>();
        int last = -1;
        for (int at = 0; at + 2 <= b.length; ) {
            int t = b[at] & 0xff, n = Math.min(b[at + 1] & 0xff, b.length - at - 2);
            byte[] part = Arrays.copyOfRange(b, at + 2, at + 2 + n), old = t == last ? m.get(t) : null;
            m.put(t, old == null ? part : join(old, part));
            last = n == 255 ? t : -1;
            at += 2 + n;
        }
        return m;
    }

    /** tlv(STATE, new byte[] {2}, SALT, salt...) */
    static byte[] tlv(Object... kv) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int i = 0; i < kv.length; i += 2) {
            byte[] v = (byte[]) kv[i + 1];
            int at = 0;
            do {
                int n = Math.min(255, v.length - at);
                o.write((Integer) kv[i]);
                o.write(n);
                o.write(v, at, n);
                at += n;
            } while (at < v.length);
        }
        return o.toByteArray();
    }

    static byte[] join(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    static String hex(byte[] b, int most) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Math.min(b.length, most); i++) s.append(String.format("%02x", b[i]));
        return s + (b.length > most ? ".." : "");
    }

    // ---- Ed25519, only for the public key that is announced ----
    private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger BY = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P);
    private static final BigInteger BX = new BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202");

    static byte[] ed25519Public(byte[] seed) {
        byte[] h = Arrays.copyOf(sha(seed), 32);
        h[0] &= (byte) 248;
        h[31] = (byte) (h[31] & 127 | 64);
        BigInteger s = little(h), x = BigInteger.ZERO, y = BigInteger.ONE;
        for (int i = s.bitLength() - 1; i >= 0; i--) {
            BigInteger[] p = add(x, y, x, y);
            if (s.testBit(i)) p = add(p[0], p[1], BX, BY);
            x = p[0];
            y = p[1];
        }
        byte[] out = new byte[32], b = bytes(y);
        for (int i = 0; i < b.length; i++) out[i] = b[b.length - 1 - i];
        if (x.testBit(0)) out[31] |= (byte) 128;
        return out;
    }
    private static BigInteger[] add(BigInteger x1, BigInteger y1, BigInteger x2, BigInteger y2) {
        BigInteger t = D.multiply(x1).multiply(x2).multiply(y1).multiply(y2).mod(P);
        return new BigInteger[] {
            x1.multiply(y2).add(x2.multiply(y1)).multiply(BigInteger.ONE.add(t).modInverse(P)).mod(P),
            y1.multiply(y2).add(x1.multiply(x2)).multiply(BigInteger.ONE.subtract(t).modInverse(P)).mod(P)};
    }
    private static BigInteger little(byte[] b) {
        byte[] r = new byte[b.length];
        for (int i = 0; i < b.length; i++) r[i] = b[b.length - 1 - i];
        return new BigInteger(1, r);
    }
}
