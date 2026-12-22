package iped.parsers.ocr;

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
import java.nio.file.Path;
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

import iped.parsers.ocr.TesseractLibrary.Result;
import iped.parsers.ocr.TesseractLibrary.Status;
import iped.parsers.util.PDFToImage;
import iped.utils.ChildProcessArgs;
import iped.utils.JavaExecutable;
import iped.utils.JvmFlags;

/**
 * Recognizes images with the Tesseract library in helper processes (see
 * {@link TesseractServer}), so a crash or a hang of Tesseract, Leptonica or an
 * image library ends a helper, which is replaced, instead of IPED. Helpers are
 * started when needed, up to a maximum, and reused: no process is started per
 * image, and a helper keeps the language data loaded. Each one recognizes an
 * image at a time.
 * <p>
 * A helper that does not answer in time, or whose caller is interrupted, is
 * killed. A crash is logged and taken as a Tesseract failure for that image.
 * Helpers left idle for a minute end, to give their memory back.
 * <p>
 * Helpers also render the pages of PDFs they recognize (see {@link PdfSession}),
 * which IPED converts out of its process: no process is started per page.
 */
public final class TesseractHelper {

    private static final Logger logger = LoggerFactory.getLogger(TesseractHelper.class);

    /**
     * Time a helper has to answer after the timeout it was given: Tesseract checks
     * it between words, not during the page layout analysis.
     */
    private static final long GRACE = 30000;

    /**
     * Time a helper has to answer when no timeout is given: OCR has no timeout of
     * its own, the parsing timeout interrupts the caller, which kills the helper.
     * This one is only a last resort.
     */
    private static final long NO_TIMEOUT_LIMIT = TimeUnit.HOURS.toMillis(1);

    /** Time a helper has to start and load Tesseract. */
    private static final long START_TIMEOUT = 60000;

    /** Images after which a helper is replaced, in case it leaks memory. */
    private static final int MAX_REQUESTS = 2000;

    /** Failures to start a helper in a row after which no other one is started. */
    private static final int MAX_START_FAILURES = 3;

    /** How often idle helpers are checked, see {@link #idleTimeout}. */
    private static final long IDLE_CHECK_PERIOD = 10000;

    private static final int CHUNK = OcrImage.CHUNK;

    private static final Object lock = new Object();
    private static final Deque<TesseractHelper> idle = new ArrayDeque<>();
    private static final Set<TesseractHelper> all = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger ids = new AtomicInteger();
    private static final AtomicLong requestIds = new AtomicLong();
    private static int starting;
    private static int startFailures;
    private static boolean disabled;
    private static boolean initialized;

    private static File windowsDir;
    private static volatile int maxHelpers = Runtime.getRuntime().availableProcessors();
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
    /** Item of each request sent, for the messages of Tesseract. */
    private final Map<Long, String> requestItems = new ConcurrentHashMap<>();

    private TesseractHelper(int id, Process process) {
        this.id = id;
        this.process = process;
        this.in = new DataInputStream(new BufferedInputStream(process.getInputStream(), CHUNK));
        this.out = new DataOutputStream(new BufferedOutputStream(process.getOutputStream(), CHUNK));
    }

