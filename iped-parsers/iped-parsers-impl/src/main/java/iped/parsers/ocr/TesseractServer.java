package iped.parsers.ocr;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import iped.parsers.ocr.TesseractLibrary.Engine;
import iped.parsers.ocr.TesseractLibrary.Result;
import iped.parsers.util.PDFToImage;
import iped.utils.ChildProcessArgs;
import iped.utils.ImageUtil;

/**
 * Main class of the helper processes started by {@link TesseractHelper}: they
 * recognize images with the Tesseract library for IPED, one at a time, so a
 * crash or a hang of Tesseract or Leptonica (or of an image library) ends a
 * helper, not IPED, which starts another one. A helper keeps its engines (one
 * per tessdata folder, language and page segmentation mode) for the next
 * images, with their language data loaded.
 * <p>
 * Protocol, on the standard input and output (DataInput/DataOutput):
 * <ul>
 * <li>start: MAGIC, PROTOCOL_VERSION, READY and the version line, or ERROR and
 * the reason;</li>
 * <li>CMD_OCR: request number, tessdata folder ("" for Tesseract's default),
 * language, page segmentation mode, timeout (ms, 0 for none), input; answer: OK
 * and the text, UNREADABLE if Leptonica could not read the image, FAILED if
 * Tesseract failed, TIMEOUT, or ERROR and a message;</li>
 * <li>input: INPUT_FILE and a path, INPUT_BLOB and the size (-1 if unknown) and
 * chunks of bytes of an image file, or INPUT_RAW with width, height, bytes per
 * pixel (1 gray, 3 RGB) and chunks of pixels; chunks are an int length and the
 * bytes, ending with a length of 0;</li>
 * <li>CMD_PDF_OPEN: request number, path of a PDF, library rendering it (see
 * {@link PDFToImage}), resolution (dpi); answer: OK and the number of pages, or
 * NOT_RENDERED and the reason. The PDF is the one of the next commands, until
 * CMD_PDF_CLOSE or another CMD_PDF_OPEN;</li>
 * <li>CMD_PDF_PAGE: request number, tessdata folder, language, page segmentation
 * mode, timeout as CMD_OCR, page (from 0) of the PDF open; the page is rendered,
 * the PDF loaded for it as a process converting a page did (ICEpdf renders some
 * pages otherwise after others of the same document), and recognized; answer as
 * CMD_OCR, or NOT_RENDERED and the reason;</li>
 * <li>CMD_PDF_CLOSE: answer OK.</li>
 * </ul>
 * Before each request, a line with {@link #REQUEST_MARK} and its number is
 * printed on the standard error, where Tesseract prints its messages, so IPED
 * can tell which image they are about. The helper ends when its standard input
 * ends, or when the process that started it ends, even if it is busy.
 */
public final class TesseractServer {

    static final int MAGIC = 0x54455353;
    static final int PROTOCOL_VERSION = 2;

    static final byte CMD_OCR = 1;
    static final byte CMD_EXIT = 3;
    static final byte CMD_PDF_OPEN = 4;
    static final byte CMD_PDF_PAGE = 5;
    static final byte CMD_PDF_CLOSE = 6;
    /** Test commands, only if {@link #TEST_PROP} is true. */
    static final byte CMD_TEST_CRASH = 100;
    static final byte CMD_TEST_HANG = 101;

    static final byte INPUT_FILE = 1;
    static final byte INPUT_BLOB = 2;
    static final byte INPUT_RAW = 3;

    static final byte READY = 1;
    static final byte OK = 2;
    static final byte UNREADABLE = 3;
    static final byte FAILED = 4;
    static final byte TIMEOUT = 5;
    static final byte ERROR = 6;
    static final byte NOT_RENDERED = 7;

    /** Start of the lines marking requests on the standard error. */
    static final String REQUEST_MARK = "#iped-tesseract-request ";

    /** Settings given by IPED. */
    static final String DIR_PROP = "iped.tesseract.dir";
    static final String TEST_PROP = "iped.tesseract.testCommands";

    /** Most engines kept, the least recently used one is freed first. */
    private static final int MAX_ENGINES = 4;

    private static final int MAX_TEXT = 1 << 30;

    private TesseractServer() {
    }

