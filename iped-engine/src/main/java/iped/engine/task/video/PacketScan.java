package iped.engine.task.video;

import static org.bytedeco.ffmpeg.global.avutil.AV_NOPTS_VALUE;

/**
 * Result of a scan of the packets of the first video stream of a file, used to
 * get its real time range. Only the first and the last packets with a timestamp
 * are kept, besides the durations stored in the file.
 */
class PacketScan {

    private final boolean tailOnly;
    private boolean timeout;
    private long packets;
    private long timedPackets;
    private boolean firstHasTime;
    private long firstPts;
    private double firstTimeBase;
    private long lastPts;
    private long lastDuration;
    private double lastTimeBase;
    private double streamDuration = Double.NaN;
    private double formatDuration = Double.NaN;

    /**
     * @param tailOnly
     *            true if just the first packet and the ones from the last keyframe
     *            to the end are read, instead of the whole file.
     */
    PacketScan(boolean tailOnly) {
        this.tailOnly = tailOnly;
    }

    /**
     * Adds a packet, in the order they are read.
     *
     * @param pts
     *            presentation timestamp, AV_NOPTS_VALUE if it has none.
     * @param duration
     *            0 if unknown.
     * @param timeBase
     *            unit of both, in seconds.
     */
    void addPacket(long pts, long duration, double timeBase) {
        boolean hasTime = pts != AV_NOPTS_VALUE;
        if (packets++ == 0) {
            firstHasTime = hasTime;
        }
        if (hasTime) {
            if (timedPackets++ == 0) {
                firstPts = pts;
                firstTimeBase = timeBase;
            }
            lastPts = pts;
            lastDuration = duration;
            lastTimeBase = timeBase;
        }
    }

    /**
     * @param streamDuration
     *            duration of the video stream stored in the file, in seconds, NaN
     *            if unknown.
     * @param formatDuration
     *            duration of the whole file stored in it, in seconds, NaN if
     *            unknown.
     */
    void setStoredDurations(double streamDuration, double formatDuration) {
        this.streamDuration = streamDuration;
        this.formatDuration = formatDuration;
    }

    void setTimeout(boolean timeout) {
        this.timeout = timeout;
    }

    /**
     * @return the timestamp of the first packet of the video that has one, in
     *         seconds, or NaN if unknown.
     */
    double getStart() {
        // In a tail scan only the first packet read is from the start of the video
        if (timedPackets == 0 || (tailOnly && !firstHasTime)) {
            return Double.NaN;
        }
        return FFmpegProbe.seconds(firstPts, firstTimeBase);
    }

    /**
     * @return the end of the last packet read that has a timestamp, in seconds, or
     *         NaN if there is none.
     */
    double getEnd() {
        if (timedPackets == 0) {
            return Double.NaN;
        }
        double end = FFmpegProbe.seconds(lastPts, lastTimeBase);
        return lastDuration == 0 ? end : end + FFmpegProbe.seconds(lastDuration, lastTimeBase);
    }

    /**
     * @return true if the last packet read is the last one of the video.
     */
    boolean isComplete() {
        if (timeout) {
            return false;
        }
        if (!tailOnly) {
            return true;
        }
        // A tail scan is trusted only if what was read agrees with the duration
        // stored in the file, which is not the case of truncated videos, for
        // example
        if (!firstHasTime || timedPackets < 2) {
            return false;
        }
        double stored = Double.isNaN(streamDuration) ? formatDuration : streamDuration;
        return stored > 0 && Math.abs(getEnd() - getStart() - stored) <= Math.max(1, stored * 0.005);
    }

    /**
     * @return true if packets were read but none of them has a timestamp.
     */
    boolean hasNoTimestamps() {
        return !timeout && packets > 0 && timedPackets == 0;
    }
}
