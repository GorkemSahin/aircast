/*
 * 10-bit HEVC motion compensation, deblocking and SAO for 32-bit ARM with NEON.
 * FFmpeg 9.1 has these for 8 bits only. Every result is the same, bit for bit, as from its C code.
 *
 * Written for AirCast; to be used under the same licence as FFmpeg: LGPL version 2.1 or later.
 */
#include <arm_neon.h>
#include <stdlib.h>
#include <string.h>

#include "libavutil/attributes.h"
#include "libavutil/common.h"
#include "libavcodec/defs.h"
#include "libavcodec/hevc/dsp.h"

#define TMP 64          /* MAX_PB_SIZE: the row length of every int16_t block */
#define inl static av_always_inline

void ff_hevc_dsp_init_10_neon(HEVCDSPContext *c);

/* ---- what happens with a finished 14-bit value ---- */
enum { PUT, UNI, BI };

inl uint16x8_t clip10(int16x8_t v)
{
    return vreinterpretq_u16_s16(vmaxq_s16(vminq_s16(v, vdupq_n_s16(1023)), vdupq_n_s16(0)));
}

inl void put_n(uint16_t *d, uint16x8_t v, int n)
{
    if (n >= 8) { vst1q_u16(d, v); return; }
    uint16x4_t l = vget_low_u16(v);
    if (n & 4) { vst1_u16(d, l); d += 4; l = vget_high_u16(v); }
    if (n & 2) vst1_lane_u32((uint32_t *) (void *) d, vreinterpret_u32_u16(l), 0);
}

inl void out(int kind, void *dst, int16x8_t v, const int16_t *src2, int n)
{
    if (kind == PUT) { put_n(dst, vreinterpretq_u16_s16(v), n); return; }
    /* (a + b + 16) >> 5 without leaving 16 bits: half of the sum first, then round */
    if (kind == BI) v = vhaddq_s16(v, vld1q_s16(src2));
    put_n(dst, clip10(vrshrq_n_s16(v, 4)), n);
}

/* ---- filters. FROM and TO leave out coefficients that are zero ---- */
#define TAP(i, v)                                                                                   \
    if (i >= from && i < to) {                                                                      \
        if (i < 4) { lo = vmlal_lane_s16(lo, vget_low_s16(v), vget_low_s16(f), (i) & 3);            \
                     hi = vmlal_lane_s16(hi, vget_high_s16(v), vget_low_s16(f), (i) & 3); }         \
        else       { lo = vmlal_lane_s16(lo, vget_low_s16(v), vget_high_s16(f), (i) & 3);           \
                     hi = vmlal_lane_s16(hi, vget_high_s16(v), vget_high_s16(f), (i) & 3); }        \
    }
inl int16x8_t mix(int from, int to, int16x8_t f, int16x8_t a, int16x8_t b, int16x8_t c, int16x8_t d,
                  int16x8_t e, int16x8_t g, int16x8_t h, int16x8_t i)
{
    int32x4_t lo = vdupq_n_s32(0), hi = lo;
    TAP(0, a) TAP(1, b) TAP(2, c) TAP(3, d) TAP(4, e) TAP(5, g) TAP(6, h) TAP(7, i)
    return vcombine_s16(vshrn_n_s32(lo, 6), vshrn_n_s32(hi, 6));
}

/* The same for samples (10 bits) and the shift by 2, but in 16 bits: twice as fast and still exact. The sum needs 18 bits, so it
 * is made in two parts, each as if 512 were taken from every sample. The coefficients of a part add up to less than 64, so
 * a part fits. (a + b) >> 2 is the halving addition and one more shift, and 512 * 64 / 4 is added back.
 * position: 1, 2, 3 for the 8-tap filters, 0 for the 4-tap ones. */
