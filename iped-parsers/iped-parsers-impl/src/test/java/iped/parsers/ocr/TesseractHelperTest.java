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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.imageio.ImageIO;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.SystemUtils;
import org.apache.fontbox.util.autodetect.FontFileFinder;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import iped.parsers.ocr.TesseractHelper.PdfException;
import iped.parsers.ocr.TesseractHelper.PdfSession;
import iped.parsers.ocr.TesseractLibrary.Engine;
import iped.parsers.ocr.TesseractLibrary.Result;
import iped.parsers.ocr.TesseractLibrary.Status;
import iped.parsers.util.PDFToImage;
import iped.parsers.util.TestTools;

/**
 * Tesseract in helper processes: same text as in this process, also for pages
 * of PDFs they render, and a crash, a hang or an interrupted caller only cost a
 * helper.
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

    /** A PDF with a line of text per page. */
    private static File textPdf(String... lines) throws IOException {
        File pdf = File.createTempFile("iped-helper-test", ".pdf");
        try (PDDocument doc = new PDDocument()) {
            for (String line : lines) {
                PDPage page = new PDPage(PDRectangle.LETTER);
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD), 36);
                    cs.newLineAtOffset(40, PDRectangle.LETTER.getHeight() - 60);
                    cs.showText(line);
                    cs.endText();
                }
            }
            doc.save(pdf);
        }
        return pdf;
    }

    @Test
    public void testPdfPagesSameTextAsInProcess() throws Exception {
        File pdf = textPdf("FIRST PAGE TEXT", "SECOND PAGE TEXT");
        try {
            for (String library : new String[] { "icepdf", "pdfbox" }) {
                try (PdfSession session = TesseractHelper.openPdf(pdf, library, 150, "pdf")) {
                    assertEquals(2, session.getNumPages());
                    for (int page = 0; page < 2; page++) {
                        // the PDF loaded for the page, as the helpers and the processes
                        // converting pages do
                        PDFToImage local = PDFToImage.forRendering(library, 150);
                        String expected;
                        try {
                            local.load(pdf);
                            expected = inProcess(OcrImage.ofImage(local.renderPage(page)), "eng");
                        } finally {
                            local.close();
                        }
                        Result result = session.recognizePage(page, dataPath, "eng", 1, 0);
                        assertEquals(Status.OK, result.getStatus());
                        assertEquals(library + " page " + page, expected, result.getText());
                        assertTrue(result.getText(),
                                result.getText().contains(page == 0 ? "FIRST PAGE TEXT" : "SECOND PAGE TEXT"));
                    }
                }
            }
        } finally {
            // the helper closed it: Windows does not delete open files
            assertTrue("PDF still open", pdf.delete());
        }
    }

    @Test
    public void testPdfNotOpenedOrPageNotRendered() throws Exception {
        File notPdf = File.createTempFile("iped-helper-test", ".pdf");
        Files.write(notPdf.toPath(), "not a PDF".getBytes(StandardCharsets.US_ASCII));
        try {
            TesseractHelper.openPdf(notPdf, "icepdf", 150, "not a PDF").close();
            fail("opened");
        } catch (PdfException e) {
            // the reason given by the helper
        } finally {
            notPdf.delete();
        }
        File pdf = textPdf("ONLY PAGE TEXT");
        try (PdfSession session = TesseractHelper.openPdf(pdf, "icepdf", 150, "pdf")) {
            try {
                session.recognizePage(5, dataPath, "eng", 1, 0);
                fail("rendered");
            } catch (PdfException e) {
                // no such page
            }
            // the helper is still in step
            Result result = session.recognizePage(0, dataPath, "eng", 1, 0);
            assertEquals(Status.OK, result.getStatus());
            assertTrue(result.getText(), result.getText().contains("ONLY PAGE TEXT"));
        } finally {
            pdf.delete();
        }
    }

    @Test
    public void testPdfSessionGoesOnAfterCrash() throws Exception {
        File pdf = textPdf("FIRST PAGE TEXT", "SECOND PAGE TEXT");
        try (PdfSession session = TesseractHelper.openPdf(pdf, "icepdf", 150, "pdf")) {
            assertEquals(Status.OK, session.recognizePage(0, dataPath, "eng", 1, 0).getStatus());
            try {
                session.testCommand(TesseractServer.CMD_TEST_CRASH, 30000);
                fail("the helper did not crash");
            } catch (IOException e) {
                assertTrue(e.toString(), e instanceof TesseractHelper.HelperCrashException);
            }
            // another helper opens the PDF again for the next page
            Result result = session.recognizePage(1, dataPath, "eng", 1, 0);
            assertEquals(Status.OK, result.getStatus());
            assertTrue(result.getText(), result.getText().contains("SECOND PAGE TEXT"));
        } finally {
            pdf.delete();
        }
    }

    /**
     * A helper that reads the font cache of PDFBox while other processes write it
     * can't use fonts anymore: the next pages go to a new one.
     */
    @Test
    public void testPdfFontsNotInitializedRetriedInNewHelper() throws Exception {
        assumeTrue("no fonts installed", !new FontFileFinder().find().isEmpty());
        File pdf = textPdf("FIRST PAGE TEXT", "SECOND PAGE TEXT", "THIRD PAGE TEXT");
        File folder = Files.createTempDirectory("iped-font-cache").toFile();
        File cache = new File(folder, ".pdfbox.cache");
        // a font whose line is only partly written, zeros in the place of the rest
        Files.write(cache.toPath(), "Arial|TTF||190\0\0|805|0|0|0|020b0604020202020204|arial.ttf|0|0\n"
                .getBytes(StandardCharsets.US_ASCII));
        TesseractHelper.shutdown();
        System.setProperty("pdfbox.fontcache", folder.getAbsolutePath());
        try (PdfSession session = TesseractHelper.openPdf(pdf, "pdfbox", 150, "fonts")) {
            long started = TesseractHelper.getStartedCount();
            try {
                session.recognizePage(0, dataPath, "eng", 1, 0);
                fail("rendered");
            } catch (PdfException e) {
                assertTrue(e.getMessage(), e.getMessage().startsWith(ExceptionInInitializerError.class.getName()));
            }
            // tried again in a new helper, which could not read the cache either
            assertEquals(started + 1, TesseractHelper.getStartedCount());
            assertTrue(cache.delete());
            for (int page = 1; page < 3; page++) {
                Result result = session.recognizePage(page, dataPath, "eng", 1, 0);
                assertEquals(Status.OK, result.getStatus());
                assertTrue(result.getText(), result.getText().contains(page == 1 ? "SECOND" : "THIRD"));
            }
            assertEquals(started + 2, TesseractHelper.getStartedCount());
        } finally {
            System.clearProperty("pdfbox.fontcache");
            TesseractHelper.shutdown();
            FileUtils.deleteDirectory(folder);
            pdf.delete();
        }
    }

    @Test
    public void testPdfPageOutOfMemoryRetriedInNewHelper() throws Exception {
        // page 1: empty, 60x60 in, 81 MB at 150 dpi, more than the heap of these
        // helpers; page 2: an image (text drawn with fonts would need more heap)
        File pdf = File.createTempFile("iped-helper-test", ".pdf");
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage(new PDRectangle(4320, 4320)));
            PDPage page = new PDPage(PDRectangle.LETTER);
            doc.addPage(page);
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(resource("test_OCR.png")));
            PDImageXObject xobject = LosslessFactory.createFromImage(doc, image);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(xobject, 20, 300, image.getWidth() / 2f, image.getHeight() / 2f);
            }
            doc.save(pdf);
        }
        TesseractHelper.shutdown();
        System.setProperty(PDFToImage.EXTERNAL_CONV_PROP, "true");
        System.setProperty(PDFToImage.EXTERNAL_CONV_MAXMEM_PROP, "64M");
        try (PdfSession session = TesseractHelper.openPdf(pdf, "icepdf", 150, "big page")) {
            long started = TesseractHelper.getStartedCount();
            try {
                session.recognizePage(0, dataPath, "eng", 1, 0);
                fail("rendered");
            } catch (PdfException e) {
                assertTrue(e.getMessage(), e.getMessage().startsWith(OutOfMemoryError.class.getName()));
            }
            // tried again in a new helper, which ran out of memory too
            assertEquals(started + 1, TesseractHelper.getStartedCount());
            Result result = session.recognizePage(1, dataPath, "por", 1, 0);
            assertEquals(Status.OK, result.getStatus());
            assertTrue(result.getText(), result.getText().contains("tudo bem"));
        } finally {
            System.clearProperty(PDFToImage.EXTERNAL_CONV_PROP);
            System.clearProperty(PDFToImage.EXTERNAL_CONV_MAXMEM_PROP);
            TesseractHelper.shutdown();
            pdf.delete();
        }
    }
}
