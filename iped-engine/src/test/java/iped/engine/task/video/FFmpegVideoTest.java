package iped.engine.task.video;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.awt.Dimension;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

import javax.imageio.ImageIO;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import iped.utils.ChildProcessArgs;

/**
 * Tests the in-process replacements of the FFprobe and FFmpeg commands. The
 * test video is 64x48, 10 frames per second, 4 seconds long, with one color per
 * second (red, lime, blue and white), B-frames and a single keyframe at the
 * start. It must be shown rotated by 90 degrees counterclockwise.
 */
public class FFmpegVideoTest {

    private static final int[][] COLORS = { { 255, 0, 0 }, { 0, 255, 0 }, { 0, 0, 255 }, { 255, 255, 255 } };

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @BeforeClass
    public static void checkLibs() {
        Assume.assumeTrue("FFmpeg libraries not available", FFmpegLibs.isAvailable());
    }

    // A name with spaces, quotes and non-ASCII characters, if the platform
    // supports them
    private File getVideo() throws IOException {
        String name = "it's a v\u00eddeo \u65e5\u672c.mp4";
        if (!System.getProperty("os.name").startsWith("Windows") && !ChildProcessArgs.canPassOnCommandLine(name)) {
            name = "it's a video.mp4";
        }
        File video = new File(temporary.getRoot(), name);
        try (InputStream in = getClass().getResourceAsStream("/video/colors.mp4")) {
            Files.copy(in, video.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return video;
    }

    @Test
    public void testReadInfo() throws IOException {
        VideoProcessResult result = new VideoProcessResult(null);
        FFmpegProbe.readInfo(getVideo(), result, 15000);
        assertEquals(4000, result.getVideoDuration());
        assertEquals(new Dimension(64, 48), result.getDimension());
        assertEquals("0", result.getVideoStream());
        // Clockwise
        assertEquals(270, result.getRotation());
        assertEquals(10f, result.getFPS(), 0);
        assertEquals(1808, result.getBitRate());
        assertEquals("mpeg4", result.getVideoFormat());
        assertEquals("MPEG-4 part 2", result.getVideoCodec());
        assertEquals("V\u00eddeo de a\u00e7\u00e3o \u65e5\u672c", result.getClipInfos().get("title"));
        assertEquals("IPED test", result.getClipInfos().get("comment"));
    }

    @Test
    public void testReadInfoNotVideo() throws IOException {
        File text = temporary.newFile("text.mp4");
        Files.write(text.toPath(), "not a video".getBytes(StandardCharsets.US_ASCII));
        VideoProcessResult result = new VideoProcessResult(null);
        FFmpegProbe.readInfo(text, result, 15000);
        assertEquals(-1, result.getVideoDuration());
        assertNull(result.getDimension());
        assertNull(result.getVideoStream());
        assertNull(result.getVideoCodec());
        assertTrue(result.getClipInfos().isEmpty());
    }

    @Test
    public void testScanPackets() throws IOException {
        for (boolean tailOnly : new boolean[] { false, true }) {
            PacketScan scan = FFmpegProbe.scanPackets(getVideo(), tailOnly, 45000);
            assertEquals(0, scan.getStart(), 0);
            // The last packet read is not the last frame shown (B-frames):
            // the old command gave this time too
            assertEquals(3.9, scan.getEnd(), 0);
            assertTrue(scan.isComplete());
            assertFalse(scan.hasNoTimestamps());
        }
    }

    @Test
    public void testScanPacketsNotVideo() throws IOException {
        File text = temporary.newFile("text.mp4");
        Files.write(text.toPath(), "not a video".getBytes(StandardCharsets.US_ASCII));
        PacketScan scan = FFmpegProbe.scanPackets(text, false, 45000);
        assertTrue(Double.isNaN(scan.getStart()));
        assertTrue(Double.isNaN(scan.getEnd()));
        assertFalse(scan.hasNoTimestamps());
        assertFalse(FFmpegProbe.scanPackets(text, true, 45000).isComplete());
    }

    @Test
    public void testExtract() throws IOException {
        File dir = temporary.newFolder();
        // The frames are rotated, so 24x32 keeps their aspect ratio
        assertFalse(FFmpegThumbs.extract(getVideo(), 4, 0, 4, 24, 32, dir, "thumb_", 45000));
        String[] names = dir.list();
        Arrays.sort(names);
        assertArrayEquals(new String[] { "thumb_00001.jpg", "thumb_00002.jpg", "thumb_00003.jpg", "thumb_00004.jpg" },
                names);
        // The targets are at 0.5, 1.5, 2.5 and 3.5 seconds
        for (int i = 0; i < names.length; i++) {
            BufferedImage image = ImageIO.read(new File(dir, names[i]));
            assertEquals(24, image.getWidth());
            assertEquals(32, image.getHeight());
            int rgb = image.getRGB(12, 16);
            int[] color = { (rgb >> 16) & 0xff, (rgb >> 8) & 0xff, rgb & 0xff };
            for (int c = 0; c < 3; c++) {
                assertEquals(names[i] + " " + Arrays.toString(color), COLORS[i][c], color[c], 24);
            }
        }
    }

    @Test
    public void testExtractTimeout() throws IOException {
        File dir = temporary.newFolder();
        assertTrue(FFmpegThumbs.extract(getVideo(), 4, 0, 4, 24, 32, dir, "thumb_", -1));
        assertEquals(0, dir.list().length);
    }

    @Test
    public void testExtractNotVideo() throws IOException {
        File text = temporary.newFile("text.mp4");
        Files.write(text.toPath(), "not a video".getBytes(StandardCharsets.US_ASCII));
        File dir = temporary.newFolder();
        assertFalse(FFmpegThumbs.extract(text, 4, 0, 4, 24, 32, dir, "thumb_", 45000));
        assertEquals(0, dir.list().length);
    }
}
