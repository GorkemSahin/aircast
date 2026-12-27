package local.aircast;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import java.nio.ByteBuffer;

/** Turns the phone's AAC-ELD sound into plain samples. */
final class AacDecoder {
    interface Sink { void play(byte[] pcm, int at, int len, long phoneUs); }
    private final MediaCodec codec;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final Sink sink;
    private byte[] pcm = new byte[4096];

    AacDecoder(Sink sink) throws Exception {
        this.sink = sink;
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD);
        // AAC-ELD, 44.1 kHz, stereo, 480 samples in a packet
        f.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[] {(byte) 0xF8, (byte) 0xE8, 0x50, 0x00}));
        codec.configure(f, null, null, 0);
        codec.start();
    }

    void decode(byte[] b, long phoneUs) {
        int i = codec.dequeueInputBuffer(5_000);
        if (i >= 0) {
            ByteBuffer in = codec.getInputBuffer(i);
            in.clear();
            in.put(b);
            codec.queueInputBuffer(i, 0, b.length, phoneUs, 0);
        }
        while ((i = codec.dequeueOutputBuffer(info, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
            if (i < 0) continue;
            if (pcm.length < info.size) pcm = new byte[info.size];
            ByteBuffer o = codec.getOutputBuffer(i);
            o.position(info.offset);
            o.get(pcm, 0, info.size);
            codec.releaseOutputBuffer(i, false);
            if (info.size > 0) sink.play(pcm, 0, info.size, info.presentationTimeUs);
        }
    }

    void close() {
        try { codec.stop(); } catch (IllegalStateException ignored) { }
        codec.release();
    }
}
