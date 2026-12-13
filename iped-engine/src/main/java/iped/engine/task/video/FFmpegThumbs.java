package iped.engine.task.video;

import static org.bytedeco.ffmpeg.avutil.AVFrame.AV_FRAME_FLAG_INTERLACED;
import static org.bytedeco.ffmpeg.avutil.AVFrame.AV_FRAME_FLAG_TOP_FIELD_FIRST;
import static org.bytedeco.ffmpeg.global.avcodec.AVDISCARD_ALL;
import static org.bytedeco.ffmpeg.global.avcodec.AVDISCARD_NONE;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_CONFIG_COLOR_RANGE;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_CONFIG_PIX_FORMAT;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_FLAG_QSCALE;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_MJPEG;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_RECEIVE_FRAME_FLAG_SYNCHRONOUS;
import static org.bytedeco.ffmpeg.global.avcodec.AV_FIELD_BB;
import static org.bytedeco.ffmpeg.global.avcodec.AV_FIELD_PROGRESSIVE;
import static org.bytedeco.ffmpeg.global.avcodec.AV_FIELD_TT;
import static org.bytedeco.ffmpeg.global.avcodec.AV_PKT_DATA_FRAME_CROPPING;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_free;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_side_data_get;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_unref;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_alloc_context3;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_decoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_encoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_free_context;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_get_supported_config;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_open2;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_parameters_to_context;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_receive_frame_flags;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_receive_packet;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_send_frame;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_send_packet;
import static org.bytedeco.ffmpeg.global.avfilter.AV_BUFFERSINK_FLAG_NO_REQUEST;
import static org.bytedeco.ffmpeg.global.avfilter.AV_BUFFERSRC_FLAG_PUSH;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersink_get_alpha_mode;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersink_get_color_range;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersink_get_colorspace;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersink_get_format;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersink_get_frame_flags;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersink_get_h;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersink_get_time_base;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersink_get_w;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersrc_add_frame_flags;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersrc_parameters_alloc;
import static org.bytedeco.ffmpeg.global.avfilter.av_buffersrc_parameters_set;
import static org.bytedeco.ffmpeg.global.avfilter.avfilter_get_by_name;
import static org.bytedeco.ffmpeg.global.avfilter.avfilter_graph_alloc;
import static org.bytedeco.ffmpeg.global.avfilter.avfilter_graph_alloc_filter;
import static org.bytedeco.ffmpeg.global.avfilter.avfilter_graph_config;
import static org.bytedeco.ffmpeg.global.avfilter.avfilter_graph_free;
import static org.bytedeco.ffmpeg.global.avfilter.avfilter_graph_parse2;
import static org.bytedeco.ffmpeg.global.avfilter.avfilter_init_dict;
import static org.bytedeco.ffmpeg.global.avfilter.avfilter_inout_free;
import static org.bytedeco.ffmpeg.global.avfilter.avfilter_link;
import static org.bytedeco.ffmpeg.global.avformat.av_guess_frame_rate;
import static org.bytedeco.ffmpeg.global.avformat.av_read_frame;
import static org.bytedeco.ffmpeg.global.avformat.avformat_close_input;
import static org.bytedeco.ffmpeg.global.avformat.avformat_find_stream_info;
import static org.bytedeco.ffmpeg.global.avutil.AVCOL_SPC_UNSPECIFIED;
import static org.bytedeco.ffmpeg.global.avutil.AVERROR_EAGAIN;
import static org.bytedeco.ffmpeg.global.avutil.AVERROR_EOF;
import static org.bytedeco.ffmpeg.global.avutil.AVMEDIA_TYPE_VIDEO;
import static org.bytedeco.ffmpeg.global.avutil.AV_FRAME_CROP_UNALIGNED;
import static org.bytedeco.ffmpeg.global.avutil.AV_FRAME_DATA_DISPLAYMATRIX;
import static org.bytedeco.ffmpeg.global.avutil.AV_NOPTS_VALUE;
import static org.bytedeco.ffmpeg.global.avutil.AV_PICTURE_TYPE_NONE;
import static org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_NONE;
import static org.bytedeco.ffmpeg.global.avutil.FF_QP2LAMBDA;
import static org.bytedeco.ffmpeg.global.avutil.av_alpha_mode_name;
import static org.bytedeco.ffmpeg.global.avutil.av_color_range_name;
import static org.bytedeco.ffmpeg.global.avutil.av_color_space_name;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_free;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_set;
import static org.bytedeco.ffmpeg.global.avutil.av_display_rotation_get;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_alloc;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_apply_cropping;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_free;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_get_side_data;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_remove_side_data;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_unref;
import static org.bytedeco.ffmpeg.global.avutil.av_free;
import static org.bytedeco.ffmpeg.global.avutil.av_get_pix_fmt_name;
import static org.bytedeco.ffmpeg.global.avutil.av_rescale;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.IntFunction;

