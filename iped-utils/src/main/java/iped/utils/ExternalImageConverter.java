package iped.utils;

import java.awt.Dimension;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import iped.utils.imagemagick.ImageMagickConverter;
import iped.utils.imagemagick.ImageMagickConverter.Pixels;
import iped.utils.imagemagick.ImageMagickHelper;
import iped.utils.imagemagick.ImageMagickHelper.HelperUnavailableException;
import iped.utils.imagemagick.ImageMagickLibrary;

/**
 * Converts images Java can't read with ImageMagick (or GraphicsMagick). How
 * ImageMagick is called is set by {@link #modeProp}: by default its library is
 * called in reused helper processes ({@link ImageMagickHelper}), or in this
 * process ({@link ImageMagickLibrary}), or one magick process is started for
 * each image, which is also used with GraphicsMagick and when the library can't
 * be used.
 */
public class ExternalImageConverter implements Closeable {
    private static Logger logger = LoggerFactory.getLogger(ExternalImageConverter.class);

    private static final String prefix = "extImgConv."; //$NON-NLS-1$

    public static final String enabledProp = prefix + "enabled"; //$NON-NLS-1$
    public static final String useGMProp = prefix + "useGM"; //$NON-NLS-1$
    public static final String winToolPathPrefixProp = prefix + "winToolPathPrefix"; //$NON-NLS-1$
    public static final String lowDensityProp = prefix + "lowDensity"; //$NON-NLS-1$
    public static final String highDensityProp = prefix + "highDensity"; //$NON-NLS-1$
    public static final String magickAreaLimitProp = prefix + "magickAreaLimit"; //$NON-NLS-1$
    public static final String minTimeoutProp = prefix + "minTimeout"; //$NON-NLS-1$
    public static final String timeoutPerMBProp = prefix + "timeoutPerMB"; //$NON-NLS-1$
    public static final String tmpDirProp = prefix + "tmpDir"; //$NON-NLS-1$

    /**
     * How ImageMagick is called: {@link #MODE_HELPERS} (the default),
     * {@link #MODE_IN_PROCESS} or {@link #MODE_PROCESSES}.
     */
    public static final String modeProp = prefix + "mode";

    /** Most helper processes at once, see {@link ImageMagickHelper}. */
    public static final String maxHelpersProp = prefix + "maxHelpers";

    /** The library, in reused helper processes. */
    public static final String MODE_HELPERS = "helpers";
    /** The library, in this process. */
    public static final String MODE_IN_PROCESS = "inprocess";
    /** A magick process per image. */
    public static final String MODE_PROCESSES = "processes";

    private static final String SAMPLE_GEOMETRY = "SAMPLE_GEOMETRY"; //$NON-NLS-1$
    private static final String RESIZE_GEOMETRY = "RESIZE_GEOMETRY"; //$NON-NLS-1$
    private static final String THREAD = "thread"; //$NON-NLS-1$
    private static final String NUM_THREADS = "numThreads"; //$NON-NLS-1$
    private static final String IM_TEMP_PATH = "MAGICK_TEMPORARY_PATH"; //$NON-NLS-1$
    private static final String GM_TEMP_PATH = "MAGICK_TMPDIR"; //$NON-NLS-1$
    private static final String MAGICK_AREA_LIMIT = "MAGICK_AREA_LIMIT"; //$NON-NLS-1$
    private static final String MAGICK_CONFIGURE_PATH = "MAGICK_CONFIGURE_PATH"; //$NON-NLS-1$
    private static final String MAGICK_CODER_MODULE_PATH = "MAGICK_CODER_MODULE_PATH";
    private static final String MAGICK_FILTER_MODULE_PATH = "MAGICK_FILTER_MODULE_PATH";
    private static final String PNG_STDOUT = "png:-";
    private static final String DENSITY = "DENSITY"; //$NON-NLS-1$
    private static final String INPUT = "INPUT"; //$NON-NLS-1$

    private static boolean commandAdjusted = false;

    private static final int sampleFactor = 2;

