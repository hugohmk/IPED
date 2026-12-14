package iped.engine.task.video;

import static org.bytedeco.ffmpeg.global.avformat.AVSEEK_FORCE;
import static org.bytedeco.ffmpeg.global.avformat.AVSEEK_SIZE;
import static org.bytedeco.ffmpeg.global.avformat.av_find_input_format;
import static org.bytedeco.ffmpeg.global.avformat.avformat_alloc_context;
import static org.bytedeco.ffmpeg.global.avformat.avformat_close_input;
import static org.bytedeco.ffmpeg.global.avformat.avformat_open_input;
import static org.bytedeco.ffmpeg.global.avformat.avio_alloc_context;
import static org.bytedeco.ffmpeg.global.avformat.avio_context_free;
import static org.bytedeco.ffmpeg.global.avutil.AVERROR_EOF;
import static org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR;
import static org.bytedeco.ffmpeg.global.avutil.AV_LOG_QUIET;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_free;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_set;
import static org.bytedeco.ffmpeg.global.avutil.av_free;
import static org.bytedeco.ffmpeg.global.avutil.av_log_set_level;
import static org.bytedeco.ffmpeg.global.avutil.av_malloc;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVCodecDescriptor;
import org.bytedeco.ffmpeg.avcodec.AVCodecParameters;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avcodec.AVPacketSideData;
import org.bytedeco.ffmpeg.avfilter.AVBufferSrcParameters;
import org.bytedeco.ffmpeg.avfilter.AVFilterContext;
import org.bytedeco.ffmpeg.avfilter.AVFilterGraph;
import org.bytedeco.ffmpeg.avfilter.AVFilterInOut;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVIOContext;
import org.bytedeco.ffmpeg.avformat.AVIOInterruptCB;
import org.bytedeco.ffmpeg.avformat.AVProgram;
import org.bytedeco.ffmpeg.avformat.AVStream;
import org.bytedeco.ffmpeg.avformat.AVStreamGroup;
import org.bytedeco.ffmpeg.avformat.Read_packet_Pointer_BytePointer_int;
import org.bytedeco.ffmpeg.avformat.Seek_Pointer_long_int;
import org.bytedeco.ffmpeg.avformat.Write_packet_Pointer_BytePointer_int;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVDictionaryEntry;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.avutil.AVFrameSideData;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.bytedeco.ffmpeg.global.avcodec;
import org.bytedeco.ffmpeg.global.avfilter;
import org.bytedeco.ffmpeg.global.avformat;
import org.bytedeco.ffmpeg.global.avutil;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.Loader;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.PointerPointer;
import org.bytedeco.javacpp.PointerScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import iped.utils.ChildProcessArgs;

/**
 * Loads the FFmpeg libraries, which are used in-process through JavaCPP, and
 * has what their users here share.
 */
final class FFmpegLibs {

    private static final Logger logger = LoggerFactory.getLogger(FFmpegLibs.class);

    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
            .startsWith("windows");

    // The classes used here, which are initialized when the libraries are
    // loaded: the initialization of a class can't be done again after it fails,
    // e.g. for lack of memory
    private static final List<Class<?>> CLASSES = List.of(AVCodec.class, AVCodecContext.class, AVCodecDescriptor.class,
            AVCodecParameters.class, AVPacket.class, AVPacketSideData.class, AVBufferSrcParameters.class,
            AVFilterContext.class, AVFilterGraph.class, AVFilterInOut.class, AVFormatContext.class, AVIOContext.class,
            AVIOInterruptCB.class, AVProgram.class, AVStream.class, AVStreamGroup.class, AVDictionary.class,
            AVDictionaryEntry.class, AVFrame.class, AVFrameSideData.class, AVRational.class, BytePointer.class,
            IntPointer.class, PointerPointer.class, PointerScope.class);

    /**
     * Size of the reads asked to a {@link Reader}: each may cost a round trip to
     * the process that has the video.
     */
    private static final int READ_SIZE = 1 << 18;

    // AVERROR(EIO)
    private static final int AVERROR_EIO = -5;

    /**
     * A video read through calls instead of from a file, e.g. from the process that
     * has it, so that it needs no temporary file.
     */
    interface Reader {

        /**
         * @return its size, in bytes.
         */
        long size();

        /**
         * Reads bytes of the video.
         *
         * @return the number of bytes read, up to length, or -1 at its end.
         */
        int read(long position, byte[] buffer, int length) throws IOException;
    }

    private static final class ReaderInput {
        final Reader reader;
        final byte[] buffer = new byte[READ_SIZE];
        long position;
        AVIOContext context;

        ReaderInput(Reader reader) {
            this.reader = reader;
        }
    }

    /**
     * The input each thread reads through a {@link Reader}, for the read and seek
     * callbacks, which get no argument for it: JavaCPP would create an object at
     * each call.
     */
    private static final ThreadLocal<ReaderInput> readers = new ThreadLocal<>();