    public static void main(String[] args) {
        // A helper hung in a library would not see its input end
        ProcessHandle.current().parent()
                .ifPresent(parent -> parent.onExit().thenRun(() -> Runtime.getRuntime().halt(3)));
        ChildProcessArgs.decodeSystemProperties(DIR_PROP, TesseractLibrary.LIBRARY_PATH_PROP);
        // The standard output carries the protocol: what is printed goes to the
        // standard error, which IPED logs
        DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1 << 16));
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.err), true));
        DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(FileDescriptor.in), 1 << 16));
        Map<String, Engine> engines = new LinkedHashMap<>(8, 0.75f, true);
        int exitCode = 0;
        try {
            out.writeInt(MAGIC);
            out.writeInt(PROTOCOL_VERSION);
            String dir = System.getProperty(DIR_PROP, "");
            TesseractLibrary library = TesseractLibrary.get(dir.isEmpty() ? null : new File(dir));
            if (library == null) {
                out.writeByte(ERROR);
                String reason = TesseractLibrary.getLoadError();
                writeString(out, reason != null ? reason : "Tesseract library not found");
                out.flush();
                exitCode = 1;
                return;
            }
            out.writeByte(READY);
            writeString(out, library.getDescription());
            out.flush();
            serve(in, out, library, engines);

        } catch (EOFException e) {
            // IPED closed the standard input
        } catch (Throwable e) {
            e.printStackTrace();
            exitCode = 1;
        } finally {
            // frees the language data: Tesseract warns about leaks at exit otherwise
            for (Engine engine : engines.values()) {
                engine.close();
            }
            System.exit(exitCode);
        }
    }

    private static void serve(DataInputStream in, DataOutputStream out, TesseractLibrary library,
            Map<String, Engine> engines) throws IOException, InterruptedException {
        boolean tests = Boolean.getBoolean(TEST_PROP);
        // the PDF open, see CMD_PDF_OPEN
        PdfFile pdf = null;
        while (true) {
            int command = in.read();
            if (command == -1 || command == CMD_EXIT) {
                return;
            }
            if (command == CMD_OCR) {
                long request = in.readLong();
                String dataPath = readString(in);
                String language = readString(in);
                int pageSegMode = in.readInt();
                long timeout = in.readLong();
                System.err.println(REQUEST_MARK + request);
                try (Arena arena = Arena.ofConfined()) {
                    Input input = readInput(in, arena);
                    try {
                        Engine engine = getEngine(library, engines, dataPath, language, pageSegMode);
                        Result result;
                        if (input.path != null) {
                            result = engine.recognizeFile(input.path, timeout);
                        } else if (input.data == null) {
                            result = new Result(TesseractLibrary.Status.UNREADABLE, null);
                        } else if (input.width > 0) {
                            result = engine.recognizeRaw(input.data, input.width, input.height, input.bytesPerPixel,
                                    timeout);
                        } else {
                            result = engine.recognizeEncoded(input.data, timeout);
                        }
                        writeResult(out, result);
                    } catch (RuntimeException | IOException e) {
                        out.writeByte(ERROR);
                        writeString(out, e.getMessage() != null ? e.getMessage() : e.toString());
                    }
                }
            } else if (command == CMD_PDF_OPEN) {
                long request = in.readLong();
                String path = readString(in);
                String pdfLibrary = readString(in);
                int resolution = in.readInt();
                System.err.println(REQUEST_MARK + request);
                if (pdf != null) {
                    pdf = null;
                    giveHeapBack();
                }
                // ImageIO readers decode images of PDFs: in the order of IPED's process
                ImageUtil.updateImageIOPluginsPriority();
                PDFToImage opened = PDFToImage.forRendering(pdfLibrary, resolution);
                try {
                    opened.load(new File(path));
                    int numPages = opened.getNumPages();
                    pdf = new PdfFile(path, pdfLibrary, resolution);
                    out.writeByte(OK);
                    out.writeInt(numPages);
                } catch (Throwable e) {
                    // any error of the libraries (e.g. out of memory, a class missing): the
                    // PDF can't be converted, as when a process converting a page fails
                    out.writeByte(NOT_RENDERED);
                    writeString(out, describe(e));
                } finally {
                    close(opened);
                }
            } else if (command == CMD_PDF_PAGE) {
                long request = in.readLong();
                String dataPath = readString(in);
                String language = readString(in);
                int pageSegMode = in.readInt();
                long timeout = in.readLong();
                int page = in.readInt();
                System.err.println(REQUEST_MARK + request);
                recognizePdfPage(out, library, engines, pdf, page, dataPath, language, pageSegMode, timeout);
            } else if (command == CMD_PDF_CLOSE) {
                pdf = null;
                giveHeapBack();
                out.writeByte(OK);
            } else if (tests && command == CMD_TEST_CRASH) {
                // an invalid memory access, like a bug in a native library
                MemorySegment.ofAddress(8).reinterpret(8).get(JAVA_LONG, 0);
            } else if (tests && command == CMD_TEST_HANG) {
                Thread.sleep(Long.MAX_VALUE);
            } else {
                throw new IOException("Unknown command " + command);
            }
            out.flush();
        }
    }

    /** A PDF open: what CMD_PDF_PAGE renders its pages with. */
    private static final class PdfFile {
        final String path;
        final String library;
        final int resolution;

        PdfFile(String path, String library, int resolution) {
            this.path = path;
            this.library = library;
            this.resolution = resolution;
        }
    }

    /**
     * Renders a page of the PDF open and recognizes it, as IPED does with the pages
     * it renders itself (OCRParser). The PDF is loaded for the page only.
     */
    private static void recognizePdfPage(DataOutputStream out, TesseractLibrary library, Map<String, Engine> engines,
            PdfFile pdf, int page, String dataPath, String language, int pageSegMode, long timeout)
            throws IOException {
        if (pdf == null) {
            out.writeByte(ERROR);
            writeString(out, "No PDF open");
            return;
        }
        BufferedImage image;
        PDFToImage document = PDFToImage.forRendering(pdf.library, pdf.resolution);
        try {
            document.load(new File(pdf.path));
            image = document.renderPage(page);
        } catch (Throwable e) {
            // any error of the libraries: the page is not converted, as when a process
            // converting it fails
            out.writeByte(NOT_RENDERED);
            writeString(out, describe(e));
            return;
        } finally {
            close(document);
        }
        try (Arena arena = Arena.ofConfined()) {
            OcrImage ocrImage = OcrImage.ofImage(image);
            image = null;
            Engine engine = getEngine(library, engines, dataPath, language, pageSegMode);
            MemorySegment data = ocrImage.toNative(arena);
            Result result;
            if (data == null) {
                result = new Result(TesseractLibrary.Status.UNREADABLE, null);
            } else if (ocrImage.getWidth() > 0) {
                result = engine.recognizeRaw(data, ocrImage.getWidth(), ocrImage.getHeight(),
                        ocrImage.getBytesPerPixel(), timeout);
            } else {
                result = engine.recognizeEncoded(data, timeout);
            }
            writeResult(out, result);
        } catch (RuntimeException | IOException e) {
            out.writeByte(ERROR);
            writeString(out, e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    /** Heap size above which the end of a PDF gives memory back. */
    private static final long HEAP_TO_GIVE_BACK = 64L << 20;

    private static void close(PDFToImage document) {
        try {
            document.close();
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    /**
     * Gives the memory of the pages of a PDF back to the system if the heap of the
     * helper grew for them: a full collection shrinks it.
     */
    private static void giveHeapBack() {
        if (Runtime.getRuntime().totalMemory() > HEAP_TO_GIVE_BACK) {
            System.gc();
        }
    }

    private static String describe(Throwable e) {
        return e.toString();
    }

    private static void writeResult(DataOutputStream out, Result result) throws IOException {
        switch (result.getStatus()) {
            case OK:
                out.writeByte(OK);
                writeText(out, result.getText());
                break;
            case UNREADABLE:
                out.writeByte(UNREADABLE);
                break;
            case FAILED:
                out.writeByte(FAILED);
                break;
            default:
                out.writeByte(TIMEOUT);
        }
    }

    private static Engine getEngine(TesseractLibrary library, Map<String, Engine> engines, String dataPath,
            String language, int pageSegMode) throws IOException {
        String key = dataPath + '\n' + language + '\n' + pageSegMode;
        Engine engine = engines.get(key);
        if (engine == null) {
            if (engines.size() >= MAX_ENGINES) {
                Iterator<Engine> eldest = engines.values().iterator();
                eldest.next().close();
                eldest.remove();
            }
            engine = library.newEngine(dataPath.isEmpty() ? null : dataPath, language, pageSegMode);
            // as in-process engines (TesseractEngines): ready before the first image
            engine.warmUp();
            engines.put(key, engine);
        }
        return engine;
    }

    /**
     * The input of a request: the path of an image file, the bytes of one, or raw
     * pixels if width > 0.
     */
    private static final class Input {
        String path;
        MemorySegment data;
        int width;
        int height;
        int bytesPerPixel;
    }

    /**
     * Reads the input of a request into native memory. Always reads all of it, to
     * stay in step with IPED. A file that can't be read gives no data.
     */
    private static Input readInput(DataInputStream in, Arena arena) throws IOException {
        Input input = new Input();
        byte kind = in.readByte();
        if (kind == INPUT_FILE) {
            // read by Leptonica, like the tesseract executable does
            input.path = readString(in);
        } else if (kind == INPUT_BLOB) {
            long size = in.readLong();
            input.data = readChunks(in, arena, size);
        } else if (kind == INPUT_RAW) {
            input.width = in.readInt();
            input.height = in.readInt();
            input.bytesPerPixel = in.readInt();
            long size = (long) input.width * input.height * input.bytesPerPixel;
            if (input.width <= 0 || input.height <= 0 || (input.bytesPerPixel != 1 && input.bytesPerPixel != 3)) {
                throw new IOException(
                        "Invalid raw image " + input.width + "x" + input.height + "x" + input.bytesPerPixel);
            }
            input.data = readChunks(in, arena, size);
            if (input.data == null || input.data.byteSize() != size) {
                throw new IOException("Raw image of " + (input.data == null ? 0 : input.data.byteSize())
                        + " bytes instead of " + size);
            }
        } else {
            throw new IOException("Unknown input " + kind);
        }
        return input;
    }

    /**
     * Reads chunks into native memory, exactly the size given if it is known.
     *
     * @return the bytes read, null if none
     */
    private static MemorySegment readChunks(DataInputStream in, Arena arena, long size) throws IOException {
        long capacity = size >= 0 ? size : 1 << 20;
        MemorySegment buffer = capacity > 0 ? arena.allocate(capacity) : MemorySegment.NULL;
        long length = 0;
        byte[] chunk = new byte[1 << 16];
        while (true) {
            int remaining = in.readInt();
            if (remaining == 0) {
                break;
            }
            if (remaining < 0) {
                throw new IOException("Invalid chunk length " + remaining);
            }
            while (remaining > 0) {
                int read = in.read(chunk, 0, Math.min(chunk.length, remaining));
                if (read < 0) {
                    throw new EOFException();
                }
                if (length + read > capacity) {
                    if (size >= 0) {
                        throw new IOException("More than the " + size + " bytes announced");
                    }
                    long newCapacity = Math.max(capacity * 2, length + read);
                    MemorySegment bigger = arena.allocate(newCapacity);
                    if (length > 0) {
                        MemorySegment.copy(buffer, 0, bigger, 0, length);
                    }
                    buffer = bigger;
                    capacity = newCapacity;
                }
                MemorySegment.copy(chunk, 0, buffer, JAVA_BYTE, length, read);
                length += read;
                remaining -= read;
            }
        }
        if (length == 0) {
            return null;
        }
        return buffer.asSlice(0, length);
    }

    static void writeString(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static String readString(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > 1 << 20) {
            throw new IOException("Invalid string length " + length);
        }
        return new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }

    /** Writes a text, which may be large, in chunks. */
    static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        for (int offset = 0; offset < bytes.length; offset += 1 << 16) {
            out.write(bytes, offset, Math.min(1 << 16, bytes.length - offset));
        }
    }

    /**
     * Reads a text written by {@link #writeText}, with small reads from the pipe.
     */
    static String readText(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > MAX_TEXT) {
            throw new IOException("Invalid text length " + length);
        }
        byte[] bytes = new byte[length];
        for (int offset = 0; offset < length;) {
            int read = in.read(bytes, offset, Math.min(1 << 16, length - offset));
            if (read < 0) {
                throw new EOFException();
            }
            offset += read;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