#define LOW(p, v, i) p = vmlaq_lane_s16(p, v, vget_low_s16(f), i)
#define HIGH(p, v, i) p = vmlaq_lane_s16(p, v, vget_high_s16(f), i)
inl int16x8_t mix16(int position, int16x8_t f, int16x8_t a, int16x8_t b, int16x8_t c, int16x8_t d,
                    int16x8_t e, int16x8_t g, int16x8_t h, int16x8_t i)
{
    int16x8_t x, y;
    if (position == 0) {
        int16x4_t t = vshl_n_s16(vpadd_s16(vget_low_s16(f), vget_low_s16(f)), 9);
        x = vdupq_lane_s16(vneg_s16(t), 0); y = vdupq_lane_s16(vneg_s16(t), 1);
        LOW(x, a, 0); LOW(x, b, 1); LOW(y, c, 2); LOW(y, d, 3);
    } else if (position == 2) {
        x = y = vdupq_n_s16(-512 * 32);
        LOW(x, a, 0); LOW(x, b, 1); LOW(x, c, 2); LOW(x, d, 3); HIGH(y, e, 0); HIGH(y, g, 1); HIGH(y, h, 2); HIGH(y, i, 3);
    } else {
        x = vdupq_n_s16(-512 * 57); y = vdupq_n_s16(-512 * 7);
        if (position == 1) { LOW(x, a, 0); LOW(x, d, 3); LOW(y, b, 1); LOW(y, c, 2); HIGH(y, e, 0); HIGH(y, g, 1); HIGH(y, h, 2); }
        else { HIGH(x, e, 0); HIGH(x, i, 3); LOW(y, b, 1); LOW(y, c, 2); LOW(y, d, 3); HIGH(y, g, 1); HIGH(y, h, 2); }
    }
    return vaddq_s16(vshrq_n_s16(vhaddq_s16(x, y), 1), vdupq_n_s16(8192));
}

/* s points at the sample of the first coefficient; strides in samples */
inl void horizontal(int pos, int taps, int kind, int16_t *dst, ptrdiff_t dstride, const int16_t *s, ptrdiff_t sstride,
                    const int16_t *src2, int height, int16x8_t f, int width)
{
    for (; height > 0; height--, s += sstride, dst += dstride, src2 += kind == BI ? TMP : 0) {
        /* the picture it reads from is rarely in the cache */
        __builtin_prefetch(s + 4 * sstride);
        __builtin_prefetch(s + 4 * sstride + 32);
        int16x8_t a = vld1q_s16(s);
        for (int x = 0; x < width; x += 8) {
            int16x8_t b = vld1q_s16(s + x + 8);
            int16x8_t v = mix16(pos, f, a, vextq_s16(a, b, 1), vextq_s16(a, b, 2), vextq_s16(a, b, 3),
                              taps == 8 ? vextq_s16(a, b, 4) : a, taps == 8 ? vextq_s16(a, b, 5) : a,
                              taps == 8 ? vextq_s16(a, b, 6) : a, taps == 8 ? vextq_s16(a, b, 7) : a);
            out(kind, dst + x, v, src2 + x, width - x);
            a = b;
        }
    }
}

/* one column of 8 samples after the other, so that each row is loaded once; height is a multiple of 2 */
inl void vertical(int pos, int from, int to, int taps, int second, int kind, int16_t *dst0, ptrdiff_t dstride, const int16_t *s0, ptrdiff_t sstride,
                  const int16_t *src20, int height, int16x8_t f, int width)
{
    for (int x = 0; x < width; x += 8) {
        const int16_t *s = s0 + x, *src2 = src20 + x;
        int16_t *dst = dst0 + x;
        const int n = width - x;
#define NEXT(v) v = vld1q_s16(s); s += sstride;
#define DONE(...) out(kind, dst, second ? mix(from, to, f, __VA_ARGS__) : mix16(pos, f, __VA_ARGS__), src2, n); dst += dstride; src2 += kind == BI ? TMP : 0;
        int16x8_t a, b, c, d, e, g, h, i;
        NEXT(a) NEXT(b) NEXT(c)
        if (taps == 4) {
            for (int y = 0; y < height; y += 2) {
                NEXT(d) DONE(a, b, c, d, a, a, a, a)
                NEXT(e) DONE(b, c, d, e, a, a, a, a)
                a = c; b = d; c = e;
            }
            continue;
        }
        NEXT(d) NEXT(e) NEXT(g) NEXT(h)
        for (int y = 0; y < height; y += 4) {
            NEXT(i) DONE(a, b, c, d, e, g, h, i)
            NEXT(a) DONE(b, c, d, e, g, h, i, a)
            NEXT(b) DONE(c, d, e, g, h, i, a, b)
            NEXT(c) DONE(d, e, g, h, i, a, b, c)
            /* the oldest is now e: put the names back */
            int16x8_t t0 = a, t1 = b, t2 = c;
            a = e; b = g; c = h; d = i; e = t0; g = t1; h = t2;
        }
#undef NEXT
#undef DONE
    }
}

