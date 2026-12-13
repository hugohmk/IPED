package iped.engine.task.video;

import static org.bytedeco.ffmpeg.global.avcodec.AVDISCARD_ALL;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_PROBE;
import static org.bytedeco.ffmpeg.global.avcodec.AV_PKT_DATA_DISPLAYMATRIX;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_free;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_side_data_get;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_unref;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_alloc_context3;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_descriptor_get;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_decoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_free_context;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_open2;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_parameters_to_context;
import static org.bytedeco.ffmpeg.global.avformat.av_read_frame;
import static org.bytedeco.ffmpeg.global.avformat.avformat_close_input;
import static org.bytedeco.ffmpeg.global.avformat.avformat_find_stream_info;
import static org.bytedeco.ffmpeg.global.avformat.avformat_seek_file;
import static org.bytedeco.ffmpeg.global.avutil.AVERROR_EOF;
import static org.bytedeco.ffmpeg.global.avutil.AVERROR_EXIT;
import static org.bytedeco.ffmpeg.global.avutil.AVMEDIA_TYPE_VIDEO;
import static org.bytedeco.ffmpeg.global.avutil.AV_NOPTS_VALUE;
import static org.bytedeco.ffmpeg.global.avutil.AV_TIME_BASE;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_iterate;
import static org.bytedeco.ffmpeg.global.avutil.av_display_rotation_get;

import java.awt.Dimension;
import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVCodecDescriptor;
import org.bytedeco.ffmpeg.avcodec.AVCodecParameters;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avcodec.AVPacketSideData;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVProgram;
import org.bytedeco.ffmpeg.avformat.AVStream;
import org.bytedeco.ffmpeg.avformat.AVStreamGroup;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVDictionaryEntry;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.PointerPointer;
import org.bytedeco.javacpp.PointerScope;

/**
 * Reads video information with the FFmpeg libraries, doing in-process what the
 * FFprobe program was called for.
 */
final class FFmpegProbe {

    // FFprobe sets it, to find all the streams of MPEG transport streams
    private static final String SCAN_ALL_PMTS = "scan_all_pmts";

    // The time a tail scan seeks to, in seconds, which is after the end of any
    // video
    private static final long AFTER_END = 999999999;

    private FFmpegProbe() {
    }