    private static ReadCallback readCallback;
    private static SeekCallback seekCallback;

    private static volatile boolean verbose;

    private static volatile boolean loaded;

    private static final long NO_DEADLINE = Long.MIN_VALUE;

    /**
     * Deadline (see {@link #deadline}) of the operation each thread is doing, read
     * by the interrupt callback.
     */
    private static final ThreadLocal<long[]> deadlines = ThreadLocal.withInitial(() -> new long[] { NO_DEADLINE });

    /**
     * The libraries call it in the thread that called them, to know if a blocking
     * operation must be aborted. A single instance serves all the threads, because
     * JavaCPP supports only 10 instances of a callback class at the same time.
     */
    private static InterruptCallback interruptCallback;

    private FFmpegLibs() {
    }

    private static class Holder {
        static final boolean available = load();
    }

    /**
     * Loads the libraries on the first call.
     *
     * @return false if they could not be loaded, e.g. on a platform with no bundled
     *         binaries.
     */
    static boolean isAvailable() {
        return Holder.available;
    }

    private static boolean load() {
        try {
            // By default, each time JavaCPP allocates native memory it checks the
            // physical memory used by the whole process and, above 4 times the
            // maximum heap size, calls System.gc() several times and then throws
            // an OutOfMemoryError. That is meant for memory released by the
            // garbage collector, while here it is released explicitly, and the
            // memory of the process includes the mapped index files.
            if (System.getProperty("org.bytedeco.javacpp.maxPhysicalBytes") == null
                    && System.getProperty("org.bytedeco.javacpp.maxphysicalbytes") == null) {
                System.setProperty("org.bytedeco.javacpp.maxPhysicalBytes", "0");
            }
            Loader.load(avutil.class);
            Loader.load(avcodec.class);
            Loader.load(avformat.class);
            Loader.load(avfilter.class);
            for (Class<?> c : CLASSES) {
                Class.forName(c.getName(), true, c.getClassLoader());
            }
            interruptCallback = new InterruptCallback();
            // So that they are never released, even if created in a PointerScope
            interruptCallback.retainReference();
            readCallback = new ReadCallback();
            readCallback.retainReference();
            seekCallback = new SeekCallback();
            seekCallback.retainReference();
            loaded = true;
            setLogLevel();
            return true;

        } catch (Throwable e) {
            logger.warn("FFmpeg libraries could not be loaded, they will not be used for videos", e);
            return false;
        }
    }

    /**
     * @param verbose
     *            if true, the libraries print their error messages to the standard
     *            error output and what is done is printed there. By default nothing
     *            is printed.
     */
    static void setVerbose(boolean verbose) {
        FFmpegLibs.verbose = verbose;
        if (loaded) {
            setLogLevel();
        }
    }

    static boolean isVerbose() {
        return verbose;
    }

    private static void setLogLevel() {
        av_log_set_level(verbose ? AV_LOG_ERROR : AV_LOG_QUIET);
    }

    /**
     * @return the URL the libraries take for a file, whatever characters its name
     *         has.
     */
    static String url(File file) {
        return "file:" + file.getAbsolutePath();
    }

    /**
     * @param timeout
     *            in milliseconds, from now.
     * @return the deadline to give to {@link #openInput} and {@link #isExpired}.
     */
    static long deadline(int timeout) {
        return System.nanoTime() + timeout * 1000000L;
    }

    /**
     * Sets the deadline of the operation the thread is doing on the input it
     * opened, from which the functions that read it fail.
     */
    static void setDeadline(long deadline) {
        deadlines.get()[0] = deadline;
    }

    static boolean isExpired(long deadline) {
        return System.nanoTime() - deadline > 0;
    }

    /**
     * @return true if the deadline passed or the thread was interrupted, as when
     *         the processing is aborted. The interruption is kept, so the caller
     *         can see it.
     */
    static boolean mustStop(long deadline) {
        return isExpired(deadline) || Thread.currentThread().isInterrupted();
    }

    /**
     * Opens an input for reading. The thread must not have another input open.
     *
     * @param format
     *            name of its format, or null to detect it.
     * @param options
     *            of the format.
     * @param deadline
     *            from which the functions that read the input fail, so they do not
     *            block or go on forever. They also fail if the thread is
     *            interrupted.
     * @return the input, to be closed with {@link #closeInput}, or null if it could
     *         not be opened.
     */
    static AVFormatContext openInput(String url, String format, Map<String, String> options, long deadline) {
        if (!isAvailable()) {
            return null;
        }
        return openInput(url, null, format, options, deadline);
    }

