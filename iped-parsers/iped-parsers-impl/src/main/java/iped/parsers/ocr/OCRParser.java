/*
 * Copyright 2012-2014, Luis Filipe da Cruz Nassif
 *
 * This file is part of Indexador e Processador de Evidências Digitais (IPED).
 *
 * IPED is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * IPED is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with IPED.  If not, see <http://www.gnu.org/licenses/>.
 */
package iped.parsers.ocr;

import iped.utils.CharsetUtil;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.apache.commons.io.IOUtils;
import org.apache.tika.annotation.TikaComponent;
import org.apache.tika.exception.TikaException;
import org.apache.tika.io.TemporaryResources;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.HttpHeaders;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.mime.MediaType;
import org.apache.tika.parser.AbstractParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.XHTMLContentHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConfig.SynchronousMode;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;

import iped.parsers.fork.ForkParser;
import iped.parsers.ocr.TesseractHelper.HelperUnavailableException;
import iped.parsers.ocr.TesseractHelper.PdfException;
import iped.parsers.ocr.TesseractHelper.PdfSession;
import iped.parsers.ocr.TesseractLibrary.Engine;
import iped.parsers.ocr.TesseractLibrary.Result;
import iped.parsers.standard.StandardParser;
import iped.parsers.util.CharCountContentHandler;
import iped.parsers.util.ItemInfo;
import iped.parsers.util.OCROutputFolder;
import iped.parsers.util.PDFToImage;
import iped.utils.ExternalImageConverter;
import iped.utils.IOUtil;
import iped.utils.ImageUtil;

/**
 * Parser OCR para imagens e PDFs via Tesseract. No caso de PDFs, é gerada uma
 * imagem para cada página. Outra opção seria extrair as imagens do PDF, mas
 * alguns softwares de digitalização geram várias imagens por página e algumas
 * linhas de texto são cortadas pelas bordas das imagens.
 * <p>
 * Tesseract runs as its library in helper processes by default, see
 * {@link Mode}: images and texts go through memory and pipes, without the
 * temporary files of a tesseract process per image.
 *
 * @author Nassif
 *
 */
@TikaComponent(name = "iped-tesseract-ocr-parser", spi = false)
public class OCRParser extends AbstractParser implements AutoCloseable {

    /**
     *
     */
    private static final long serialVersionUID = 1L;

    private static Logger LOGGER;

    private static final String OUTPUT_REGEX = "Tesseract Open Source OCR Engine v.* with Leptonica"; //$NON-NLS-1$

    public static final String OCR_CHAR_COUNT = "ocrCharCount"; //$NON-NLS-1$

    private static final String TOOL_NAME = "tesseract"; //$NON-NLS-1$

    private static final String CHILD_PREFIX = "-child-";
    private static final String PAGES_PREFIX = "-pages-";

    private static final String OCR_STORAGE = "ocr-results.db"; //$NON-NLS-1$

    private static final String CREATE_TABLE = "CREATE TABLE IF NOT EXISTS ocr(id TEXT PRIMARY KEY, text TEXT);"; //$NON-NLS-1$

    private static final String INSERT_DATA = "INSERT INTO ocr(id, text) VALUES(?,?) ON CONFLICT(id) DO NOTHING"; //$NON-NLS-1$

    private static final String SELECT_EXACT = "SELECT text FROM ocr WHERE id=?;"; //$NON-NLS-1$

    private static final String SELECT_ALL = "SELECT id, text FROM ocr WHERE id >= ? AND id < ?"; //$NON-NLS-1$

    private static final String TESSERACT_ERROR_MSG = "tesseract returned error code ";

    private static final String INPUT_FILE_TOKEN = "${INPUT}"; //$NON-NLS-1$

    private static final String OUTPUT_FILE_TOKEN = "${OUTPUT}"; //$NON-NLS-1$

    public static final String ENABLE_PROP = TOOL_NAME + ".enabled"; //$NON-NLS-1$
    public static final String TOOL_PATH_PROP = TOOL_NAME + ".path"; //$NON-NLS-1$
    public static final String LANGUAGE_PROP = "ocr.language"; //$NON-NLS-1$
    public static final String PAGE_SEGMODE_PROP = "ocr.pageSegMode"; //$NON-NLS-1$
    public static final String SKIP_KNOWN_FILES_PROP = "ocr.skipKnownFiles"; //$NON-NLS-1$
    public static final String MIN_SIZE_PROP = "ocr.minFileSize"; //$NON-NLS-1$
    public static final String MAX_SIZE_PROP = "ocr.maxFileSize"; //$NON-NLS-1$
    public static final String SUBSET_TO_OCR = "subsetToOcr"; //$NON-NLS-1$
    public static final String SUBSET_SEPARATOR = "_#_"; //$NON-NLS-1$
    public static final String TEXT_DIR = "text"; //$NON-NLS-1$
    public static final String PROCESS_NON_STANDARD_FORMATS_PROP = "ocr.processNonStandard"; //$NON-NLS-1$
    public static final String MAX_CONV_IMAGE_SIZE_PROP = "ocr.maxConvImageSize"; //$NON-NLS-1$
    /** How Tesseract is run, see {@link Mode}. */
    public static final String MODE_PROP = "ocr.tesseractMode";
    /** Most helper processes at once in {@link Mode#HELPERS}, 0 for the default. */
    public static final String HELPERS_PROP = "ocr.tesseractHelpers";

    /** How Tesseract is run. */
    public enum Mode {
        /**
         * The Tesseract library in helper processes, which keep the language data
         * loaded between images: a crash ends a helper, not IPED.
         */
        HELPERS,
        /**
         * The Tesseract library in this process: the fastest, but a crash of Tesseract
         * or of an image library ends IPED.
         */
        INPROCESS,
        /** A tesseract process per image, the way older versions of IPED did it. */
        PROCESSES;

        /** Parses a mode name, case ignored ("processes" = "process"). */
        public static Mode parse(String name) {
            String value = name == null ? "" : name.trim().toUpperCase(Locale.ROOT);
            if (value.equals("PROCESS")) {
                return PROCESSES;
            }
            if (value.equals("IN-PROCESS") || value.equals("IN_PROCESS")) {
                return INPROCESS;
            }
            return value.isEmpty() ? HELPERS : Mode.valueOf(value);
        }
    }

    /**
     * Largest image read into memory to be sent to Tesseract when it is not a
     * file already: larger ones go through a temporary file, as before.
     */
    private static final long MAX_IN_MEMORY = 32 << 20;