inl int16x8_t coef(const int8_t *f, int taps)
{
    int16x8_t v = vmovl_s8(vld1_s8(f));
    return taps == 8 ? v : vcombine_s16(vget_low_s16(v), vdup_n_s16(0));
}

/* the two quarter positions have 7 coefficients, the half position 8 */
#define EACH(TAPS, M, CALL)                                        \
    if (TAPS == 4) { enum { pos = 0, from = 0, to = 4 }; CALL; }            \
    else if (M == 1) { enum { pos = 1, from = 0, to = 7 }; CALL; }          \
    else if (M == 3) { enum { pos = 3, from = 1, to = 8 }; CALL; }          \
    else { enum { pos = 2, from = 0, to = 8 }; CALL; }

static av_noinline void first_h8(int16_t *tmp, const int16_t *s, ptrdiff_t st, int height, intptr_t mx, int width)
{
    const int16x8_t f = coef(ff_hevc_qpel_filters[mx], 8);
    EACH(8, mx, horizontal(pos, 8, PUT, tmp, TMP, s, st, NULL, height, f, width))
}
static av_noinline void first_h4(int16_t *tmp, const int16_t *s, ptrdiff_t st, int height, intptr_t mx, int width)
{
    horizontal(0, 4, PUT, tmp, TMP, s, st, NULL, height, coef(ff_hevc_epel_filters[mx], 4), width);
}

inl void filter(int taps, int kind, uint8_t *dst8, ptrdiff_t ds, const uint8_t *src8, ptrdiff_t ss,
                const int16_t *src2, int height, intptr_t mx, intptr_t my, int H, int V, int width)
{
    const int before = taps / 2 - 1;
    const int16_t *src = (const int16_t *) (const void *) src8;
    int16_t *dst = (int16_t *) (void *) dst8;
    int16_t tmp[(TMP + 8) * TMP] __attribute__((aligned(16)));
    ss /= 2;
    ds /= 2;
#define COEF(m) coef(taps == 8 ? ff_hevc_qpel_filters[m] : ff_hevc_epel_filters[m], taps)
    if (!H && !V) {
        for (; height > 0; height--, src += ss, dst += ds, src2 += kind == BI ? TMP : 0)
            for (int x = 0; x < width; x += 8) out(kind, dst + x, vshlq_n_s16(vld1q_s16(src + x), 4), src2 + x, width - x);
    } else if (!V) {
        const int16x8_t f = COEF(mx);
        EACH(taps, mx, horizontal(pos, taps, kind, dst, ds, src - before, ss, src2, height, f, width))
    } else if (!H) {
        const int16x8_t f = COEF(my);
        EACH(taps, my, vertical(pos, from, to, taps, 0, kind, dst, ds, src - before * ss, ss, src2, height, f, width))
    } else {
        const int16x8_t f = COEF(my);
        if (taps == 8) first_h8(tmp, src - before * ss - before, ss, height + 7, mx, width);
        else first_h4(tmp, src - before * ss - before, ss, height + 3, mx, width);
        EACH(taps, my, vertical(pos, from, to, taps, 1, kind, dst, ds, tmp, TMP, src2, height, f, width))
    }
#undef COEF
}