    /**
     * Opens an input read through a {@link Reader}, as
     * {@link #openInput(String, String, Map, long)} opens a file.
     *
     * @param name
     *            of the video, which helps detecting its format.
     */
    static AVFormatContext openInput(Reader reader, String name, String format, Map<String, String> options,
            long deadline) {
        if (!isAvailable()) {
            return null;
        }
        // Allocated by FFmpeg, which may replace it
        Pointer buffer = av_malloc(READ_SIZE);
        if (buffer == null || buffer.isNull()) {
            return null;
        }
        AVIOContext context = avio_alloc_context(new BytePointer(buffer), READ_SIZE, 0, null, readCallback,
                (Write_packet_Pointer_BytePointer_int) null, seekCallback);
        if (context == null || context.isNull()) {
            av_free(buffer);
            return null;
        }
        ReaderInput readerInput = new ReaderInput(reader);
        readerInput.context = context;
        readers.set(readerInput);
        AVFormatContext input = openInput(name, context, format, options, deadline);
        if (input == null) {
            freeReader();
        }
        return input;
    }

    private static AVFormatContext openInput(String url, AVIOContext context, String format,
            Map<String, String> options, long deadline) {
        AVFormatContext input = avformat_alloc_context();
        if (input == null) {
            return null;
        }
        // The callback gets no argument: JavaCPP would create an object for it
        // at each call
        deadlines.get()[0] = deadline;
        input.interrupt_callback().callback(interruptCallback).opaque(null);
        if (context != null) {
            // FFmpeg does not free it: see freeReader()
            input.pb(context);
        }

        AVDictionary dictionary = new AVDictionary(null);
        for (Map.Entry<String, String> option : options.entrySet()) {
            av_dict_set(dictionary, option.getKey(), option.getValue(), 0);
        }
        // On Windows the libraries take file names in UTF-8, elsewhere they pass
        // them to the system as they are
        Charset charset = IS_WINDOWS ? StandardCharsets.UTF_8 : ChildProcessArgs.commandLineCharset();
        BytePointer urlBytes = new BytePointer(url, charset);
        try {
            // When it fails, it frees the input
            int ret = avformat_open_input(input, urlBytes, format == null ? null : av_find_input_format(format),
                    dictionary);
            return ret < 0 ? null : input;

        } finally {
            urlBytes.close();
            av_dict_free(dictionary);
        }
    }

    /**
     * Closes an input from {@link #openInput}, and frees what reading it through a
     * {@link Reader} used.
     */
    static void closeInput(AVFormatContext input) {
        ReaderInput readerInput = readers.get();
        boolean read = readerInput != null && input.pb() != null
                && input.pb().address() == readerInput.context.address();
        avformat_close_input(input);
        if (read) {
            freeReader();
        }
    }

    private static void freeReader() {
        ReaderInput readerInput = readers.get();
        if (readerInput != null) {
            readers.remove();
            // The buffer given may have been replaced
            av_free(readerInput.context.buffer());
            avio_context_free(readerInput.context);
        }
    }

    /**
     * Must not throw or allocate memory: an exception can't go through the native
     * code that calls it and aborts the JVM.
     */
    private static class InterruptCallback extends AVIOInterruptCB.Callback_Pointer {
        @Override
        public int call(Pointer opaque) {
            try {
                long deadline = deadlines.get()[0];
                return deadline != NO_DEADLINE && mustStop(deadline) ? 1 : 0;
            } catch (Throwable e) {
                return 1;
            }
        }
    }

    /**
     * Reads the input of the thread through its {@link Reader}. Must not throw.
     */
    private static class ReadCallback extends Read_packet_Pointer_BytePointer_int {
        @Override
        public int call(Pointer opaque, BytePointer buf, int size) {
            try {
                ReaderInput input = readers.get();
                if (input == null) {
                    return AVERROR_EIO;
                }
                int n = input.reader.read(input.position, input.buffer, Math.min(size, input.buffer.length));
                if (n <= 0) {
                    return AVERROR_EOF;
                }
                buf.put(input.buffer, 0, n);
                input.position += n;
                return n;

            } catch (Throwable e) {
                return AVERROR_EIO;
            }
        }
    }

    /**
     * Moves in the input of the thread, or gives its size. Must not throw.
     */
    private static class SeekCallback extends Seek_Pointer_long_int {
        @Override
        public long call(Pointer opaque, long offset, int whence) {
            try {
                ReaderInput input = readers.get();
                if (input == null) {
                    return -1;
                }
                long size = input.reader.size();
                if ((whence & AVSEEK_SIZE) != 0) {
                    return size;
                }
                long position;
                switch (whence & ~AVSEEK_FORCE) {
                    case 0: // SEEK_SET
                        position = offset;
                        break;
                    case 1: // SEEK_CUR
                        position = input.position + offset;
                        break;
                    case 2: // SEEK_END
                        position = size + offset;
                        break;
                    default:
                        return -1;
                }
                if (position < 0) {
                    return -1;
                }
                input.position = position;
                return position;

            } catch (Throwable e) {
                return -1;
            }
        }
    }
}
