package iped.parsers.ocr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.SystemUtils;
import org.junit.BeforeClass;
import org.junit.Test;

import iped.parsers.ocr.TesseractLibrary.Engine;
import iped.parsers.ocr.TesseractLibrary.Result;
import iped.parsers.ocr.TesseractLibrary.Status;
import iped.parsers.util.TestTools;

/**
 * The Tesseract library through FFM, in this process: same text as the
 * tesseract executable of the same build, raw pixels same as a PNG of them,
 * errors and cancellation.
 */
public class TesseractLibraryTest {

    private static TesseractLibrary library;
    private static String toolDir;
    private static String dataPath;

    @BeforeClass
    public static void load() {
        File dir = null;
        if (SystemUtils.IS_OS_WINDOWS) {
            toolDir = TestTools.dir("tesseract");
            dir = new File(toolDir);
            dataPath = new File(dir, "tessdata").getAbsolutePath();
        }
        library = TesseractLibrary.get(dir);
        assumeTrue("Tesseract 5 library not available: " + TesseractLibrary.getLoadError(), library != null);
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = TesseractLibraryTest.class.getResourceAsStream("/test-files/" + name)) {
            return in.readAllBytes();
        }
    }

    private static Result recognizeEncoded(Engine engine, byte[] bytes) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment data = arena.allocate(bytes.length);
            MemorySegment.copy(bytes, 0, data, java.lang.foreign.ValueLayout.JAVA_BYTE, 0, bytes.length);
            return engine.recognizeEncoded(data, 0);
        }
    }

    private static Result recognizeImage(Engine engine, BufferedImage image) throws IOException {
        OcrImage ocrImage = OcrImage.ofImage(image);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment data = ocrImage.toNative(arena);
            if (ocrImage.getWidth() > 0) {
                return engine.recognizeRaw(data, ocrImage.getWidth(), ocrImage.getHeight(), ocrImage.getBytesPerPixel(),
                        0);
            }
            return engine.recognizeEncoded(data, 0);
        }
    }

    /**
     * Text the tesseract executable of the same folder writes for an image file.
     */
    private static String runExecutable(File image, String language) throws Exception {
        File out = File.createTempFile("tess-test", "");
        try {
            ProcessBuilder builder = new ProcessBuilder(toolDir + "tesseract", image.getAbsolutePath(),
                    out.getAbsolutePath(), "-l", language, "--psm", "1");
            builder.redirectErrorStream(true);
            Process process = builder.start();
            process.getInputStream().readAllBytes();
            assertTrue(process.waitFor(120, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            File txt = new File(out.getPath() + ".txt");
            String text = new String(Files.readAllBytes(txt.toPath()), StandardCharsets.UTF_8);
            txt.delete();
            return text;
        } finally {
            out.delete();
        }
    }

    @Test
    public void testVersion() {
        assertTrue(library.getVersion(), library.getVersion().startsWith("5."));
        assertNotNull(library.getLeptonicaVersion());
        assertTrue(library.getDescription(), library.getDescription().contains("Tesseract 5."));
        if (SystemUtils.IS_OS_WINDOWS) {
            // the shipped build reads these formats itself
            String libraries = library.getImageLibraries();
            for (String name : new String[] { "libpng", "libjpeg", "libtiff", "libgif", "libwebp", "libopenjp2" }) {
                assertTrue(libraries, libraries.contains(name));
            }
        }
    }

    @Test
    public void testSameTextAsExecutable() throws Exception {
        assumeTrue(SystemUtils.IS_OS_WINDOWS);
        byte[] png = resource("test_OCR.png");
        File file = File.createTempFile("tess-test", ".png");
        try (Engine engine = library.newEngine(dataPath, "por", 1)) {
            Files.write(file.toPath(), png);
            Result result = recognizeEncoded(engine, png);
            assertEquals(Status.OK, result.getStatus());
            assertTrue(result.getText(), result.getText().contains("Tudo certo, o que estamos fazendo"));
            assertEquals(runExecutable(file, "por"), result.getText());
        } finally {
            file.delete();
        }
    }

    @Test
    public void testRawSameAsPng() throws Exception {
        BufferedImage original = ImageIO.read(new java.io.ByteArrayInputStream(resource("test_OCR.png")));
        BufferedImage rgb = convert(original, BufferedImage.TYPE_3BYTE_BGR);
        BufferedImage intRgb = convert(original, BufferedImage.TYPE_INT_RGB);
        BufferedImage gray = convert(original, BufferedImage.TYPE_BYTE_GRAY);
        try (Engine engine = library.newEngine(dataPath, "por", 1)) {
            for (BufferedImage image : new BufferedImage[] { rgb, intRgb, gray }) {
                Result raw = recognizeImage(engine, image);
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                assertTrue(ImageIO.write(image, "png", png));
                Result encoded = recognizeEncoded(engine, png.toByteArray());
                assertEquals(Status.OK, raw.getStatus());
                assertEquals("image type " + image.getType(), encoded.getText(), raw.getText());
                assertTrue(raw.getText(), raw.getText().contains("OCRParser"));
            }
            // an image with alpha goes as a PNG, which Leptonica reads with its alpha
            BufferedImage argb = convert(original, BufferedImage.TYPE_INT_ARGB);
            assertEquals(0, OcrImage.ofImage(argb).getWidth());
            assertEquals(Status.OK, recognizeImage(engine, argb).getStatus());
        }
    }

    private static BufferedImage convert(BufferedImage image, int type) {
        BufferedImage converted = new BufferedImage(image.getWidth(), image.getHeight(), type);
        Graphics2D g = converted.createGraphics();
        g.drawImage(image, 0, 0, null);
        g.dispose();
        return converted;
    }

    /** An image with lines of text, drawn here. */
    static BufferedImage textImage(String[] lines) {
        BufferedImage image = new BufferedImage(1600, 120 + lines.length * 60, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, image.getWidth(), image.getHeight());
        g.setColor(Color.BLACK);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font(Font.SERIF, Font.PLAIN, 40));
        for (int i = 0; i < lines.length; i++) {
            g.drawString(lines[i], 60, 100 + i * 60);
        }
        g.dispose();
        return image;
    }

    @Test
    public void testEngineReuse() throws Exception {
        BufferedImage first = textImage(new String[] { "The quick brown fox jumps over the lazy dog.",
                "Pack my box with five dozen liquor jugs." });
        BufferedImage second = textImage(
                new String[] { "Sphinx of black quartz, judge my vow.", "How vexingly quick daft zebras jump!" });
        String firstFresh;
        String secondFresh;
        try (Engine engine = library.newEngine(dataPath, "eng", 1)) {
            firstFresh = recognizeImage(engine, first).getText();
        }
        try (Engine engine = library.newEngine(dataPath, "eng", 1)) {
            secondFresh = recognizeImage(engine, second).getText();
        }
        assertTrue(firstFresh, firstFresh.contains("quick brown fox"));
        try (Engine engine = library.newEngine(dataPath, "eng", 1)) {
            for (int i = 0; i < 3; i++) {
                assertEquals(firstFresh, recognizeImage(engine, first).getText());
                assertEquals(secondFresh, recognizeImage(engine, second).getText());
            }
        }
    }

    @Test
    public void testUnreadable() throws Exception {
        byte[] garbage = new byte[5000];
        new Random(1).nextBytes(garbage);
        try (Engine engine = library.newEngine(dataPath, "eng", 1)) {
            assertEquals(Status.UNREADABLE, recognizeEncoded(engine, garbage).getStatus());
            // a truncated PNG
            byte[] png = resource("test_OCR.png");
            byte[] truncated = java.util.Arrays.copyOf(png, 200);
            Status status = recognizeEncoded(engine, truncated).getStatus();
            assertTrue(status.toString(), status == Status.UNREADABLE || status == Status.OK);
            // the engine still works
            assertEquals(Status.OK, recognizeEncoded(engine, png).getStatus());
        }
    }

    @Test
    public void testImageTooLarge() throws Exception {
        // like the tesseract executable: "Image too large", an error
        BufferedImage wide = new BufferedImage(40000, 20, BufferedImage.TYPE_BYTE_GRAY);
        try (Engine engine = library.newEngine(dataPath, "eng", 1)) {
            assertEquals(Status.FAILED, recognizeImage(engine, wide).getStatus());
            BufferedImage ok = textImage(new String[] { "Still working after an error." });
            Result result = recognizeImage(engine, ok);
            assertEquals(Status.OK, result.getStatus());
            assertTrue(result.getText(), result.getText().contains("working"));
        }
    }

    @Test
    public void testBadLanguage() {
        try (Engine engine = library.newEngine(dataPath, "xyz_no_such_language", 1)) {
            fail("initialized with a language without traineddata");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("xyz_no_such_language"));
        }
    }

    @Test
    public void testInterruptCancels() throws Exception {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            lines.add("Line " + i + " of a page with many words to recognize slowly.");
        }
        BufferedImage page = textImage(lines.toArray(new String[0]));
        try (Engine engine = library.newEngine(dataPath, "eng", 1)) {
            Thread.currentThread().interrupt();
            Result result;
            try {
                result = recognizeImage(engine, page);
            } finally {
                // the interrupt is kept, as for an interrupted tesseract process
                assertTrue(Thread.interrupted());
            }
            assertEquals(Status.CANCELLED, result.getStatus());
            // and the engine still works
            assertEquals(Status.OK, recognizeImage(engine, page).getStatus());
            // a deadline in the past cancels too
            try (Arena arena = Arena.ofConfined()) {
                OcrImage image = OcrImage.ofImage(page);
                MemorySegment data = image.toNative(arena);
                assertEquals(Status.CANCELLED,
                        engine.recognizeRaw(data, image.getWidth(), image.getHeight(), image.getBytesPerPixel(), 1)
                                .getStatus());
            }
        }
    }

    @Test
    public void testFileInput() throws Exception {
        File file = File.createTempFile("tess-test", ".png");
        try (Engine engine = library.newEngine(dataPath, "por", 1); Arena arena = Arena.ofConfined()) {
            FileUtils.writeByteArrayToFile(file, resource("test_OCR.png"));
            MemorySegment data = OcrImage.ofFile(file).toNative(arena);
            Result result = engine.recognizeEncoded(data, 0);
            assertEquals(Status.OK, result.getStatus());
            assertEquals(recognizeEncoded(engine, resource("test_OCR.png")).getText(), result.getText());
            // read by Leptonica from disk, as the executable does
            Result fromDisk = engine.recognizeFile(file.getAbsolutePath(), 0);
            assertEquals(Status.OK, fromDisk.getStatus());
            assertEquals(result.getText(), fromDisk.getText());
            assertEquals(Status.UNREADABLE, engine.recognizeFile(file.getAbsolutePath() + ".missing", 0).getStatus());
        } finally {
            file.delete();
        }
    }
}
