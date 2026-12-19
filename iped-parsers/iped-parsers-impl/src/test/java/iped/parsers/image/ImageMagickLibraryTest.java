package iped.parsers.image;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.awt.Dimension;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import org.apache.commons.lang3.SystemUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import iped.parsers.util.TestTools;
import iped.utils.ExternalImageConverter;

/**
 * Converts images with the ImageMagick library, in helper processes and in this
 * process, and compares them with the magick processes it replaces. On Windows
 * it uses the build unpacked in target/tools, elsewhere the installed
 * ImageMagick, skipped if it is not 7.1 or later.
 */
public class ImageMagickLibraryTest {

    private static final String[] FILES = { "test_OCR.psd", "test_OCR.svg", "test_lenaJp2.jp2", "test_horseGif.gif",
            "test_lenaTiff.tiff", "test_lenaBmp.bmp", "test_lenaPng.png", "test_lenaJpeg.jpg", "test_OCR.tiff",
            // read from memory by libheif in the library modes, by ImageMagick's coder in
            // the processes; 97x95 10 bit with alpha and 12 bit images use 16 bit pixels
            "test_lenaHeic.heic", "test_lenaAvif.avif", "test_lenaHeic10Alpha.heic", "test_lenaAvif12.avif" };

    private static final String[] PROPS = { ExternalImageConverter.enabledProp,
            ExternalImageConverter.winToolPathPrefixProp, ExternalImageConverter.modeProp,
            ExternalImageConverter.minTimeoutProp, ExternalImageConverter.timeoutPerMBProp };

    private static final Map<String, String> savedProps = new HashMap<>();

    private static ExternalImageConverter inProcess;
    private static ExternalImageConverter helpers;
    private static ExternalImageConverter process;
    private static ExternalImageConverter noTime;
    private static ExternalImageConverter noTimeHelpers;

    @BeforeClass
    public static void setUp() {
        for (String prop : PROPS) {
            savedProps.put(prop, System.getProperty(prop));
        }
        System.setProperty(ExternalImageConverter.enabledProp, "true");
        if (SystemUtils.IS_OS_WINDOWS) {
            TestTools.dir("imagemagick");
            System.setProperty(ExternalImageConverter.winToolPathPrefixProp, TestTools.ROOT);
        }
        System.setProperty(ExternalImageConverter.modeProp, ExternalImageConverter.MODE_IN_PROCESS);
        inProcess = new ExternalImageConverter();
        System.setProperty(ExternalImageConverter.minTimeoutProp, "0");
        System.setProperty(ExternalImageConverter.timeoutPerMBProp, "0");
        noTime = new ExternalImageConverter();
        System.setProperty(ExternalImageConverter.modeProp, ExternalImageConverter.MODE_HELPERS);
        noTimeHelpers = new ExternalImageConverter();
        System.setProperty(ExternalImageConverter.minTimeoutProp, "20");
        System.setProperty(ExternalImageConverter.timeoutPerMBProp, "2");
        helpers = new ExternalImageConverter();
        System.setProperty(ExternalImageConverter.modeProp, ExternalImageConverter.MODE_PROCESSES);
        process = new ExternalImageConverter();
    }

    @AfterClass
    public static void tearDown() throws IOException {
        for (ExternalImageConverter converter : new ExternalImageConverter[] { inProcess, helpers, process, noTime,
                noTimeHelpers }) {
            if (converter != null) {
                converter.close();
            }
        }
        savedProps.forEach((prop, value) -> {
            if (value == null) {
                System.clearProperty(prop);
            } else {
                System.setProperty(prop, value);
            }
        });
    }

    private static byte[] read(String name) throws IOException {
        try (InputStream in = ImageMagickLibraryTest.class.getResourceAsStream("/test-files/" + name)) {
            return in.readAllBytes();
        }
    }

    private static boolean isLinearGray(BufferedImage image) {
        return image.getColorModel().getColorSpace().getType() == ColorSpace.TYPE_GRAY;
    }

    /**
     * ARGB of a pixel, without the linear to sRGB conversion getRGB() does for gray
     * images.
     */
    private static int argb(BufferedImage image, int x, int y) {
        if (isLinearGray(image)) {
            int bits = image.getColorModel().getComponentSize(0);
            int gray = image.getRaster().getSample(x, y, 0) >> (bits - 8);
            int alpha = image.getRaster().getNumBands() > 1 ? image.getRaster().getSample(x, y, 1) >> (bits - 8) : 255;
            return alpha << 24 | gray << 16 | gray << 8 | gray;
        }
        return image.getRGB(x, y);
    }