    private static String[] CMD = { "magick", "convert", "-limit", THREAD, NUM_THREADS, "-density", DENSITY, "-sample", //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$
            SAMPLE_GEOMETRY, "-resize", RESIZE_GEOMETRY, INPUT, PNG_STDOUT }; //$NON-NLS-1$ //$NON-NLS-2$

    private final String winToolPathPrefix;
    private final String toolPath;
    private final boolean enabled;
    private final boolean useGM;
    private final int lowDensity;
    private final int highDensity;
    private final String magickAreaLimit;
    private final int minTimeout;
    private final int timeoutPerMB;
    private final File tmpDir;

    private final String mode;

    /**
     * Converter calling the ImageMagick library, or null to start processes; see
     * {@link #getLibraryConverter()}.
     */
    private volatile ImageMagickConverter libraryConverter;
    private volatile boolean libraryChecked;

    private int numThreads = 1;

    private ExecutorService executorService = null;
    private boolean ownsExecutor;

    /**
     * Must be instantiated lazily, so command line adjustment will use the configured system properties.
     * 
     */
    public ExternalImageConverter(ExecutorService executorService) {
        this(executorService, false);
    }

    /**
     * Must be instantiated lazily, so command line adjustment will use the configured system properties.
     * 
     */
    public ExternalImageConverter() {
        this(Executors.newCachedThreadPool(), true);
    }

    /**
     * Must be instantiated lazily, so command line adjustment will use the configured system properties.
     * 
     */
    private ExternalImageConverter(ExecutorService executorService, boolean ownsExecutor) {
        super();
        this.executorService = executorService;
        this.ownsExecutor = ownsExecutor;

        enabled = Boolean.valueOf(System.getProperty(enabledProp, "false").trim()); //$NON-NLS-1$
        useGM = Boolean.valueOf(System.getProperty(useGMProp, "false").trim()); //$NON-NLS-1$
        winToolPathPrefix = System.getProperty(winToolPathPrefixProp, "").trim(); //$NON-NLS-1$
        lowDensity = Integer.parseInt(System.getProperty(lowDensityProp, "96").trim()); //$NON-NLS-1$
        highDensity = Integer.parseInt(System.getProperty(highDensityProp, "250").trim()); //$NON-NLS-1$
        magickAreaLimit = System.getProperty(magickAreaLimitProp, "32").trim() + "MP"; //$NON-NLS-1$  //$NON-NLS-2$
        minTimeout = Integer.parseInt(System.getProperty(minTimeoutProp, "20").trim()); //$NON-NLS-1$
        timeoutPerMB = Integer.parseInt(System.getProperty(timeoutPerMBProp, "2").trim()); //$NON-NLS-1$
        tmpDir = new File(System.getProperty(tmpDirProp, System.getProperty("java.io.tmpdir"))); //$NON-NLS-1$
        toolPath = winToolPathPrefix.isEmpty() ? "" //$NON-NLS-1$
                : winToolPathPrefix + File.separatorChar + "tools" //$NON-NLS-1$
                        + File.separatorChar + (useGM ? "graphicsmagick" : "imagemagick"); //$NON-NLS-1$ //$NON-NLS-2$

        mode = System.getProperty(modeProp, MODE_HELPERS).trim().toLowerCase();
        if (enabled && !useGM && MODE_HELPERS.equals(mode)) {
            int maxHelpers = Integer.parseInt(System.getProperty(maxHelpersProp, "0").trim());
            ImageMagickHelper.configure(toolPath.isEmpty() ? null : new File(toolPath), getAreaLimit(), tmpDir,
                    maxHelpers);
        }
    }

    /** Whether ImageMagick is called by helper processes, see {@link #modeProp}. */
    private boolean useHelpers() {
        return enabled && !useGM && MODE_HELPERS.equals(mode) && ImageMagickHelper.isAvailable();
    }

    /**
     * The converter calling the ImageMagick library, or null if processes are
     * used. The library is loaded on first use, not when this is created (for
     * instance by a viewer, while the UI starts).
     */
    private ImageMagickConverter getLibraryConverter() {
        if (!libraryChecked) {
            synchronized (this) {
                if (!libraryChecked) {
                    if (enabled && !useGM && MODE_IN_PROCESS.equals(mode)) {
                        libraryConverter = createLibraryConverter();
                    }
                    libraryChecked = true;
                }
            }
        }
        return libraryConverter;
    }