    private static ScheduledThreadPoolExecutor createWatchdog() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "TesseractHelperWatchdog");
            t.setDaemon(true);
            return t;
        });
        // Most deadlines are cancelled, as recognitions end in time: drop them at
        // once instead of keeping them until they would have run
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /**
     * Thrown when no helper could be used: helpers failed to start. Nothing was
     * sent, so the image can be recognized otherwise.
     */
    public static class HelperUnavailableException extends IOException {
        private static final long serialVersionUID = 1L;

        HelperUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Thrown when a helper starts but can't work, e.g. Tesseract not found. */
    static class HelperRefusedException extends IOException {
        private static final long serialVersionUID = 1L;

        HelperRefusedException(String message) {
            super(message);
        }
    }

    /**
     * Thrown when the helper could not open a PDF or render a page of it: the
     * message is the reason. The helper answered normally.
     */
    public static class PdfException extends IOException {
        private static final long serialVersionUID = 1L;

        PdfException(String message) {
            super(message);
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
     * Sets how helpers load Tesseract, see {@link TesseractLibrary#get}, and the
     * most helpers at once. Helpers already running don't change.
     *
     * @param maxHelpers
     *            0 or less keeps the current maximum
     */
    public static void configure(File windowsDir, int maxHelpers) {
        synchronized (lock) {
            TesseractHelper.windowsDir = windowsDir;
            if (maxHelpers > 0) {
                TesseractHelper.maxHelpers = maxHelpers;
                lock.notifyAll();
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
     * @return the version line of the Tesseract of the helpers
     */
    public static String checkAvailable() throws IOException, TimeoutException {
        TesseractHelper helper = acquire();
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

    public static int getMaxHelpers() {
        return maxHelpers;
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
     * Recognizes an image in a helper, like
     * {@link TesseractLibrary.Engine#recognizeEncoded} or
     * {@link TesseractLibrary.Engine#recognizeRaw}.
     *
     * @param dataPath
     *            the tessdata folder, or null for Tesseract's default
     * @param timeoutMillis
     *            time after which Tesseract stops, 0 for none
     * @param itemPath
     *            the item, for the messages of Tesseract in the log
     * @return the result; a helper crash gives {@link Status#FAILED}
     * @throws HelperUnavailableException
     *             if no helper could be started: nothing was read from the image
     * @throws OcrImage.SourceException
     *             if the image could not be read from its source
     * @throws IOException
     *             if the helper answered an error, e.g. a language without its
     *             traineddata
     * @throws TimeoutException
     *             if the helper did not answer in time, or the calling thread was
     *             interrupted: the helper was killed
     */
    static Result recognize(OcrImage image, String dataPath, String language, int pageSegMode, long timeoutMillis,
            String itemPath) throws IOException, TimeoutException {
        TesseractHelper helper = acquire();
        boolean reusable = false;
        long limit = timeoutMillis > 0 ? timeoutMillis + GRACE : NO_TIMEOUT_LIMIT;
        long request = requestIds.incrementAndGet();
        helper.requestItems.put(request, itemPath != null ? itemPath : "");
        try {
            Result result = helper.withDeadline(limit, () -> {
                helper.out.writeByte(TesseractServer.CMD_OCR);
                helper.out.writeLong(request);
                TesseractServer.writeString(helper.out, dataPath != null ? dataPath : "");
                TesseractServer.writeString(helper.out, language);
                helper.out.writeInt(pageSegMode);
                helper.out.writeLong(timeoutMillis);
                image.writeTo(helper.out);
                helper.out.flush();
                return readResult(helper, helper.in.readByte(), timeoutMillis);
            });
            reusable = true;
            return result;

        } catch (HelperErrorException e) {
            // e.g. a language without its traineddata: the helper answered normally
            reusable = true;
            throw new IOException(e.getMessage());

        } catch (TimeoutException e) {
            // a helper that answered the timeout itself can be reused
            reusable = !helper.isKilled() && helper.process.isAlive();
            throw e;

        } catch (HelperCrashException e) {
            crashedCount.incrementAndGet();
            logger.warn("{} while recognizing {}", e.getMessage(), itemPath);
            return new Result(Status.FAILED, null);

        } finally {
            release(helper, reusable);
        }
    }

    /**
     * Opens a PDF in a helper, to render and recognize its pages there, see
     * {@link PdfSession}.
     *
     * @param pdfLibrary
     *            the library rendering the pages, see {@link PDFToImage}
     * @param resolution
     *            the resolution of the images of the pages, in dpi
     * @param itemPath
     *            the item, for the messages of the helper in the log
     * @throws PdfException
     *             if the helper could not open the PDF
     * @throws HelperUnavailableException
     *             if no helper could be started
     * @throws TimeoutException
     *             if the helper did not answer in time, or the calling thread was
     *             interrupted: the helper was killed
     */
    static PdfSession openPdf(File pdf, String pdfLibrary, int resolution, String itemPath)
            throws IOException, TimeoutException {
        PdfSession session = new PdfSession(pdf.getAbsolutePath(), pdfLibrary, resolution,
                itemPath != null ? itemPath : "");
        session.open();
        return session;
    }

    /**
     * A PDF open in a helper, which renders its pages and recognizes them, one
     * after the other: the same helper serves all of them (it loads the document
     * for each page, as a process converting a page did). After a crash or a
     * timeout, the next page goes to another helper, which opens the document
     * again. Closing it frees the helper.
     */
    static final class PdfSession implements AutoCloseable {

        private final String path;
        private final String pdfLibrary;
        private final int resolution;
        private final String itemPath;
        private TesseractHelper helper;
        // the next helper opening the document is a new one, see recognizePage
        private boolean freshHelper;
        private int numPages;
        // why the document could not be opened again after a crash: the next pages
        // are not tried, they could crash helpers too
        private String broken;

        private PdfSession(String path, String pdfLibrary, int resolution, String itemPath) {
            this.path = path;
            this.pdfLibrary = pdfLibrary;
            this.resolution = resolution;
            this.itemPath = itemPath;
        }

        int getNumPages() {
            return numPages;
        }

        /**
         * Gets a helper and opens the document in it; in a new helper again if the
         * helper can't be used anymore, see {@link #recognizePage}.
         */
        private void open() throws IOException, TimeoutException {
            try {
                openOnce();
            } catch (PdfException e) {
                if (!needsNewHelper(e)) {
                    throw e;
                }
                freshHelper = true;
                openOnce();
            }
        }

        private void openOnce() throws IOException, TimeoutException {
            TesseractHelper opening = acquire(freshHelper);
            freshHelper = false;
            boolean reusable = false;
            long request = requestIds.incrementAndGet();
            opening.requestItems.put(request, itemPath);
            try {
                numPages = opening.withDeadline(NO_TIMEOUT_LIMIT, () -> {
                    opening.out.writeByte(TesseractServer.CMD_PDF_OPEN);
                    opening.out.writeLong(request);
                    TesseractServer.writeString(opening.out, path);
                    TesseractServer.writeString(opening.out, pdfLibrary);
                    opening.out.writeInt(resolution);
                    opening.out.flush();
                    byte status = opening.in.readByte();
                    if (status == TesseractServer.OK) {
                        return opening.in.readInt();
                    }
                    if (status == TesseractServer.NOT_RENDERED) {
                        throw new PdfException(TesseractServer.readString(opening.in));
                    }
                    throw new IOException("Invalid answer of Tesseract helper " + opening.id + ": " + status);
                });
                reusable = true;
                helper = opening;

            } catch (PdfException e) {
                // e.g. a helper out of memory is not reused
                reusable = !needsNewHelper(e);
                throw e;

            } catch (TimeoutException e) {
                reusable = !opening.isKilled() && opening.process.isAlive();
                throw e;

            } catch (HelperCrashException e) {
                crashedCount.incrementAndGet();
                logger.warn("{} while opening {}", e.getMessage(), itemPath);
                throw new PdfException(e.getMessage());

            } finally {
                if (helper != opening) {
                    release(opening, reusable);
                }
            }
        }

        /**
         * Renders a page and recognizes it, like {@link TesseractHelper#recognize}
         * does with an image.
         *
         * @param page
         *            the page, from 0
         * @return the result; a helper crash gives {@link Status#FAILED}
         * @throws PdfException
         *             if the page could not be rendered (in a new helper again if the
         *             helper can't be used anymore, e.g. out of memory), or the
         *             document opened again in another helper
         */
        Result recognizePage(int page, String dataPath, String language, int pageSegMode, long timeoutMillis)
                throws IOException, TimeoutException {
            try {
                return recognizePageOnce(page, dataPath, language, pageSegMode, timeoutMillis);
            } catch (PdfException e) {
                if (!needsNewHelper(e) || helper != null) {
                    throw e;
                }
                // The heap of a helper holds more than the page, unlike a process that
                // converted only it: a new helper, with all its heap, renders the page.
                // Or it can't use the fonts, see needsNewHelper
                freshHelper = true;
                return recognizePageOnce(page, dataPath, language, pageSegMode, timeoutMillis);
            }
        }

        private Result recognizePageOnce(int page, String dataPath, String language, int pageSegMode,
                long timeoutMillis) throws IOException, TimeoutException {
            if (helper == null) {
                if (broken != null) {
                    throw new PdfException(broken);
                }
                try {
                    open();
                } catch (PdfException e) {
                    broken = "not opened again: " + e.getMessage();
                    throw e;
                }
            }
            TesseractHelper current = helper;
            boolean reusable = false;
            long limit = timeoutMillis > 0 ? timeoutMillis + GRACE : NO_TIMEOUT_LIMIT;
            long request = requestIds.incrementAndGet();
            current.requestItems.put(request, itemPath);
            try {
                Result result = current.withDeadline(limit, () -> {
                    current.out.writeByte(TesseractServer.CMD_PDF_PAGE);
                    current.out.writeLong(request);
                    TesseractServer.writeString(current.out, dataPath != null ? dataPath : "");
                    TesseractServer.writeString(current.out, language);
                    current.out.writeInt(pageSegMode);
                    current.out.writeLong(timeoutMillis);
                    current.out.writeInt(page);
                    current.out.flush();
                    byte status = current.in.readByte();
                    if (status == TesseractServer.NOT_RENDERED) {
                        throw new PdfException(TesseractServer.readString(current.in));
                    }
                    return readResult(current, status, timeoutMillis);
                });
                reusable = true;
                return result;

            } catch (HelperErrorException | PdfException e) {
                // the helper answered normally; e.g. one out of memory is not reused
                reusable = !needsNewHelper(e);
                if (e instanceof PdfException) {
                    throw e;
                }
                throw new IOException(e.getMessage());

            } catch (TimeoutException e) {
                reusable = !current.isKilled() && current.process.isAlive();
                throw e;

            } catch (HelperCrashException e) {
                crashedCount.incrementAndGet();
                logger.warn("{} while recognizing page {} of {}", e.getMessage(), page + 1, itemPath);
                return new Result(Status.FAILED, null);

            } finally {
                if (!reusable) {
                    // the next page goes to another helper
                    helper = null;
                    release(current, false);
                }
            }
        }

        /**
         * For tests: makes the helper of the session crash or hang, see
         * {@link TesseractServer}. The next page goes to another helper.
         */
        void testCommand(byte command, long timeoutMillis) throws IOException, TimeoutException {
            TesseractHelper current = helper;
            helper = null;
            try {
                current.withDeadline(timeoutMillis, () -> {
                    current.out.writeByte(command);
                    current.out.flush();
                    // the helper crashes or hangs: anything read is not an answer
                    throw new IOException("Unexpected answer " + current.in.readByte());
                });
            } finally {
                release(current, false);
            }
        }

        /** Closes the document in the helper and frees the helper. */
        @Override
        public void close() {
            TesseractHelper current = helper;
            if (current == null) {
                return;
            }
            helper = null;
            boolean reusable = false;
            try {
                current.withDeadline(START_TIMEOUT, () -> {
                    current.out.writeByte(TesseractServer.CMD_PDF_CLOSE);
                    current.out.flush();
                    byte status = current.in.readByte();
                    if (status != TesseractServer.OK) {
                        throw new IOException("Invalid answer of Tesseract helper " + current.id + ": " + status);
                    }
                    return null;
                });
                reusable = true;
            } catch (IOException | TimeoutException e) {
                // not reused: killed, its document is closed with it
            } finally {
                release(current, reusable);
            }
        }
    }

    /**
     * Reads the answer to a recognition after its status.
     */
    private static Result readResult(TesseractHelper helper, byte status, long timeoutMillis)
            throws IOException, TimeoutException {
        switch (status) {
            case TesseractServer.OK:
                return new Result(Status.OK, TesseractServer.readText(helper.in));
            case TesseractServer.UNREADABLE:
                return new Result(Status.UNREADABLE, null);
            case TesseractServer.FAILED:
                return new Result(Status.FAILED, null);
            case TesseractServer.TIMEOUT:
                throw new TimeoutException("Tesseract timeout (" + timeoutMillis + " ms)");
            case TesseractServer.ERROR:
                String message = TesseractServer.readString(helper.in);
                throw new HelperErrorException(message);
            default:
                throw new IOException("Invalid answer of Tesseract helper " + helper.id + ": " + status);
        }
    }

    /**
     * Whether a helper could not open a PDF or render a page for a reason that a new
     * helper may not have: it ran out of heap, or a class could not be initialized,
     * which a process does not try again. The one of the fonts of PDFBox fails if
     * the helper reads their cache while other processes write it, and all the next
     * pages with fonts would fail in that helper.
     */
    private static boolean needsNewHelper(IOException e) {
        String message = e instanceof PdfException ? e.getMessage() : null;
        return message != null && (message.startsWith(OutOfMemoryError.class.getName())
                || message.startsWith(ExceptionInInitializerError.class.getName())
                || message.startsWith(NoClassDefFoundError.class.getName()));
    }

    /** An error answer: the helper is still in step and can be reused. */
    private static final class HelperErrorException extends IOException {
        private static final long serialVersionUID = 1L;

        HelperErrorException(String message) {
            super(message);
        }
    }

    /** For tests: makes a helper crash or hang, see {@link TesseractServer}. */
    static void testCommand(byte command, long timeoutMillis) throws IOException, TimeoutException {
        TesseractHelper helper = acquire();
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
            throw new TimeoutException("Interrupted before using Tesseract helper " + id);
        }
        Object token = new Object();
        if (!exchange.compareAndSet(null, token)) {
            throw new IllegalStateException("Tesseract helper " + id + " is in use or was killed");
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

        } catch (HelperRefusedException | HelperErrorException | PdfException e) {
            // answers: the helper is in step
            throw e;

        } catch (OcrImage.SourceException e) {
            // not a failure of the helper, but it waits for the rest of the image: it
            // is not reused
            throw e;

        } catch (IOException e) {
            if (isKilled()) {
                killedCount.incrementAndGet();
                TimeoutException timeoutException = new TimeoutException("Tesseract helper " + id + " killed "
                        + (interruptKilled ? "as its caller was interrupted" : "after " + timeout + " ms"));
                timeoutException.initCause(e);
                throw timeoutException;
            }
            // A JVM that crashes prints its error report on the standard output, read
            // here as an invalid answer, then ends
            if (e instanceof EOFException || endsSoon()) {
                throw new HelperCrashException("Tesseract helper " + id + " ended unexpectedly" + getExitCode(), e);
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
     *             if the calling thread was interrupted
     */
    private static TesseractHelper acquire() throws IOException, TimeoutException {
        return acquire(false);
    }

    /**
     * @param fresh
     *            a helper started for the caller, an idle one ended to make room if
     *            needed, instead of an idle one
     * @throws TimeoutException
     *             if the calling thread was interrupted
     */
    private static TesseractHelper acquire(boolean fresh) throws IOException, TimeoutException {
        synchronized (lock) {
            while (true) {
                if (disabled) {
                    throw new HelperUnavailableException("Tesseract helpers could not be started", null);
                }
                TesseractHelper helper;
                while ((helper = idle.pollLast()) != null) {
                    if (!fresh && helper.process.isAlive()) {
                        return helper;
                    }
                    helper.destroy();
                    if (fresh) {
                        break;
                    }
                }
                if (all.size() + starting < maxHelpers) {
                    starting++;
                    break;
                }
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    TimeoutException timeout = new TimeoutException("Interrupted waiting for a Tesseract helper");
                    timeout.initCause(e);
                    throw timeout;
                }
            }
            if (!initialized) {
                Runtime.getRuntime().addShutdownHook(new Thread(TesseractHelper::shutdown, "TesseractHelperEnd"));
                watchdog.scheduleWithFixedDelay(TesseractHelper::endIdleHelpers, IDLE_CHECK_PERIOD, IDLE_CHECK_PERIOD,
                        TimeUnit.MILLISECONDS);
                initialized = true;
            }
        }
        // Starting takes about half a second, other callers need not wait
        TesseractHelper helper = null;
        try {
            helper = start();
            return helper;
        } catch (IOException e) {
            synchronized (lock) {
                if (++startFailures >= MAX_START_FAILURES && !disabled) {
                    disabled = true;
                    logger.error("Tesseract helper failed to start {} times in a row, not used anymore: {}",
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

    private static void release(TesseractHelper helper, boolean reusable) {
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
     * Ends the helpers idle for longer than {@link #idleTimeout}. They are the
     * first ones of the queue, which gives the last one released first.
     */
    static void endIdleHelpers() {
        try {
            List<TesseractHelper> ended = new ArrayList<>();
            synchronized (lock) {
                long now = System.nanoTime();
                long timeout = TimeUnit.MILLISECONDS.toNanos(idleTimeout);
                while (!idle.isEmpty() && now - idle.peekFirst().idleSince >= timeout) {
                    ended.add(idle.pollFirst());
                }
            }
            for (TesseractHelper helper : ended) {
                // killed: it has nothing to save, and the watchdog must not wait
                helper.destroy();
            }
        } catch (RuntimeException e) {
            // keep the periodic task running
            logger.warn("Error ending idle Tesseract helpers", e);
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
        for (TesseractHelper helper : all) {
            helper.destroy();
        }
    }

    private static TesseractHelper start() throws IOException, TimeoutException {
        int id = ids.incrementAndGet();
        File dir;
        synchronized (lock) {
            dir = windowsDir;
        }
        Map<String, String> env = new HashMap<>();
        List<String> cmd = new ArrayList<>();
        cmd.add(JavaExecutable.getPath());
        cmd.addAll(JvmFlags.NATIVE_AND_UNSAFE_NO_JAVAFX);
        // The work is done by Tesseract, in native memory: a small Java heap,
        // committed when needed, a light JIT, no performance data file. Pages of
        // PDFs are rendered on the heap: the one a worker of PDFToImage has, when they
        // are converted out of IPED's process (see OCRParser)
        PDFToImage pdfSettings = new PDFToImage();
        cmd.add("-Xms8m");
        cmd.add("-Xmx" + (pdfSettings.isExternalConversion() ? pdfSettings.getExternalConversionMaxMemory() : "256m"));
        cmd.add("-XX:MinHeapFreeRatio=10");
        cmd.add("-XX:MaxHeapFreeRatio=30");
        cmd.add("-XX:+UseSerialGC");
        cmd.add("-XX:TieredStopAtLevel=1");
        cmd.add("-XX:ReservedCodeCacheSize=32m");
        cmd.add("-XX:-UsePerfData");
        // Not headless, as the processes that converted pages were not: headless, Java
        // 2D draws some text of PDFs otherwise (without the desktop's font settings),
        // and OCR gives other text. Without a display Java is headless anyway
        // The standard output carries the protocol
        cmd.add("-XX:+DisplayVMOutputToStderr");
        cmd.add("-Xlog:disable");
        cmd.add("-Xlog:all=warning:stderr");
        // If a library crashes it: a report in the temp folder, no core dump
        cmd.add("-XX:-CreateCoredumpOnCrash");
        String tmp = System.getProperty("java.io.tmpdir");
        String errorFile = new File(tmp, "tesseract-helper-%p.log").getPath();
        if (ChildProcessArgs.canPassOnCommandLine(errorFile)) {
            cmd.add("-XX:ErrorFile=" + errorFile);
        }
        if (dir != null) {
            cmd.add(ChildProcessArgs.systemPropertyArg(TesseractServer.DIR_PROP, dir.getAbsolutePath()));
        }
        String library = System.getProperty(TesseractLibrary.LIBRARY_PATH_PROP);
        if (library != null) {
            cmd.add(ChildProcessArgs.systemPropertyArg(TesseractLibrary.LIBRARY_PATH_PROP, library));
        }
        if (testCommands) {
            cmd.add("-D" + TesseractServer.TEST_PROP + "=true");
            String fontCache = System.getProperty("pdfbox.fontcache");
            if (fontCache != null) {
                cmd.add("-Dpdfbox.fontcache=" + fontCache);
            }
        }
        cmd.addAll(ChildProcessArgs.tempDirArgs(tmp, env));
        // Leptonica reads JPEG and PNM images from memory through a temporary file on
        // Windows (no fmemopen), in the folder of TMP, which it gets in the ANSI code
        // page: IPED's temporary folder, or its short name
        if (System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).startsWith("windows")) {
            String leptonicaTemp = ChildProcessArgs.canPassOnCommandLine(tmp) ? tmp : WindowsPaths.getShortPath(tmp);
            if (leptonicaTemp != null && ChildProcessArgs.canPassOnCommandLine(leptonicaTemp)) {
                env.put("TMP", leptonicaTemp);
                env.put("TEMP", leptonicaTemp);
            }
        }
        // libraries built with OpenMP: one thread per recognition, as the tesseract
        // processes had
        if (System.getenv("OMP_THREAD_LIMIT") == null) {
            env.put("OMP_THREAD_LIMIT", "1");
        }
        // The working folder is the Tesseract folder: tessdata is then given relative
        // to it if its path is out of the ANSI code page (TesseractLibrary.Engine.
        // nativePath); or a folder above the jars, given relative to it, if their
        // paths can't be passed on the command line
        File workingDir = dir != null && dir.isDirectory() ? dir : null;
        List<String> classpath = getClasspath();
        if (!classpath.stream().allMatch(ChildProcessArgs::canPassOnCommandLine)) {
            List<Path> paths = new ArrayList<>();
            classpath.forEach(path -> paths.add(Path.of(stripWildcard(path))));
            if (workingDir != null) {
                paths.add(workingDir.toPath());
            }
            Path common = commonAncestor(paths);
            if (common != null) {
                List<String> relative = new ArrayList<>();
                for (String path : classpath) {
                    String folder = stripWildcard(path);
                    String name = common.relativize(Path.of(folder)).toString();
                    relative.add(folder.equals(path) ? name : name + File.separator + "*");
                }
                classpath = relative;
                workingDir = common.toFile();
            }
        }
        cmd.add("-cp");
        cmd.add(String.join(File.pathSeparator, classpath));
        cmd.add(TesseractServer.class.getName());

        ProcessBuilder builder = new ProcessBuilder(cmd);
        builder.environment().putAll(env);
        if (workingDir != null) {
            builder.directory(workingDir);
        }
        Process process = builder.start();
        TesseractHelper helper = new TesseractHelper(id, process);
        all.add(helper);
        boolean ok = false;
        try {
            helper.logStdErr();
            String text = helper.withDeadline(START_TIMEOUT, () -> {
                if (helper.in.readInt() != TesseractServer.MAGIC) {
                    throw new IOException("Not a Tesseract helper");
                }
                int protocol = helper.in.readInt();
                if (protocol != TesseractServer.PROTOCOL_VERSION) {
                    throw new IOException("Tesseract helper with protocol " + protocol);
                }
                byte status = helper.in.readByte();
                String message = TesseractServer.readString(helper.in);
                if (status != TesseractServer.READY) {
                    throw new HelperRefusedException(message);
                }
                return message;
            });
            helper.requests = 0;
            if (version == null) {
                logger.info("Tesseract helper processes use {}", text);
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
            throw new IOException("Tesseract helper " + id + " failed to start: " + e.getMessage(), e);

        } catch (IOException e) {
            throw new IOException("Tesseract helper " + id + " failed to start: " + e.getMessage(), e);

        } finally {
            if (!ok) {
                helper.destroy();
            }
        }
    }

    /**
     * The classes the helper needs: these ones and IPED's utilities, from the jar
     * or folder each one comes from, first; then, to render pages of PDFs, IPED's
     * jars, or the classpath of this process if the classes are not in jars (tests).
     */
    private static List<String> getClasspath() throws IOException {
        List<String> paths = new ArrayList<>();
        for (Class<?> c : new Class<?>[] { TesseractServer.class, ChildProcessArgs.class }) {
            try {
                String path = new File(c.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
                if (!paths.contains(path)) {
                    paths.add(path);
                }
            } catch (Exception e) {
                throw new IOException("Classpath of " + c + " not found", e);
            }
        }
        File first = new File(paths.get(0));
        if (first.isFile()) {
            paths.add(new File(first.getParentFile(), "*").getPath());
        } else {
            for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
                if (!entry.isEmpty() && !paths.contains(entry)) {
                    paths.add(entry);
                }
            }
        }
        return paths;
    }

    /** The folder of a classpath entry with a wildcard ("folder/*"), else the entry. */
    private static String stripWildcard(String path) {
        if (path.endsWith(File.separator + "*") || path.endsWith("/*")) {
            return path.substring(0, path.length() - 2);
        }
        return path;
    }

    /**
     * The deepest folder above all the paths whose relative names can be passed on
     * the command line, or null.
     */
    static Path commonAncestor(List<Path> paths) {
        Path common = null;
        for (Path path : paths) {
            Path parent = path.toAbsolutePath().normalize().getParent();
            if (common == null) {
                common = parent;
            } else {
                while (common != null && !parent.startsWith(common)) {
                    common = common.getParent();
                }
            }
            if (common == null) {
                return null;
            }
        }
        if (common != null) {
            for (Path path : paths) {
                if (!ChildProcessArgs
                        .canPassOnCommandLine(common.relativize(path.toAbsolutePath().normalize()).toString())) {
                    return null;
                }
            }
        }
        return common;
    }

    /**
     * Logs what the helper prints, at debug level: the messages of Tesseract and
     * Leptonica, each one with the item of the request it is about.
     */
    private void logStdErr() {
        InputStream err = process.getErrorStream();
        Thread thread = new Thread(() -> {
            String item = null;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(err, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith(TesseractServer.REQUEST_MARK)) {
                        try {
                            long request = Long.parseLong(line.substring(TesseractServer.REQUEST_MARK.length()));
                            item = requestItems.remove(request);
                        } catch (NumberFormatException e) {
                            item = null;
                        }
                        continue;
                    }
                    if (!line.isBlank()) {
                        if (item != null) {
                            logger.debug("OCR msg from {}\t{}", item, line);
                        } else {
                            logger.debug("Tesseract helper {}: {}", id, line);
                        }
                    }
                }
            } catch (IOException e) {
                // the helper ended
            }
        }, "TesseractHelperStdErr-" + id);
        thread.setDaemon(true);
        thread.start();
    }
}
