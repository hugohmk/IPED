package iped.utils.imagemagick;

import java.awt.Dimension;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import iped.utils.ChildProcessArgs;
import iped.utils.JavaExecutable;
import iped.utils.JvmFlags;
import iped.utils.imagemagick.ImageMagickConverter.Pixels;

/**
 * Converts images with the ImageMagick library in helper processes (see
 * {@link ImageMagickServer}), so a crash or a hang of ImageMagick or of a
 * library it uses ends a helper, which is replaced, instead of IPED. Helpers
 * are started when needed, up to a maximum, and reused: no process is started
 * per image. Each one converts an image at a time, with the threads the caller
 * asks for.
 * <p>
 * A helper that does not answer in time, or whose caller is interrupted, is
 * killed. A crash is logged and the image is taken as unreadable. Helpers left
 * idle for a minute end, to give their memory back.
 */
public final class ImageMagickHelper {

    private static final Logger logger = LoggerFactory.getLogger(ImageMagickHelper.class);

    /**
     * Time a helper has to answer after the deadline it was given: ImageMagick
     * checks it between rows, but some libraries decode a whole image at once.
     */
    private static final long GRACE = 5000;

    /** Time a helper has to start and load ImageMagick. */
    private static final long START_TIMEOUT = 60000;

    /** Images after which a helper is replaced, in case it leaks memory. */
    private static final int MAX_REQUESTS = 2000;

    /** Failures to start a helper in a row after which no other one is started. */
    private static final int MAX_START_FAILURES = 3;

    /** How often idle helpers are checked, see {@link #idleTimeout}. */
    private static final long IDLE_CHECK_PERIOD = 10000;

    private static final int CHUNK = 1 << 16;

    private static final Object lock = new Object();
    private static final Deque<ImageMagickHelper> idle = new ArrayDeque<>();
    private static final Set<ImageMagickHelper> all = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger ids = new AtomicInteger();
    private static int starting;
    private static int startFailures;
    private static boolean disabled;
    private static boolean initialized;

    private static File windowsDir;
    private static long areaLimit;
    private static File tempDir;
    private static volatile int maxHelpers = Math.max(2, Runtime.getRuntime().availableProcessors() / 2);
    private static volatile String version;
    private static volatile boolean testCommands;

    /** Time after which an idle helper ends, in ms. */
    private static volatile long idleTimeout = 60000;

    private static final AtomicLong startedCount = new AtomicLong();
    private static final AtomicLong crashedCount = new AtomicLong();
    private static final AtomicLong killedCount = new AtomicLong();

    private static final ScheduledThreadPoolExecutor watchdog = createWatchdog();

    /** State of a helper killed by the watchdog, which is never used again. */
    private static final Object KILLED = new Object();

    private final int id;
    private final Process process;
    private final DataInputStream in;
    private final DataOutputStream out;
    private int requests;
    // When it was last released, in System.nanoTime(), guarded by lock
    private long idleSince;
    // The token of the exchange running, null between exchanges, or KILLED
    private final AtomicReference<Object> exchange = new AtomicReference<>();
    private volatile boolean interruptKilled;

    private ImageMagickHelper(int id, Process process) {
        this.id = id;
        this.process = process;
        this.in = new DataInputStream(new BufferedInputStream(process.getInputStream(), CHUNK));
        this.out = new DataOutputStream(new BufferedOutputStream(process.getOutputStream(), CHUNK));
    }

