package iped.parsers.ocr;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BOOLEAN;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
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
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The Tesseract C API (libtesseract 5) and the few Leptonica functions used
 * with it, called with the Java Foreign Function and Memory API
 * (java.lang.foreign), so images are recognized without starting a tesseract
 * process for each one, and without the temporary files it reads and writes.
 * <p>
 * Only Tesseract 5 is used: on Windows the DLL build shipped in tools/tesseract
 * (tesseract5x.dll and leptonica-x.y.z.dll), on other systems the installed
 * library (libtesseract.so.5). With older versions, like the Tesseract 4 of
 * some Linux distributions, {@link #get} returns null and the callers start
 * tesseract processes as before.
 * <p>
 * The results are those of the tesseract executable of the same build: the
 * engine is initialized as it does, an image file is read by Leptonica from
 * memory as the executable reads it from disk, and the text is what it writes
 * to its text output. An {@link Engine} is not thread-safe: use one per thread
 * at a time. Engines are reused for many images, they keep the language data
 * loaded.
 * <p>
 * The library is loaded once per JVM and never unloaded.
 */
public final class TesseractLibrary {

    /**
     * System property with the path of the Tesseract library to load instead of the
     * default ones. On Windows, the Leptonica DLL must be in the same folder.
     */
    public static final String LIBRARY_PATH_PROP = "iped.tesseract.library";

    private static final boolean IS_WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT)
            .startsWith("windows");

    private static final Linker LINKER = Linker.nativeLinker();

    private static final Object initLock = new Object();
    private static TesseractLibrary instance;
    private static boolean loadTried;
    private static String loadError;

    /** Recognitions running, by the id given to the cancel callback. */
    private static final ConcurrentHashMap<Long, Call> calls = new ConcurrentHashMap<>();
    private static final AtomicLong callIds = new AtomicLong();

    // tesseract::OcrEngineMode
    private static final int OEM_DEFAULT = 3;

    // tesseract::PageSegMode
    private static final int PSM_SINGLE_BLOCK = 6;

    // Leptonica message severity: only errors, as the tesseract executable sets
    private static final int L_SEVERITY_ERROR = 5;

    private final String libraryPath;
    private final String version;
    private final String leptonicaVersion;
    private final String imageLibraries;
    private final Charset pathCharset;

    private final MemorySegment cancelFunction;

    private final MethodHandle baseApiCreate;
    private final MethodHandle baseApiDelete;
    private final MethodHandle baseApiInit4;
    private final MethodHandle baseApiSetPageSegMode;
    private final MethodHandle baseApiGetPageSegMode;
    private final MethodHandle baseApiSetVariable;
    private final MethodHandle baseApiSetImage;
    private final MethodHandle baseApiSetImage2;
    private final MethodHandle baseApiRecognize;
    private final MethodHandle baseApiGetUtf8Text;
    private final MethodHandle baseApiClear;
    private final MethodHandle baseApiEnd;
    private final MethodHandle deleteText;
    private final MethodHandle monitorCreate;
    private final MethodHandle monitorDelete;
    private final MethodHandle monitorSetCancelFunc;
    private final MethodHandle monitorSetCancelThis;
    private final MethodHandle pixReadMem;
    private final MethodHandle pixRead;
    private final MethodHandle pixDestroy;
    private final MethodHandle leptSetStderrHandler;
    private final MethodHandle baseApiClearAdaptiveClassifier;

    /**
     * Returns the library, loading it on the first call, or null if it can't be
     * used: the reason is in {@link #getLoadError()}, callers should start
     * tesseract processes instead.
     *
     * @param windowsDir
     *            on Windows, the folder of the Tesseract DLL build
     *            (tools/tesseract), null if not known (then null is returned and a
     *            later call can load it); ignored on other systems
     */
    public static TesseractLibrary get(File windowsDir) {
        synchronized (initLock) {
            String customPath = System.getProperty(LIBRARY_PATH_PROP);
            boolean custom = customPath != null && !customPath.isBlank();
            if (!loadTried && IS_WINDOWS && windowsDir == null && !custom) {
                return null;
            }
            if (!loadTried) {
                loadTried = true;
                try {
                    instance = new TesseractLibrary(windowsDir);
                } catch (Throwable e) {
                    loadError = e.toString();
                }
            }
            return instance;
        }
    }

    /** Why the library could not be loaded, or null. */
    public static String getLoadError() {
        synchronized (initLock) {
            return loadError;
        }
    }

    private TesseractLibrary(File windowsDir) throws Throwable {
        Arena arena = Arena.global();
        SymbolLookup tesseract;
        SymbolLookup leptonica;
        String customPath = System.getProperty(LIBRARY_PATH_PROP);
        if (IS_WINDOWS) {
            Path dll;
            if (customPath != null && !customPath.isBlank()) {
                dll = Path.of(customPath).toAbsolutePath();
            } else {
                if (windowsDir == null) {
                    throw new IOException("Tesseract folder not set");
                }
                dll = findWindowsDll(windowsDir.toPath().toAbsolutePath(), "tesseract5", ".dll");
            }
            Path leptonicaDll = findWindowsDll(dll.getParent(), "leptonica-", ".dll");
            WindowsLoader loader = new WindowsLoader(arena);
            // Leptonica first: the Tesseract DLL needs it
            leptonica = loader.load(leptonicaDll);
            tesseract = loader.load(dll);
            libraryPath = dll.toString();
            pathCharset = nativeCharset();
        } else {
            limitOpenMp();
            String[] names = customPath != null && !customPath.isBlank() ? new String[] { customPath }
                    : systemLibraryNames();
            SymbolLookup found = null;
            String foundName = null;
            for (String name : names) {
                try {
                    found = name.contains("/") ? SymbolLookup.libraryLookup(Path.of(name), arena)
                            : SymbolLookup.libraryLookup(name, arena);
                    foundName = name;
                    break;
                } catch (IllegalArgumentException e) {
                    // not found
                }
            }
            if (found == null) {
                throw new IOException("Tesseract 5 library not found, tried " + List.of(names));
            }
            tesseract = found;
            // the Leptonica functions are found through the dependencies of Tesseract
            leptonica = found;
            libraryPath = foundName;
            pathCharset = Charset.forName(System.getProperty("sun.jnu.encoding", "UTF-8"));
        }

        MethodHandle tessVersion = function(tesseract, "TessVersion", FunctionDescriptor.of(ADDRESS));
        version = string((MemorySegment) tessVersion.invokeExact());
        // checked before anything else: the functions and values used here are those
        // of Tesseract 5
        if (version == null || !version.startsWith("5.")) {
            throw new IOException("Tesseract 5 is needed, found " + version + " (" + libraryPath + ")");
        }

        baseApiCreate = function(tesseract, "TessBaseAPICreate", FunctionDescriptor.of(ADDRESS));
        baseApiDelete = function(tesseract, "TessBaseAPIDelete", FunctionDescriptor.ofVoid(ADDRESS));
        // BOOL is an int in the C API
        baseApiInit4 = function(tesseract, "TessBaseAPIInit4", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS,
                ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT));
        baseApiSetPageSegMode = function(tesseract, "TessBaseAPISetPageSegMode",
                FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT));
        baseApiGetPageSegMode = function(tesseract, "TessBaseAPIGetPageSegMode",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        baseApiSetVariable = function(tesseract, "TessBaseAPISetVariable",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
        baseApiSetImage = function(tesseract, "TessBaseAPISetImage",
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
        baseApiSetImage2 = function(tesseract, "TessBaseAPISetImage2", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));
        baseApiRecognize = function(tesseract, "TessBaseAPIRecognize",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        baseApiGetUtf8Text = function(tesseract, "TessBaseAPIGetUTF8Text", FunctionDescriptor.of(ADDRESS, ADDRESS));
        baseApiClear = function(tesseract, "TessBaseAPIClear", FunctionDescriptor.ofVoid(ADDRESS));
        baseApiClearAdaptiveClassifier = function(tesseract, "TessBaseAPIClearAdaptiveClassifier",
                FunctionDescriptor.ofVoid(ADDRESS));
        baseApiEnd = function(tesseract, "TessBaseAPIEnd", FunctionDescriptor.ofVoid(ADDRESS));
        deleteText = function(tesseract, "TessDeleteText", FunctionDescriptor.ofVoid(ADDRESS));
        monitorCreate = function(tesseract, "TessMonitorCreate", FunctionDescriptor.of(ADDRESS));
        monitorDelete = function(tesseract, "TessMonitorDelete", FunctionDescriptor.ofVoid(ADDRESS));
        monitorSetCancelFunc = function(tesseract, "TessMonitorSetCancelFunc",
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));
        monitorSetCancelThis = function(tesseract, "TessMonitorSetCancelThis",
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));

        pixReadMem = function(leptonica, "pixReadMem", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG));
        pixRead = function(leptonica, "pixRead", FunctionDescriptor.of(ADDRESS, ADDRESS));
        pixDestroy = function(leptonica, "pixDestroy", FunctionDescriptor.ofVoid(ADDRESS));
        leptSetStderrHandler = function(leptonica, "leptSetStderrHandler", FunctionDescriptor.ofVoid(ADDRESS));
        MethodHandle setMsgSeverity = function(leptonica, "setMsgSeverity", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
        MethodHandle getLeptonicaVersion = function(leptonica, "getLeptonicaVersion", FunctionDescriptor.of(ADDRESS));
        MethodHandle getImagelibVersions = function(leptonica, "getImagelibVersions", FunctionDescriptor.of(ADDRESS));
        MethodHandle leptFree = function(leptonica, "lept_free", FunctionDescriptor.ofVoid(ADDRESS));

        MemorySegment text = (MemorySegment) getLeptonicaVersion.invokeExact();
        leptonicaVersion = string(text);
        leptFree.invokeExact(text);
        text = (MemorySegment) getImagelibVersions.invokeExact();
        imageLibraries = string(text);
        leptFree.invokeExact(text);

        // like the tesseract executable: no debugging or informational messages from
        // Leptonica (process-wide)
        int previous = (int) setMsgSeverity.invokeExact(L_SEVERITY_ERROR);

        MethodHandle cancel = MethodHandles.lookup().findStatic(TesseractLibrary.class, "cancel",
                MethodType.methodType(boolean.class, MemorySegment.class, int.class));
        cancelFunction = LINKER.upcallStub(cancel, FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, JAVA_INT), arena);
    }

    /**
     * Libraries of the distributions are often built with OpenMP, which would use
     * several threads per recognition: IPED recognizes many images at once, the
     * tesseract processes got OMP_THREAD_LIMIT=1. Set before the library (and its
     * OpenMP runtime) is loaded, unless the user set it.
     */
    private static void limitOpenMp() {
        if (System.getenv("OMP_THREAD_LIMIT") != null) {
            return;
        }
        try (Arena local = Arena.ofConfined()) {
            MethodHandle setenv = LINKER.downcallHandle(LINKER.defaultLookup().find("setenv").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
            int ok = (int) setenv.invokeExact(local.allocateFrom("OMP_THREAD_LIMIT"), local.allocateFrom("1"), 0);
        } catch (Throwable t) {
            // not a libc with setenv: the default thread count
        }
    }

    /**
     * Names of an installed Tesseract 5: libtesseract.so.5 for the autotools builds
     * of most distributions, libtesseract.so.5.x for CMake builds (their soname has
     * the minor version), libtesseract.so from development packages (checked to be
     * Tesseract 5 after loading).
     */
    private static String[] systemLibraryNames() {
        List<String> names = new ArrayList<>();
        names.add("libtesseract.so.5");
        for (int minor = 9; minor >= 0; minor--) {
            names.add("libtesseract.so.5." + minor);
        }
        names.add("libtesseract.so");
        return names.toArray(new String[0]);
    }

    /**
     * Finds the DLL of a name prefix in a folder, e.g. tesseract55.dll or
     * leptonica-1.87.0.dll: the names have the version.
     */
    private static Path findWindowsDll(Path dir, String prefix, String suffix) throws IOException {
        List<Path> found = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, prefix + "*" + suffix)) {
                stream.forEach(found::add);
            }
        }
        if (found.isEmpty()) {
            throw new IOException("Tesseract DLL build not found: no " + prefix + "*" + suffix + " in " + dir);
        }
        // the most recent version if there are several
        found.sort(null);
        return found.get(found.size() - 1);
    }

    /**
     * Loads DLLs by their full path with LoadLibraryExW, which takes any path (the
     * JDK converts paths to the ANSI code page), each one resolving its own
     * dependencies from its folder: the Visual C++ runtime there is used, unless
     * one is loaded already (e.g. the JRE's). Symbols are found with GetProcAddress
     * in the module loaded.
     */
    private static final class WindowsLoader {

        private final Arena arena;
        private final MethodHandle loadLibraryEx;
        private final MethodHandle getProcAddress;
        private final MemoryLayout stateLayout = Linker.Option.captureStateLayout();
        private final VarHandle lastError = stateLayout
                .varHandle(MemoryLayout.PathElement.groupElement("GetLastError"));

        WindowsLoader(Arena arena) {
            this.arena = arena;
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", arena);
            loadLibraryEx = LINKER.downcallHandle(kernel32.find("LoadLibraryExW").orElseThrow(),
                    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_INT),
                    Linker.Option.captureCallState("GetLastError"));
            getProcAddress = LINKER.downcallHandle(kernel32.find("GetProcAddress").orElseThrow(),
                    FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
        }

        SymbolLookup load(Path dll) throws Throwable {
            MemorySegment module;
            int error;
            try (Arena local = Arena.ofConfined()) {
                MemorySegment state = local.allocate(stateLayout);
                // LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS
                int flags = 0x100 | 0x1000;
                module = (MemorySegment) loadLibraryEx.invokeExact(state,
                        local.allocateFrom(dll.toString(), StandardCharsets.UTF_16LE), MemorySegment.NULL, flags);
                error = (int) lastError.get(state, 0L);
            }
            if (module.equals(MemorySegment.NULL)) {
                throw new IOException("Could not load " + dll + ", Windows error " + error);
            }
            MemorySegment handle = module;
            return name -> {
                try (Arena local = Arena.ofConfined()) {
                    MemorySegment address = (MemorySegment) getProcAddress.invokeExact(handle,
                            local.allocateFrom(name));
                    return address.equals(MemorySegment.NULL) ? Optional.empty() : Optional.of(address);
                } catch (Throwable t) {
                    throw rethrow(t);
                }
            };
        }
    }

    /**
     * The charset Tesseract gets file names in on Windows: it opens them with
     * fopen, which takes the ANSI code page.
     */
    private static Charset nativeCharset() {
        String name = System.getProperty("sun.jnu.encoding");
        try {
            return name != null ? Charset.forName(name) : Charset.defaultCharset();
        } catch (RuntimeException e) {
            return Charset.defaultCharset();
        }
    }

    private static MethodHandle function(SymbolLookup lookup, String name, FunctionDescriptor descriptor) {
        MemorySegment symbol = lookup.find(name)
                .orElseThrow(() -> new UnsatisfiedLinkError("Tesseract/Leptonica function not found: " + name));
        return LINKER.downcallHandle(symbol, descriptor);
    }

    /**
     * Reads a file into native memory (not mapped: a read error of the evidence
     * must not be a memory access error in a library).
     *
     * @return the bytes, null if the file is empty or can't be read
     */
    static MemorySegment readFile(Path path, Arena arena) {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size <= 0) {
                return null;
            }
            MemorySegment data = arena.allocate(size);
            long offset = 0;
            while (offset < size) {
                int read = channel.read(data.asSlice(offset, Math.min(1 << 20, size - offset)).asByteBuffer());
                if (read < 0) {
                    break;
                }
                offset += read;
            }
            return offset > 0 ? data.asSlice(0, offset) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * A null-terminated string in any charset: allocateFrom only takes the standard
     * ones, not the ANSI code pages of Windows.
     */
    private static MemorySegment cString(Arena arena, String text, Charset charset) {
        byte[] bytes = text.getBytes(charset);
        MemorySegment segment = arena.allocate(bytes.length + 1L);
        MemorySegment.copy(bytes, 0, segment, JAVA_BYTE, 0, bytes.length);
        segment.set(JAVA_BYTE, bytes.length, (byte) 0);
        return segment;
    }

    private static String string(MemorySegment pointer) {
        if (pointer.equals(MemorySegment.NULL)) {
            return null;
        }
        return pointer.reinterpret(Long.MAX_VALUE).getString(0, StandardCharsets.UTF_8);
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

    /** Version of Tesseract, like "5.5.5". */
    public String getVersion() {
        return version;
    }

    /** Version of Leptonica, like "leptonica-1.87.0". */
    public String getLeptonicaVersion() {
        return leptonicaVersion;
    }

    /**
     * Image libraries Leptonica was built with, like "libgif 6.1.3 : libjpeg 6b
     * (libjpeg-turbo 3.2.1) : libpng 1.6.59 : ...".
     */
    public String getImageLibraries() {
        return imageLibraries;
    }

    public String getLibraryPath() {
        return libraryPath;
    }

    /** Version line like the one the tesseract executable prints. */
    public String getDescription() {
        return "Tesseract " + version + ", " + leptonicaVersion + " (" + imageLibraries + ")";
    }

    private static volatile Consumer<String> messageHandler;
    private boolean messagesRedirected;

    /**
     * For the library in a process whose standard error is not meant for it, like
     * IPED: Tesseract's messages ("Estimating resolution as...") are dropped, its
     * debug_file being the null device, and Leptonica's ones (errors reading an
     * image) are given to the handler. Both settings are process-wide.
     */
    public synchronized void redirectMessages(Consumer<String> handler) {
        messageHandler = handler;
        if (messagesRedirected) {
            return;
        }
        try (Arena local = Arena.ofConfined()) {
            // a global variable: set through any TessBaseAPI, even not initialized
            MemorySegment api = (MemorySegment) baseApiCreate.invokeExact();
            int ok = (int) baseApiSetVariable.invokeExact(api, local.allocateFrom("debug_file"),
                    local.allocateFrom("/dev/null"));
            baseApiDelete.invokeExact(api);
            MethodHandle handle = MethodHandles.lookup().findStatic(TesseractLibrary.class, "leptonicaMessage",
                    MethodType.methodType(void.class, MemorySegment.class));
            MemorySegment stub = LINKER.upcallStub(handle, FunctionDescriptor.ofVoid(ADDRESS), Arena.global());
            leptSetStderrHandler.invokeExact(stub);
            messagesRedirected = true;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Leptonica's stderr handler. It must never throw. */
    private static void leptonicaMessage(MemorySegment message) {
        try {
            Consumer<String> handler = messageHandler;
            String text = string(message);
            if (handler != null && text != null) {
                handler.accept(text.strip());
            }
        } catch (Throwable t) {
            // ignored
        }
    }

    // --- Cancellation ------------------------------------------------------------

    /**
     * A recognition that Tesseract abandons when its deadline passes or when the
     * calling thread is interrupted. Tesseract checks it between words: the page
     * layout analysis before them can't be stopped.
     */
    static final class Call implements AutoCloseable {

        private final long id = callIds.incrementAndGet();
        private final long deadline;
        private final boolean hasDeadline;
        private final Thread thread = Thread.currentThread();
        private volatile boolean cancelled;

        Call(long timeoutMillis) {
            this.hasDeadline = timeoutMillis > 0;
            this.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMillis));
            calls.put(id, this);
        }

        boolean proceed() {
            if (cancelled) {
                return false;
            }
            if ((hasDeadline && System.nanoTime() - deadline > 0) || thread.isInterrupted()) {
                cancelled = true;
                return false;
            }
            return true;
        }

        boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void close() {
            calls.remove(id);
        }
    }

    /**
     * TessCancelFunc called by Tesseract during the recognition: true makes it
     * stop. It must never throw.
     */
    private static boolean cancel(MemorySegment cancelThis, int words) {
        try {
            Call call = calls.get(cancelThis.address());
            return call != null && !call.proceed();
        } catch (Throwable t) {
            return false;
        }
    }

    // --- Engines
    // -------------------------------------------------------------------

    /** Outcome of a recognition. */
    public enum Status {
        /** Recognized: the text is in the result, maybe empty. */
        OK,
        /** Leptonica could not read the image. */
        UNREADABLE,
        /** Tesseract failed, e.g. "Image too large". */
        FAILED,
        /** Stopped: deadline passed or the thread was interrupted. */
        CANCELLED
    }

    /** Result of a recognition: the text if OK. */
    public static final class Result {

        private final Status status;
        private final String text;

        Result(Status status, String text) {
            this.status = status;
            this.text = text;
        }

        public Status getStatus() {
            return status;
        }

        /** The text if OK (as Tesseract's text output has it), else null. */
        public String getText() {
            return text;
        }

        @Override
        public String toString() {
            return status + (text != null ? " (" + text.length() + " chars)" : "");
        }
    }

    /**
     * Creates an engine, initialized like the tesseract executable does with "-l
     * language --psm pageSegMode".
     *
     * @param dataPath
     *            the tessdata folder, or null for Tesseract's default
     *            (TESSDATA_PREFIX or the compiled-in folder)
     * @throws IOException
     *             if Tesseract could not be initialized, e.g. a language without
     *             its traineddata file
     */
    public Engine newEngine(String dataPath, String language, int pageSegMode) throws IOException {
        return new Engine(dataPath, language, pageSegMode);
    }

    /**
     * A TessBaseAPI with its language data loaded, reused for many images. Not
     * thread-safe.
     */
    public final class Engine implements AutoCloseable {

        private final String dataPath;
        private final String language;
        private final int pageSegMode;
        private MemorySegment api;
        private MemorySegment monitor;

        private Engine(String dataPath, String language, int pageSegMode) throws IOException {
            this.dataPath = dataPath;
            this.language = language;
            this.pageSegMode = pageSegMode;
            try (Arena local = Arena.ofConfined()) {
                MemorySegment path = MemorySegment.NULL;
                if (dataPath != null && !dataPath.isEmpty()) {
                    path = cString(local, nativePath(dataPath), pathCharset);
                }
                api = (MemorySegment) baseApiCreate.invokeExact();
                if (api.equals(MemorySegment.NULL)) {
                    throw new OutOfMemoryError("TessBaseAPICreate failed");
                }
                int failed = (int) baseApiInit4.invokeExact(api, path, local.allocateFrom(language), OEM_DEFAULT,
                        MemorySegment.NULL, 0, MemorySegment.NULL, MemorySegment.NULL, 0L, 0);
                if (failed != 0) {
                    throw new IOException("Could not initialize tesseract with language " + language
                            + (dataPath != null ? " and tessdata " + dataPath : ""));
                }
                // like the tesseract executable: its command line mode unless a config
                // file changed the default one
                if ((int) baseApiGetPageSegMode.invokeExact(api) == PSM_SINGLE_BLOCK) {
                    baseApiSetPageSegMode.invokeExact(api, pageSegMode);
                }
                monitor = (MemorySegment) monitorCreate.invokeExact();
                monitorSetCancelFunc.invokeExact(monitor, cancelFunction);
            } catch (IOException | RuntimeException | Error e) {
                close();
                throw e;
            } catch (Throwable t) {
                close();
                throw rethrow(t);
            }
        }

        /**
         * A path Tesseract can open with fopen, which takes the ANSI code page on
         * Windows. For a path out of it: its short (8.3) form if the volume keeps them,
         * else the path relative to the working folder, if it is in it (the helper
         * processes run in the Tesseract folder): Windows resolves it from the real
         * name of the working folder.
         */
        private String nativePath(String path) {
            if (!IS_WINDOWS || pathCharset.newEncoder().canEncode(path)) {
                return path;
            }
            String shortPath = WindowsPaths.getShortPath(path);
            if (shortPath != null && pathCharset.newEncoder().canEncode(shortPath)) {
                return shortPath;
            }
            try {
                Path workingDir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
                Path target = Path.of(path).toAbsolutePath().normalize();
                if (target.startsWith(workingDir)) {
                    String relative = workingDir.relativize(target).toString();
                    if (pathCharset.newEncoder().canEncode(relative)) {
                        return relative.isEmpty() ? "." : relative;
                    }
                }
            } catch (RuntimeException e) {
                // not a usable path
            }
            return path;
        }

        public String getDataPath() {
            return dataPath;
        }

        public String getLanguage() {
            return language;
        }

        public int getPageSegMode() {
            return pageSegMode;
        }

        /**
         * Sets a Tesseract variable, like "-c name=value".
         *
         * @return false if there is no such variable
         */
        public boolean setVariable(String name, String value) {
            try (Arena local = Arena.ofConfined()) {
                return (int) baseApiSetVariable.invokeExact(api, local.allocateFrom(name),
                        local.allocateFrom(value)) != 0;
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        /**
         * Recognizes a small blank image, so what Tesseract loads at the first
         * recognition, like the OSD model for the page segmentation modes with OSD, is
         * loaded now.
         */
        public void warmUp() {
            try (Arena local = Arena.ofConfined()) {
                int size = 64;
                MemorySegment blank = local.allocate((long) size * size);
                blank.fill((byte) 0xff);
                recognizeRaw(blank, size, size, 1, 0);
            }
        }

        /**
         * Recognizes an image file read by Leptonica, like the tesseract executable
         * does with an image that is not a TIFF (only its first image is read).
         *
         * @param data
         *            the bytes of the file, in native memory
         * @param timeoutMillis
         *            time after which the recognition stops, 0 for none
         */
        public Result recognizeEncoded(MemorySegment data, long timeoutMillis) {
            if (Thread.currentThread().isInterrupted()) {
                return new Result(Status.CANCELLED, null);
            }
            MemorySegment pix;
            try {
                pix = (MemorySegment) pixReadMem.invokeExact(data, data.byteSize());
            } catch (Throwable t) {
                throw rethrow(t);
            }
            return recognizePix(pix, timeoutMillis);
        }

        /**
         * Recognizes an image file, read by Leptonica from disk as the tesseract
         * executable reads it. Leptonica reads JPEG and PNM files from memory through a
         * temporary file on Windows (no fmemopen): this does not. A path fopen can't
         * open (out of the ANSI code page, without a short name) is read here into
         * memory instead.
         */
        public Result recognizeFile(String path, long timeoutMillis) {
            if (Thread.currentThread().isInterrupted()) {
                return new Result(Status.CANCELLED, null);
            }
            String name = nativePath(path);
            if (pathCharset.newEncoder().canEncode(name)) {
                MemorySegment pix;
                try (Arena local = Arena.ofConfined()) {
                    pix = (MemorySegment) pixRead.invokeExact(cString(local, name, pathCharset));
                } catch (Throwable t) {
                    throw rethrow(t);
                }
                return recognizePix(pix, timeoutMillis);
            }
            try (Arena local = Arena.ofConfined()) {
                MemorySegment data = readFile(Path.of(path), local);
                if (data == null) {
                    return new Result(Status.UNREADABLE, null);
                }
                return recognizeEncoded(data, timeoutMillis);
            }
        }

        private Result recognizePix(MemorySegment pix, long timeoutMillis) {
            if (pix.equals(MemorySegment.NULL)) {
                return new Result(Status.UNREADABLE, null);
            }
            try {
                baseApiSetImage2.invokeExact(api, pix);
                return recognize(timeoutMillis);
            } catch (Throwable t) {
                throw rethrow(t);
            } finally {
                destroyPix(pix);
            }
        }

        /**
         * Recognizes raw pixels: rows of width * bytesPerPixel bytes, gray (1) or RGB
         * (3, in that order), top row first.
         */
        public Result recognizeRaw(MemorySegment pixels, int width, int height, int bytesPerPixel, long timeoutMillis) {
            if (width <= 0 || height <= 0 || (bytesPerPixel != 1 && bytesPerPixel != 3)
                    || pixels.byteSize() < (long) width * height * bytesPerPixel) {
                throw new IllegalArgumentException(
                        "Invalid raw image " + width + "x" + height + "x" + bytesPerPixel + ": " + pixels.byteSize());
            }
            if (Thread.currentThread().isInterrupted()) {
                return new Result(Status.CANCELLED, null);
            }
            // Tesseract refuses images over 32767 pixels ("Image too large") after
            // copying them into a Pix, which Leptonica can't create from 2^31 bytes on:
            // Tesseract would then use a null Pix
            if (width > Short.MAX_VALUE || height > Short.MAX_VALUE
                    || (long) width * height * (bytesPerPixel == 3 ? 4 : 1) >= (1L << 31)) {
                return new Result(Status.FAILED, null);
            }
            try {
                baseApiSetImage.invokeExact(api, pixels, width, height, bytesPerPixel, width * bytesPerPixel);
                return recognize(timeoutMillis);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        private Result recognize(long timeoutMillis) throws Throwable {
            try (Call call = new Call(timeoutMillis)) {
                // each image as with a new engine: legacy models adapt to what they
                // recognize (LSTM-only ones don't), and words are added to the document
                // dictionary
                baseApiClearAdaptiveClassifier.invokeExact(api);
                monitorSetCancelThis.invokeExact(monitor, MemorySegment.ofAddress(call.id));
                int status = (int) baseApiRecognize.invokeExact(api, monitor);
                if (call.isCancelled()) {
                    return new Result(Status.CANCELLED, null);
                }
                if (status < 0) {
                    return new Result(Status.FAILED, null);
                }
                MemorySegment text = (MemorySegment) baseApiGetUtf8Text.invokeExact(api);
                if (text.equals(MemorySegment.NULL)) {
                    return new Result(Status.FAILED, null);
                }
                try {
                    return new Result(Status.OK, string(text));
                } finally {
                    deleteText.invokeExact(text);
                }
            } finally {
                // frees the image and the results, keeps the language data
                baseApiClear.invokeExact(api);
            }
        }

        private void destroyPix(MemorySegment pix) {
            try (Arena local = Arena.ofConfined()) {
                MemorySegment pointer = local.allocate(ADDRESS);
                pointer.set(ADDRESS, 0, pix);
                pixDestroy.invokeExact(pointer);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        /** Frees the engine and its language data. */
        @Override
        public void close() {
            try {
                if (monitor != null && !monitor.equals(MemorySegment.NULL)) {
                    monitorDelete.invokeExact(monitor);
                }
                monitor = null;
                if (api != null && !api.equals(MemorySegment.NULL)) {
                    baseApiEnd.invokeExact(api);
                    baseApiDelete.invokeExact(api);
                }
                api = null;
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }
    }
}