#define MC(NAME, TAPS, H, V)                                                                                              \
static void put_##NAME(int16_t *dst, const uint8_t *src, ptrdiff_t ss, int height, intptr_t mx, intptr_t my, int width)     \
{ filter(TAPS, PUT, (uint8_t *) dst, 2 * TMP, src, ss, NULL, height, mx, my, H, V, width); }                                      \
static void uni_##NAME(uint8_t *dst, ptrdiff_t ds, const uint8_t *src, ptrdiff_t ss, int height, intptr_t mx, intptr_t my, int width) \
{ filter(TAPS, UNI, dst, ds, src, ss, NULL, height, mx, my, H, V, width); }                                                       \
static void bi_##NAME(uint8_t *dst, ptrdiff_t ds, const uint8_t *src, ptrdiff_t ss, const int16_t *src2, int height,        \
                      intptr_t mx, intptr_t my, int width)                                                                  \
{ filter(TAPS, BI, dst, ds, src, ss, src2, height, mx, my, H, V, width); }
MC(pel, 4, 0, 0)
MC(qpel_h, 8, 1, 0)
MC(qpel_v, 8, 0, 1)
MC(qpel_hv, 8, 1, 1)
MC(epel_h, 4, 1, 0)
MC(epel_v, 4, 0, 1)
MC(epel_hv, 4, 1, 1)

/* ---- edges: 4 samples along the edge at a time ---- */
inl int16x4_t clip3(int16x4_t v, int16x4_t t) { return vmax_s16(vmin_s16(v, t), vneg_s16(t)); }
inl int16x4_t pixel10(int16x4_t v) { return vmax_s16(vmin_s16(v, vdup_n_s16(1023)), vdup_n_s16(0)); }

/* p3 p2 p1 p0 q0 q1 q2 q3; across: the edge is vertical, so the 8 samples lie in one row */
inl void load8(int16x4_t *r, const int16_t *pix, ptrdiff_t stride, int across)
{
    if (!across) { for (int i = 0; i < 8; i++) r[i] = vld1_s16(pix + (i - 4) * stride); return; }
    for (int half = 0; half < 2; half++) {
        const int16_t *s = pix - 4 + 4 * half;
        int16x4x2_t a = vtrn_s16(vld1_s16(s), vld1_s16(s + stride)), b = vtrn_s16(vld1_s16(s + 2 * stride), vld1_s16(s + 3 * stride));
        int32x2x2_t c = vtrn_s32(vreinterpret_s32_s16(a.val[0]), vreinterpret_s32_s16(b.val[0])),
                    d = vtrn_s32(vreinterpret_s32_s16(a.val[1]), vreinterpret_s32_s16(b.val[1]));
        r[4 * half + 0] = vreinterpret_s16_s32(c.val[0]); r[4 * half + 1] = vreinterpret_s16_s32(d.val[0]);
        r[4 * half + 2] = vreinterpret_s16_s32(c.val[1]); r[4 * half + 3] = vreinterpret_s16_s32(d.val[1]);
    }
}
/* writes samples 2..5 (p1 p0 q0 q1) or, if wide, 1..6 */
inl void store(int16_t *pix, ptrdiff_t stride, int across, const int16x4_t *r, int wide)
{
    if (!across) { for (int i = wide ? 1 : 2; i < (wide ? 7 : 6); i++) vst1_s16(pix + (i - 4) * stride, r[i]); return; }
    if (wide) {
        int16x4x3_t a = {{r[1], r[2], r[3]}}, b = {{r[4], r[5], r[6]}};
#define ROW(i) vst3_lane_s16(pix - 3 + i * stride, a, i); vst3_lane_s16(pix + i * stride, b, i);
        ROW(0) ROW(1) ROW(2) ROW(3)
#undef ROW
    } else {
        int16x4x4_t a = {{r[2], r[3], r[4], r[5]}};
        vst4_lane_s16(pix - 2, a, 0); vst4_lane_s16(pix - 2 + stride, a, 1); vst4_lane_s16(pix - 2 + 2 * stride, a, 2); vst4_lane_s16(pix - 2 + 3 * stride, a, 3);
    }
}

