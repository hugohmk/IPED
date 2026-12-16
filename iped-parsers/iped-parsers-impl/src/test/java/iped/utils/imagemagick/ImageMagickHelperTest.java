package iped.utils.imagemagick;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.commons.lang3.SystemUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import iped.parsers.util.TestTools;
import iped.utils.imagemagick.ImageMagickConverter.Pixels;

/**
 * ImageMagick helper processes: same results as in this process, and a crash, a
 * hang or an interrupt only ends a helper; an interrupted start or an
 * unreadable input are not failures of helpers. In iped-parsers-impl, which has
 * the ImageMagick build of Windows in target/tools; elsewhere the installed
 * ImageMagick 7.1+ is used, skipped if missing.
 */
public class ImageMagickHelperTest {

    private static final File TEMP = new File(System.getProperty("java.io.tmpdir"));
    private static File dir;

    @BeforeClass
    public static void setUp() {
        if (SystemUtils.IS_OS_WINDOWS) {
            dir = new File(TestTools.dir("imagemagick"));
        }
        ImageMagickHelper.shutdown();
        ImageMagickHelper.setTestCommands(true);
        ImageMagickHelper.configure(dir, 32_000_000, TEMP, 2);
        try {
            ImageMagickHelper.checkAvailable();
        } catch (IOException | TimeoutException e) {
            assumeTrue("ImageMagick helpers not available: " + e, false);
        }
    }

    @AfterClass
    public static void tearDown() {
        ImageMagickHelper.shutdown();
        ImageMagickHelper.setTestCommands(false);
    }

    private static byte[] read(String name) throws IOException {
        try (InputStream in = ImageMagickHelperTest.class.getResourceAsStream("/test-files/" + name)) {
            return in.readAllBytes();
        }
    }

    private static Pixels convert(byte[] data, int maxDimension, int threads) throws Exception {
        return ImageMagickHelper.convert(new ByteArrayInputStream(data), null, (long) data.length, maxDimension, 96,
                60000, threads);
    }

    @Test
    public void testSamePixelsAsInProcess() throws Exception {
        ImageMagickLibrary library = ImageMagickLibrary.get(dir, 32_000_000, TEMP);
        assumeTrue("ImageMagick library not loaded", library != null);
        ImageMagickConverter converter = new ImageMagickConverter(library, TEMP);
        for (String name : new String[] { "test_OCR.psd", "test_OCR.svg", "test_lenaJp2.jp2", "test_horseGif.gif",
                "test_lenaPng.png" }) {
            byte[] data = read(name);
            Pixels inProcess = converter.getPixels(new ByteArrayInputStream(data), (long) data.length, 256, 96, 60000);
            Pixels helper = convert(data, 256, 1);
            assertNotNull(name, helper);
            assertEquals(name, inProcess.width, helper.width);
            assertEquals(name, inProcess.height, helper.height);
            assertEquals(name, inProcess.alpha, helper.alpha);
            assertArrayEquals(name, inProcess.data, helper.data);
        }
    }

    @Test
    public void testThreads() throws Exception {
        byte[] data = read("test_OCR.psd");
        Pixels one = convert(data, 2400, 1);
        Pixels four = convert(data, 2400, 4);
        assertEquals(2400, one.width);
        assertArrayEquals(one.data, four.data);
    }

    @Test
    public void testCrashIsContained() throws Exception {
        try {
            ImageMagickHelper.testCommand(ImageMagickServer.CMD_TEST_CRASH, 60000);
            fail("no crash");
        } catch (ImageMagickHelper.HelperCrashException e) {
            // expected
        }
        // another helper takes its place
        assertNotNull(convert(read("test_lenaPng.png"), 256, 1));
    }

    @Test
    public void testHangIsKilled() throws Exception {
        long killed = ImageMagickHelper.getKilledCount();
        long start = System.nanoTime();
        try {
            ImageMagickHelper.testCommand(ImageMagickServer.CMD_TEST_HANG, 1000);
            fail("no timeout");
        } catch (TimeoutException e) {
            // expected
        }
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
        assertEquals(killed + 1, ImageMagickHelper.getKilledCount());
        assertNotNull(convert(read("test_lenaPng.png"), 256, 1));
    }

    @Test
    public void testInterruptKillsHelper() throws Exception {
        Thread caller = Thread.currentThread();
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        executor.schedule(caller::interrupt, 300, TimeUnit.MILLISECONDS);
        long start = System.nanoTime();
        try {
            ImageMagickHelper.testCommand(ImageMagickServer.CMD_TEST_HANG, 60000);
            fail("not interrupted");
        } catch (TimeoutException e) {
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
        } finally {
            executor.shutdownNow();
            Thread.interrupted();
        }
        assertNotNull(convert(read("test_lenaPng.png"), 256, 1));
    }

    @Test
    public void testInputErrorIsNotACrash() throws Exception {
        byte[] data = read("test_lenaPng.png");
        // a helper is idle: the time below is the exchange only
        assertNotNull(convert(data, 256, 1));
        long crashed = ImageMagickHelper.getCrashedCount();
        boolean first = true;
        for (IOException error : new IOException[] { new IOException("bad sector"), new EOFException("truncated") }) {
            InputStream in = new SequenceInputStream(new ByteArrayInputStream(data, 0, 1000), new InputStream() {
                @Override
                public int read() throws IOException {
                    throw error;
                }
            });
            long start = System.nanoTime();
            try {
                ImageMagickHelper.convert(in, null, (long) data.length, 256, 96, 60000, 1);
                fail("no error");
            } catch (IOException e) {
                assertSame(error, e);
            }
            if (first) {
                // not taken as a helper that may have crashed, which waits for it
                assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(1500));
                first = false;
            }
        }
        assertEquals(crashed, ImageMagickHelper.getCrashedCount());
        assertNotNull(convert(data, 256, 1));
    }

    @Test
    public void testInterruptedStartsAreNotFailures() throws Exception {
        byte[] data = read("test_lenaPng.png");
        Thread caller = Thread.currentThread();
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        try {
            // more than the failed starts that make helpers unused
            for (int i = 0; i < 6; i++) {
                ImageMagickHelper.shutdown();
                if (i % 2 == 0) {
                    // before the start
                    caller.interrupt();
                } else {
                    // while the helper starts
                    executor.schedule(caller::interrupt, 50, TimeUnit.MILLISECONDS);
                }
                try {
                    convert(data, 256, 1);
                    fail("not interrupted");
                } catch (TimeoutException e) {
                    // expected
                } finally {
                    Thread.interrupted();
                }
            }
        } finally {
            executor.shutdownNow();
            Thread.interrupted();
        }
        assertTrue(ImageMagickHelper.isAvailable());
        assertNotNull(convert(data, 256, 1));
    }

    @Test
    public void testIdleHelpersEnd() throws Exception {
        byte[] data = read("test_lenaPng.png");
        assertNotNull(convert(data, 256, 1));
        assertTrue(ImageMagickHelper.getRunningCount() > 0);
        ImageMagickHelper.setIdleTimeout(100);
        try {
            Thread.sleep(300);
            ImageMagickHelper.endIdleHelpers();
            assertEquals(0, ImageMagickHelper.getRunningCount());
        } finally {
            ImageMagickHelper.setIdleTimeout(60000);
        }
        // started again when needed
        assertNotNull(convert(data, 256, 1));
    }
}
