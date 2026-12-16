package iped.parsers.video;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.apache.commons.io.IOUtils;
import org.apache.tika.config.ServiceLoader;
import org.apache.tika.detect.DefaultDetector;
import org.apache.tika.detect.Detector;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.mime.MediaType;
import org.apache.tika.mime.MimeTypes;
import org.junit.Test;

public class OggDetectorTest {

    private static byte[] getBytes(String name) throws IOException {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(name)) {
            return IOUtils.toByteArray(in);
        }
    }

    // A stream that is not a file, as an item in a disk image, which counts the
    // bytes read from it
    private static TikaInputStream getStream(byte[] bytes, long[] read) {
        InputStream counting = new FilterInputStream(new ByteArrayInputStream(bytes)) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                read[0] += Math.max(n, 0);
                return n;
            }
        };
        return TikaInputStream.get(new BufferedInputStream(counting));
    }

    /**
     * Checks that the type of an Ogg file is the one the detector of
     * vorbis-java-tika finds, without a temporary file, and that the stream is read
     * again from its start.
     *
     * @return the bytes read from the stream.
     */
    private static long check(byte[] bytes, String type, Detector detector) throws IOException {
        long[] read = { 0 };
        try (TikaInputStream tis = getStream(bytes, read)) {
            // That one copies the stream to a temporary file
            assertEquals(type, new org.gagravarr.tika.OggDetector().detect(tis, new Metadata()).toString());
            assertTrue(tis.hasFile());
        }
        read[0] = 0;
        try (TikaInputStream tis = getStream(bytes, read)) {
            assertEquals(type, detector.detect(tis, new Metadata()).toString());
            assertFalse(tis.hasFile());
            assertArrayEquals(Arrays.copyOf(bytes, 64), IOUtils.toByteArray(tis, 64));
        }
        return read[0];
    }

    @Test
    public void testTypes() throws IOException {
        OggDetector detector = new OggDetector();
        check(getBytes("test-files/test_audioOpus.opus"), "audio/opus", detector);
        check(getBytes("test-files/test_audioVorbis.ogg"), "audio/vorbis", detector);
        // Two audio streams of different kinds
        check(getBytes("test-files/test_audioOpusVorbis.ogg"), "audio/ogg", detector);
        // VP8, which it does not know, and Vorbis
        check(getBytes("test-files/test_videoVp8.ogv"), "application/ogg", detector);
    }

    @Test
    public void testLongFile() throws IOException {
        // A chained file of 2 MB, whose links are all Vorbis
        byte[] link = getBytes("test-files/test_audioVorbis.ogg");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (out.size() < 2 << 20) {
            out.write(link);
        }
        PrintStream err = System.err;
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        long read;
        try {
            System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
            read = check(out.toByteArray(), "audio/vorbis", new OggDetector());
        } finally {
            System.setErr(err);
        }
        // The start, up to 1 MB, and the bytes read again from it
        assertTrue(String.valueOf(read), read <= (1 << 20) + 64);
        // Cut at the end of a page, which the detector does not warn about
        assertEquals("", errors.toString(StandardCharsets.UTF_8));
    }

    @Test
    public void testNotOgg() throws IOException {
        byte[] bytes = "OggT is not an Ogg file".getBytes(StandardCharsets.US_ASCII);
        try (TikaInputStream tis = getStream(bytes, new long[1])) {
            assertEquals(MediaType.OCTET_STREAM, new OggDetector().detect(tis, new Metadata()));
            assertArrayEquals(bytes, IOUtils.toByteArray(tis));
        }
        assertEquals(MediaType.OCTET_STREAM, new OggDetector().detect(null, new Metadata()));
    }

    /**
     * Checks the detectors of the configuration, ParserConfig.xml: all but the one
     * of vorbis-java-tika, which this one replaces.
     */
    @Test
    public void testDefaultDetector() throws IOException {
        DefaultDetector detector = new DefaultDetector(MimeTypes.getDefaultMimeTypes(), new ServiceLoader(),
                List.of(org.gagravarr.tika.OggDetector.class));
        assertTrue(detector.getDetectors().stream().anyMatch(d -> d instanceof OggDetector));
        assertFalse(detector.getDetectors().stream().anyMatch(d -> d instanceof org.gagravarr.tika.OggDetector));
        check(getBytes("test-files/test_audioOpus.opus"), "audio/opus", detector);
    }
}
