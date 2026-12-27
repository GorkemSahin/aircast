#!/usr/bin/env python3
"""Reads a trace from AirCast and says what the phone sent and how evenly the TV showed it.
Usage: trace.py trace.csv [start_second end_second]"""
import sys
from collections import Counter

def pct(v, p):
    v = sorted(v)
    return v[min(len(v) - 1, int(len(v) * p))] if v else float('nan')

rows = {k: [] for k in 'VADPRS'}
sessions = 1
for line in open(sys.argv[1]):
    f = line.strip().split(',')
    if len(f) == 5 and f[0] in rows:
        v = tuple(map(int, f[1:]))
        # A new session: another device has another clock, and the same one leaves a gap
        if f[0] == 'V' and rows['V'] and not -1e6 < v[0] - rows['V'][-1][0] < 60e6:
            rows = {k: [] for k in rows} | {'S': rows['S'][-1:]}
            sessions += 1
        rows[f[0]].append(v)
if sessions > 1: print('the last of %d sessions' % sessions)
V = rows['V']
if not V: sys.exit('no video in this trace')
t0 = V[0][0]
lo, hi = (float(sys.argv[2]), float(sys.argv[3])) if len(sys.argv) > 3 else (0, 1e9)
inside = lambda pts: lo <= (pts - t0) / 1e6 <= hi
for s in rows['S']: print('size: phone screen %dx%d, sent %dx%d' % s)
V = [v for v in V if inside(v[0])]
span = (V[-1][0] - V[0][0]) / 1e6
print('video: %d frames in %.1f s = %.1f fps, %.1f Mbps, %d key frames' % (len(V), span, (len(V) - 1) / span, sum(v[2] for v in V) * 8 / span / 1e6, sum(v[3] for v in V)))
d = [(b[0] - a[0]) / 1000 for a, b in zip(V, V[1:])]
print('time between frames on the phone, in 60ths of a second:', dict(sorted(Counter(min(round(x / 16.667), 12) for x in d).items())), '(12 = 12 or more)')
one = [x for x in d if 8 < x < 25]
if one: print('  frames one refresh apart: %.2f ms on average, 1%% to 99%%: %.2f to %.2f' % (sum(one) / len(one), pct(one, .01), pct(one, .99)))
per = Counter(int((v[0] - t0) / 1e6) for v in V)
print('frames in each second:', ' '.join(str(per.get(s, 0)) for s in range(min(per), max(per) + 1)))
late = [v[1] - v[0] for v in V]
base = min(late)
late = [(x - base) / 1000 for x in late]
print('late arrival after the fastest frame, ms: half %.0f, 95%% %.0f, 99%% %.0f, most %.0f; over 200 ms: %d' % (pct(late, .5), pct(late, .95), pct(late, .99), max(late), sum(x > 200 for x in late)))
A = [a for a in rows['A'] if inside(a[0])]
if A:
    al = [(a[1] - a[0] - base) / 1000 for a in A]
    ad = Counter(round((b[0] - a[0]) / 1000) for a, b in zip(A, A[1:]))
    print('sound: %d packets, kind %d; time between them in ms: %s' % (len(A), A[0][3], ad.most_common(4)))
    print('  arrival against the fastest video frame, ms: least %.0f, half %.0f, most %.0f' % (min(al), pct(al, .5), max(al)))
R = [r for r in rows['R'] if inside(r[0])]
P = [p for p in rows['P'] if inside(p[0])]
if R:
    print('shown: %d, dropped by us: %d, sent but never shown: %d' % (len(R), sum(p[3] == 0 for p in P), len(V) - len(set(r[0] for r in R)) - sum(p[3] == 0 for p in P)))
    delay = [(r[1] - r[0] - base) / 1000 for r in R]
    print('delay from fastest arrival to screen, ms: half %.0f, 1%% to 99%%: %.0f to %.0f' % (pct(delay, .5), pct(delay, .01), pct(delay, .99)))
    # Judder: a frame stays on the TV for a different number of refreshes than on the phone
    off = Counter()
    where = []
    for a, b in zip(R, R[1:]):
        want, got = (b[0] - a[0]) / 16667, (b[1] - a[1]) / 16667
        if want > 12: continue
        e = round(got) - round(want)
        off[e] += 1
        if e: where.append((b[0] - t0) / 1e6)
    n = sum(off.values())
    # The decoder's report is one refresh late for a frame that is followed by a refresh without a new one.
    # So this counts too much where 60 and 30 fps mix. SurfaceFlinger's times are right: dumpsys SurfaceFlinger --latency.
    print('refreshes shown minus wanted:', dict(sorted(off.items())), '= %.2f%% wrong' % (100 * (n - off[0]) / max(n, 1)))
    print('  seconds with a wrong frame:', dict(sorted(Counter(int(x) for x in where).items())))
