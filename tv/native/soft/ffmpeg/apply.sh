#!/bin/bash
# Adds hevcdsp10_neon.c to FFmpeg's source. Safe to run again.
set -euo pipefail
cd "$(dirname "$0")"
A=${1:-../../../../third_party/ffmpeg}/libavcodec/arm
cmp -s hevcdsp10_neon.c "$A/hevcdsp10_neon.c" || cp hevcdsp10_neon.c "$A/hevcdsp10_neon.c"
grep -q hevcdsp10_neon "$A/Makefile" || perl -pi -e 's{^(NEON-OBJS-\$\(CONFIG_HEVC_DECODER\)\s*\+= )}{$1arm/hevcdsp10_neon.o }' "$A/Makefile"
grep -q init_10_neon "$A/hevcdsp_init_neon.c" || perl -0pi -e 's/(av_cold void ff_hevc_dsp_init_neon)/void ff_hevc_dsp_init_10_neon(HEVCDSPContext *c);\n$1/; s/(    if \(bit_depth == 10\) \{\n)/$1        ff_hevc_dsp_init_10_neon(c);\n/' "$A/hevcdsp_init_neon.c"
grep -c "init_10_neon" "$A/hevcdsp_init_neon.c" | grep -qx 2 && grep -q "hevcdsp10_neon.o" "$A/Makefile" || { echo "FFmpeg's files look different, nothing changed there"; exit 1; }