    private boolean ENABLED = Boolean.valueOf(System.getProperty(ENABLE_PROP, "false")); //$NON-NLS-1$
    private String TOOL_PATH = System.getProperty(TOOL_PATH_PROP, ""); //$NON-NLS-1$
    private String LANGUAGE = System.getProperty(LANGUAGE_PROP, "por"); //$NON-NLS-1$
    private String PAGESEGMODE = System.getProperty(PAGE_SEGMODE_PROP, "1"); //$NON-NLS-1$
    private boolean SKIP_KNOWN_FILES = Boolean.valueOf(System.getProperty(SKIP_KNOWN_FILES_PROP, "false")); //$NON-NLS-1$
    private long MIN_SIZE = Long.parseLong(System.getProperty(MIN_SIZE_PROP, "10000"));
    private long MAX_SIZE = Long.parseLong(System.getProperty(MAX_SIZE_PROP, "100000000"));
    private List<String> bookmarksToOCR = Arrays
            .asList(System.getProperty(SUBSET_TO_OCR, SUBSET_SEPARATOR).split(SUBSET_SEPARATOR)); // $NON-NLS-1$;
    private boolean PROCESS_NON_STANDARD_FORMATS = Boolean.valueOf(System.getProperty(PROCESS_NON_STANDARD_FORMATS_PROP, "true")); //$NON-NLS-1$
    private int MAX_CONV_IMAGE_SIZE = Integer.valueOf(System.getProperty(MAX_CONV_IMAGE_SIZE_PROP, "3000")); //$NON-NLS-1$
    private Mode MODE = Mode.parse(System.getProperty(MODE_PROP, "helpers"));
    private int MAX_HELPERS = Integer.parseInt(System.getProperty(HELPERS_PROP, "0").trim());

    private static AtomicBoolean checked = new AtomicBoolean();

    /**
     * The mode used, set by the first parser created with OCR enabled: the one
     * configured, or {@link Mode#PROCESSES} if the library can't be used.
     */
    private static volatile Mode effectiveMode = Mode.PROCESSES;

    private static final AtomicBoolean helpersLost = new AtomicBoolean();

    private static HashMap<File, Connection> connMap = new HashMap<>();

    private static final Set<MediaType> directSupportedTypes = getDirectSupportedTypes();
    private static final Set<MediaType> nonStandardSupportedTypes = getNonStandardSupportedTypes();
    private static final Set<MediaType> nonImageSupportedTypes = getNonImageSupportedTypes();

    private static final Map<String,Set<MediaType>> librarySupportedTypes = getLibrarySupportedTypes();

    private static final Set<MediaType> imageSupportedTypes = new HashSet<MediaType>();
    private static final Set<MediaType> allSupportedTypes = new HashSet<MediaType>();

    // Root folder to store ocr results
    private File outputBase;
    private String[] command;
    private Random random = new Random();

    static {
        imageSupportedTypes.addAll(directSupportedTypes);
        imageSupportedTypes.addAll(nonStandardSupportedTypes);

        allSupportedTypes.addAll(imageSupportedTypes);
        allSupportedTypes.addAll(nonImageSupportedTypes);
    }

    public static Set<MediaType> getImageSupportedTypes() {
        return imageSupportedTypes;
    }

    private static Set<MediaType> getDirectSupportedTypes() {
        HashSet<MediaType> types = new HashSet<MediaType>();

        types.add(MediaType.image("png")); //$NON-NLS-1$
        types.add(MediaType.image("jpeg")); //$NON-NLS-1$
        types.add(MediaType.image("tiff")); //$NON-NLS-1$
        types.add(MediaType.image("bmp")); //$NON-NLS-1$
        types.add(MediaType.image("x-portable-bitmap")); //$NON-NLS-1$
        types.add(MediaType.image("x-portable-graymap")); //$NON-NLS-1$
        types.add(MediaType.image("x-portable-pixmap")); //$NON-NLS-1$

        return types;
    }

    private static Set<MediaType> getNonImageSupportedTypes() {
        HashSet<MediaType> types = new HashSet<MediaType>();
        types.add(MediaType.application("pdf")); //$NON-NLS-1$
        return types;
    }

    private static Set<MediaType> getNonStandardSupportedTypes() {
        HashSet<MediaType> types = new HashSet<MediaType>();

        types.add(MediaType.image("gif")); //$NON-NLS-1$
        types.add(MediaType.image("jp2")); //$NON-NLS-1$
        types.add(MediaType.image("jpx")); //$NON-NLS-1$
        types.add(MediaType.image("webp")); //$NON-NLS-1$

        types.add(MediaType.image("aces")); //$NON-NLS-1$
        types.add(MediaType.image("emf")); //$NON-NLS-1$
        types.add(MediaType.image("heic")); //$NON-NLS-1$
        types.add(MediaType.image("heif")); //$NON-NLS-1$
        types.add(MediaType.image("heic-sequence")); //$NON-NLS-1$
        types.add(MediaType.image("heif-sequence")); //$NON-NLS-1$
        types.add(MediaType.image("svg+xml")); //$NON-NLS-1$
        types.add(MediaType.image("vnd.adobe.photoshop")); //$NON-NLS-1$
        types.add(MediaType.image("vnd.wap.wbmp")); //$NON-NLS-1$
        types.add(MediaType.image("vnd.zbrush.dcx")); //$NON-NLS-1$
        types.add(MediaType.image("vnd.zbrush.pcx")); //$NON-NLS-1$
        types.add(MediaType.image("wmf")); //$NON-NLS-1$
        types.add(MediaType.image("x-cmu-raster")); //$NON-NLS-1$
        types.add(MediaType.image("x-jp2-codestream")); //$NON-NLS-1$
        types.add(MediaType.image("x-rgb")); //$NON-NLS-1$
        types.add(MediaType.image("x-xbitmap")); //$NON-NLS-1$
        types.add(MediaType.image("x-jbig2"));

        return types;
    }

    private static Map<String, Set<MediaType>> getLibrarySupportedTypes() {
        Map<String, Set<MediaType>> libraryToTypes = new HashMap<String, Set<MediaType>>();

        HashSet<MediaType> types = new HashSet<MediaType>();
        types.add(MediaType.image("gif")); //$NON-NLS-1$
        libraryToTypes.put("libgif", types); //$NON-NLS-1$

        types = new HashSet<MediaType>();
        types.add(MediaType.image("jp2")); //$NON-NLS-1$
        types.add(MediaType.image("jpx")); //$NON-NLS-1$
        libraryToTypes.put("libopenjp2", types); //$NON-NLS-1$

        types = new HashSet<MediaType>();
        types.add(MediaType.image("webp")); //$NON-NLS-1$
        libraryToTypes.put("libwebp", types); //$NON-NLS-1$

        return libraryToTypes;
    }

