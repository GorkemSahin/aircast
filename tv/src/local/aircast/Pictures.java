package local.aircast;

import android.media.MediaCodecInfo;
import android.media.MediaFormat;

/** The picture of a video, shown by the clock of a SoftPlayer. */
abstract class Pictures {
    interface Clock { /** Seconds in the video. */ double now(); }

    abstract void seek(double s);
    /** Returns when the surface is free. */
    abstract void stop();

    protected volatile double tick, period = 1 / 60.;   // when the screen refreshed once, and how often it does, in seconds
    private double lastShown, lastPts;
    /** From any thread, now and then. */
    void refreshes(double tick, double period) { this.tick = tick; this.period = period; }

    /**
     * The time to give the TV for a picture that belongs at "at". Without this, a time close to a refresh falls now before and
     * now after it, and pictures stay 1 and 3 refreshes instead of 2 and 2.
     */
    protected long refresh(double at, double pts) {
        double p = period, t = tick, next = lastShown + pts - lastPts;
        double shown = t + Math.round(((Math.abs(at - next) < p * .75 ? next : at) - t) / p) * p;
        lastShown = shown;
        lastPts = pts;
        return (long) ((shown - p / 2) * 1e9);   // the TV takes the first refresh after the given time
    }

    /** Some devices call an iPhone's HDR video Dolby Vision, and then have no decoder for it. It is HEVC with extra notes, and plays as that. */
    static MediaFormat plain(MediaFormat f) {
        if (!"video/dolby-vision".equals(f.getString(MediaFormat.KEY_MIME))) return f;
        f.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC);
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
        return f;
    }
}