inl void luma(uint8_t *pix8, ptrdiff_t stride, int across, int beta, const int32_t *tcs, const uint8_t *no_ps, const uint8_t *no_qs)
{
    int16_t *all = (int16_t *) (void *) pix8;
    stride /= 2;
    beta <<= 2;
    for (int j = 0; j < 2; j++) {
        int16_t *pix = all + j * 4 * (across ? stride : 1);
        const ptrdiff_t x = across ? 1 : stride, y3 = 3 * (across ? stride : 1);
        const int tc = tcs[j] << 2, no_p = no_ps[j], no_q = no_qs[j];
#define A(i, o) pix[(i) * x + (o)]
        const int dp0 = abs(A(-3, 0) - 2 * A(-2, 0) + A(-1, 0)), dq0 = abs(A(2, 0) - 2 * A(1, 0) + A(0, 0));
        const int dp3 = abs(A(-3, y3) - 2 * A(-2, y3) + A(-1, y3)), dq3 = abs(A(2, y3) - 2 * A(1, y3) + A(0, y3));
        const int d0 = dp0 + dq0, d3 = dp3 + dq3;
        if (d0 + d3 >= beta) continue;
        const int tc25 = (tc * 5 + 1) >> 1;
        const int strong = abs(A(-4, 0) - A(-1, 0)) + abs(A(3, 0) - A(0, 0)) < beta >> 3 && abs(A(-1, 0) - A(0, 0)) < tc25 &&
                           abs(A(-4, y3) - A(-1, y3)) + abs(A(3, y3) - A(0, y3)) < beta >> 3 && abs(A(-1, y3) - A(0, y3)) < tc25 &&
                           d0 << 1 < beta >> 2 && d3 << 1 < beta >> 2;
#undef A
        int16x4_t r[8];
        load8(r, pix, stride, across);
        const int16x4_t p3 = r[0], p2 = r[1], p1 = r[2], p0 = r[3], q0 = r[4], q1 = r[5], q2 = r[6], q3 = r[7];
        if (strong) {
            const int16x4_t t = vdup_n_s16(tc << 1), pq = vadd_s16(p0, q0);
            if (!no_p) {
                int16x4_t s = vadd_s16(vadd_s16(p2, p1), pq);                                   /* p2 + p1 + p0 + q0 */
                r[3] = vadd_s16(p0, clip3(vsub_s16(vrshr_n_s16(vadd_s16(vadd_s16(s, vadd_s16(p1, pq)), q1), 3), p0), t));
                r[2] = vadd_s16(p1, clip3(vsub_s16(vrshr_n_s16(s, 2), p1), t));
                r[1] = vadd_s16(p2, clip3(vsub_s16(vrshr_n_s16(vadd_s16(s, vshl_n_s16(vadd_s16(p3, p2), 1)), 3), p2), t));
            }
            if (!no_q) {
                int16x4_t s = vadd_s16(vadd_s16(q2, q1), pq);
                r[4] = vadd_s16(q0, clip3(vsub_s16(vrshr_n_s16(vadd_s16(vadd_s16(s, vadd_s16(q1, pq)), p1), 3), q0), t));
                r[5] = vadd_s16(q1, clip3(vsub_s16(vrshr_n_s16(s, 2), q1), t));
                r[6] = vadd_s16(q2, clip3(vsub_s16(vrshr_n_s16(vadd_s16(s, vshl_n_s16(vadd_s16(q3, q2), 1)), 3), q2), t));
            }
            store(pix, stride, across, r, 1);
        } else {
            const int side = (beta + (beta >> 1)) >> 3;
            const int16x4_t t = vdup_n_s16(tc), t2 = vdup_n_s16(tc >> 1);
            int16x4_t d = vrshr_n_s16(vmls_n_s16(vmul_n_s16(vsub_s16(q0, p0), 9), vsub_s16(q1, p1), 3), 4);
            uint16x4_t on = vclt_s16(vabs_s16(d), vdup_n_s16(FFMIN(10 * tc, 32767)));
            if (!vget_lane_u64(vreinterpret_u64_u16(on), 0)) continue;
            d = clip3(d, t);
            if (!no_p) r[3] = vbsl_s16(on, pixel10(vadd_s16(p0, d)), p0);
            if (!no_q) r[4] = vbsl_s16(on, pixel10(vsub_s16(q0, d)), q0);
            if (!no_p && dp0 + dp3 < side)
                r[2] = vbsl_s16(on, pixel10(vadd_s16(p1, clip3(vshr_n_s16(vadd_s16(vsub_s16(vrhadd_s16(p2, p0), p1), d), 1), t2))), p1);
            if (!no_q && dq0 + dq3 < side)
                r[5] = vbsl_s16(on, pixel10(vadd_s16(q1, clip3(vshr_n_s16(vsub_s16(vsub_s16(vrhadd_s16(q2, q0), q1), d), 1), t2))), q1);
            store(pix, stride, across, r, 0);
        }
    }
}
static void luma_h(uint8_t *p, ptrdiff_t s, int b, const int32_t *tc, const uint8_t *np, const uint8_t *nq) { luma(p, s, 0, b, tc, np, nq); }
static void luma_v(uint8_t *p, ptrdiff_t s, int b, const int32_t *tc, const uint8_t *np, const uint8_t *nq) { luma(p, s, 1, b, tc, np, nq); }