    @Override
    public Set<MediaType> getSupportedTypes(ParseContext arg0) {
        return PROCESS_NON_STANDARD_FORMATS ? allSupportedTypes : directSupportedTypes;
    }

    public boolean isEnabled() {
        return this.ENABLED;
    }

    /** The mode used by the parsers of this process, see {@link Mode}. */
    public static Mode getEffectiveMode() {
        return effectiveMode;
    }

    /**
     * For tests: the next parser created with OCR enabled checks Tesseract again,
     * in its own mode.
     */
    static void resetForTests() {
        synchronized (checked) {
            checked.set(false);
            effectiveMode = Mode.PROCESSES;
            helpersLost.set(false);
        }
    }

    public OCRParser() {
        String tesseractPath = TOOL_NAME;
        if (!TOOL_PATH.isEmpty())
            tesseractPath = TOOL_PATH + "/" + TOOL_NAME; //$NON-NLS-1$ //$NON-NLS-2$

        String[] cmd = { tesseractPath, INPUT_FILE_TOKEN, OUTPUT_FILE_TOKEN, "-l", LANGUAGE, "--psm", PAGESEGMODE }; //$NON-NLS-1$ //$NON-NLS-2$
        this.command = cmd;

        try {
            synchronized (checked) {
                if (ENABLED && !checked.getAndSet(true)) {
                    LOGGER = LoggerFactory.getLogger(OCRParser.class);
                    List<String> info = null;
                    if (MODE != Mode.PROCESSES) {
                        info = checkLibrary();
                    }
                    if (info == null) {
                        info = checkVersionInfo(cmd[0], "-v");
                        effectiveMode = Mode.PROCESSES;
                    } else {
                        effectiveMode = getLibraryMode();
                    }
                    LOGGER.info("Detected Tesseract " + (info.isEmpty() ? "" : info.get(0))); //$NON-NLS-1$
                    if (info.size() <= 1) {
                        LOGGER.info("No Tesseract optional image libraries detected."); //$NON-NLS-1$
                    } else {
                        LOGGER.info("Tesseract optional image libraries: " + info.subList(1, info.size())); //$NON-NLS-1$
                        for (int i = 1; i < info.size(); i++) {
                            Set<MediaType> types = librarySupportedTypes.get(info.get(i));
                            directSupportedTypes.addAll(types);
                            nonStandardSupportedTypes.removeAll(types);
                        }
                    }
                    LOGGER.info("Process non-standard image formats {}.", //$NON-NLS-1$
                            PROCESS_NON_STANDARD_FORMATS ? "enabled" : "disabled");
                }
            }
        } catch (IOException | InterruptedException e) {
            throw new RuntimeException("Error running " + cmd[0], e); //$NON-NLS-1$
        }
    }

    /**
     * The mode of the library: in-process if configured, or in the external
     * parsing processes, which are isolated already (a crash ends one of them,
     * which is replaced), else helpers. Never in-process as a fallback.
     */
    private Mode getLibraryMode() {
        if (MODE == Mode.INPROCESS || Boolean.getBoolean(ForkParser.IN_FORK_SERVER_PROP)) {
            return Mode.INPROCESS;
        }
        return Mode.HELPERS;
    }

    /** Folder of the Tesseract build shipped with IPED, on Windows. */
    private File getWindowsDir() {
        return TOOL_PATH.isEmpty() ? null : new File(TOOL_PATH);
    }

    /**
     * The tessdata folder: the one of the build shipped with IPED on Windows,
     * otherwise Tesseract's default, like the tesseract command.
     */
    private String getDataPath() {
        if (TOOL_PATH.isEmpty() || !System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows")) {
            return null;
        }
        String prefix = System.getenv("TESSDATA_PREFIX");
        if (prefix != null && !prefix.isEmpty()) {
            // the executable reads it before its own folder: Tesseract's default
            return null;
        }
        return new File(TOOL_PATH, "tessdata").getAbsolutePath();
    }

    private int getPageSegMode() {
        return Integer.parseInt(PAGESEGMODE.trim());
    }

    /**
     * Checks that the Tesseract library can be used in the configured mode.
     *
     * @return the version and the optional image libraries, like
     *         {@link #checkVersionInfo}, or null if it can't be used (logged): then
     *         tesseract processes are used
     */
    private List<String> checkLibrary() {
        String description;
        Mode mode = getLibraryMode();
        try {
            int pageSegMode = getPageSegMode();
            // 0 (OSD only) and 2 (layout only) produce no text with the executable,
            // the library would recognize: they and invalid modes run the executable
            if (pageSegMode < 0 || pageSegMode > 13 || pageSegMode == 0 || pageSegMode == 2) {
                throw new IOException("page segmentation mode " + pageSegMode + " not supported by the library");
            }
            if (mode == Mode.HELPERS) {
                TesseractHelper.configure(getWindowsDir(), MAX_HELPERS);
                description = TesseractHelper.checkAvailable();
            } else {
                TesseractLibrary library = TesseractLibrary.get(getWindowsDir());
                if (library == null) {
                    String reason = TesseractLibrary.getLoadError();
                    throw new IOException(reason != null ? reason : "Tesseract library not found");
                }
                library.redirectMessages(message -> LOGGER.debug("OCR msg from Leptonica\t{}", message));
                description = library.getDescription();
            }
        } catch (Exception e) {
            LOGGER.warn("Tesseract library not used, tesseract processes will be used instead: {}", e.getMessage());
            return null;
        }
        LOGGER.info("Tesseract library used {}", mode == Mode.HELPERS
                ? "in up to " + TesseractHelper.getMaxHelpers() + " helper processes"
                : "in-process");
        // the same information as "tesseract -v": version, then image libraries
        List<String> lines = new ArrayList<>();
        String version = description.replace("Tesseract", "").trim();
        lines.add(version);
        lines.add(description);
        return extractInfo(lines);
    }

    private boolean isFromBookmarkToOCR(ItemInfo ocrContext) {

        if (bookmarksToOCR.size() == 0)
            return true;

        for (String group : bookmarksToOCR) {
            for (String bookmark : ocrContext.getBookmarks())
                if (group.equalsIgnoreCase(bookmark))
                    return true;
            for (String category : ocrContext.getCategories())
                if (group.equalsIgnoreCase(category))
                    return true;
        }

        return false;
    }