    private ImageMagickConverter createLibraryConverter() {
        File dir = toolPath.isEmpty() ? null : new File(toolPath);
        ImageMagickLibrary library = ImageMagickLibrary.get(dir, getAreaLimit(), tmpDir);
        return library != null ? new ImageMagickConverter(library, tmpDir) : null;
    }

    /** Pixels of an image kept in memory, megapixels like MAGICK_AREA_LIMIT. */
    private long getAreaLimit() {
        try {
            return Math.round(Double.parseDouble(magickAreaLimit.replace("MP", "")) * 1_000_000);
        } catch (NumberFormatException e) {
            logger.warn("Invalid ImageMagick area limit: {}", magickAreaLimit);
            return 0;
        }
    }

    /**
     * Whether images are converted by the ImageMagick library, in helper processes
     * or in this process. Starts a helper or loads the library if not done yet.
     */
    public boolean isUsingLibrary() {
        if (useHelpers()) {
            try {
                ImageMagickHelper.checkAvailable();
                return true;
            } catch (TimeoutException e) {
                clearInterrupt();
                return false;
            } catch (IOException e) {
                return false;
            }
        }
        return getLibraryConverter() != null;
    }

    /**
     * Whether toolPath has the "dll" build of ImageMagick, with its coder modules
     * in separate DLLs.
     */
    private static boolean isModulesBuild(String toolPath) {
        return !toolPath.isEmpty() && new File(toolPath, "modules").isDirectory();
    }

    /**
     * Adjusts the command to the installed tool, once, when processes are first
     * needed.
     */
    private static synchronized void adjustCommand(String toolPath, boolean useGM) {
        if (commandAdjusted) {
            return;
        }
        if (!useGM && isModulesBuild(toolPath)) {
            // the "dll" build of ImageMagick 7.1.2 writes nothing to png:- (stdout),
            // the same file descriptor works
            CMD[CMD.length - 1] = "png:fd:1";
        }
        if (useGM) {
            CMD[0] = "gm";
            for (int i = 1; i < CMD.length; i++) {
                if (CMD[i].equals(THREAD)) {
                    CMD[i] = "threads";
                    break;
                }
            }
        } else {
            String[] cmd = { "magick", "-version" };
            cmd = adjustToolPath(cmd, toolPath);
            boolean ok = testCmd(cmd);
            if (!ok) {
                cmd[0] = "convert";
                cmd = adjustToolPath(cmd, toolPath);
                ok = testCmd(cmd);
                if (ok) {
                    // fallback to legacy imagemagick command
                    CMD = Arrays.copyOfRange(CMD, 1, CMD.length);
                } else {
                    logger.error("Imagemagick command is not working!");
                }
            }
        }
        CMD = adjustToolPath(CMD, toolPath);
        commandAdjusted = true;
    }

    private static final String[] adjustToolPath(String[] cmd, String toolPath) {
        if (!toolPath.isEmpty()) {
            cmd[0] = toolPath + File.separatorChar + cmd[0];
        }
        return cmd;
    }

