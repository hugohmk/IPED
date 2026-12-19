package iped.utils.imagemagick;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.io.File;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The ImageMagick MagickWand C API, called in-process with the Java Foreign
 * Function and Memory API (java.lang.foreign), so images are converted without
 * starting a magick process for each one.
 * <p>
 * Only recent versions are used, ImageMagick 7.1 or later, from their shared
 * library builds: on Windows the "dll" build shipped in tools/imagemagick, on
 * other systems the installed library (libMagickWand-7.*.so.10). With older
 * versions, like the ImageMagick 6 of some Linux distributions, or a static
 * build like the portable magick.exe, {@link #get} returns null and the callers
 * start magick processes as before.
 * <p>
 * The library is loaded and initialized once per JVM and never unloaded. Its
 * settings (resource limits, temporary folder) are process-wide in ImageMagick,
 * so the first {@link #get} call that loads it sets them. ImageMagick runs with
 * one thread per conversion: IPED converts many images at once, and progress
 * monitor callbacks then always come from the calling thread.
 */
public final class ImageMagickLibrary {

    private static final Logger logger = LoggerFactory.getLogger(ImageMagickLibrary.class);

    /**
     * System property with the path of the MagickWand library to load, instead of
     * the default ones.
     */
    public static final String LIBRARY_PATH_PROP = "iped.imagemagick.library";

    /**
     * System property: false makes ImageMagick read HEIF/AVIF images through a
     * temporary file, as its coder does, instead of {@link HeifDecoder}.
     */
    public static final String HEIF_FROM_MEMORY_PROP = "iped.imagemagick.heifFromMemory";

    private static final boolean IS_WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT)
            .startsWith("windows");

    private static final String WAND_DLL = "CORE_RL_MagickWand_.dll";
    private static final String CORE_DLL = "CORE_RL_MagickCore_.dll";

    private static final Linker LINKER = Linker.nativeLinker();

    private static final Object initLock = new Object();
    private static ImageMagickLibrary instance;
    private static boolean loadTried;
    private static String loadError;

    /** Conversions running, by the id given to the progress monitor. */
    private static final ConcurrentHashMap<Long, Call> calls = new ConcurrentHashMap<>();
    private static final AtomicLong callIds = new AtomicLong();

    /** Oldest version used, 7.1.0, as given by MagickGetVersion(). */
    private static final long MIN_VERSION = 0x710;

    // Values of ImageMagick 7 enums (MagickCore headers)

    // MagickBooleanType
    private static final int MAGICK_TRUE = 1;

    // StorageType
    private static final int CHAR_PIXEL = 1;
    private static final int SHORT_PIXEL = 7;

    // RegistryType
    private static final int STRING_REGISTRY_TYPE = 3;

    // FilterType: the default filter, chosen like "-resize" does
    private static final int UNDEFINED_FILTER = 0;

    // ResourceType
    private static final int AREA_RESOURCE = 1;
    private static final int THREAD_RESOURCE = 7;

    // ColorspaceType
    private static final int SRGB_COLORSPACE = 23;

    /**
     * Colorspaces of IssRGBCompatibleColorspace(): GRAY, RGB, scRGB, sRGB,
     * Transparent, LinearGRAY, DisplayP3, Adobe98 and ProPhoto.
     */
    private static final boolean[] SRGB_COMPATIBLE = new boolean[64];
    static {
        for (int colorspace : new int[] { 3, 21, 22, 23, 24, 33, 35, 36, 37 }) {
            SRGB_COMPATIBLE[colorspace] = true;
        }
    }

    private final String libraryPath;
    private final String version;

    private final MemorySegment progressMonitor;

    /** Reads HEIF/AVIF images from memory, or null. */
    private final HeifDecoder heifDecoder;

    /** Reads damaged TIFF images in part, or null. */
    private final PartialTiffReader partialTiffReader;

    private final MethodHandle newMagickWand;
    private final MethodHandle destroyMagickWand;
    private final MethodHandle magickReadImage;
    private final MethodHandle magickReadImageBlob;
    private final MethodHandle magickPingImageBlob;
    private final MethodHandle magickPingImage;
    private final MethodHandle magickSetFilename;
    private final MethodHandle magickSetResolution;
    private final MethodHandle magickSetOption;
    private final MethodHandle magickSetProgressMonitor;
    private final MethodHandle magickGetNumberImages;
    private final MethodHandle magickSetIteratorIndex;
    private final MethodHandle magickGetImageWidth;
    private final MethodHandle magickGetImageHeight;
    private final MethodHandle magickSampleImage;
    private final MethodHandle magickResizeImage;
    private final MethodHandle magickGetImageColorspace;
    private final MethodHandle magickTransformImageColorspace;
    private final MethodHandle magickGetImageAlphaChannel;
    private final MethodHandle magickExportImagePixels;
    private final MethodHandle magickGetException;
    private final MethodHandle magickRelinquishMemory;
    private final MethodHandle magickSetResourceLimit;
    private final MethodHandle magickConstituteImage;
    private int threadLimit = 1;

    /**
     * Returns the library, loading and initializing it on the first call, or null
     * if it can't be used: the reason is logged once and callers should start
     * magick processes instead.
     *
     * @param windowsDir
     *            on Windows, the folder of the ImageMagick "dll" build
     *            (tools/imagemagick), null if not known yet (then null is returned
     *            and a later call can load it); ignored on other systems
     * @param areaLimit
     *            maximum number of pixels of an image kept in memory, larger ones
     *            use a disk cache (like MAGICK_AREA_LIMIT); 0 keeps the default
     * @param tempDir
     *            folder for ImageMagick temporary files, or null for its default
     */
    public static ImageMagickLibrary get(File windowsDir, long areaLimit, File tempDir) {
        synchronized (initLock) {
            String customPath = System.getProperty(LIBRARY_PATH_PROP);
            if (!loadTried && IS_WINDOWS && windowsDir == null && (customPath == null || customPath.isBlank())) {
                return null;
            }
            if (!loadTried) {
                loadTried = true;
                try {
                    instance = new ImageMagickLibrary(windowsDir, areaLimit, tempDir);
                } catch (Throwable e) {
                    loadError = e.toString();
                    logger.warn("ImageMagick library not loaded, magick processes will be used instead: {}",
                            e.toString());
                    logger.debug("", e);
                }
            }
            return instance;
        }
    }

    private ImageMagickLibrary(File windowsDir, long areaLimit, File tempDir) throws Throwable {
        Arena arena = Arena.global();
        SymbolLookup lookup;
        String customPath = System.getProperty(LIBRARY_PATH_PROP);
        if (customPath != null && !customPath.isBlank()) {
            if (IS_WINDOWS) {
                Path dll = Path.of(customPath).toAbsolutePath();
                lookup = loadWindowsBuild(dll.getParent(), dll, arena);
            } else {
                lookup = SymbolLookup.libraryLookup(Path.of(customPath), arena);
            }
            libraryPath = customPath;
        } else if (IS_WINDOWS) {
            if (windowsDir == null) {
                throw new IOException("ImageMagick folder not set");
            }
            Path dir = windowsDir.toPath().toAbsolutePath();
            Path dll = dir.resolve(WAND_DLL);
            lookup = loadWindowsBuild(dir, dll, arena);
            libraryPath = dll.toString();
        } else {
            String[] found = new String[1];
            lookup = loadSystemLibrary(arena, found);
            libraryPath = found[0];
        }

        newMagickWand = function(lookup, "NewMagickWand", FunctionDescriptor.of(ADDRESS));
        destroyMagickWand = function(lookup, "DestroyMagickWand", FunctionDescriptor.of(ADDRESS, ADDRESS));
        magickReadImage = function(lookup, "MagickReadImage", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        magickReadImageBlob = function(lookup, "MagickReadImageBlob",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG));
        magickPingImageBlob = function(lookup, "MagickPingImageBlob",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG));
        magickPingImage = function(lookup, "MagickPingImage", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        magickSetFilename = function(lookup, "MagickSetFilename", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        magickSetResolution = function(lookup, "MagickSetResolution",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_DOUBLE, JAVA_DOUBLE));
        magickSetOption = function(lookup, "MagickSetOption",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        magickSetProgressMonitor = function(lookup, "MagickSetProgressMonitor",
                FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        magickGetNumberImages = function(lookup, "MagickGetNumberImages", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        magickSetIteratorIndex = function(lookup, "MagickSetIteratorIndex",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG));
        magickGetImageWidth = function(lookup, "MagickGetImageWidth", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        magickGetImageHeight = function(lookup, "MagickGetImageHeight", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
        magickSampleImage = function(lookup, "MagickSampleImage",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG));
        magickGetImageColorspace = function(lookup, "MagickGetImageColorspace",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        magickTransformImageColorspace = function(lookup, "MagickTransformImageColorspace",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        magickGetImageAlphaChannel = function(lookup, "MagickGetImageAlphaChannel",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        magickExportImagePixels = function(lookup, "MagickExportImagePixels", FunctionDescriptor.of(JAVA_INT, ADDRESS,
                JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, ADDRESS, JAVA_INT, ADDRESS));
        magickGetException = function(lookup, "MagickGetException", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
        magickRelinquishMemory = function(lookup, "MagickRelinquishMemory", FunctionDescriptor.of(ADDRESS, ADDRESS));
        MethodHandle magickWandGenesis = function(lookup, "MagickWandGenesis", FunctionDescriptor.ofVoid());
        MethodHandle magickGetVersion = function(lookup, "MagickGetVersion", FunctionDescriptor.of(ADDRESS, ADDRESS));
        magickConstituteImage = function(lookup, "MagickConstituteImage",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, ADDRESS, JAVA_INT, ADDRESS));
        magickSetResourceLimit = function(lookup, "MagickSetResourceLimit",
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG));
        MethodHandle magickGetResourceLimit = function(lookup, "MagickGetResourceLimit",
                FunctionDescriptor.of(JAVA_LONG, JAVA_INT));

        // MagickCore functions: on Windows they are in another DLL
        SymbolLookup coreLookup = lookup;
        if (IS_WINDOWS) {
            coreLookup = SymbolLookup.libraryLookup(Path.of(libraryPath).resolveSibling(CORE_DLL), arena);
        }
        MethodHandle acquireExceptionInfo = function(coreLookup, "AcquireExceptionInfo",
                FunctionDescriptor.of(ADDRESS));
        MethodHandle destroyExceptionInfo = function(coreLookup, "DestroyExceptionInfo",
                FunctionDescriptor.of(ADDRESS, ADDRESS));
        MethodHandle setImageRegistry = function(coreLookup, "SetImageRegistry",
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));

        // checked before initializing it: the enum values and functions used here
        // are those of ImageMagick 7
        try (Arena local = Arena.ofConfined()) {
            MemorySegment number = local.allocate(JAVA_LONG);
            version = string((MemorySegment) magickGetVersion.invokeExact(number));
            if (number.get(JAVA_LONG, 0) < MIN_VERSION) {
                throw new IOException("ImageMagick 7.1 or later is needed, found " + version);
            }
        }
        magickResizeImage = function(lookup, "MagickResizeImage",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_INT));

        magickWandGenesis.invokeExact();

        // One thread per conversion, see the class comment. Thread and area limits
        // are process-wide.
        int ok = (int) magickSetResourceLimit.invokeExact(THREAD_RESOURCE, 1L);
        if (areaLimit > 0) {
            ok = (int) magickSetResourceLimit.invokeExact(AREA_RESOURCE, areaLimit);
        }
        if (tempDir != null) {
            // like "-define registry:temporary-path=...", read when creating
            // temporary files (pixel cache on disk, formats that need a file)
            try (Arena local = Arena.ofConfined()) {
                MemorySegment exception = (MemorySegment) acquireExceptionInfo.invokeExact();
                ok = (int) setImageRegistry.invokeExact(STRING_REGISTRY_TYPE, local.allocateFrom("temporary-path"),
                        local.allocateFrom(tempDir.getAbsolutePath()), exception);
                MemorySegment ignored = (MemorySegment) destroyExceptionInfo.invokeExact(exception);
            }
        }

        MethodHandle progress = MethodHandles.lookup().findStatic(ImageMagickLibrary.class, "progress",
                MethodType.methodType(int.class, MemorySegment.class, long.class, long.class, MemorySegment.class));
        progressMonitor = LINKER.upcallStub(progress,
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, ADDRESS), arena);

        heifDecoder = Boolean.parseBoolean(System.getProperty(HEIF_FROM_MEMORY_PROP, "true"))
                ? HeifDecoder.load(IS_WINDOWS ? Path.of(libraryPath).getParent() : null)
                : null;
        partialTiffReader = PartialTiffReader.load(lookup, coreLookup, progressMonitor);

        logger.info("ImageMagick library loaded in-process: {} ({}), threads={}, area limit={}", version, libraryPath,
                (long) magickGetResourceLimit.invokeExact(THREAD_RESOURCE),
                (long) magickGetResourceLimit.invokeExact(AREA_RESOURCE));
    }

    /**
     * Loads the ImageMagick "dll" build of a folder. That build is meant to be
     * installed: it finds its coder modules through the registry or the
     * MAGICK_CODER_MODULE_PATH variable, and loads them with
     * LOAD_WITH_ALTERED_SEARCH_PATH, which does not search the folder of their
     * CORE_RL_*.dll dependencies. So the variables are set in this process and the
     * DLLs of the folder are loaded first, each one resolving its own dependencies
     * from the folder. DLLs already loaded with the same name, like the Visual C++
     * runtime of the JRE, are used instead of those of the folder, as Windows would
     * do anyway.
     */
    private static SymbolLookup loadWindowsBuild(Path dir, Path wandDll, Arena arena) throws Throwable {
        if (!Files.isRegularFile(wandDll)) {
            throw new IOException("Shared library build of ImageMagick not found: " + wandDll);
        }
        SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", arena);
        MethodHandle setEnvironmentVariable = function(kernel32, "SetEnvironmentVariableW",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        MethodHandle getModuleHandle = function(kernel32, "GetModuleHandleW", FunctionDescriptor.of(ADDRESS, ADDRESS));
        Linker.Option lastError = Linker.Option.captureCallState("GetLastError");
        MethodHandle loadLibraryEx = LINKER.downcallHandle(kernel32.find("LoadLibraryExW").orElseThrow(),
                FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT), lastError);
        MemoryLayout stateLayout = Linker.Option.captureStateLayout();
        VarHandle lastErrorHandle = stateLayout.varHandle(MemoryLayout.PathElement.groupElement("GetLastError"));

        try (Arena local = Arena.ofConfined()) {
            Path modules = dir.resolve("modules");
            String[][] variables = { //
                    { "MAGICK_CONFIGURE_PATH", dir.toString() },
                    { "MAGICK_CODER_MODULE_PATH", modules.resolve("coders").toString() },
                    { "MAGICK_FILTER_MODULE_PATH", modules.resolve("filters").toString() } };
            for (String[] variable : variables) {
                int ok = (int) setEnvironmentVariable.invokeExact(wide(local, variable[0]), wide(local, variable[1]));
                if (ok == 0) {
                    throw new IOException("Could not set " + variable[0]);
                }
            }

            List<Path> dlls = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.dll")) {
                stream.forEach(dlls::add);
            }
            dlls.sort(null);
            MemorySegment state = local.allocate(stateLayout);
            int flags = 0x100 | 0x1000; // LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS
            for (Path dll : dlls) {
                String name = dll.getFileName().toString();
                String lowerName = name.toLowerCase(Locale.ROOT);
                if (lowerName.contains("magick++") || lowerName.startsWith("mfc")) {
                    // C++ API and GUI libraries, not used
                    continue;
                }
                MemorySegment loaded = (MemorySegment) getModuleHandle.invokeExact(wide(local, name));
                if (!loaded.equals(MemorySegment.NULL)) {
                    continue;
                }
                MemorySegment module = (MemorySegment) loadLibraryEx.invokeExact(state, wide(local, dll.toString()),
                        MemorySegment.NULL, flags);
                if (module.equals(MemorySegment.NULL)) {
                    // only the formats that need it will fail, as with magick.exe; if
                    // it is a core library, loading the wand library below fails
                    int error = (int) lastErrorHandle.get(state, 0L);
                    logger.warn("Could not load {}, Windows error {}", dll, error);
                }
            }
        }
        return SymbolLookup.libraryLookup(wandDll, arena);
    }

    /**
     * Loads the installed MagickWand library of ImageMagick 7.1, whose name has the
     * quantum depth and the HDRI option, like libMagickWand-7.Q16HDRI.so.10 (10 is
     * the version of its interface since ImageMagick 7.1.0). The names without
     * version are links installed by development packages.
     */
    private static SymbolLookup loadSystemLibrary(Arena arena, String[] found) throws IOException {
        String[] quantums = { "Q16HDRI", "Q16", "Q8", "Q8HDRI", "Q32HDRI", "Q32" };
        List<String> names = new ArrayList<>();
        for (String suffix : new String[] { ".so.10", ".so" }) {
            for (String quantum : quantums) {
                names.add("libMagickWand-7." + quantum + suffix);
            }
        }
        for (String name : names) {
            try {
                SymbolLookup lookup = SymbolLookup.libraryLookup(name, arena);
                found[0] = name;
                return lookup;
            } catch (IllegalArgumentException e) {
                // not found
            }
        }
        throw new IOException("ImageMagick 7.1 library not found, tried " + names);
    }

    static MethodHandle function(SymbolLookup lookup, String name, FunctionDescriptor descriptor) {
        MemorySegment symbol = lookup.find(name)
                .orElseThrow(() -> new UnsatisfiedLinkError("ImageMagick function not found: " + name));
        return LINKER.downcallHandle(symbol, descriptor);
    }

    private static MemorySegment wide(Arena arena, String s) {
        return arena.allocateFrom(s, StandardCharsets.UTF_16LE);
    }

    private static String string(MemorySegment pointer) {
        if (pointer.equals(MemorySegment.NULL)) {
            return null;
        }
        return pointer.reinterpret(Long.MAX_VALUE).getString(0);
    }

    static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        if (t instanceof Error) {
            throw (Error) t;
        }
        return new IllegalStateException(t);
    }

    /** Why the library could not be loaded, or null. */
    public static String getLoadError() {
        synchronized (initLock) {
            return loadError;
        }
    }

    /**
     * Version string of the loaded library, like "ImageMagick 7.1.2-38 Q8 x64...".
     */
    public String getVersion() {
        return version;
    }

    public String getLibraryPath() {
        return libraryPath;
    }

    /**
     * Sets the most threads a conversion may use. The limit is process-wide: only
     * for a process converting one image at a time, like the helper processes, see
     * {@link ImageMagickServer}.
     */
    public synchronized void setThreadLimit(int threads) {
        threads = Math.max(1, threads);
        if (threads == threadLimit) {
            return;
        }
        try {
            if ((int) magickSetResourceLimit.invokeExact(THREAD_RESOURCE, (long) threads) == MAGICK_TRUE) {
                threadLimit = threads;
            }
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // --- Conversions in progress: deadline and cancellation --------------------

    /**
     * Starts a conversion that ImageMagick abandons when its deadline passes or
     * when the calling thread is interrupted. Must be closed by the same thread.
     */
    public Call startCall(long timeoutMillis) {
        Call call = new Call(timeoutMillis);
        calls.put(call.id, call);
        return call;
    }

    /** A conversion with a deadline, see {@link #startCall(long)}. */
    public static final class Call implements AutoCloseable {

        private final long id = callIds.incrementAndGet();
        private final long deadline;
        private final long timeoutMillis;
        private final Thread thread = Thread.currentThread();
        private volatile boolean cancelled;

        private Call(long timeoutMillis) {
            this.timeoutMillis = timeoutMillis;
            this.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        }

        long getId() {
            return id;
        }

        /** Whether ImageMagick may go on, cancelling the call if not. */
        boolean proceed() {
            if (cancelled) {
                return false;
            }
            if (System.nanoTime() - deadline > 0 || thread.isInterrupted()) {
                cancelled = true;
                return false;
            }
            return true;
        }

        /**
         * Throws TimeoutException if the call was cancelled or its deadline passed: an
         * ImageMagick result is then incomplete, even if it reported success.
         */
        public void check() throws TimeoutException {
            if (!proceed()) {
                throw new TimeoutException("ImageMagick conversion timeout (" + timeoutMillis + " ms)"
                        + (thread.isInterrupted() ? " or interrupted" : ""));
            }
        }

        @Override
        public void close() {
            calls.remove(id);
        }
    }

    /** Whether the call of this id must stop, for callbacks of other libraries. */
    static boolean shouldCancel(long id) {
        Call call = calls.get(id);
        return call != null && !call.proceed();
    }

    HeifDecoder getHeifDecoder() {
        return heifDecoder;
    }

    PartialTiffReader getPartialTiffReader() {
        return partialTiffReader;
    }

    /**
     * MagickProgressMonitor called by ImageMagick, usually once per row: returning
     * MagickFalse makes it stop. It must never throw.
     */
    private static int progress(MemorySegment text, long offset, long extent, MemorySegment clientData) {
        try {
            Call call = calls.get(clientData.address());
            return call == null || call.proceed() ? MAGICK_TRUE : 0;
        } catch (Throwable t) {
            return MAGICK_TRUE;
        }
    }

    // --- MagickWand calls --------------------------------------------------------

    public MemorySegment newWand() {
        try {
            MemorySegment wand = (MemorySegment) newMagickWand.invokeExact();
            if (wand.equals(MemorySegment.NULL)) {
                throw new OutOfMemoryError("NewMagickWand failed");
            }
            return wand;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public void destroyWand(MemorySegment wand) {
        try {
            MemorySegment ignored = (MemorySegment) destroyMagickWand.invokeExact(wand);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Makes ImageMagick report its progress to the call, which can stop it. */
    public void setProgressMonitor(MemorySegment wand, Call call) {
        try {
            MemorySegment ignored = (MemorySegment) magickSetProgressMonitor.invokeExact(wand, progressMonitor,
                    MemorySegment.ofAddress(call.id));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Density for vector formats, like "-density". */
    public void setDensity(MemorySegment wand, int density) {
        try (Arena arena = Arena.ofConfined()) {
            int ok = (int) magickSetResolution.invokeExact(wand, (double) density, (double) density);
            ok = (int) magickSetOption.invokeExact(wand, arena.allocateFrom("density"),
                    arena.allocateFrom(Integer.toString(density)));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Sets the file name used by the next blob read: "[0]" makes it read only the
     * first frame.
     */
    public void setFilename(MemorySegment wand, String filename) {
        try (Arena arena = Arena.ofConfined()) {
            int ok = (int) magickSetFilename.invokeExact(wand, arena.allocateFrom(filename));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Reads a file, the path may end with a frame selection like "[0]". */
    public boolean readImage(MemorySegment wand, String path) {
        try (Arena arena = Arena.ofConfined()) {
            return (int) magickReadImage.invokeExact(wand, arena.allocateFrom(path)) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public boolean readImageBlob(MemorySegment wand, MemorySegment blob) {
        try {
            return (int) magickReadImageBlob.invokeExact(wand, blob, blob.byteSize()) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Reads only the attributes of the images of a file, like "identify -ping". */
    public boolean pingImage(MemorySegment wand, String path) {
        try (Arena arena = Arena.ofConfined()) {
            return (int) magickPingImage.invokeExact(wand, arena.allocateFrom(path)) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Reads only the attributes of the images, like "identify -ping". */
    public boolean pingImageBlob(MemorySegment wand, MemorySegment blob) {
        try {
            return (int) magickPingImageBlob.invokeExact(wand, blob, blob.byteSize()) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public long getNumberImages(MemorySegment wand) {
        try {
            return (long) magickGetNumberImages.invokeExact(wand);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Selects the image the next calls work on. */
    public boolean setIteratorIndex(MemorySegment wand, long index) {
        try {
            return (int) magickSetIteratorIndex.invokeExact(wand, index) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public long getWidth(MemorySegment wand) {
        try {
            return (long) magickGetImageWidth.invokeExact(wand);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public long getHeight(MemorySegment wand) {
        try {
            return (long) magickGetImageHeight.invokeExact(wand);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Scales the image with pixel sampling, like "-sample". */
    public boolean sample(MemorySegment wand, long width, long height) {
        try {
            return (int) magickSampleImage.invokeExact(wand, width, height) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Resizes the image with the default filter, like "-resize". */
    public boolean resize(MemorySegment wand, long width, long height) {
        try {
            return (int) magickResizeImage.invokeExact(wand, width, height, UNDEFINED_FILTER) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Transforms the image to sRGB if its colorspace is not sRGB compatible (like
     * CMYK), as the PNG encoder does.
     */
    public boolean toSRGB(MemorySegment wand) {
        try {
            int colorspace = (int) magickGetImageColorspace.invokeExact(wand);
            if (colorspace >= 0 && colorspace < SRGB_COMPATIBLE.length && SRGB_COMPATIBLE[colorspace]) {
                return true;
            }
            return (int) magickTransformImageColorspace.invokeExact(wand, SRGB_COLORSPACE) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public boolean hasAlpha(MemorySegment wand) {
        try {
            return (int) magickGetImageAlphaChannel.invokeExact(wand) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Exports the pixels of the image as bytes, in the order of map (like "BGR" or
     * "ABGR").
     */
    public boolean exportPixels(MemorySegment wand, long width, long height, String map, MemorySegment pixels) {
        try (Arena arena = Arena.ofConfined()) {
            return (int) magickExportImagePixels.invokeExact(wand, 0L, 0L, width, height, arena.allocateFrom(map),
                    CHAR_PIXEL, pixels) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Adds an image made of pixels to the wand, like reading it.
     *
     * @param map
     *            order of the channels, like "RGB" or "RGBA"
     * @param shortPixels
     *            true if each channel takes 16 bits, else 8
     */
    public boolean constituteImage(MemorySegment wand, long width, long height, String map, boolean shortPixels,
            MemorySegment pixels) {
        try (Arena arena = Arena.ofConfined()) {
            return (int) magickConstituteImage.invokeExact(wand, width, height, arena.allocateFrom(map),
                    shortPixels ? SHORT_PIXEL : CHAR_PIXEL, pixels) == MAGICK_TRUE;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** The last error or warning of the wand, or null if none. */
    public String getException(MemorySegment wand) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment severity = arena.allocate(JAVA_INT);
            MemorySegment message = (MemorySegment) magickGetException.invokeExact(wand, severity);
            try {
                String text = string(message);
                int type = severity.get(JAVA_INT, 0);
                return type == 0 && (text == null || text.isBlank()) ? null : type + ": " + text;
            } finally {
                if (!message.equals(MemorySegment.NULL)) {
                    MemorySegment ignored = (MemorySegment) magickRelinquishMemory.invokeExact(message);
                }
            }
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }
}