inl void chroma(uint8_t *pix8, ptrdiff_t stride, int across, const int32_t *tcs, const uint8_t *no_p, const uint8_t *no_q)
{
    stride /= 2;
    for (int j = 0; j < 2; j++) {
        int16_t *pix = (int16_t *) (void *) pix8 + j * 4 * (across ? stride : 1);
        if (tcs[j] <= 0) continue;
        int16x4_t r[4];
        if (across) {
            int16x4x4_t a = {{vdup_n_s16(0), vdup_n_s16(0), vdup_n_s16(0), vdup_n_s16(0)}};
            a = vld4_lane_s16(pix - 2, a, 0); a = vld4_lane_s16(pix - 2 + stride, a, 1);
            a = vld4_lane_s16(pix - 2 + 2 * stride, a, 2); a = vld4_lane_s16(pix - 2 + 3 * stride, a, 3);
            r[0] = a.val[0]; r[1] = a.val[1]; r[2] = a.val[2]; r[3] = a.val[3];
        } else for (int i = 0; i < 4; i++) r[i] = vld1_s16(pix + (i - 2) * stride);
        int16x4_t d = clip3(vrshr_n_s16(vsub_s16(vadd_s16(vshl_n_s16(vsub_s16(r[2], r[1]), 2), r[0]), r[3]), 3), vdup_n_s16(tcs[j] << 2));
        if (!no_p[j]) r[1] = pixel10(vadd_s16(r[1], d));
        if (!no_q[j]) r[2] = pixel10(vsub_s16(r[2], d));
        if (across) {
            int16x4x2_t a = {{r[1], r[2]}};
            vst2_lane_s16(pix - 1, a, 0); vst2_lane_s16(pix - 1 + stride, a, 1); vst2_lane_s16(pix - 1 + 2 * stride, a, 2); vst2_lane_s16(pix - 1 + 3 * stride, a, 3);
        } else { vst1_s16(pix - stride, r[1]); vst1_s16(pix, r[2]); }
    }
}
static void chroma_h(uint8_t *p, ptrdiff_t s, const int32_t *tc, const uint8_t *np, const uint8_t *nq) { chroma(p, s, 0, tc, np, nq); }
static void chroma_v(uint8_t *p, ptrdiff_t s, const int32_t *tc, const uint8_t *np, const uint8_t *nq) { chroma(p, s, 1, tc, np, nq); }

/* ---- SAO; the offsets of 10-bit video fit into 8 bits ---- */
inl uint16x8_t offset(uint16x8_t v, int8x8_t o)
{
    return clip10(vaddw_s8(vreinterpretq_s16_u16(v), o));
}

