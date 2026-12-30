package local.aircast;

import java.math.BigInteger;
import java.util.Arrays;

/** Pairs with senders that keep the zero bytes at the start of a number and with senders that leave them out. One number in 256 has them. */
public final class Pairing {
    static final BigInteger G = BigInteger.valueOf(5);
    static final byte[] USER = "Pair-Setup".getBytes();
    static byte[] form(BigInteger i, boolean full) { return full ? Ap2Client.pad(i) : Ap2Client.raw(i); }

    /** The sender's part. keepU, keepS, keepM: whether it keeps the zeros in the three places where numbers are hashed. */
    static final class Sender {
        final BigInteger A, S;
        final byte[] proof, answer, K;
        Sender(byte[] salt, byte[] theirs, BigInteger x, boolean keepU, boolean keepS, boolean keepM) {
            A = G.modPow(x, Hap.N);
            BigInteger B = new BigInteger(1, theirs), k = new BigInteger(1, Hap.sha(Ap2Client.pad(Hap.N), Ap2Client.pad(G))), px = new BigInteger(1, Hap.sha(salt, Hap.sha("Pair-Setup:3939".getBytes())));
            BigInteger u = new BigInteger(1, Hap.sha(form(A, keepU), form(B, keepU)));
            S = B.subtract(k.multiply(G.modPow(px, Hap.N))).mod(Hap.N).modPow(x.add(u.multiply(px)), Hap.N);
            K = Hap.sha(form(S, keepS));
            byte[] hn = Hap.sha(Ap2Client.raw(Hap.N)), hg = Hap.sha(Ap2Client.raw(G));
            for (int i = 0; i < 64; i++) hn[i] ^= hg[i];
            proof = Hap.sha(hn, Hap.sha(USER), salt, form(A, keepM), form(B, keepM), K);
            answer = Hap.sha(form(A, keepM), proof, K);
        }
    }
    static boolean pairs(Hap h, BigInteger x, int kind) {
        Sender s = new Sender(h.salt, h.publicKey, x, (kind & 1) != 0, (kind & 2) != 0, (kind & 4) != 0);
        return Arrays.equals(h.proof(Ap2Client.pad(s.A), s.proof), s.answer) && Arrays.equals(h.key, s.K);
    }
    static BigInteger secret() { return new BigInteger(1, Hap.random(32)); }

    static int wrong;
    static void check(String what, boolean ok) { if (!ok) wrong++; System.out.println((ok ? "ok     " : "WRONG  ") + what); }

    public static void main(String[] a) {
        int zeros = 0;
        for (int i = 0; i < 1500; i++) if (new Hap("3939").publicKey[0] == 0) zeros++;
        check("our number never begins with zero: " + zeros + " of 1500 did", zeros == 0);

        BigInteger x;
        do x = secret(); while (Ap2Client.pad(G.modPow(x, Hap.N))[0] != 0);
        int bad = 0;
        for (int kind = 0; kind < 8; kind++) if (!pairs(new Hap("3939"), x, kind)) bad++;
        check("the sender's number begins with zero: " + bad + " of 8 kinds of senders fail", bad == 0);

        bad = 0;
        for (int kind = 0; kind < 8; kind++) {
            Hap h = new Hap("3939");
            BigInteger y;
            do y = secret(); while (Ap2Client.pad(new Sender(h.salt, h.publicKey, y, (kind & 1) != 0, true, true).S)[0] != 0);
            if (!pairs(h, y, kind)) bad++;
        }
        check("the shared number begins with zero: " + bad + " of 8 kinds of senders fail", bad == 0);

        bad = 0;
        for (int i = 0; i < 400; i++) if (!pairs(new Hap("3939"), secret(), i % 8)) bad++;
        check("random pairings: " + bad + " of 400 fail", bad == 0);

        Hap h = new Hap("3939");
        Sender s = new Sender(h.salt, h.publicKey, x, true, true, true);
        s.proof[5] ^= 1;
        check("a wrong proof is refused", h.proof(Ap2Client.pad(s.A), s.proof) == null && h.key == null);
        System.out.println(wrong == 0 ? "ALL RIGHT" : wrong + " WRONG");
        System.exit(wrong == 0 ? 0 : 1);
    }
}