    private static boolean testCmd(String[] cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder();
            pb.command(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] buf = new byte[1024];
            while (p.getInputStream().read(buf) != -1)
                ;
            return p.waitFor() == 0;

        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    public void setNumThreads(int numThreads) {
        this.numThreads = numThreads;
    }

    private String[] getCmd(int maxDimension, boolean highRes, Object objIn) {
        String[] cmd = CMD.clone();
        for (int i = 0; i < cmd.length; i++) {
            String c = CMD[i];
            if (c.equals(SAMPLE_GEOMETRY))
                cmd[i] = String.format("%1$dx%1$d>", maxDimension * sampleFactor);
            else if (c.equals(RESIZE_GEOMETRY))
                cmd[i] = String.format("%1$dx%1$d>", maxDimension);
            else if (c.equals(NUM_THREADS))
                cmd[i] = String.valueOf(numThreads);
            else if (c.equals(DENSITY))
                cmd[i] = String.valueOf(highRes ? highDensity : lowDensity);
            else if (c.equals(INPUT))
                cmd[i] = objIn instanceof File ? ((File) objIn).getAbsolutePath() : "-";
        }
        return cmd;
    }

    public BufferedImage getImage(InputStream in, int maxDimension, boolean highRes, Long imageSize) {
        try {
            return doGetImage(in, maxDimension, highRes, imageSize, false);
        } catch (TimeoutException e) {
            return null;
        }
    }

    public BufferedImage getImage(File in, int maxDimension, boolean highRes, Long imageSize) {
        try {
            return doGetImage(in, maxDimension, highRes, imageSize, false);
        } catch (TimeoutException e) {
            return null;
        }
    }

    /**
     * Sets up the environment of a magick {@link ProcessBuilder}.
     *
     * ImageMagick "installed-mode" Windows builds locate their configuration files
     * (delegates.xml, policy.xml, colors.xml, ...) through the Windows registry (written by the
     * installer) or through the MAGICK_CONFIGURE_PATH environment variable. IPED ships a portable
     * binary and installs no registry keys, so without this variable magick probes and fails to
     * find its config on every launch (~0.5s per process), and that startup cost serializes across
     * the many concurrent magick processes IPED spawns (one per worker), causing thousands of
     * thumbnail timeouts on high-core machines (see sepinf-inc/IPED#2905). Pointing it at the
     * bundled tools/imagemagick folder fixes it. On Linux toolPath is empty and the
     * system-installed magick finds its own config, so this is a no-op there.
     */
    private void setProcessEnvironment(ProcessBuilder pb) {
        pb.environment().put(useGM ? GM_TEMP_PATH : IM_TEMP_PATH, tmpDir.getAbsolutePath());
        pb.environment().put(MAGICK_AREA_LIMIT, magickAreaLimit);
        if (!useGM && !toolPath.isEmpty())
            pb.environment().put(MAGICK_CONFIGURE_PATH, toolPath);
        if (!useGM && isModulesBuild(toolPath)) {
            // The "dll" build finds its coder modules through these variables or the
            // registry (written by its installer), and loads them without searching
            // the folder of their CORE_RL_*.dll dependencies, so it must be in the PATH
            File modules = new File(toolPath, "modules");
            pb.environment().put(MAGICK_CODER_MODULE_PATH, new File(modules, "coders").getPath());
            pb.environment().put(MAGICK_FILTER_MODULE_PATH, new File(modules, "filters").getPath());
            String path = pb.environment().get("PATH");
            pb.environment().put("PATH", path == null ? toolPath : toolPath + File.pathSeparator + path);
        }
    }

    public Dimension getDimension(InputStream in) {
        if (!enabled)
            return null;

        if (useHelpers()) {
            try {
                return ImageMagickHelper.ping(in, null, minTimeout * 1000L);
            } catch (TimeoutException e) {
                clearInterrupt();
                return null;
            } catch (HelperUnavailableException e) {
                // nothing was read: a process reads it
                logger.debug("No ImageMagick helper, a process is used", e);
            } catch (IOException e) {
                logger.debug("ImageMagick helper not used", e);
                return null;
            }
        }
        ImageMagickConverter libraryConverter = getLibraryConverter();
        if (libraryConverter != null) {
            try {
                return libraryConverter.getDimension(in, null, minTimeout * 1000L);
            } catch (TimeoutException | IOException e) {
                clearInterrupt();
                return null;
            } catch (RuntimeException e) {
                logger.warn("Error reading image dimensions with ImageMagick", e);
                return null;
            }
        }

        adjustCommand(toolPath, useGM);
        ProcessBuilder pb = new ProcessBuilder();
        setProcessEnvironment(pb);

        // One line per frame, so the first line has only the dimensions of the first frame
        String[] cmd = { CMD[0], "identify", "-ping", "-format", "%w %h\\n", "-" };
        try {
            pb.command(cmd);
            Process p = pb.start();
            sendInputStream(in, p);
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.ISO_8859_1))) {
                String line = reader.readLine();
                if (line != null) {
                    String[] d = line.trim().split(" ");
                    if (d.length >= 2) {
                        return new Dimension(Integer.parseInt(d[0]), Integer.parseInt(d[1]));
                    }
                }
            }
        } catch (IOException e) {
            e.printStackTrace();
        } catch (NumberFormatException e) {
            // Unexpected output, dimensions are unknown
        }
        return null;
    }

    public BufferedImage getImage(InputStream in, int maxDim, boolean highRes, Long imageSize, boolean throwTimeout)
            throws TimeoutException {
        return doGetImage(in, maxDim, highRes, imageSize, throwTimeout);
    }

    private BufferedImage doGetImage(Object objIn, int maxDim, boolean highRes, Long imageSize, boolean throwTimeout)
            throws TimeoutException {

        if (!enabled)
            return null;

        if (useHelpers()) {
            try {
                return getImageWithLibrary(null, objIn, maxDim, highRes, imageSize, throwTimeout);
            } catch (HelperUnavailableException e) {
                // nothing was read: a process converts it
                logger.debug("No ImageMagick helper, a process is used", e);
            }
        } else {
            ImageMagickConverter libraryConverter = getLibraryConverter();
            if (libraryConverter != null) {
                try {
                    return getImageWithLibrary(libraryConverter, objIn, maxDim, highRes, imageSize, throwTimeout);
                } catch (HelperUnavailableException e) {
                    // only thrown by helpers
                    throw new IllegalStateException(e);
                }
            }
        }
        return getImageWithProcess(objIn, maxDim, highRes, imageSize, throwTimeout);
    }

    private BufferedImage getImageWithProcess(Object objIn, int maxDim, boolean highRes, Long imageSize,
            boolean throwTimeout) throws TimeoutException {
        adjustCommand(toolPath, useGM);
        ProcessBuilder pb = new ProcessBuilder();
        setProcessEnvironment(pb);

        pb.command(getCmd(maxDim, highRes, objIn));
        Process p = null;
        try {
            p = pb.start();
        } catch (IOException e) {
            logger.error("Error executing " + (useGM ? "graphicsMagick" : "imageMagick") + ". " //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
                    + "Check if it is installed and if its path is configured!"); //$NON-NLS-1$
            logger.warn("", e);
        }
        BufferedImage result = null;
        if (p != null) {
            Future<?> sendFuture = objIn instanceof InputStream ? sendInputStream((InputStream) objIn, p) : null;
            ignoreErrorStream(p);
            Future<BufferedImage> resultFuture = getResultFuture(p);
            int timeout = getTotalTimeout(imageSize);
            if (highRes) 
                timeout *= 2;
            try {
                if (sendFuture != null)
                    sendFuture.get(timeout, TimeUnit.SECONDS);
                result = resultFuture.get(timeout, TimeUnit.SECONDS);
            } catch (TimeoutException | InterruptedException e) {
                if (throwTimeout) {
                    if (e instanceof TimeoutException) {
                        throw (TimeoutException) e;
                    } else {
                        TimeoutException te = new TimeoutException(e.getMessage());
                        te.initCause(e);
                        throw te;
                    }
                } else {
                    logger.warn("Timeout converting image to PNG, elapsed {} s.", timeout); //$NON-NLS-1$
                }
            } catch (ExecutionException e) {
                throw new RuntimeException(e);
            } finally {
                try {
                    p.destroy();
                    boolean exited = p.waitFor(2, TimeUnit.SECONDS);
                    if (!exited) {
                        p.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
        }
        return result;
    }

    /**
     * Same as the process path: the same timeout, a TimeoutException or null when
     * it passes, and null if the image can't be read.
     *
     * @param libraryConverter
     *            the converter of this process, or null to use a helper process
     */
    private BufferedImage getImageWithLibrary(ImageMagickConverter libraryConverter, Object objIn, int maxDim,
            boolean highRes, Long imageSize, boolean throwTimeout)
            throws TimeoutException, HelperUnavailableException {
        int timeout = getTotalTimeout(imageSize);
        if (highRes)
            timeout *= 2;
        int density = highRes ? highDensity : lowDensity;
        try {
            if (libraryConverter == null) {
                File file = objIn instanceof File ? (File) objIn : null;
                InputStream in = file == null ? (InputStream) objIn : null;
                Pixels pixels = ImageMagickHelper.convert(in, file, imageSize, maxDim, density, timeout * 1000L,
                        numThreads);
                return pixels != null ? pixels.toBufferedImage() : null;
            }
            if (objIn instanceof File) {
                return libraryConverter.getImage((File) objIn, maxDim, density, timeout * 1000L);
            }
            return libraryConverter.getImage((InputStream) objIn, imageSize, maxDim, density, timeout * 1000L);
        } catch (TimeoutException e) {
            clearInterrupt();
            if (throwTimeout) {
                throw e;
            }
            logger.warn("Timeout converting image with ImageMagick, elapsed {} s.", timeout);
            return null;
        } catch (HelperUnavailableException e) {
            throw e;
        } catch (IOException e) {
            // error reading the input, like when sending it to a process
            logger.debug("Error reading image to convert", e);
            return null;
        } catch (RuntimeException e) {
            logger.warn("Error converting image with ImageMagick", e);
            return null;
        }
    }

    /**
     * An interrupt cancels a conversion of the library like a timeout. The process
     * path took it as an InterruptedException, which clears it: do the same, so
     * the interrupted task finishes its item like before.
     */
    private static void clearInterrupt() {
        Thread.interrupted();
    }

    public int getTotalTimeout(Long imageSize) {
        if (imageSize == null)
            return minTimeout;
        return minTimeout + (int) (imageSize >> 20) * timeoutPerMB;
    }

    private Future<BufferedImage> getResultFuture(final Process p) {
        Callable<BufferedImage> callable = new ResultCallable(p);
        return submit(callable);
    }

    private void ignoreErrorStream(final Process p) {
        Runnable runnable = new IgnoreErrorStreamRunnable(p);
        submit(runnable);
    }

    private Future<?> sendInputStream(final InputStream in, final Process p) {
        Runnable runnable = new SendInputStreamRunnable(p, in);
        return submit(runnable);
    }

    private <V> Future<V> submit(Callable<V> callable) {
        return executorService.submit(callable);
    }

    private Future<?> submit(Runnable runnable) {
        return executorService.submit(runnable);
    }

    public void finish(long timeoutInMilis) {
        if (ownsExecutor && executorService != null) {
            executorService.shutdown();
            try {
                executorService.awaitTermination(timeoutInMilis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
    }

    @Override
    public void close() throws IOException {
        finish(10000);
    }

    private static class IgnoreErrorStreamRunnable implements Runnable {
        private final Process p;

        private IgnoreErrorStreamRunnable(Process p) {
            this.p = p;
        }

        @Override
        public void run() {
            InputStream in = p.getErrorStream();
            int i = 0;
            byte[] buf = new byte[8192];
            try {
                while (i != -1 && p.isAlive()) {
                    i = in.read(buf);
                }
            } catch (IOException e) {
            } finally {
                IOUtil.closeQuietly(in);
            }
        }
    }

    private class ResultCallable implements Callable<BufferedImage> {
        private final Process p;

        private ResultCallable(Process p) {
            this.p = p;
        }

        @Override
        public BufferedImage call() {
            InputStream in = p.getInputStream();
            try {
                return ImageIO.read(in);
            } catch (IOException e) {
                return null;
            } finally {
                IOUtil.closeQuietly(in);
            }
        }
    }

    private static class SendInputStreamRunnable implements Runnable {
        private final Process p;
        private final InputStream in;

        private SendInputStreamRunnable(Process p, InputStream in) {
            this.p = p;
            this.in = in;
        }

        @Override
        public void run() {
            OutputStream out = p.getOutputStream();
            int i = 0;
            byte[] buf = new byte[64 * 1024];
            try {
                while (i != -1 && p.isAlive()) {
                    out.write(buf, 0, i);
                    out.flush();
                    i = in.read(buf);
                }
            } catch (IOException e) {
            } finally {
                IOUtil.closeQuietly(out);
            }
        }
    }
}