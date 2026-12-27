#!/usr/bin/env python3
"""Explains the header (SPS) of an H.264 stream. Usage: sps.py HEX, as logged by AirCast"""
import sys
b = bytes.fromhex(sys.argv[1]).replace(b'\0\0\3', b'\0\0')[1:]
bits = ''.join(f'{x:08b}' for x in b); p = 0
def u(n):
    global p; v = int(bits[p:p + n], 2); p += n; return v
def ue():
    z = 0
    while u(1) == 0: z += 1
    return (1 << z) - 1 + (u(z) if z else 0)
print('profile', u(8), 'flags', u(8), 'level', u(8), 'id', ue())
print('chroma', ue(), 'depth', ue(), ue(), 'bypass', u(1), 'scaling', u(1))
print('frame number bits', ue() + 4); t = ue(); print('order type', t, 'bits', ue() + 4 if t == 0 else '')
print('reference frames', ue(), 'gaps', u(1), 'size', (ue() + 1) * 16, (ue() + 1) * 16, 'progressive', u(1), 'direct8x8', u(1))
c = u(1); print('crop', [ue() for _ in range(4)] if c else None)
if u(1):
    print('aspect', u(8) if u(1) else None, 'overscan', u(1) if u(1) else None)
    if u(1): print('format', u(3), 'full range', u(1), 'color', (u(8), u(8), u(8)) if u(1) else None)
    print('chroma place', (ue(), ue()) if u(1) else None)
    print('timing', (u(32), u(32), u(1)) if u(1) else None)
    print('hrd', u(1), u(1), 'pic struct', u(1))
    print('restriction', dict(zip(('mv', 'bytes', 'mbbits', 'h', 'v', 'reorder', 'dpb'), (u(1), ue(), ue(), ue(), ue(), ue(), ue()))) if u(1) else None)
print('rest', bits[p:])