    private static synchronized Connection getConnection(File outputBase) {
        File db = new File(outputBase, OCR_STORAGE);
        Connection conn = connMap.get(db);
        if (conn != null) {
            return conn;
        }
        db.getParentFile().mkdirs();
        try {
            SQLiteConfig config = new SQLiteConfig();
            config.setSynchronous(SynchronousMode.NORMAL);
            config.setBusyTimeout(3600000);
            conn = config.createConnection("jdbc:sqlite:" + db.getAbsolutePath());
            connMap.put(db, conn);

            try (Statement stmt = conn.createStatement()) {
                stmt.executeUpdate(CREATE_TABLE);
            }

        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        return conn;
    }

    @Override
    public void close() throws SQLException {
        synchronized (this.getClass()) {
            for (Connection con : connMap.values()) {
                con.close();
            }
            connMap.clear();
        }
    }

    /**
     * The text OCRed from the pages of an item: written to the XHTML page by page,
     * trimmed, and kept as Tesseract wrote it, to be stored.
     */
    private static final class OcrText {

        private final XHTMLContentHandler xhtml;
        private final StringBuilder stored = new StringBuilder();

        OcrText(XHTMLContentHandler xhtml) {
            this.xhtml = xhtml;
        }

        void addPage(String pageText, boolean store) throws SAXException {
            xhtml.characters(pageText.trim());
            if (store) {
                // a line break before each page, as IOUtil.copyFile(page, output, true)
                // appends the text files of the pages in the processes mode; the whole
                // text is trimmed before it is stored
                stored.append('\n').append(pageText);
            }
        }
    }

    /**
     * The item being OCRed, read as needed: the library modes do not need a file,
     * except for the formats IPED reads itself before OCR (PDF, TIFF, others).
     */
    private static final class Source {

        private final TikaInputStream stream;
        private final TemporaryResources tmp;
        private final long size;
        private byte[] bytes;
        private File file;

        Source(TikaInputStream stream, TemporaryResources tmp, long size) {
            this.stream = stream;
            this.tmp = tmp;
            this.size = size;
        }

        /** The item as a file: a temporary copy if it is not a file already. */
        File getFile() throws IOException {
            if (file == null) {
                if (bytes != null) {
                    // read into memory before: a copy of the bytes
                    file = tmp.createTemporaryFile();
                    Files.write(file.toPath(), bytes);
                } else {
                    file = stream.getFile();
                }
            }
            return file;
        }

        /** The item for the Tesseract library: its file, or its bytes. */
        OcrImage getImage() throws IOException {
            if (file != null || stream.hasFile()) {
                return OcrImage.ofFile(getFile());
            }
            if (bytes == null) {
                if (size < 0 || size > MAX_IN_MEMORY) {
                    return OcrImage.ofFile(getFile());
                }
                bytes = IOUtils.toByteArray(stream);
            }
            return OcrImage.ofBytes(bytes);
        }

        /** Same as {@link ImageUtil#isCompressedBMP(File)}, without needing a file. */
        boolean isCompressedBMP() throws IOException {
            if (file != null) {
                return ImageUtil.isCompressedBMP(file);
            }
            byte[] b = new byte[34];
            int read = stream.peek(b);
            if (read >= b.length) {
                return !(b[30] == 0 && b[31] == 0 && b[32] == 0 && b[33] == 0);
            }
            return true;
        }
    }

    /**
     * Executes the configured external command and passes the given document stream
     * as a simple XHTML document to the given SAX content handler.
     */
    @Override
    public void parse(TikaInputStream stream, ContentHandler handler, Metadata metadata, ParseContext context)
            throws IOException, SAXException, TikaException {

        if (!ENABLED)
            return;

        CharCountContentHandler countHandler = new CharCountContentHandler(handler);
        XHTMLContentHandler xhtml = new XHTMLContentHandler(countHandler, metadata);
        xhtml.startDocument();

        TemporaryResources tmp = new TemporaryResources();
        File output = null, tmpOutput = null;
        String outFileName = null;
        try {
            boolean library = effectiveMode != Mode.PROCESSES;
            File input = null;
            long size;
            if (!library) {
                input = stream.getFile();
                size = stream.getLength();
            } else {
                // the length only, without making a copy of the item
                size = stream.hasLength() ? stream.getLength() : -1;
            }
            if (metadata.get(HttpHeaders.CONTENT_LENGTH) != null)
                size = Long.parseLong(metadata.get(HttpHeaders.CONTENT_LENGTH));
            if (size < 0)
                size = stream.getLength();
            Source source = new Source(stream, tmp, size);
            ItemInfo itemInfo = context.get(ItemInfo.class);
            String itemPath = itemInfo.getPath();

            // only some pages of a PDF, when its parser selected them
            OCRPages pages = context.get(OCRPages.class);

            OCROutputFolder outDir = context.get(OCROutputFolder.class);
            if (outDir != null)
                outputBase = new File(outDir.getPath(), TEXT_DIR);

            if (size >= MIN_SIZE && size <= MAX_SIZE && (bookmarksToOCR == null || isFromBookmarkToOCR(itemInfo))
                    && !(SKIP_KNOWN_FILES && itemInfo.isKnown())) {
                if (outputBase != null && itemInfo != null && itemInfo.getHash() != null) {
                    String hash = itemInfo.getHash();
                    outFileName = hash;
                    if (itemInfo.getChild() > -1) {
                        outFileName += CHILD_PREFIX + itemInfo.getChild();
                    }
                    if (pages != null) {
                        outFileName += PAGES_PREFIX + pages.getId();
                    }

                    String ocrText = getOcrTextFromDb(outFileName, outputBase);
                    if (ocrText != null) {
                        extractOutput(ocrText, xhtml); //$NON-NLS-1$
                        return;
                    }

                    String outPath = hash.charAt(0) + "/" + hash.charAt(1); //$NON-NLS-1$
                    output = new File(outputBase, outPath + "/" + outFileName + ".txt"); //$NON-NLS-1$ //$NON-NLS-2$
                }

                if (output == null || !output.exists()) {

                    String mediaType = metadata.get(StandardParser.INDEXER_CONTENT_TYPE);
                    if (library) {
                        OcrText text = new OcrText(xhtml);
                        parseWithLibrary(text, source, mediaType, itemPath, pages);
                        storeOcrTextInDb(outFileName, text.stored.toString().trim(), outputBase);
                        return;
                    }

                    // tesseract writes its text there: without item hashes (e.g. triage with
                    // OCR enabled) the db had not created the folder yet for the first images,
                    // whose text was lost
                    if (outputBase != null) {
                        outputBase.mkdirs();
                    }
                    tmpOutput = new File(outputBase, "ocr-" + random.nextLong() + ".txt"); //$NON-NLS-1$ //$NON-NLS-2$

                    if (mediaType.equals("application/pdf")) {
                        parsePDF(xhtml, tmp, input, tmpOutput, itemPath, pages);

                    } else if (nonStandardSupportedTypes.contains(MediaType.parse(mediaType))
                            || (mediaType.equals("image/bmp") && ImageUtil.isCompressedBMP(input))) {
                        parseNonStandard(xhtml, input, tmpOutput, mediaType, itemPath);

                    } else {
                        try {
                            if (mediaType.equals("image/tiff")) {
                                // tiff needs to be OCRed per page to avoid timeouts
                                parseTiff(xhtml, tmp, input, tmpOutput, itemPath);
                            } else {
                                parse(xhtml, input, tmpOutput, itemPath);
                            }

                        } catch (TikaException e) {
                            if (e.toString().contains(TESSERACT_ERROR_MSG)) {
                                // retry possible corrupted images converting them before OCR
                                parseNonStandard(xhtml, input, tmpOutput, mediaType, itemPath);
                            } else {
                                throw e;
                            }
                        }
                    }

                    byte[] bytes;
                    if (tmpOutput.exists()) {
                        bytes = Files.readAllBytes(tmpOutput.toPath());
                    } else {
                        bytes = new byte[0];
                    }

                    String ocrText = new String(bytes, "UTF-8").trim(); //$NON-NLS-1$
                    storeOcrTextInDb(outFileName, ocrText, outputBase);

                } else {
                    extractOutput(output, xhtml);
                }
            }

        } finally {
            // Call before endDocument() to avoid counting non-OCR characters
            int charCount = countHandler.getCharCount();
            xhtml.endDocument();
            metadata.set(OCRParser.OCR_CHAR_COUNT, Integer.toString(charCount));
            if (tmpOutput != null) {
                tmpOutput.delete();
            }
            tmp.dispose();
        }
    }

    private static String getOcrTextFromDb(String id, File outputBase) throws IOException {
        try (PreparedStatement ps = getConnection(outputBase).prepareStatement(SELECT_EXACT)) {
            ps.setString(1, id);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                return rs.getString(1);
            }
        } catch (SQLException e) {
            throw new IOException(e);
        }
        return null;
    }