    /** Largest difference of a channel between two images of the same size. */
    private static int maxDifference(BufferedImage a, BufferedImage b) {
        int max = 0;
        for (int y = 0; y < a.getHeight(); y++) {
            for (int x = 0; x < a.getWidth(); x++) {
                int p = argb(a, x, y);
                int q = argb(b, x, y);
                for (int shift = 0; shift < 32; shift += 8) {
                    max = Math.max(max, Math.abs(((p >>> shift) & 0xFF) - ((q >>> shift) & 0xFF)));
                }
            }
        }
        return max;
    }

    /**
     * The converters using the ImageMagick library: in this process and in helpers.
     */
    private static ExternalImageConverter[] libraries() {
        assumeTrue("ImageMagick library not loaded", inProcess.isUsingLibrary());
        assumeTrue("ImageMagick helpers not started", helpers.isUsingLibrary());
        return new ExternalImageConverter[] { inProcess, helpers };
    }

    @Test
    public void testSameImagesAsProcess() throws Exception {
        // the Windows build (Q8) is the same for both, Q16 builds of other systems
        // may differ in rounding (16 bit PNG output)
        int tolerance = SystemUtils.IS_OS_WINDOWS ? 0 : 1;
        int compared = 0;
        for (ExternalImageConverter library : libraries()) {
            for (String name : FILES) {
                for (boolean highRes : new boolean[] { false, true }) {
                    byte[] data = read(name);
                    int maxDim = highRes ? 1000 : 256;
                    BufferedImage fromLibrary = library.getImage(new ByteArrayInputStream(data), maxDim, highRes,
                            (long) data.length);
                    BufferedImage fromProcess = process.getImage(new ByteArrayInputStream(data), maxDim, highRes,
                            (long) data.length);
                    assertNotNull(name, fromLibrary);
                    if (fromProcess == null) {
                        if (SystemUtils.IS_OS_WINDOWS) {
                            fail("magick process failed: " + name);
                        }
                        continue;
                    }
                    assertEquals(name, fromProcess.getWidth(), fromLibrary.getWidth());
                    assertEquals(name, fromProcess.getHeight(), fromLibrary.getHeight());
                    assertEquals(name, isLinearGray(fromProcess), isLinearGray(fromLibrary));
                    assertTrue(name, maxDifference(fromProcess, fromLibrary) <= tolerance);
                    compared++;
                }
            }
        }
        assumeTrue("magick processes did not work", compared > 0);
    }

    @Test
    public void testFileInput() throws Exception {
        for (ExternalImageConverter library : libraries()) {
            File file = File.createTempFile("magick-test", ".psd");
            try {
                Files.write(file.toPath(), read("test_OCR.psd"));
                BufferedImage fromLibrary = library.getImage(file, 1000, true, file.length());
                assertNotNull(fromLibrary);
                assertEquals(1000, fromLibrary.getWidth());
                BufferedImage fromProcess = process.getImage(file, 1000, true, file.length());
                if (fromProcess != null) {
                    assertTrue(maxDifference(fromProcess, fromLibrary) <= (SystemUtils.IS_OS_WINDOWS ? 0 : 1));
                }
            } finally {
                file.delete();
            }
        }
    }

    @Test
    public void testDimension() throws Exception {
        for (ExternalImageConverter library : libraries()) {
            for (String name : FILES) {
                byte[] data = read(name);
                Dimension fromLibrary = library.getDimension(new ByteArrayInputStream(data));
                assertNotNull(name, fromLibrary);
                Dimension fromProcess = process.getDimension(new ByteArrayInputStream(data));
                if (fromProcess != null) {
                    assertEquals(name, fromProcess, fromLibrary);
                }
            }
            assertEquals(new Dimension(5333, 3000),
                    library.getDimension(new ByteArrayInputStream(read("test_OCR.psd"))));
        }
    }

    @Test
    public void testNotAnImage() throws Exception {
        for (ExternalImageConverter library : libraries()) {
            byte[] text = "not an image".getBytes();
            assertNull(library.getImage(new ByteArrayInputStream(text), 256, false, (long) text.length));
            assertNull(library.getImage(new ByteArrayInputStream(new byte[0]), 256, false, 0L));
            assertNull(library.getDimension(new ByteArrayInputStream(text)));
        }
    }

    // Pages of the TIFF images made here: gray, without compression
    private static final int PAGE_SIZE = 64;
    private static final int STRIP_ROWS = 8;
    private static final int STRIPS = PAGE_SIZE / STRIP_ROWS;
    private static final int STRIP_BYTES = PAGE_SIZE * STRIP_ROWS;
    private static final int TAGS = 9;
    /** Where the list of the strips of the first page is. */
    private static final int STRIP_OFFSETS = 8 + 2 + 12 * TAGS + 4;

    private static int gray(int page, int row) {
        return 40 + 100 * page + row;
    }

    private static void putTag(ByteBuffer tiff, int tag, int count, int value) {
        // A list of numbers of 32 bits, or a number of 16 bits
        tiff.putShort((short) tag).putShort((short) (count > 1 ? 4 : 3)).putInt(count).putInt(value);
    }