    private static ScheduledThreadPoolExecutor createWatchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "ImageMagickHelperWatchdog");
            t.setDaemon(true);
            return t;
        });
        // Most deadlines are cancelled, as conversions end in time: drop them at
        // once instead of keeping them until they would have run
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /**
     * Thrown when no helper could be used: helpers failed to start. Nothing was
     * sent, so the image can be converted otherwise.
     */
    public static class HelperUnavailableException extends IOException {
        private static final long serialVersionUID = 1L;

        HelperUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Thrown when a helper starts but can't work, e.g. ImageMagick not found. */
    static class HelperRefusedException extends IOException {
        private static final long serialVersionUID = 1L;

        HelperRefusedException(String message) {
            super(message);
        }
    }

    /**
     * Thrown when the image to send could not be read. The helper did nothing
     * wrong, but it waits for the rest of the input, so it is not reused.
     */
    private static final class InputException extends IOException {
        private static final long serialVersionUID = 1L;

        InputException(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** Thrown when a helper ended while working, e.g. crashed in a library. */
    static class HelperCrashException extends IOException {
        private static final long serialVersionUID = 1L;

        HelperCrashException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Sets how helpers load ImageMagick, see {@link ImageMagickLibrary#get}, and
     * the most helpers at once. Settings of helpers already running don't change.
     */
    public static void configure(File windowsDir, long areaLimit, File tempDir, int maxHelpers) {
        synchronized (lock) {
            ImageMagickHelper.windowsDir = windowsDir;
            ImageMagickHelper.areaLimit = areaLimit;
            ImageMagickHelper.tempDir = tempDir;
            if (maxHelpers > 0) {
                ImageMagickHelper.maxHelpers = maxHelpers;
            }
        }
    }

    /** Whether helpers can be used: false after they failed to start. */
    public static boolean isAvailable() {
        synchronized (lock) {
            return !disabled;
        }
    }

    /**
     * Starts a helper if none is running, to check that they work.
     *
     * @return the ImageMagick version of the helpers
     */
    public static String checkAvailable() throws IOException, TimeoutException {
        ImageMagickHelper helper = acquire();
        release(helper, true);
        return version;
    }

    /** For tests: lets helpers crash or hang on demand. */
    static void setTestCommands(boolean enabled) {
        testCommands = enabled;
    }

    /** For tests: sets {@link #idleTimeout}. */
    static void setIdleTimeout(long millis) {
        idleTimeout = millis;
    }

    /** Helpers running, idle or working. */
    static int getRunningCount() {
        return all.size();
    }

    public static String getVersion() {
        return version;
    }

    public static long getStartedCount() {
        return startedCount.get();
    }

    public static long getCrashedCount() {
        return crashedCount.get();
    }

    public static long getKilledCount() {
        return killedCount.get();
    }

    /**
     * Same as
     * {@link ImageMagickConverter#getPixels(InputStream, Long, int, int, long)}, in
     * a helper.
     *
     * @param file
     *            the image, if it is a file; then in is not used
     * @param threads
     *            most threads the conversion may use
     * @return the pixels, or null if ImageMagick could not read the image or the
     *         helper crashed
     * @throws HelperUnavailableException
     *             if no helper could be started: nothing was read from in
     * @throws IOException
     *             if the input could not be read
     * @throws TimeoutException
     *             if the helper did not answer in time, or the calling thread was
     *             interrupted: the helper was killed
     */
    public static Pixels convert(InputStream in, File file, Long size, int maxDimension, int density,
            long timeoutMillis, int threads) throws IOException, TimeoutException {
        ImageMagickHelper helper = acquire();
        boolean reusable = false;
        try {
            Pixels pixels = helper.withDeadline(timeoutMillis + GRACE, () -> {
                helper.out.writeByte(ImageMagickServer.CMD_CONVERT);
                helper.out.writeInt(threads);
                helper.out.writeInt(maxDimension);
                helper.out.writeInt(density);
                helper.out.writeLong(timeoutMillis);
                helper.out.writeLong(size != null ? size : -1);
                helper.writeInput(in, file);
                byte status = helper.in.readByte();
                if (status == ImageMagickServer.OK) {
                    int width = helper.in.readInt();
                    int height = helper.in.readInt();
                    boolean alpha = helper.in.readBoolean();
                    long length = (long) width * height * (alpha ? 4 : 3);
                    if (width <= 0 || height <= 0 || length > Integer.MAX_VALUE - 16) {
                        throw new IOException("Invalid answer of ImageMagick helper: " + width + "x" + height);
                    }
                    byte[] data = new byte[(int) length];
                    // Small reads: the JDK reads a pipe into a native buffer of the size
                    // asked, allocated for each read, and each read here gets a chunk
                    for (int offset = 0; offset < data.length;) {
                        int read = helper.in.read(data, offset, Math.min(CHUNK, data.length - offset));
                        if (read < 0) {
                            throw new EOFException();
                        }
                        offset += read;
                    }
                    return new Pixels(width, height, alpha, data);
                }
                return helper.readNotOk(status);
            });
            reusable = true;
            return pixels;

        } catch (TimeoutException e) {
            // a helper that answered the timeout itself can be reused
            reusable = !helper.isKilled() && helper.process.isAlive();
            throw e;

        } catch (HelperCrashException e) {
            crashedCount.incrementAndGet();
            logger.warn("{}, the image is skipped", e.getMessage());
            return null;

        } finally {
            release(helper, reusable);
        }
    }

    /**
     * Same as {@link ImageMagickConverter#getDimension(InputStream, Long, long)},
     * in a helper.
     */
    public static Dimension ping(InputStream in, Long size, long timeoutMillis) throws IOException, TimeoutException {
        ImageMagickHelper helper = acquire();
        boolean reusable = false;
        try {
            Dimension dimension = helper.withDeadline(timeoutMillis + GRACE, () -> {
                helper.out.writeByte(ImageMagickServer.CMD_PING);
                helper.out.writeLong(timeoutMillis);
                helper.out.writeLong(size != null ? size : -1);
                helper.writeInput(in, null);
                byte status = helper.in.readByte();
                if (status == ImageMagickServer.OK) {
                    return new Dimension(helper.in.readInt(), helper.in.readInt());
                }
                return helper.readNotOk(status);
            });
            reusable = true;
            return dimension;

        } catch (TimeoutException e) {
            reusable = !helper.isKilled() && helper.process.isAlive();
            throw e;

        } catch (HelperCrashException e) {
            crashedCount.incrementAndGet();
            logger.warn("{}, the image is skipped", e.getMessage());
            return null;

        } finally {
            release(helper, reusable);
        }
    }

    /** For tests: makes a helper crash or hang, see {@link ImageMagickServer}. */
    static void testCommand(byte command, long timeoutMillis) throws IOException, TimeoutException {
        ImageMagickHelper helper = acquire();
        boolean reusable = false;
        try {
            helper.withDeadline(timeoutMillis, () -> {
                helper.out.writeByte(command);
                helper.out.flush();
                // the helper crashes or hangs: anything read is not an answer
                throw new IOException("Unexpected answer " + helper.in.readByte());
            });
            reusable = true;
        } finally {
            release(helper, reusable);
        }
    }

    /** Sends the input: a path, or the stream in chunks. */
    private void writeInput(InputStream input, File file) throws IOException {
        if (file != null) {
            out.writeByte(ImageMagickServer.INPUT_FILE);
            ImageMagickServer.writeString(out, file.getAbsolutePath());
        } else {
            out.writeByte(ImageMagickServer.INPUT_BLOB);
            byte[] buffer = new byte[CHUNK];
            while (true) {
                int read;
                try {
                    read = input.read(buffer);
                } catch (IOException e) {
                    throw new InputException(e);
                }
                if (read == -1) {
                    break;
                }
                if (read > 0) {
                    out.writeInt(read);
                    out.write(buffer, 0, read);
                }
            }
            out.writeInt(0);
        }
        out.flush();
    }

    /** Reads an answer that is not OK: null, or a timeout or error exception. */
    private <T> T readNotOk(byte status) throws IOException, TimeoutException {
        if (status == ImageMagickServer.NONE) {
            return null;
        }
        if (status == ImageMagickServer.TIMEOUT) {
            throw new TimeoutException("ImageMagick conversion timeout");
        }
        if (status == ImageMagickServer.ERROR) {
            String message = ImageMagickServer.readString(in);
            logger.debug("ImageMagick helper {} error: {}", id, message);
            return null;
        }
        throw new IOException("Invalid answer of ImageMagick helper " + id + ": " + status);
    }

    interface Exchange<T> {
        T run() throws IOException, TimeoutException;
    }

    /**
     * Runs an exchange with the helper, which is killed if it does not end in time,
     * or if the calling thread is interrupted. The watchdog and the end of the
     * exchange race for its token: a watchdog that fires late cannot kill the
     * helper during a later exchange, and a helper killed is never used again.
     */
    private <T> T withDeadline(long timeout, Exchange<T> exchangeCall) throws IOException, TimeoutException {
        Thread caller = Thread.currentThread();
        if (caller.isInterrupted()) {
            // like the conversions in this process, which stop at once
            throw new TimeoutException("Interrupted before using ImageMagick helper " + id);
        }
        Object token = new Object();
        if (!exchange.compareAndSet(null, token)) {
            throw new IllegalStateException("ImageMagick helper " + id + " is in use or was killed");
        }
        requests++;
        ScheduledFuture<?> deadline = watchdog.schedule(() -> killIfRunning(token, false), timeout,
                TimeUnit.MILLISECONDS);
        // reading the pipe does not end when the caller is interrupted
        ScheduledFuture<?> interruptCheck = watchdog.scheduleWithFixedDelay(() -> {
            if (caller.isInterrupted()) {
                killIfRunning(token, true);
            }
        }, 100, 100, TimeUnit.MILLISECONDS);
        try {
            return exchangeCall.run();

        } catch (HelperRefusedException e) {
            throw e;

        } catch (InputException e) {
            // not a failure of the helper, but it is not reused
            throw (IOException) e.getCause();

        } catch (IOException e) {
            if (isKilled()) {
                killedCount.incrementAndGet();
                TimeoutException timeoutException = new TimeoutException("ImageMagick helper " + id + " killed "
                        + (interruptKilled ? "as its caller was interrupted" : "after " + timeout + " ms"));
                timeoutException.initCause(e);
                throw timeoutException;
            }
            // A JVM that crashes prints its error report on the standard output, read
            // here as an invalid answer, then ends
            if (e instanceof EOFException || endsSoon()) {
                throw new HelperCrashException("ImageMagick helper " + id + " ended unexpectedly" + getExitCode(), e);
            }
            throw e;

        } finally {
            deadline.cancel(false);
            interruptCheck.cancel(false);
            // Ended, unless the watchdog was first
            exchange.compareAndSet(token, null);
        }
    }

    private void killIfRunning(Object token, boolean interrupted) {
        if (exchange.compareAndSet(token, KILLED)) {
            interruptKilled = interrupted;
            process.destroyForcibly();
        }
    }

    private boolean isKilled() {
        return exchange.get() == KILLED;
    }

    private boolean endsSoon() {
        try {
            return process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return !process.isAlive();
        }
    }

    private String getExitCode() {
        try {
            if (process.waitFor(1, TimeUnit.SECONDS)) {
                return ", exit code " + process.exitValue();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "";
    }

    /**
     * @throws TimeoutException
     *             if the calling thread was interrupted, like a conversion
     */
    private static ImageMagickHelper acquire() throws IOException, TimeoutException {
        synchronized (lock) {
            while (true) {
                if (disabled) {
                    throw new HelperUnavailableException("ImageMagick helpers could not be started", null);
                }
                ImageMagickHelper helper;
                while ((helper = idle.pollLast()) != null) {
                    if (helper.process.isAlive()) {
                        return helper;
                    }
                    helper.destroy();
                }
                if (all.size() + starting < maxHelpers) {
                    starting++;
                    break;
                }
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    TimeoutException timeout = new TimeoutException("Interrupted waiting for an ImageMagick helper");
                    timeout.initCause(e);
                    throw timeout;
                }
            }
            if (!initialized) {
                Runtime.getRuntime().addShutdownHook(new Thread(ImageMagickHelper::shutdown, "ImageMagickHelperEnd"));
                watchdog.scheduleWithFixedDelay(ImageMagickHelper::endIdleHelpers, IDLE_CHECK_PERIOD, IDLE_CHECK_PERIOD,
                        TimeUnit.MILLISECONDS);
                initialized = true;
            }
        }
        // Starting takes about half a second, other callers need not wait
        ImageMagickHelper helper = null;
        try {
            helper = start();
            return helper;
        } catch (IOException e) {
            synchronized (lock) {
                if (++startFailures >= MAX_START_FAILURES && !disabled) {
                    disabled = true;
                    logger.error("ImageMagick helper failed to start {} times in a row, not used anymore: {}",
                            startFailures, e.getMessage());
                } else {
                    logger.warn(e.getMessage());
                }
            }
            throw new HelperUnavailableException(e.getMessage(), e);
        } finally {
            synchronized (lock) {
                starting--;
                if (helper != null) {
                    startFailures = 0;
                }
                lock.notifyAll();
            }
        }
    }

    private static void release(ImageMagickHelper helper, boolean reusable) {
        synchronized (lock) {
            if (reusable && helper.requests < MAX_REQUESTS && !helper.isKilled() && helper.process.isAlive()) {
                helper.idleSince = System.nanoTime();
                idle.addLast(helper);
                lock.notifyAll();
                return;
            }
        }
        helper.destroy();
    }

    /**
     * Ends the helpers idle for longer than {@link #idleTimeout}, e.g. after the
     * gallery of the UI was used. They are the first ones of the queue, which gives
     * the last one released first.
     */
    static void endIdleHelpers() {
        try {
            List<ImageMagickHelper> ended = new ArrayList<>();
            synchronized (lock) {
                long now = System.nanoTime();
                long timeout = TimeUnit.MILLISECONDS.toNanos(idleTimeout);
                while (!idle.isEmpty() && now - idle.peekFirst().idleSince >= timeout) {
                    ended.add(idle.pollFirst());
                }
            }
            for (ImageMagickHelper helper : ended) {
                helper.destroy();
            }
        } catch (RuntimeException e) {
            // keep the periodic task running
            logger.warn("Error ending idle ImageMagick helpers", e);
        }
    }

    private void destroy() {
        all.remove(this);
        try {
            out.close();
        } catch (IOException e) {
            // already ended
        }
        process.destroyForcibly();
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    /** Ends all the helpers. Others can be started after it. */
    public static void shutdown() {
        synchronized (lock) {
            idle.clear();
        }
        for (ImageMagickHelper helper : all) {
            helper.destroy();
        }
    }

    private static ImageMagickHelper start() throws IOException, TimeoutException {
        int id = ids.incrementAndGet();
        File dir;
        long area;
        File temp;
        synchronized (lock) {
            dir = windowsDir;
            area = areaLimit;
            temp = tempDir;
        }
        Map<String, String> env = new HashMap<>();
        List<String> cmd = new ArrayList<>();
        cmd.add(JavaExecutable.getPath());
        cmd.addAll(JvmFlags.NATIVE_AND_UNSAFE_NO_JAVAFX);
        // The work is done by ImageMagick, in native memory: a small Java heap,
        // committed when needed, a light JIT, no performance data file
        cmd.add("-Xms8m");
        cmd.add("-Xmx512m");
        cmd.add("-XX:MinHeapFreeRatio=10");
        cmd.add("-XX:MaxHeapFreeRatio=30");
        cmd.add("-XX:+UseSerialGC");
        cmd.add("-XX:TieredStopAtLevel=1");
        cmd.add("-XX:ReservedCodeCacheSize=32m");
        cmd.add("-XX:-UsePerfData");
        cmd.add("-Djava.awt.headless=true");
        // The standard output carries the protocol
        cmd.add("-XX:+DisplayVMOutputToStderr");
        cmd.add("-Xlog:disable");
        cmd.add("-Xlog:all=warning:stderr");
        // If a library crashes it: a report in the temp folder, no core dump
        cmd.add("-XX:-CreateCoredumpOnCrash");
        String tmp = System.getProperty("java.io.tmpdir");
        String errorFile = new File(tmp, "imagemagick-helper-%p.log").getPath();
        if (ChildProcessArgs.canPassOnCommandLine(errorFile)) {
            cmd.add("-XX:ErrorFile=" + errorFile);
        }
        if (dir != null) {
            cmd.add(ChildProcessArgs.systemPropertyArg(ImageMagickServer.DIR_PROP, dir.getAbsolutePath()));
        }
        cmd.add("-D" + ImageMagickServer.AREA_PROP + "=" + area);
        if (temp != null) {
            cmd.add(ChildProcessArgs.systemPropertyArg(ImageMagickServer.TEMP_PROP, temp.getAbsolutePath()));
        }
        String library = System.getProperty(ImageMagickLibrary.LIBRARY_PATH_PROP);
        if (library != null) {
            cmd.add(ChildProcessArgs.systemPropertyArg(ImageMagickLibrary.LIBRARY_PATH_PROP, library));
        }
        String heifFromMemory = System.getProperty(ImageMagickLibrary.HEIF_FROM_MEMORY_PROP);
        if (heifFromMemory != null) {
            cmd.add("-D" + ImageMagickLibrary.HEIF_FROM_MEMORY_PROP + "=" + heifFromMemory);
        }
        if (testCommands) {
            cmd.add("-D" + ImageMagickServer.TEST_PROP + "=true");
        }
        cmd.addAll(ChildProcessArgs.tempDirArgs(tmp, env));
        cmd.add("-cp");
        cmd.add(getClasspath());
        cmd.add(ImageMagickServer.class.getName());

        ProcessBuilder builder = new ProcessBuilder(cmd);
        builder.environment().putAll(env);
        Process process = builder.start();
        ImageMagickHelper helper = new ImageMagickHelper(id, process);
        all.add(helper);
        boolean ok = false;
        try {
            helper.logStdErr();
            String text = helper.withDeadline(START_TIMEOUT, () -> {
                if (helper.in.readInt() != ImageMagickServer.MAGIC) {
                    throw new IOException("Not an ImageMagick helper");
                }
                int protocol = helper.in.readInt();
                if (protocol != ImageMagickServer.PROTOCOL_VERSION) {
                    throw new IOException("ImageMagick helper with protocol " + protocol);
                }
                byte status = helper.in.readByte();
                String message = ImageMagickServer.readString(helper.in);
                if (status != ImageMagickServer.READY) {
                    throw new HelperRefusedException(message);
                }
                return message;
            });
            helper.requests = 0;
            if (version == null) {
                logger.info("ImageMagick helper processes use {}", text);
            }
            version = text;
            startedCount.incrementAndGet();
            ok = true;
            return helper;

        } catch (TimeoutException e) {
            if (Thread.currentThread().isInterrupted()) {
                // the caller was interrupted: not a failure of the helper
                throw e;
            }
            throw new IOException("ImageMagick helper " + id + " failed to start: " + e.getMessage(), e);

        } catch (IOException e) {
            throw new IOException("ImageMagick helper " + id + " failed to start: " + e.getMessage(), e);

        } finally {
            if (!ok) {
                helper.destroy();
            }
        }
    }

    /**
     * The classes the helper needs: these ones and the logging API, from the jar or
     * folder each one comes from.
     */
    private static String getClasspath() throws IOException {
        List<String> paths = new ArrayList<>();
        for (Class<?> c : new Class<?>[] { ImageMagickServer.class, LoggerFactory.class }) {
            try {
                String path = new File(c.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
                if (!paths.contains(path)) {
                    paths.add(path);
                }
            } catch (Exception e) {
                throw new IOException("Classpath of " + c + " not found", e);
            }
        }
        return String.join(File.pathSeparator, paths);
    }

    private void logStdErr() {
        InputStream err = process.getErrorStream();
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(err, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    logger.debug("ImageMagick helper {}: {}", id, line);
                }
            } catch (IOException e) {
                // the helper ended
            }
        }, "ImageMagickHelperStdErr-" + id);
        thread.setDaemon(true);
        thread.start();
    }
}
