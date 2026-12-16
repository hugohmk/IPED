package iped.parsers.ocr;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import iped.parsers.ocr.TesseractLibrary.Engine;

/**
 * Engines of the Tesseract library in this process, reused by the threads that
 * recognize images: an engine is used by one thread at a time, and kept with
 * its language data loaded for the next image.
 */
final class TesseractEngines {

    private static final Map<String, Deque<Engine>> idle = new HashMap<>();
    private static final List<Engine> all = new ArrayList<>();
    private static boolean hookAdded;
    private static final Object initLock = new Object();
    private static final boolean IS_WINDOWS = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT)
            .startsWith("windows");

    private TesseractEngines() {
    }

    private static String key(String dataPath, String language, int pageSegMode) {
        return dataPath + '\n' + language + '\n' + pageSegMode;
    }

    /**
     * An engine for these settings, idle or new: give it back with
     * {@link #release}.
     */
    static Engine acquire(TesseractLibrary library, String dataPath, String language, int pageSegMode)
            throws IOException {
        String key = key(dataPath, language, pageSegMode);
        synchronized (idle) {
            Deque<Engine> engines = idle.get(key);
            if (engines != null && !engines.isEmpty()) {
                return engines.pollLast();
            }
        }
        Engine engine;
        if (IS_WINDOWS) {
            // One at a time: Tesseract parses parts of its models (unicharset, the OSD
            // model) with a C++ stream per line, and the Visual C++ runtime takes a
            // global lock (std::_Lockit) for each stream: 48 engines initialized at
            // once spent minutes of CPU waiting for it, instead of 0.1 s each
            synchronized (initLock) {
                engine = library.newEngine(dataPath, language, pageSegMode);
                engine.warmUp();
            }
        } else {
            // other threads need not wait while the language data is loaded
            engine = library.newEngine(dataPath, language, pageSegMode);
            engine.warmUp();
        }
        synchronized (idle) {
            if (all.isEmpty() && !hookAdded) {
                // engines left at exit make Tesseract print leak warnings
                Runtime.getRuntime().addShutdownHook(new Thread(TesseractEngines::closeIdle, "TesseractEnginesEnd"));
                hookAdded = true;
            }
            all.add(engine);
        }
        return engine;
    }

    static void release(Engine engine) {
        String key = key(engine.getDataPath(), engine.getLanguage(), engine.getPageSegMode());
        synchronized (idle) {
            idle.computeIfAbsent(key, k -> new ArrayDeque<>()).addLast(engine);
        }
    }

    /** Engines created, idle or in use. */
    static int getCount() {
        synchronized (idle) {
            return all.size();
        }
    }

    /**
     * Frees the idle engines, e.g. at the end of the processing. Engines in use are
     * kept: the threads using them may still be running.
     */
    static void closeIdle() {
        List<Engine> closing = new ArrayList<>();
        synchronized (idle) {
            for (Deque<Engine> engines : idle.values()) {
                closing.addAll(engines);
                engines.clear();
            }
            all.removeAll(closing);
        }
        for (Engine engine : closing) {
            engine.close();
        }
    }
}