    /** A TIFF image with the directories of all its pages first, then the pixels. */
    private static byte[] createTiff(int pages) {
        int pixels = 8 + pages * (2 + 12 * TAGS + 4 + 8 * STRIPS);
        ByteBuffer tiff = ByteBuffer.allocate(pixels + pages * STRIPS * STRIP_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        tiff.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
        for (int page = 0; page < pages; page++) {
            int lists = tiff.position() + 2 + 12 * TAGS + 4;
            tiff.putShort((short) TAGS);
            putTag(tiff, 256, 1, PAGE_SIZE); // width
            putTag(tiff, 257, 1, PAGE_SIZE); // height
            putTag(tiff, 258, 1, 8); // bits per sample
            putTag(tiff, 259, 1, 1); // no compression
            putTag(tiff, 262, 1, 1); // 0 is black
            putTag(tiff, 273, STRIPS, lists); // where the strips are
            putTag(tiff, 277, 1, 1); // samples per pixel
            putTag(tiff, 278, 1, STRIP_ROWS); // rows per strip
            putTag(tiff, 279, STRIPS, lists + 4 * STRIPS); // bytes of the strips
            tiff.putInt(page + 1 < pages ? lists + 8 * STRIPS : 0); // next page
            for (int i = 0; i < STRIPS; i++) {
                tiff.putInt(pixels + (page * STRIPS + i) * STRIP_BYTES);
            }
            for (int i = 0; i < STRIPS; i++) {
                tiff.putInt(STRIP_BYTES);
            }
        }
        for (int page = 0; page < pages; page++) {
            for (int row = 0; row < PAGE_SIZE; row++) {
                for (int x = 0; x < PAGE_SIZE; x++) {
                    tiff.put((byte) gray(page, row));
                }
            }
        }
        return tiff.array();
    }

    /** The image must have the first rows of the first page, and be black below. */
    private static void checkFirstPage(ExternalImageConverter library, byte[] tiff, int rows) {
        BufferedImage image = library.getImage(new ByteArrayInputStream(tiff), 256, false, (long) tiff.length);
        assertNotNull(image);
        assertEquals(PAGE_SIZE, image.getWidth());
        assertEquals(PAGE_SIZE, image.getHeight());
        for (int y = 0; y < PAGE_SIZE; y++) {
            int expected = y < rows ? gray(0, y) : 0;
            for (int x = 0; x < PAGE_SIZE; x++) {
                assertEquals("row " + y, expected, argb(image, x, y) & 0xFF);
            }
        }
    }

    @Test
    public void testDamagedTiff() throws Exception {
        byte[] whole = createTiff(1);
        byte[] cut = Arrays.copyOf(whole, whole.length - 3 * STRIP_BYTES);
        // the first page has strips out of the file, the second one is whole
        byte[] pages = createTiff(2);
        for (int strip = STRIPS - 2; strip < STRIPS; strip++) {
            ByteBuffer.wrap(pages).order(ByteOrder.LITTLE_ENDIAN).putInt(STRIP_OFFSETS + 4 * strip, 1 << 30);
        }
        for (ExternalImageConverter library : libraries()) {
            checkFirstPage(library, whole, PAGE_SIZE);
            checkFirstPage(library, cut, PAGE_SIZE - 3 * STRIP_ROWS);
            checkFirstPage(library, pages, PAGE_SIZE - 2 * STRIP_ROWS);
            // without its directory there is nothing to decode
            byte[] start = Arrays.copyOf(whole, 64);
            assertNull(library.getImage(new ByteArrayInputStream(start), 256, false, (long) start.length));
        }
    }

    @Test
    public void testTimeout() throws Exception {
        libraries();
        byte[] data = read("test_OCR.psd");
        for (ExternalImageConverter converter : new ExternalImageConverter[] { noTime, noTimeHelpers }) {
            try {
                converter.getImage(new ByteArrayInputStream(data), 256, false, (long) data.length, true);
                fail("no timeout");
            } catch (TimeoutException e) {
                // expected
            }
            assertNull(converter.getImage(new ByteArrayInputStream(data), 256, false, (long) data.length));
        }
    }

    @Test
    public void testInterrupt() throws Exception {
        byte[] data = read("test_lenaPng.png");
        for (ExternalImageConverter library : libraries()) {
            Thread.currentThread().interrupt();
            try {
                library.getImage(new ByteArrayInputStream(data), 256, false, (long) data.length, true);
                fail("not interrupted");
            } catch (TimeoutException e) {
                // like an InterruptedException of the process path, which cleared it
                assertFalse(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            // the next conversion works
            assertNotNull(library.getImage(new ByteArrayInputStream(data), 256, false, (long) data.length));
        }
    }
}