import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avcodec.AVPacketSideData;
import org.bytedeco.ffmpeg.avfilter.AVBufferSrcParameters;
import org.bytedeco.ffmpeg.avfilter.AVFilterContext;
import org.bytedeco.ffmpeg.avfilter.AVFilterGraph;
import org.bytedeco.ffmpeg.avfilter.AVFilterInOut;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVStream;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.avutil.AVFrameSideData;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.PointerPointer;
import org.bytedeco.javacpp.PointerScope;

/**
 * Extracts frames of a video with the FFmpeg libraries, doing in-process what
 * the FFmpeg program was called for, the same way it does: the frames go from a
 * demuxer to a decoder, then to a graph of filters and to a JPEG encoder.
 * <p>
 * The concat demuxer gets a list with one entry per thumb: each entry seeks to
 * its target time (inpoint) and reads the next 2 seconds. The duration gives
 * each entry its own slot in the output timeline, keeping the timestamps
 * increasing. A single decoder handles the entries one after the other, which
 * helps in broken or partial videos, where an entry may begin at a point a new
 * decoder cannot start from.
 * <p>
 * The select filter keeps only the first frame at or after each inpoint:
 * concatdec_select drops the frames decoded before it (from the previous
 * keyframe) and the prev_selected_t test drops the ones after it.
 */
final class FFmpegThumbs {

    private static final String SELECT = "select='concatdec_select*not(lt(t-prev_selected_t,5))'";