static void sao_band(uint8_t *dst8, const uint8_t *src8, ptrdiff_t sd, ptrdiff_t ss, const int16_t *val, int left, int width, int height)
{
    int8_t tab[32] = {0};
    int8x8x4_t t;
    for (int k = 0; k < 4; k++) tab[(k + left) & 31] = val[k + 1];
    for (int k = 0; k < 4; k++) t.val[k] = vld1_s8(tab + 8 * k);
    for (int y = 0; y < height; y++, dst8 += sd, src8 += ss) {
        uint16_t *d = (uint16_t *) (void *) dst8;
        const uint16_t *s = (const uint16_t *) (const void *) src8;
        int x = 0;
        for (; x + 8 <= width; x += 8) {
            uint16x8_t v = vld1q_u16(s + x);
            vst1q_u16(d + x, offset(v, vtbl4_s8(t, vreinterpret_s8_u8(vshrn_n_u16(v, 5)))));
        }
        for (; x < width; x++) d[x] = av_clip_uintp2(s[x] + tab[(s[x] >> 5) & 31], 10);
    }
}

static void sao_edge(uint8_t *dst8, const uint8_t *src8, ptrdiff_t sd, const int16_t *val, int eo, int width, int height)
{
    enum { SS = (2 * TMP + AV_INPUT_BUFFER_PADDING_SIZE) / 2 };
    static const int step[4] = {1, SS, SS + 1, SS - 1};
    const int o = step[eo];
    const int8_t tab[8] = {val[1], val[2], val[0], val[3], val[4]};
    const int8x8_t t = vld1_s8(tab);
    const uint16_t *s = (const uint16_t *) (const void *) src8;
    for (int y = 0; y < height; y++, dst8 += sd, s += SS) {
        uint16_t *d = (uint16_t *) (void *) dst8;
        int x = 0;
        for (; x + 8 <= width; x += 8) {
            uint16x8_t v = vld1q_u16(s + x), a = vld1q_u16(s + x - o), b = vld1q_u16(s + x + o);
            /* a comparison gives -1 where it holds: 2 + sign(v - a) + sign(v - b) */
            uint16x8_t i = vaddq_u16(vsubq_u16(vcltq_u16(v, a), vcgtq_u16(v, a)), vsubq_u16(vcltq_u16(v, b), vcgtq_u16(v, b)));
            vst1q_u16(d + x, offset(v, vtbl1_s8(t, vreinterpret_s8_u8(vmovn_u16(vaddq_u16(i, vdupq_n_u16(2)))))));
        }
        for (; x < width; x++) {
            int v = s[x], a = s[x - o], b = s[x + o];
            d[x] = av_clip_uintp2(v + tab[2 + (v > a) - (v < a) + (v > b) - (v < b)], 10);
        }
    }
}

av_cold void ff_hevc_dsp_init_10_neon(HEVCDSPContext *c)
{
    for (int i = 1; i < 10; i++) {      /* 0 is the width of 2 luma samples, which does not exist; chroma has it */
#define SET(TABLE, V, H, NAME)                              \
        c->put_hevc_##TABLE[i][V][H]     = put_##NAME;      \
        c->put_hevc_##TABLE##_bi[i][V][H] = bi_##NAME;      \
        if (V | H) c->put_hevc_##TABLE##_uni[i][V][H] = uni_##NAME;
        SET(qpel, 0, 0, pel) SET(qpel, 0, 1, qpel_h) SET(qpel, 1, 0, qpel_v) SET(qpel, 1, 1, qpel_hv)
        SET(epel, 0, 0, pel) SET(epel, 0, 1, epel_h) SET(epel, 1, 0, epel_v) SET(epel, 1, 1, epel_hv)
    }
    c->hevc_h_loop_filter_luma = c->hevc_h_loop_filter_luma_c = luma_h;
    c->hevc_v_loop_filter_luma = c->hevc_v_loop_filter_luma_c = luma_v;
    c->hevc_h_loop_filter_chroma = c->hevc_h_loop_filter_chroma_c = chroma_h;
    c->hevc_v_loop_filter_chroma = c->hevc_v_loop_filter_chroma_c = chroma_v;
    for (int i = 0; i < 5; i++) { c->sao_band_filter[i] = sao_band; c->sao_edge_filter[i] = sao_edge; }
}