    /**
     * Reads the information of the video streams of a file into result, replacing
     * what it has. Does what this command and the parsing of its output did:
     * <p>
     * ffprobe -v error -select_streams v -show_entries stream:format:program -of
     * default=nw=1 -i in
     * <p>
     * The parsing took the first line of each kind, so the values come from the
     * first video stream FFprobe printed, which is the first one of a program if
     * there are programs, except the size, which comes from the first stream it
     * could open a decoder for, and the rotation, which comes from the first one
     * that has a display matrix. The tags of all the programs and video streams and
     * of the file are taken. Unlike from the text, their values are decoded as
     * UTF-8 whatever the platform, and are kept whole when they have line breaks or
     * "=".
     *
     * @param timeout
     *            in milliseconds.
     */
    static void readInfo(File in, VideoProcessResult result, int timeout) {
        long start = System.nanoTime();
        long duration = -1;
        Dimension dimension = null;
        String videoStream = null;
        int rotation = 0;
        float fps = -1;
        long bitRate = -1;
        String format = null;
        String codec = null;

        long deadline = FFmpegLibs.deadline(timeout);
        try (PointerScope scope = new PointerScope()) {
            AVFormatContext input = FFmpegLibs.openInput(FFmpegLibs.url(in), null, Map.of(SCAN_ALL_PMTS, "1"),
                    deadline);
            if (input != null) {
                try {
                    Dimension[] codedSizes;
                    // FFprobe printed nothing if it could not open a decoder
                    if (avformat_find_stream_info(input, (PointerPointer<?>) null) >= 0
                            && !FFmpegLibs.mustStop(deadline) && (codedSizes = openDecoders(input)) != null) {
                        List<AVStream> streams = getPrintedVideoStreams(input);
                        for (int i = 0; i < input.nb_programs(); i++) {
                            AVProgram program = input.programs(i);
                            if (program != null) {
                                putTags(program.metadata(), result.getClipInfos());
                            }
                        }
                        for (int i = 0; i < input.nb_streams(); i++) {
                            if (input.streams(i).codecpar().codec_type() == AVMEDIA_TYPE_VIDEO) {
                                putTags(input.streams(i).metadata(), result.getClipInfos());
                            }
                        }
                        putTags(input.metadata(), result.getClipInfos());

                        if (streams.isEmpty()) {
                            // The lines of the file were the first ones
                            if (input.duration() != AV_NOPTS_VALUE) {
                                duration = getMillis(input.duration(), 1 / (double) AV_TIME_BASE);
                            }
                            if (input.bit_rate() > 0) {
                                bitRate = input.bit_rate();
                            }
                        } else {
                            AVStream first = streams.get(0);
                            AVCodecParameters parameters = first.codecpar();
                            // MPlayer takes a stream number of a single digit
                            if (first.index() <= 9) {
                                videoStream = String.valueOf(first.index());
                            }
                            AVCodecDescriptor descriptor = avcodec_descriptor_get(parameters.codec_id());
                            format = descriptor == null ? "unknown" : descriptor.name().getString();
                            codec = descriptor == null || descriptor.long_name() == null ? "unknown"
                                    : descriptor.long_name().getString();
                            AVRational frameRate = first.avg_frame_rate();
                            fps = (float) frameRate.num() / (float) frameRate.den();
                            if (first.duration() != AV_NOPTS_VALUE) {
                                AVRational timeBase = first.time_base();
                                duration = getMillis(first.duration(), timeBase.num() / (double) timeBase.den());
                            }
                            if (parameters.bit_rate() > 0) {
                                bitRate = parameters.bit_rate();
                            }
                            boolean hasRotation = false;
                            for (AVStream stream : streams) {
                                if (dimension == null) {
                                    dimension = codedSizes[stream.index()];
                                }
                                if (!hasRotation) {
                                    Integer streamRotation = getRotation(stream.codecpar());
                                    if (streamRotation != null) {
                                        rotation = streamRotation;
                                        hasRotation = true;
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    avformat_close_input(input);
                }
            }
        }

        result.setVideoDuration(duration);
        result.setDimension(dimension);
        result.setVideoStream(videoStream);
        result.setRotation(rotation);
        result.setFPS(fps);
        result.setBitRate(bitRate);
        result.setVideoFormat(format);
        result.setVideoCodec(codec);
        if (FFmpegLibs.isVerbose()) {
            System.err.println("FFmpeg info of " + in + ": duration " + duration + " ms, dimension "
                    + (dimension == null ? null : dimension.width + "x" + dimension.height) + ", stream " + videoStream
                    + ", rotation " + rotation + ", codec " + format + " (" + (System.nanoTime() - start) / 1000000
                    + " ms)");
        }
    }

    /**
     * @return the video streams in the order FFprobe printed them: those of the
     *         programs, those of the stream groups, then all of them.
     */
    private static List<AVStream> getPrintedVideoStreams(AVFormatContext input) {
        List<AVStream> streams = new ArrayList<>();
        for (int i = 0; i < input.nb_programs(); i++) {
            AVProgram program = input.programs(i);
            if (program != null) {
                IntPointer indexes = program.stream_index();
                for (int j = 0; j < program.nb_stream_indexes(); j++) {
                    int index = indexes.get(j);
                    if (index >= 0 && index < input.nb_streams()) {
                        addIfVideo(input.streams(index), streams);
                    }
                }
            }
        }
        for (int i = 0; i < input.nb_stream_groups(); i++) {
            AVStreamGroup group = input.stream_groups(i);
            for (int j = 0; j < group.nb_streams(); j++) {
                addIfVideo(group.streams(j), streams);
            }
        }
        for (int i = 0; i < input.nb_streams(); i++) {
            addIfVideo(input.streams(i), streams);
        }
        return streams;
    }

    private static void addIfVideo(AVStream stream, List<AVStream> streams) {
        if (stream.codecpar().codec_type() == AVMEDIA_TYPE_VIDEO) {
            streams.add(stream);
        }
    }

    /**
     * Opens a decoder for each stream that has one, as FFprobe did.
     *
     * @return for each stream, the size of its frames as coded, as the decoder
     *         knows it before decoding any (e.g. 0x0 for MPEG-1 and MPEG-2, whose
     *         decoder learns it from the frames), or null if it is not a video
     *         stream or there is no decoder for it. Null if a decoder could not be
     *         opened.
     */
    private static Dimension[] openDecoders(AVFormatContext input) {
        Dimension[] codedSizes = new Dimension[input.nb_streams()];
        for (int i = 0; i < input.nb_streams(); i++) {
            AVStream stream = input.streams(i);
            AVCodecParameters parameters = stream.codecpar();
            AVCodec decoder = parameters.codec_id() == AV_CODEC_ID_PROBE ? null
                    : avcodec_find_decoder(parameters.codec_id());
            if (decoder == null) {
                continue;
            }
            AVCodecContext context = avcodec_alloc_context3(decoder);
            if (context == null) {
                return null;
            }
            try {
                if (avcodec_parameters_to_context(context, parameters) < 0) {
                    return null;
                }
                context.pkt_timebase(stream.time_base());
                // The decoder gets the coded size from the headers when it is opened
                if (avcodec_open2(context, decoder, (AVDictionary) null) < 0) {
                    return null;
                }
                if (parameters.codec_type() == AVMEDIA_TYPE_VIDEO) {
                    codedSizes[i] = new Dimension(context.coded_width(), context.coded_height());
                }
            } finally {
                avcodec_free_context(context);
            }
        }
        return codedSizes;
    }

    private static long getMillis(long ts, double timeBase) {
        double seconds = seconds(ts, timeBase);
        return Double.isNaN(seconds) ? -1 : (long) (1000 * seconds);
    }

    /**
     * @return the clockwise rotation, in degrees from 0 to 359, the stream must be
     *         shown with, or null if it has no display matrix.
     */
    private static Integer getRotation(AVCodecParameters parameters) {
        AVPacketSideData matrix = av_packet_side_data_get(parameters.coded_side_data(), parameters.nb_coded_side_data(),
                AV_PKT_DATA_DISPLAYMATRIX);
        if (matrix == null || matrix.size() < 9 * Integer.BYTES) {
            return null;
        }
        // The angle is counterclockwise; FFprobe printed it as an integer
        double angle = av_display_rotation_get(new IntPointer(matrix.data()));
        int rotation = Double.isNaN(angle) ? 0 : (int) -(long) angle;
        return rotation < 0 ? rotation + 360 : rotation;
    }

    private static void putTags(AVDictionary dictionary, Map<String, String> tags) {
        AVDictionaryEntry entry = null;
        while ((entry = av_dict_iterate(dictionary, entry)) != null) {
            // Spaces and control characters around "key=value" are removed, as
            // they were from the lines FFprobe printed
            String key = entry.key().getString(StandardCharsets.UTF_8);
            String value = entry.value().getString(StandardCharsets.UTF_8);
            int start = 0;
            while (start < key.length() && key.charAt(start) <= ' ') {
                start++;
            }
            int end = value.length();
            while (end > 0 && value.charAt(end - 1) <= ' ') {
                end--;
            }
            if (end > 0) {
                tags.put(key.substring(start), value.substring(0, end));
            }
        }
    }

    /**
     * Reads the packets of the first video stream, without decoding them. Does what
     * this command did:
     * <p>
     * ffprobe -v error -fflags +discardcorrupt -select_streams v:0 -show_entries
     * packet=pts_time,duration_time:stream=duration:format=duration -of csv=p=1 -i
     * in
     * <p>
     * which, for a tail scan, also had: -read_intervals %+#1,999999999%+#1000000000
     *
     * @param tailOnly
     *            if true, reads just the first packet and the ones from the last
     *            keyframe to the end, instead of the whole file.
     * @param timeout
     *            in milliseconds.
     */
    static PacketScan scanPackets(File in, boolean tailOnly, int timeout) {
        long start = System.nanoTime();
        PacketScan scan = new PacketScan(tailOnly);
        long deadline = FFmpegLibs.deadline(timeout);
        // Whether it was stopped by the deadline or an interruption: an incomplete
        // scan, as when FFprobe was killed
        boolean stopped = false;
        try (PointerScope scope = new PointerScope()) {
            // Corrupt packets are discarded here too, as they are not decoded
            // when the frames are extracted
            AVFormatContext input = FFmpegLibs.openInput(FFmpegLibs.url(in), null,
                    Map.of(SCAN_ALL_PMTS, "1", "fflags", "+discardcorrupt"), deadline);
            if (input == null) {
                stopped = FFmpegLibs.mustStop(deadline);
            } else {
                AVPacket packet = av_packet_alloc();
                try {
                    if (packet != null) {
                        if (avformat_find_stream_info(input, (PointerPointer<?>) null) < 0
                                || FFmpegLibs.mustStop(deadline)) {
                            stopped = FFmpegLibs.mustStop(deadline);

                        } else if (openDecoders(input) != null) {
                            // FFprobe read nothing if it could not open a decoder
                            stopped = scanPackets(input, packet, tailOnly, scan, deadline);
                        }
                    }
                } finally {
                    av_packet_free(packet);
                    avformat_close_input(input);
                }
            }
        }
        scan.setTimeout(stopped);
        if (FFmpegLibs.isVerbose()) {
            System.err.println("FFmpeg " + (tailOnly ? "tail" : "full") + " packet scan of " + in + ": start "
                    + scan.getStart() + " s, end " + scan.getEnd() + " s, complete " + scan.isComplete() + ", stopped "
                    + stopped + " (" + (System.nanoTime() - start) / 1000000 + " ms)");
        }
        return scan;
    }

    /**
     * @return true if it was stopped by the deadline or an interruption.
     */
    private static boolean scanPackets(AVFormatContext input, AVPacket packet, boolean tailOnly, PacketScan scan,
            long deadline) {
        AVStream video = null;
        for (int i = 0; i < input.nb_streams(); i++) {
            AVStream stream = input.streams(i);
            if (video == null && stream.codecpar().codec_type() == AVMEDIA_TYPE_VIDEO) {
                video = stream;
            } else {
                stream.discard(AVDISCARD_ALL);
            }
        }

        if (tailOnly) {
            // One packet from the start, then seeks to a time after the end,
            // which goes to the last keyframe, and reads until the end
            if (readPackets(input, packet, video, 1, scan, deadline)) {
                return true;
            }
            int ret = avformat_seek_file(input, -1, -Long.MAX_VALUE, AFTER_END * AV_TIME_BASE, Long.MAX_VALUE, 0);
            if (ret < 0) {
                // FFprobe printed nothing more
                return isStopped(ret, deadline);
            }
        }
        if (readPackets(input, packet, video, Long.MAX_VALUE, scan, deadline)) {
            return true;
        }

        double streamDuration = Double.NaN;
        if (video != null && video.duration() != AV_NOPTS_VALUE) {
            AVRational timeBase = video.time_base();
            streamDuration = seconds(video.duration(), timeBase.num() / (double) timeBase.den());
        }
        double formatDuration = input.duration() == AV_NOPTS_VALUE ? Double.NaN
                : seconds(input.duration(), 1 / (double) AV_TIME_BASE);
        scan.setStoredDurations(streamDuration, formatDuration);
        return false;
    }

    /**
     * Reads packets until the end of the input, an error, the deadline or the
     * packet of the video stream that comes after maxPackets of them.
     *
     * @return true if it was stopped by the deadline or an interruption.
     */
    private static boolean readPackets(AVFormatContext input, AVPacket packet, AVStream video, long maxPackets,
            PacketScan scan, long deadline) {
        int index = video == null ? -1 : video.index();
        AVRational timeBase = video == null ? null : video.time_base();
        long count = 0;
        while (true) {
            if (FFmpegLibs.mustStop(deadline)) {
                return true;
            }
            int ret = av_read_frame(input, packet);
            if (ret < 0) {
                return isStopped(ret, deadline);
            }
            boolean last = false;
            if (packet.stream_index() == index) {
                last = count++ >= maxPackets;
                if (!last) {
                    scan.addPacket(packet.pts(), packet.duration(), timeBase.num() / (double) timeBase.den());
                }
            }
            av_packet_unref(packet);
            if (last) {
                return false;
            }
        }
    }

    /**
     * @param ret
     *            error returned by a function that reads the input.
     * @return true if the error comes from the deadline or an interruption.
     */
    private static boolean isStopped(int ret, long deadline) {
        // The interrupt callback makes the reading fail with AVERROR_EXIT
        return ret == AVERROR_EXIT || (ret != AVERROR_EOF && FFmpegLibs.mustStop(deadline));
    }

    /**
     * @param ts
     *            a timestamp or a duration.
     * @param timeBase
     *            its unit, in seconds.
     * @return the time in seconds, rounded to microseconds as FFprobe prints it,
     *         which keeps the values it gave. NaN if it is not a number.
     */
    static double seconds(long ts, double timeBase) {
        double seconds = timeBase * ts;
        if (!Double.isFinite(seconds)) {
            return Double.NaN;
        }
        double rounded = new BigDecimal(seconds).setScale(6, RoundingMode.HALF_EVEN).doubleValue();
        return rounded == 0 && seconds < 0 ? -0.0 : rounded;
    }
}