    /**
     * Limits the extractions done at the same time. The libraries serialize part of
     * the work of all the threads of the process: in the Windows binaries, the
     * formatting of decimal numbers takes a global lock, and the concat demuxer
     * formats the timestamps of each packet for a debug message. With more
     * extractions at the same time, they spend more time waiting for each other
     * than working: with 48 threads, 2.5 times the CPU time and 1.5 times the time
     * of 8 threads.
     */
    private static final Semaphore SLOTS = new Semaphore(
            Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2)), true);

    // Quality of the JPEG images, from 1 (best) to 31
    private static final int QUALITY = 2;

    private final int numThumbs;
    private final int width;
    private final int height;
    private final File dir;
    private final String prefix;
    private final long deadline;

    private AVFormatContext input;
    private AVStream stream;
    private AVCodecContext decoder;
    // Of the stream, set in the frames if it is known
    private AVRational sampleAspectRatio;
    private AVRational frameRate;
    private AVCodecContext encoder;
    private AVPacket packet;
    // Decoded
    private AVFrame frame;
    // Out of the filters
    private AVFrame filtered;

    private AVFilterGraph graph;
    private AVFilterContext source;
    private AVFilterContext sink;

    // What the graph was built for: when a frame differs, it is built again
    private int format = AV_PIX_FMT_NONE;
    private int frameWidth;
    private int frameHeight;
    private int colorSpace;
    private int colorRange;
    private int alphaMode;
    private boolean hasMatrix;
    // Display matrix of the frames, which tells how to rotate and flip them
    private int[] matrix;

    // What comes out of the first graph, which the next ones have to keep
    // because the encoder is opened for it
    private String outFormat;
    private int outWidth;
    private int outHeight;

    // Timestamp and estimated duration of the last frame decoded
    private long lastPts = AV_NOPTS_VALUE;
    private long lastDuration;
    private long decoded;

    private int written;
    private boolean timeout;

    private FFmpegThumbs(int numThumbs, int width, int height, File dir, String prefix, long deadline) {
        this.numThumbs = numThumbs;
        this.width = width;
        this.height = height;
        this.dir = dir;
        this.prefix = prefix;
        this.deadline = deadline;
    }

    /**
     * Extracts numThumbs frames into dir, as prefix + number (5 digits, from 1) +
     * ".jpg". The targets are the centers of numThumbs equal slices of the video.
     * The frame taken for each target is the first one at or after it, if there is
     * one in the next 2 seconds. Does what this command did:
     * <p>
     * ffmpeg -v error -filter_threads 1 -copyts -fflags +discardcorrupt -f concat
     * -safe 0 -segment_time_metadata 1 -i list -map 0:v:0 -vf
     * select='concatdec_select*not(lt(t-prev_selected_t,5))',scale=width:height
     * -fps_mode passthrough -frames:v numThumbs -threads 1 -q:v 2 -start_number 1
     * prefix%05d.jpg
     * <p>
     * where list had these lines for each target t:
     * <p>
     * file 'file:in'<br>
     * inpoint t<br>
     * outpoint t + 2<br>
     * duration duration + 10
     *
     * @param videoStart
     *            time of the first frame of the video, in seconds.
     * @param duration
     *            of the video, in seconds.
     * @param width
     *            of the extracted frames, already rotated as the video asks for.
     * @param height
     *            of the extracted frames, already rotated as the video asks for.
     * @param timeout
     *            in milliseconds. The frames extracted before it are kept.
     * @return true if the timeout was reached.
     */
    static boolean extract(File in, int numThumbs, double videoStart, double duration, int width, int height, File dir,
            String prefix, int timeout) {
        // The time waited for a slot does not count in the timeout
        try {
            SLOTS.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        try {
            return extract(in, numThumbs, videoStart, duration, width, height, dir, prefix,
                    FFmpegLibs.deadline(timeout));
        } finally {
            SLOTS.release();
        }
    }

    private static boolean extract(File in, int numThumbs, double videoStart, double duration, int width, int height,
            File dir, String prefix, long deadline) {
        long start = System.nanoTime();
        FFmpegThumbs thumbs = new FFmpegThumbs(numThumbs, width, height, dir, prefix, deadline);
        try (PointerScope scope = new PointerScope()) {
            try {
                thumbs.open(in, videoStart, duration);
                thumbs.run();

            } catch (IOException e) {
                // The frames extracted before the failure are kept
                thumbs.timeout = FFmpegLibs.isExpired(deadline);

            } finally {
                thumbs.close();
            }
        }
        if (FFmpegLibs.isVerbose()) {
            System.err.println("FFmpeg thumbs of " + in + ": " + numThumbs + " from " + videoStart + " s in " + duration
                    + " s, " + width + "x" + height + ": " + thumbs.written + " written, timeout " + thumbs.timeout
                    + " (" + (System.nanoTime() - start) / 1000000 + " ms)");
        }
        return thumbs.timeout;
    }

    private void open(File in, double videoStart, double duration) throws IOException {
        // The single quotes of the file name are escaped as the list requires
        String file = "file '" + FFmpegLibs.url(in).replace("'", "'\\''") + "'\n";
        StringBuilder list = new StringBuilder("data:text/plain,");
        for (int i = 0; i < numThumbs; i++) {
            double t = videoStart + duration * (i + 0.5) / numThumbs;
            list.append(file).append(String.format(Locale.ROOT, "inpoint %.6f\noutpoint %.6f\nduration %.6f\n", t,
                    t + 2, duration + 10));
        }
        // "discardcorrupt" drops the incomplete last packet of truncated videos,
        // which otherwise may stop the reading of all the other entries (the
        // concat demuxer fails to convert it in H.264 videos)
        input = FFmpegLibs.openInput(list.toString(), "concat",
                Map.of("safe", "0", "segment_time_metadata", "1", "fflags", "+discardcorrupt"), deadline);
        if (input == null) {
            throw new IOException("Could not open " + in);
        }
        // What it does not find may be found when decoding
        avformat_find_stream_info(input, (PointerPointer<?>) null);

        for (int i = 0; i < input.nb_streams(); i++) {
            AVStream s = input.streams(i);
            if (stream == null && s.codecpar().codec_type() == AVMEDIA_TYPE_VIDEO) {
                stream = s;
                s.discard(AVDISCARD_NONE);
            } else {
                s.discard(AVDISCARD_ALL);
            }
        }
        if (stream == null) {
            throw new IOException("No video stream in " + in);
        }

        AVCodec codec = avcodec_find_decoder(stream.codecpar().codec_id());
        if (codec == null || (decoder = avcodec_alloc_context3(codec)) == null) {
            throw new IOException("No decoder for " + in);
        }
        check(avcodec_parameters_to_context(decoder, stream.codecpar()));
        if (stream.sample_aspect_ratio().num() != 0) {
            decoder.sample_aspect_ratio(stream.sample_aspect_ratio());
        }
        sampleAspectRatio = new AVRational().num(decoder.sample_aspect_ratio().num())
                .den(decoder.sample_aspect_ratio().den());
        frameRate = av_guess_frame_rate(input, stream, null);
        decoder.pkt_timebase(stream.time_base());
        // The frames are cropped here, so that it is not limited by the
        // alignment of the data (see filter())
        decoder.apply_cropping(0);
        AVDictionary options = new AVDictionary(null);
        av_dict_set(options, "threads", "auto", 0);
        int ret = avcodec_open2(decoder, codec, options);
        av_dict_free(options);
        check(ret);

        encoder = avcodec_alloc_context3(avcodec_find_encoder(AV_CODEC_ID_MJPEG));
        packet = av_packet_alloc();
        frame = av_frame_alloc();
        filtered = av_frame_alloc();
        if (encoder == null || packet == null || frame == null || filtered == null) {
            throw new IOException("Out of memory");
        }
        encoder.flags(encoder.flags() | AV_CODEC_FLAG_QSCALE);
        encoder.global_quality(FF_QP2LAMBDA * QUALITY);
    }

    private void close() {
        if (graph != null) {
            avfilter_graph_free(graph);
        }
        if (filtered != null) {
            av_frame_free(filtered);
        }
        if (frame != null) {
            av_frame_free(frame);
        }
        if (packet != null) {
            av_packet_free(packet);
        }
        if (encoder != null) {
            avcodec_free_context(encoder);
        }
        if (decoder != null) {
            avcodec_free_context(decoder);
        }
        if (input != null) {
            avformat_close_input(input);
        }
    }

    private static void check(int ret) throws IOException {
        if (ret < 0) {
            throw new IOException("FFmpeg error " + ret);
        }
    }

    /**
     * Reads, decodes, filters and writes the frames, until all the thumbs are
     * written, the input ends or the deadline is reached.
     */
    private void run() throws IOException {
        boolean endOfInput = false;
        while (written < numThumbs) {
            if (FFmpegLibs.mustStop(deadline)) {
                timeout = FFmpegLibs.isExpired(deadline);
                return;
            }
            if (!endOfInput) {
                int ret = av_read_frame(input, packet);
                if (ret == AVERROR_EAGAIN()) {
                    // Not expected from files, but the FFmpeg program tries again
                    // after a while
                    sleep();
                    continue;
                }
                // An error ends the input like its end does
                if (ret < 0) {
                    endOfInput = true;

                } else if (packet.stream_index() != stream.index() || packet.size() == 0) {
                    // An empty packet would tell the decoder that the input ended
                    av_packet_unref(packet);
                    continue;
                }
            }
            // At the end of the input, the frames still in the decoder are taken
            int ret = avcodec_send_packet(decoder, endOfInput ? null : packet);
            av_packet_unref(packet);
            if (ret == AVERROR_EOF && !endOfInput) {
                return;
            }
            while (written < numThumbs) {
                if (FFmpegLibs.mustStop(deadline)) {
                    timeout = FFmpegLibs.isExpired(deadline);
                    return;
                }
                // As the FFmpeg program does, the first frame is waited for
                // even if the decoder could take more packets before it
                ret = avcodec_receive_frame_flags(decoder, frame,
                        decoded == 0 ? AV_CODEC_RECEIVE_FRAME_FLAG_SYNCHRONOUS : 0);
                if (ret == AVERROR_EOF) {
                    return;
                }
                if (ret == AVERROR_EAGAIN()) {
                    break;
                }
                // Frames with errors are skipped
                if (ret >= 0) {
                    decoded++;
                    filter();
                    av_frame_unref(frame);
                }
            }
        }
    }

    private static void sleep() throws IOException {
        try {
            Thread.sleep(10);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    /**
     * Sends the decoded frame to the filters and writes what comes out of them.
     */
    private void filter() throws IOException {
        frame.time_base(decoder.pkt_timebase());
        long pts = frame.best_effort_timestamp();
        if (pts == AV_NOPTS_VALUE) {
            // No timestamp: follows the previous frame
            pts = lastPts == AV_NOPTS_VALUE ? 0 : lastPts + lastDuration;
        }
        frame.pts(pts);
        lastDuration = estimateDuration(pts);
        lastPts = pts;

        if (sampleAspectRatio.num() != 0) {
            frame.sample_aspect_ratio(sampleAspectRatio);
        }
        check(av_frame_apply_cropping(frame, AV_FRAME_CROP_UNALIGNED));

        AVFrameSideData sideData = av_frame_get_side_data(frame, AV_FRAME_DATA_DISPLAYMATRIX);
        int[] frameMatrix = null;
        if (sideData != null && sideData.size() >= 9 * Integer.BYTES) {
            frameMatrix = new int[9];
            new IntPointer(sideData.data()).get(frameMatrix);
        }
        if (graph == null || format != frame.format() || frameWidth != frame.width() || frameHeight != frame.height()
                || colorSpace != frame.colorspace() || colorRange != frame.color_range()
                || alphaMode != frame.alpha_mode() || hasMatrix != (frameMatrix != null)
                || (hasMatrix && !Arrays.equals(matrix, frameMatrix))) {
            format = frame.format();
            frameWidth = frame.width();
            frameHeight = frame.height();
            colorSpace = frame.colorspace();
            colorRange = frame.color_range();
            alphaMode = frame.alpha_mode();
            hasMatrix = frameMatrix != null;
            // When the matrix is gone, the last one goes on being used
            if (hasMatrix) {
                matrix = frameMatrix;
            }
            buildGraph();
        }
        // The graph rotates and flips the frames as the matrix tells
        av_frame_remove_side_data(frame, AV_FRAME_DATA_DISPLAYMATRIX);
        check(av_buffersrc_add_frame_flags(source, frame, AV_BUFFERSRC_FLAG_PUSH));

        while (written < numThumbs) {
            int ret = av_buffersink_get_frame_flags(sink, filtered, AV_BUFFERSINK_FLAG_NO_REQUEST);
            if (ret == AVERROR_EAGAIN() || ret == AVERROR_EOF) {
                break;
            }
            check(ret);
            try {
                write();
            } finally {
                av_frame_unref(filtered);
            }
        }
    }

    /**
     * @return the duration of the decoded frame, in the time base of the stream, to
     *         give a timestamp to the next frame if it has none.
     */
    private long estimateDuration(long pts) {
        AVRational timeBase = frame.time_base();
        long diff = lastPts == AV_NOPTS_VALUE ? -1 : pts - lastPts;
        long duration = frame.duration();
        // A duration of 1 is likely made up when the frames are farther apart
        if (duration > 0 && !(duration == 1 && diff > 2)) {
            return duration;
        }
        if (diff > 0) {
            return diff;
        }
        if (duration > 0) {
            return duration;
        }
        AVRational rate = decoder.framerate();
        if (rate.num() != 0 && rate.den() != 0) {
            long fields = frame.repeat_pict() + 2;
            long codecDuration = av_rescale(fields, (long) rate.den() * timeBase.den(),
                    2L * rate.num() * timeBase.num());
            if (codecDuration > 0) {
                return codecDuration;
            }
        }
        rate = stream.avg_frame_rate();
        if (rate.num() != 0 && rate.den() != 0) {
            long frameDuration = av_rescale(1, (long) rate.den() * timeBase.den(), (long) rate.num() * timeBase.num());
            if (frameDuration > 0) {
                return frameDuration;
            }
        }
        return Math.max(lastDuration, 1);
    }

    /**
     * Builds the graph of filters for the format of the decoded frame: source,
     * cropping and rotation asked by the file, selection, scaling, conversion to a
     * format of the encoder and sink.
     */
    private void buildGraph() throws IOException {
        if (graph != null) {
            avfilter_graph_free(graph);
        }
        graph = avfilter_graph_alloc();
        if (graph == null) {
            throw new IOException("Out of memory");
        }
        graph.nb_threads(1);

        source = avfilter_graph_alloc_filter(graph, avfilter_get_by_name("buffer"), "in");
        sink = avfilter_graph_alloc_filter(graph, avfilter_get_by_name("buffersink"), "out");
        AVBufferSrcParameters parameters = av_buffersrc_parameters_alloc();
        if (source == null || sink == null || parameters == null) {
            av_free(parameters);
            throw new IOException("Out of memory");
        }
        parameters.format(format);
        parameters.width(frameWidth);
        parameters.height(frameHeight);
        parameters.time_base(frame.time_base());
        parameters.frame_rate(frameRate);
        if (frame.sample_aspect_ratio().den() > 0) {
            parameters.sample_aspect_ratio(frame.sample_aspect_ratio());
        }
        parameters.color_space(colorSpace);
        parameters.color_range(colorRange);
        parameters.alpha_mode(alphaMode);
        int ret = av_buffersrc_parameters_set(source, parameters);
        av_free(parameters);
        check(ret);
        check(avfilter_init_dict(source, (AVDictionary) null));
        check(avfilter_init_dict(sink, (AVDictionary) null));

        StringBuilder filters = new StringBuilder();
        filters.append(getCropFilter()).append(getRotationFilters());
        filters.append(SELECT).append(",scale=").append(width).append(':').append(height);
        if (outFormat == null) {
            String formats = getSupported(AV_CODEC_CONFIG_PIX_FORMAT, f -> av_get_pix_fmt_name(f));
            String ranges = getSupported(AV_CODEC_CONFIG_COLOR_RANGE, r -> av_color_range_name(r));
            filters.append(",format=");
            if (formats != null) {
                filters.append("pix_fmts=").append(formats).append(':');
            }
            if (ranges != null) {
                filters.append("color_ranges=").append(ranges);
            }
        } else {
            // As the FFmpeg program does when the graph is built again
            filters.append(",scale=").append(outWidth).append(':').append(outHeight).append(",format=")
                    .append(outFormat);
        }

        AVFilterInOut inputs = new AVFilterInOut(null);
        AVFilterInOut outputs = new AVFilterInOut(null);
        try {
            check(avfilter_graph_parse2(graph, filters.toString(), inputs, outputs));
            check(avfilter_link(source, 0, inputs.filter_ctx(), inputs.pad_idx()));
            check(avfilter_link(outputs.filter_ctx(), outputs.pad_idx(), sink, 0));
        } finally {
            avfilter_inout_free(inputs);
            avfilter_inout_free(outputs);
        }
        check(avfilter_graph_config(graph, null));

        if (outFormat == null) {
            outWidth = av_buffersink_get_w(sink);
            outHeight = av_buffersink_get_h(sink);
            outFormat = "pix_fmts=" + av_get_pix_fmt_name(av_buffersink_get_format(sink)).getString();
            if (av_buffersink_get_colorspace(sink) != AVCOL_SPC_UNSPECIFIED) {
                outFormat += ":color_spaces=" + av_color_space_name(av_buffersink_get_colorspace(sink)).getString();
            }
            outFormat += ":color_ranges=" + av_color_range_name(av_buffersink_get_color_range(sink)).getString();
            if (av_buffersink_get_alpha_mode(sink) != 0) {
                outFormat += ":alpha_modes=" + av_alpha_mode_name(av_buffersink_get_alpha_mode(sink)).getString();
            }
        }
    }

    /**
     * @return the filter that applies the cropping stored in the file, followed by
     *         a comma, or an empty string if there is none.
     */
    private String getCropFilter() {
        AVPacketSideData cropping = av_packet_side_data_get(stream.codecpar().coded_side_data(),
                stream.codecpar().nb_coded_side_data(), AV_PKT_DATA_FRAME_CROPPING);
        if (cropping == null || cropping.size() < 4 * Integer.BYTES) {
            return "";
        }
        int[] crop = new int[4];
        new IntPointer(cropping.data()).get(crop);
        if ((crop[0] | crop[1] | crop[2] | crop[3]) == 0) {
            return "";
        }
        String top = Integer.toUnsignedString(crop[0]);
        String bottom = Integer.toUnsignedString(crop[1]);
        String left = Integer.toUnsignedString(crop[2]);
        String right = Integer.toUnsignedString(crop[3]);
        return "crop=w=iw-" + left + "-" + right + ":h=ih-" + top + "-" + bottom + ":x=" + left + ":y=" + top + ",";
    }

    /**
     * @return the filters that rotate and flip the frames as their display matrix
     *         tells, each followed by a comma.
     */
    private String getRotationFilters() {
        if (matrix == null) {
            return "";
        }
        // Clockwise, in whole degrees from 0 to 360
        double angle = av_display_rotation_get(matrix);
        angle = -Math.copySign(Math.floor(Math.abs(angle) + 0.5), angle);
        angle -= 360 * Math.floor(angle / 360 + 0.9 / 360);
        if (Math.abs(angle - 90) < 1) {
            return matrix[3] > 0 ? "transpose=cclock_flip," : "transpose=clock,";
        }
        if (Math.abs(angle - 180) < 1) {
            return (matrix[0] < 0 ? "hflip," : "") + (matrix[4] < 0 ? "vflip," : "");
        }
        if (Math.abs(angle - 270) < 1) {
            return matrix[3] < 0 ? "transpose=clock_flip," : "transpose=cclock,";
        }
        if (Math.abs(angle) > 1) {
            return String.format(Locale.ROOT, "rotate=%f*PI/180,", angle);
        }
        if (Math.abs(angle) < 1 && matrix[4] < 0) {
            return "vflip,";
        }
        return "";
    }

    /**
     * @param config
     *            one of AV_CODEC_CONFIG_*.
     * @return the names of the values the encoder supports, separated by "|", or
     *         null if it supports any.
     */
    private String getSupported(int config, IntFunction<BytePointer> name) throws IOException {
        PointerPointer<Pointer> values = new PointerPointer<>(1L);
        IntPointer count = new IntPointer(1L);
        check(avcodec_get_supported_config(encoder, null, config, 0, values, count));
        if (values.get(0) == null) {
            return null;
        }
        IntPointer list = new IntPointer(values.get(0));
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < count.get(); i++) {
            names.append(i > 0 ? "|" : "").append(name.apply(list.get(i)).getString());
        }
        return names.toString();
    }

    /**
     * Encodes the filtered frame and writes it to the next file.
     */
    private void write() throws IOException {
        if (written == 0) {
            encoder.width(filtered.width());
            encoder.height(filtered.height());
            encoder.pix_fmt(filtered.format());
            encoder.time_base(av_buffersink_get_time_base(sink));
            encoder.sample_aspect_ratio(filtered.sample_aspect_ratio());
            encoder.color_range(filtered.color_range());
            encoder.color_primaries(filtered.color_primaries());
            encoder.color_trc(filtered.color_trc());
            encoder.colorspace(filtered.colorspace());
            encoder.alpha_mode(filtered.alpha_mode());
            encoder.chroma_sample_location(filtered.chroma_location());
            if ((filtered.flags() & AV_FRAME_FLAG_INTERLACED) == 0) {
                encoder.field_order(AV_FIELD_PROGRESSIVE);
            } else {
                encoder.field_order(
                        (filtered.flags() & AV_FRAME_FLAG_TOP_FIELD_FIRST) != 0 ? AV_FIELD_TT : AV_FIELD_BB);
            }
            check(avcodec_open2(encoder, null, (AVDictionary) null));
        }
        filtered.quality(encoder.global_quality());
        filtered.pict_type(AV_PICTURE_TYPE_NONE);
        if (filtered.sample_aspect_ratio().num() != 0) {
            encoder.sample_aspect_ratio(filtered.sample_aspect_ratio());
        }
        check(avcodec_send_frame(encoder, filtered));
        check(avcodec_receive_packet(encoder, packet));
        try {
            byte[] data = new byte[packet.size()];
            packet.data().get(data);
            Files.write(new File(dir, prefix + String.format(Locale.ROOT, "%05d", written + 1) + ".jpg").toPath(),
                    data);
            written++;
        } finally {
            av_packet_unref(packet);
        }
    }
}