    private static void storeOcrTextInDb(String id, String ocrText, File outputBase) throws IOException {
        try (PreparedStatement ps = getConnection(outputBase).prepareStatement(INSERT_DATA)) {
            ps.setString(1, id);
            ps.setString(2, ocrText);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException(e);
        }
    }

    public static void copyOcrResults(String hash, File inputBase, File outputBase) throws IOException {
        File sourceDb = new File(inputBase, OCRParser.TEXT_DIR + File.separator + OCRParser.OCR_STORAGE);
        File targetDb = new File(outputBase, OCRParser.TEXT_DIR + File.separator + OCRParser.OCR_STORAGE);
        if (!sourceDb.exists())
            return;
        try (PreparedStatement ps = getConnection(sourceDb.getParentFile()).prepareStatement(SELECT_ALL)) {
            ps.setString(1, hash);
            ps.setString(2, hash.substring(0, hash.length() - 1) + (char) (hash.charAt(hash.length() - 1) + 1));
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                String id = rs.getString(1);
                String ocrText = rs.getString(2);
                storeOcrTextInDb(id, ocrText, targetDb.getParentFile());
            }
        } catch (SQLException e) {
            throw new IOException(e);
        }

    }

    // --- Library modes: no tesseract process, images and texts through memory ---------

    /**
     * Same as the processes path of {@link #parse}, with the Tesseract library:
     * the images go to Tesseract through memory, the text comes back as a string.
     */
    private void parseWithLibrary(OcrText text, Source source, String mediaType, String itemPath, OCRPages pages)
            throws IOException, SAXException, TikaException {

        if (mediaType.equals("application/pdf")) {
            parsePDF(text, source.getFile(), itemPath, pages);

        } else if (nonStandardSupportedTypes.contains(MediaType.parse(mediaType))
                || (mediaType.equals("image/bmp") && source.isCompressedBMP())) {
            parseNonStandard(text, source.getFile(), mediaType, itemPath);

        } else {
            try {
                if (mediaType.equals("image/tiff")) {
                    // tiff needs to be OCRed per page to avoid timeouts
                    parseTiff(text, source.getFile(), itemPath);
                } else {
                    text.addPage(recognize(source.getImage(), itemPath), true);
                }

            } catch (TikaException e) {
                if (e.toString().contains(TESSERACT_ERROR_MSG)) {
                    // retry possible corrupted images converting them before OCR; the
                    // stored text is the retry's, as tesseract overwrote the output file
                    // with it in the processes mode (the pages already in the XHTML stay)
                    text.stored.setLength(0);
                    parseNonStandard(text, source.getFile(), mediaType, itemPath);
                } else {
                    throw e;
                }
            }
        }
    }

    private void parseTiff(OcrText text, File input, String itemPath)
            throws IOException, SAXException, TikaException {
        ImageReader reader = null;
        try (ImageInputStream iis = ImageIO.createImageInputStream(input)) {
            reader = ImageIO.getImageReaders(iis).next();
            reader.setInput(iis, false, true);
            int numPages = reader.getNumImages(true);
            // OCR tiff per page to avoid timeouts
            for (int page = 0; page < numPages; page++) {
                try {
                    BufferedImage image = readTiffPage(reader, page);
                    text.addPage(recognize(image, itemPath), outputBase != null);
                } catch (IOException e) {
                    // ignore and try next page
                }
            }

        } finally {
            if (reader != null)
                reader.dispose();
        }
    }

    private void parseNonStandard(OcrText text, File input, String mediaType, String itemPath)
            throws IOException, SAXException, TikaException {
        BufferedImage img = getNonStandardImage(input, mediaType);
        if (img != null) {
            text.addPage(recognize(img, itemPath), true);
        }
    }

    private void parsePDF(OcrText text, File input, String itemPath, OCRPages pages)
            throws IOException, SAXException, TikaException {
        PDFToImage pdfConverter = new PDFToImage();
        if (pdfConverter.isExternalConversion() && getLibraryMode() == Mode.HELPERS) {
            // out of IPED's process as well, without the workers of PDFToImage: the
            // helper that recognizes the pages renders them
            parsePDFInHelper(text, input, itemPath, pdfConverter, pages);
            return;
        }
        try {
            pdfConverter.load(input);
            for (int page = 0; page < pdfConverter.getNumPages(); page++) {
                if (pages != null && !pages.contains(page)) {
                    continue;
                }
                String pageText;
                if (pdfConverter.isExternalConversion()) {
                    // converted by another process, into a file
                    File imageFile = null;
                    try {
                        imageFile = File.createTempFile("iped-ocr", "." + PDFToImage.EXT);
                        boolean success = pdfConverter.convert(page, imageFile);
                        if (!success || !imageFile.exists())
                            continue;
                        pageText = recognizePage(OcrImage.ofFile(imageFile), itemPath, page);
                    } finally {
                        if (imageFile != null)
                            imageFile.delete();
                    }
                } else {
                    BufferedImage image = pdfConverter.render(page);
                    if (image == null)
                        continue;
                    pageText = recognizePage(OcrImage.ofImage(image), itemPath, page);
                }
                if (pageText != null) {
                    text.addPage(pageText, outputBase != null);
                }
            }
        } finally {
            pdfConverter.close();
        }
    }

    /**
     * Pages in a row a helper could not render after which the rest of a PDF is
     * skipped: e.g. a page count of millions for the pages there are. High enough
     * for pages after a damaged part of a PDF (e.g. carved) to be OCRed still.
     */
    private static final int MAX_PAGES_NOT_RENDERED_IN_A_ROW = 100;

    /** Pages of a PDF not rendered that are logged each, the others are counted. */
    private static final int MAX_PAGE_WARNINGS = 10;

    /**
     * The pages of a PDF rendered and recognized in a helper, which opens the PDF:
     * the conversion out of IPED's process of {@link PDFToImage}, without its
     * workers. As in {@link #parsePDF}, a page not rendered or not recognized is
     * logged and skipped.
     */
    private void parsePDFInHelper(OcrText text, File input, String itemPath, PDFToImage settings, OCRPages pages)
            throws IOException, SAXException, TikaException {
        PdfSession session;
        try {
            session = TesseractHelper.openPdf(input, settings.getPdfLibrary(), settings.getResolution(), itemPath);
        } catch (PdfException e) {
            // as PDFToImage.load in this process
            throw new TikaException("Error loading PDF", e);
        } catch (IOException | TimeoutException e) {
            TikaException failure = recognitionFailure(e);
            if (failure.toString().contains(TESSERACT_ERROR_MSG)) {
                // e.g. no helper: as the pages that could not be recognized
                LOGGER.warn("Skipping OCR of " + itemPath + ": " + failure.getMessage());
                return;
            }
            throw failure;
        }
        int notRendered = 0;
        try (session) {
            int numPages = session.getNumPages();
            int inARow = 0;
            for (int page = 0; page < numPages; page++) {
                if (pages != null && !pages.contains(page)) {
                    continue;
                }
                int current = page;
                String pageText;
                try {
                    pageText = recognizePage(() -> textOf(() -> session.recognizePage(current, getDataPath(),
                            LANGUAGE, getPageSegMode(), 0)), itemPath, page);
                } catch (PdfException e) {
                    notRendered++;
                    if (notRendered <= MAX_PAGE_WARNINGS) {
                        // as PDFToImage.convert
                        LOGGER.warn("{} error creating image of page {} of {}: {}", Thread.currentThread().getName(),
                                page, input.getAbsolutePath(), e.getMessage());
                    }
                    if (++inARow >= MAX_PAGES_NOT_RENDERED_IN_A_ROW && page + 1 < numPages) {
                        LOGGER.warn("Skipping the last {} pages of {}: {} pages in a row could not be rendered",
                                numPages - page - 1, itemPath, inARow);
                        break;
                    }
                    continue;
                }
                inARow = 0;
                if (pageText != null) {
                    text.addPage(pageText, outputBase != null);
                }
            }
        }
        if (notRendered > MAX_PAGE_WARNINGS) {
            LOGGER.warn("{} pages of {} could not be rendered", notRendered, itemPath);
        }
    }

    /** A recognition in a helper or in this process. */
    private interface Recognition {
        Result run() throws IOException, TimeoutException;
    }

    /** The text of a page, see {@link #recognizePage(PageText, String, int)}. */
    private interface PageText {
        String get() throws IOException, TikaException;
    }

    private String recognizePage(OcrImage image, String itemPath, int page) throws IOException, TikaException {
        return recognizePage(() -> recognize(image, itemPath), itemPath, page);
    }

    /**
     * Same as {@link #parsePage}: a Tesseract error on a page is logged and the
     * page skipped.
     *
     * @return the text, or null if the page was skipped
     */
    private String recognizePage(PageText pageText, String itemPath, int page) throws IOException, TikaException {
        try {
            return pageText.get();
        } catch (TikaException e) {
            if (e.toString().contains(TESSERACT_ERROR_MSG)) {
                LOGGER.warn("Skipping OCR of page " + (page + 1) + " of " + itemPath + ": " + e.getMessage());
                return null;
            } else {
                throw e;
            }
        }
    }

    private String recognize(BufferedImage image, String itemPath) throws IOException, TikaException {
        return recognize(OcrImage.ofImage(image), itemPath);
    }

    /**
     * Recognizes an image with the Tesseract library, in the configured mode.
     *
     * @param image
     *            the image, null if it could not be encoded (a Tesseract error, as a
     *            file tesseract can't read)
     * @return the text, as Tesseract writes it to its text output
     * @throws TikaException
     *             if Tesseract could not read or recognize the image (the message
     *             has {@link #TESSERACT_ERROR_MSG}), or if the thread was interrupted
     */
    private String recognize(OcrImage image, String itemPath) throws IOException, TikaException {
        if (image == null) {
            throw new TikaException(TESSERACT_ERROR_MSG + "(image could not be encoded)");
        }
        return textOf(() -> getLibraryMode() == Mode.HELPERS
                ? TesseractHelper.recognize(image, getDataPath(), LANGUAGE, getPageSegMode(), 0, itemPath)
                : recognizeInProcess(image));
    }

    /**
     * The text of a recognition, see {@link #recognize(OcrImage, String)}.
     *
     * @throws PdfException
     *             if a helper could not render a page of a PDF
     */
    private String textOf(Recognition recognition) throws IOException, TikaException {
        Result result;
        try {
            result = recognition.run();
        } catch (PdfException e) {
            // the caller tells about the page
            throw e;
        } catch (OcrImage.SourceException e) {
            throw (IOException) e.getCause();
        } catch (IOException | TimeoutException e) {
            throw recognitionFailure(e);
        }
        switch (result.getStatus()) {
            case OK:
                return result.getText();
            case UNREADABLE:
                throw new TikaException(TESSERACT_ERROR_MSG + "(image not read by Leptonica)");
            case FAILED:
                throw new TikaException(TESSERACT_ERROR_MSG + "(recognition failed)");
            default:
                // cancelled: the thread was interrupted
                throw new TikaException(this.getClass().getSimpleName() + " interrupted");
        }
    }

    /**
     * The exception of a recognition that could not be made, see
     * {@link #recognize(OcrImage, String)}.
     */
    private TikaException recognitionFailure(Exception e) {
        if (e instanceof HelperUnavailableException) {
            // nothing was read from the image: the next images go to tesseract
            // processes if helpers are not available anymore
            if (!TesseractHelper.isAvailable() && helpersLost.compareAndSet(false, true)) {
                LOGGER.error("Tesseract helpers not available anymore, tesseract processes used instead");
                effectiveMode = Mode.PROCESSES;
            }
            return new TikaException(TESSERACT_ERROR_MSG + "(no Tesseract helper: " + e.getMessage() + ")", e);
        }
        // a helper killed (TimeoutException), as the thread was interrupted (e.g.
        // parsing timeout) or after the last resort limit, or an error answer, e.g. a
        // language without traineddata: tesseract exits with an error
        if (Thread.currentThread().isInterrupted()) {
            return new TikaException(this.getClass().getSimpleName() + " interrupted", e);
        }
        return new TikaException(TESSERACT_ERROR_MSG + "(" + e.getMessage() + ")", e);
    }

    private Result recognizeInProcess(OcrImage image) throws IOException {
        TesseractLibrary library = TesseractLibrary.get(getWindowsDir());
        if (library == null) {
            throw new IOException("Tesseract library not loaded: " + TesseractLibrary.getLoadError());
        }
        Engine engine = TesseractEngines.acquire(library, getDataPath(), LANGUAGE, getPageSegMode());
        try (Arena arena = Arena.ofConfined()) {
            if (image.getFile() != null) {
                return engine.recognizeFile(image.getFile().getAbsolutePath(), 0);
            }
            MemorySegment data = image.toNative(arena);
            if (data == null) {
                return new Result(TesseractLibrary.Status.UNREADABLE, null);
            }
            if (image.getWidth() > 0) {
                return engine.recognizeRaw(data, image.getWidth(), image.getHeight(), image.getBytesPerPixel(), 0);
            }
            return engine.recognizeEncoded(data, 0);
        } finally {
            TesseractEngines.release(engine);
        }
    }

    // --- Images IPED reads itself before OCR, for both paths --------------------------

    private BufferedImage readTiffPage(ImageReader reader, int page) throws IOException {
        ImageReadParam params = reader.getDefaultReadParam();
        int w0 = reader.getWidth(page);
        int h0 = reader.getHeight(page);

        int sampling = ImageUtil.getSamplingFactor(w0, h0, MAX_CONV_IMAGE_SIZE * 2);
        int w1 = (int) Math.ceil((float) w0 / sampling);
        int h1 = (int) Math.ceil((float) h0 / sampling);

        BufferedImage image = reader.getImageTypes(page).next().createBufferedImage(w1, h1);
        params.setDestination(image);
        params.setSourceSubsampling(sampling, sampling, 0, 0);
        try {
            reader.read(page, params);
        } catch (IOException e) {
        }

        if (image.getWidth() > MAX_CONV_IMAGE_SIZE || image.getHeight() > MAX_CONV_IMAGE_SIZE)
            image = ImageUtil.resizeImage(image, MAX_CONV_IMAGE_SIZE, MAX_CONV_IMAGE_SIZE, BufferedImage.TYPE_3BYTE_BGR);
        return image;
    }

    private BufferedImage getNonStandardImage(File input, String mediaType) throws IOException {
        BufferedImage img = ImageUtil.getSubSampledImage(input, MAX_CONV_IMAGE_SIZE * 2, mediaType);
        if (img == null) {
            try (ExternalImageConverter converter = new ExternalImageConverter()) {
                img = converter.getImage(input, MAX_CONV_IMAGE_SIZE, true, input.length());
            }
        }
        if (img != null) {
            if (img.getWidth() > MAX_CONV_IMAGE_SIZE || img.getHeight() > MAX_CONV_IMAGE_SIZE)
                img = ImageUtil.resizeImage(img, MAX_CONV_IMAGE_SIZE, MAX_CONV_IMAGE_SIZE, BufferedImage.TYPE_3BYTE_BGR);
        }
        return img;
    }

    // --- Processes mode: a tesseract process per image ---------------------------------

    private void parseTiff(XHTMLContentHandler xhtml, TemporaryResources tmp, File input, File output, String itemPath)
            throws IOException, SAXException, TikaException {

        ImageReader reader = null;
        try (ImageInputStream iis = ImageIO.createImageInputStream(input)) {
            reader = ImageIO.getImageReaders(iis).next();
            reader.setInput(iis, false, true);
            int numPages = reader.getNumImages(true);
            // OCR tiff per page to avoid timeouts
            for (int page = 0; page < numPages; page++) {
                File imageFile = null;
                try {
                    BufferedImage image = readTiffPage(reader, page);
                    imageFile = File.createTempFile("iped-ocr", "." + PDFToImage.EXT); //$NON-NLS-1$ //$NON-NLS-2$
                    ImageIO.write(image, PDFToImage.EXT, imageFile);
                    File imageText = new File(imageFile.getAbsolutePath() + ".txt"); //$NON-NLS-1$
                    parse(xhtml, imageFile, imageText, itemPath);
                    if (imageText.exists()) {
                        if (outputBase != null)
                            IOUtil.copyFile(imageText, output, true);
                        imageText.delete();
                    }
                } catch (IOException e) {
                    // ignore and try next page
                } finally {
                    if (imageFile != null)
                        imageFile.delete();
                }
            }

        } finally {
            if (reader != null)
                reader.dispose();
        }
    }

    private void parseNonStandard(XHTMLContentHandler xhtml, File input, File output, String mediaType, String itemPath)
            throws IOException, SAXException, TikaException {
        File imageFile = null;
        try {
            BufferedImage img = getNonStandardImage(input, mediaType);
            if (img != null) {
                imageFile = File.createTempFile("iped-ocr", "." + PDFToImage.EXT); //$NON-NLS-1$ //$NON-NLS-2$
                ImageIO.write(img, PDFToImage.EXT, imageFile);

                if (imageFile.exists())
                    parse(xhtml, imageFile, output, itemPath);
            }
        } finally {
            if (imageFile != null)
                imageFile.delete();
        }
    }

    private void parsePDF(XHTMLContentHandler xhtml, TemporaryResources tmp, File input, File output, String itemPath,
            OCRPages pages) throws IOException, SAXException, TikaException {

        PDFToImage pdfConverter = new PDFToImage();
        try {
            pdfConverter.load(input);
            for (int page = 0; page < pdfConverter.getNumPages(); page++) {
                if (pages != null && !pages.contains(page)) {
                    continue;
                }
                File imageFile = null;
                try {
                    imageFile = File.createTempFile("iped-ocr", "." + PDFToImage.EXT);
                    boolean success = pdfConverter.convert(page, imageFile);
                    if (!success || !imageFile.exists())
                        continue;
                    File imageText = new File(imageFile.getAbsolutePath() + ".txt"); //$NON-NLS-1$
                    parsePage(xhtml, imageFile, imageText, itemPath, page);
                    if (imageText.exists()) {
                        if (outputBase != null)
                            IOUtil.copyFile(imageText, output, true);
                        imageText.delete();
                    }
                } finally {
                    if (imageFile != null)
                        imageFile.delete();
                }
            }
        } finally {
            pdfConverter.close();
        }
    }

    /**
     * OCR one rendered PDF page. A tesseract error on a single page (e.g. "Image
     * too large" for pages rendered above 32767px) is logged and skipped, so the
     * other pages are still OCRed. Other exceptions, like interruption, are
     * propagated.
     */
    private void parsePage(XHTMLContentHandler xhtml, File input, File output, String itemPath, int page)
            throws IOException, SAXException, TikaException {
        try {
            parse(xhtml, input, output, itemPath);
        } catch (TikaException e) {
            if (e.toString().contains(TESSERACT_ERROR_MSG)) {
                LOGGER.warn("Skipping OCR of page " + (page + 1) + " of " + itemPath + ": " + e.getMessage()); //$NON-NLS-1$ //$NON-NLS-2$
            } else {
                throw e;
            }
        }
    }

    private void parse(XHTMLContentHandler xhtml, File input, File output, String itemPath)
            throws IOException, SAXException, TikaException {

        // Build our command
        String[] cmd = new String[command.length];
        System.arraycopy(command, 0, cmd, 0, command.length);
        for (int i = 0; i < cmd.length; i++) {
            if (cmd[i].indexOf(INPUT_FILE_TOKEN) != -1) {
                cmd[i] = cmd[i].replace(INPUT_FILE_TOKEN, input.getPath());
            }
            if (cmd[i].indexOf(OUTPUT_FILE_TOKEN) != -1) {
                String outputPrefix = output.getPath().substring(0, output.getPath().length() - 4);
                cmd[i] = cmd[i].replace(OUTPUT_FILE_TOKEN, outputPrefix);
            }
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        Map<String, String> env = pb.environment();
        // try to disable OpenMP
        env.put("OMP_THREAD_LIMIT", "1"); //$NON-NLS-1$ //$NON-NLS-2$

        Process process = pb.start();

        process.getOutputStream().close();

        InputStream out = process.getInputStream();
        InputStream err = process.getErrorStream();

        logStream("OCR MSG", out, itemPath); //$NON-NLS-1$
        logStream("OCR ERROR", err, itemPath); //$NON-NLS-1$

        try {
            int status = process.waitFor();
            if (status != 0) {
                throw new TikaException(TESSERACT_ERROR_MSG + status);
            }
        } catch (InterruptedException e) {
            // System.out.println(new Date() + "\t[AVISO]\t" +
            // "Interrompendo OCRParsing of " + input.getPath());
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new TikaException(this.getClass().getSimpleName() + " interrupted", e); //$NON-NLS-1$

        }
        if (output.exists())
            extractOutput(output, xhtml);

    }

    private void extractOutput(File output, XHTMLContentHandler xhtml) throws SAXException, IOException {
        byte[] bytes = Files.readAllBytes(output.toPath());
        String ocrText = new String(bytes, "UTF-8").trim(); //$NON-NLS-1$
        extractOutput(ocrText, xhtml);
    }

    private void extractOutput(String ocrText, XHTMLContentHandler xhtml) throws SAXException, IOException {
        xhtml.characters(ocrText);
    }

    /**
     *
     * @param process
     *            process
     * @param stream
     *            input stream
     */
    private void logStream(final String logType, final InputStream stream, String itemPath) {
        new Thread() {
            @Override
            public void run() {
                Reader reader = new InputStreamReader(stream, CharsetUtil.NATIVE);
                StringBuilder out = new StringBuilder();
                char[] buffer = new char[1024];
                try {
                    for (int n = reader.read(buffer); n != -1; n = reader.read(buffer))
                        out.append(buffer, 0, n);
                } catch (IOException e) {
                    e.printStackTrace();
                } finally {
                    IOUtil.closeQuietly(stream);
                }

                String msg = out.toString().replaceAll(OUTPUT_REGEX, "").replaceAll("\r?\n", " ").trim();
                if (!msg.isEmpty())
                    LOGGER.debug("OCR msg from " + itemPath + "\t" + msg);

                return;
            }
        }.start();
    }

    public static List<String> checkVersionInfo(String... checkCmd) throws IOException, InterruptedException {
        Process process = Runtime.getRuntime().exec(checkCmd);
        int result = process.waitFor();

        if (result != 0) {
            throw new IOException("Returned error code " + result); //$NON-NLS-1$
        }
        return extractVersion(process.getInputStream());
    }

    private static List<String> extractVersion(InputStream is) throws IOException {
        return extractInfo(IOUtils.readLines(is));
    }

    /**
     * The version (first line, "tesseract 5.5.5") and the optional image libraries
     * found in the other lines.
     */
    private static List<String> extractInfo(List<String> lines) {
        String version = lines.get(0).replace("tesseract", "").trim(); //$NON-NLS-1$ //$NON-NLS-2$
        if (version.startsWith("v")) {
            version = version.substring(1);
        }
        List<String> info = new ArrayList<String>();
        info.add(version);
        for (String libName : librarySupportedTypes.keySet()) {
            for (String l : lines) {
                if (l.contains(libName)) {
                    info.add(libName);
                    break;
                }
            }
        }
        return info;
    }

}
