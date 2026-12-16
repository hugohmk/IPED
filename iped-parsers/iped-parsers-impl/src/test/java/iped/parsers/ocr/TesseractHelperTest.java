package iped.parsers.ocr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.SystemUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import iped.parsers.ocr.TesseractLibrary.Engine;
import iped.parsers.ocr.TesseractLibrary.Result;
import iped.parsers.ocr.TesseractLibrary.Status;
import iped.parsers.util.TestTools;

/**
 * Tesseract in helper processes: same text as in this process, and a crash, a
 * hang or an interrupted caller only cost a helper.
 */
public class TesseractHelperTest {

    private static String dataPath;
    private static File windowsDir;

    @BeforeClass
    public static void setUp() throws Exception {
        if (SystemUtils.IS_OS_WINDOWS) {
            windowsDir = new File(TestTools.dir("tesseract"));
            dataPath = new File(windowsDir, "tessdata").getAbsolutePath();
        }
        assumeTrue("Tesseract 5 library not available", TesseractLibrary.get(windowsDir) != null);
        TesseractHelper.setTestCommands(true);
        TesseractHelper.configure(windowsDir, 2);
        TesseractHelper.checkAvailable();
    }

    @AfterClass
    public static void tearDown() {
        TesseractHelper.shutdown();
        TesseractHelper.setTestCommands(false);
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = TesseractHelperTest.class.getResourceAsStream("/test-files/" + name)) {
            return in.readAllBytes();
        }
    }

    private static String inProcess(OcrImage image, String language) throws IOException {
        try (Engine engine = TesseractLibrary.get(windowsDir).newEngine(dataPath, language, 1);
                Arena arena = Arena.ofConfined()) {
            MemorySegment data = image.toNative(arena);
            Result result = image.getWidth() > 0
                    ? engine.recognizeRaw(data, image.getWidth(), image.getHeight(), image.getBytesPerPixel(), 0)
                    : engine.recognizeEncoded(data, 0);
            assertEquals(Status.OK, result.getStatus());
            return result.getText();
        }
    }

    @Test
    public void testSameTextAsInProcess() throws Exception {
        byte[] png = resource("test_OCR.png");
        String expected = inProcess(OcrImage.ofBytes(png), "por");
        // bytes, stream and file inputs
        Result result = TesseractHelper.recognize(OcrImage.ofBytes(png), dataPath, "por", 1, 0, "bytes");
        assertEquals(Status.OK, result.getStatus());
        assertEquals(expected, result.getText());
        result = TesseractHelper.recognize(OcrImage.ofStream(new ByteArrayInputStream(png), -1), dataPath, "por", 1, 0,
                "stream");
        assertEquals(expected, result.getText());
        File file = File.createTempFile("tess-helper-test", ".png");
        try {
            FileUtils.writeByteArrayToFile(file, png);
            result = TesseractHelper.recognize(OcrImage.ofFile(file), dataPath, "por", 1, 0, "file");
            assertEquals(expected, result.getText());
        } finally {
            assertTrue(file.delete());
        }
        // raw pixels
        BufferedImage page = TesseractLibraryTest
                .textImage(new String[] { "Raw pixels sent through the pipe.", "Second line of text." });
        OcrImage raw = OcrImage.ofImage(page);
        assertEquals(page.getWidth(), raw.getWidth());
        result = TesseractHelper.recognize(raw, dataPath, "eng", 1, 0, "raw");
        assertEquals(inProcess(raw, "eng"), result.getText());
        assertTrue(result.getText(), result.getText().contains("pipe"));
    }

    @Test
    public void testUnreadableAndErrors() throws Exception {
        Result result = TesseractHelper.recognize(OcrImage.ofBytes(new byte[] { 1, 2, 3, 4, 5 }), dataPath, "eng", 1, 0,
                "garbage");
        assertEquals(Status.UNREADABLE, result.getStatus());
        BufferedImage wide = new BufferedImage(40000, 20, BufferedImage.TYPE_BYTE_GRAY);
        assertEquals(Status.FAILED,
                TesseractHelper.recognize(OcrImage.ofImage(wide), dataPath, "eng", 1, 0, "wide").getStatus());
        try {
            TesseractHelper.recognize(OcrImage.ofBytes(resource("test_OCR.png")), dataPath, "xyz_no_such_language", 1,
                    0, "language");
            fail("no error for a language without traineddata");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("xyz_no_such_language"));
        }
        // the helpers still work
        assertEquals(Status.OK, TesseractHelper
                .recognize(OcrImage.ofBytes(resource("test_OCR.png")), dataPath, "por", 1, 0, "after").getStatus());
    }

    @Test
    public void testCrashIsContained() throws Exception {
        long crashes = TesseractHelper.getCrashedCount();
        try {
            TesseractHelper.testCommand(TesseractServer.CMD_TEST_CRASH, 30000);
            fail("the helper did not crash");
        } catch (IOException e) {
            // HelperCrashException: the helper ended
            assertTrue(e.toString(), e instanceof TesseractHelper.HelperCrashException);
        }
        assertEquals(crashes, TesseractHelper.getCrashedCount());
        assertEquals(Status.OK, TesseractHelper
                .recognize(OcrImage.ofBytes(resource("test_OCR.png")), dataPath, "por", 1, 0, "after").getStatus());
    }

    @Test
    public void testHangIsKilled() throws Exception {
        long killed = TesseractHelper.getKilledCount();
        long start = System.nanoTime();
        try {
            TesseractHelper.testCommand(TesseractServer.CMD_TEST_HANG, 1000);
            fail("no timeout");
        } catch (TimeoutException e) {
            // killed by the watchdog
        }
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
        assertEquals(killed + 1, TesseractHelper.getKilledCount());
        assertEquals(Status.OK, TesseractHelper
                .recognize(OcrImage.ofBytes(resource("test_OCR.png")), dataPath, "por", 1, 0, "after").getStatus());
    }

    @Test
    public void testInterruptKillsHelper() throws Exception {
        Thread caller = Thread.currentThread();
        Thread interrupter = new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            caller.interrupt();
        });
        interrupter.start();
        long start = System.nanoTime();
        try {
            TesseractHelper.testCommand(TesseractServer.CMD_TEST_HANG, 60000);
            fail("no timeout");
        } catch (TimeoutException e) {
            // killed as its caller was interrupted
        } finally {
            assertTrue(Thread.interrupted());
            interrupter.join();
        }
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
    }

    @Test
    public void testCommonAncestor() {
        java.nio.file.Path root = new File(System.getProperty("java.io.tmpdir")).toPath().toAbsolutePath();
        java.nio.file.Path a = root.resolve("iped/lib/a.jar");
        java.nio.file.Path b = root.resolve("iped/lib/b.jar");
        java.nio.file.Path tools = root.resolve("iped/tools/tesseract");
        assertEquals(root.resolve("iped"), TesseractHelper.commonAncestor(java.util.List.of(a, b, tools)));
        assertEquals(root.resolve("iped/lib"), TesseractHelper.commonAncestor(java.util.List.of(a, b)));
    }

    @Test
    public void testIdleHelpersEnd() throws Exception {
        TesseractHelper.recognize(OcrImage.ofBytes(resource("test_OCR.png")), dataPath, "por", 1, 0, "idle");
        assertTrue(TesseractHelper.getRunningCount() > 0);
        TesseractHelper.setIdleTimeout(1);
        try {
            Thread.sleep(50);
            TesseractHelper.endIdleHelpers();
            assertEquals(0, TesseractHelper.getRunningCount());
        } finally {
            TesseractHelper.setIdleTimeout(60000);
        }
        // others start when needed
        assertEquals(Status.OK, TesseractHelper
                .recognize(OcrImage.ofBytes(resource("test_OCR.png")), dataPath, "por", 1, 0, "again").getStatus());
    }
}
