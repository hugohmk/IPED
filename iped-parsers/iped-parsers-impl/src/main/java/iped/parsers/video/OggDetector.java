package iped.parsers.video;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import org.apache.commons.io.IOUtils;
import org.apache.tika.detect.Detector;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.mime.MediaType;

/**
 * Detects the types of Ogg files with the OggDetector of vorbis-java-tika,
 * which it replaces (see ParserConfig.xml), without temporary files. That one
 * asks for the length of the stream, so Tika copies a stream that is not a
 * file, e.g. in a disk image, to a temporary file, and then it reads the whole
 * file, keeping it in memory. This one gives it just the start of the file, up
 * to 1 MB, where the first packets of all its streams are. Only the streams of
 * the later links of a chained file, rarely of other kinds, are not seen.
 */
public class OggDetector implements Detector {

    private static final long serialVersionUID = 1L;

    private static final int MAX_READ = 1 << 20;

    // Size of the header of an Ogg page, followed by its lacing values
    private static final int PAGE_HEADER = 27;

    private final Detector detector = new org.gagravarr.tika.OggDetector();

    @Override
    public MediaType detect(InputStream input, Metadata metadata) throws IOException {
        if (input == null || !input.markSupported() || TikaInputStream.cast(input) == null) {
            // It reads at most 4 bytes of these
            return detector.detect(input, metadata);
        }
        byte[] start;
        input.mark(MAX_READ);
        try {
            start = readStart(input);
        } finally {
            input.reset();
        }
        if (start == null) {
            return MediaType.OCTET_STREAM;
        }
        // Its length is known, so it is not copied to a temporary file
        try (TikaInputStream tis = TikaInputStream.get(start)) {
            return detector.detect(tis, metadata);
        }
    }

    /**
     * @return the start of an Ogg file, up to the end of its last whole page if the
     *         file goes on after it, or null if it is not an Ogg file.
     */
    private static byte[] readStart(InputStream input) throws IOException {
        byte[] magic = new byte[4];
        if (IOUtils.read(input, magic) < magic.length || magic[0] != 'O' || magic[1] != 'g' || magic[2] != 'g'
                || magic[3] != 'S') {
            return null;
        }
        byte[] buffer = Arrays.copyOf(magic, 1 << 16);
        int length = magic.length;
        while (true) {
            int read = IOUtils.read(input, buffer, length, buffer.length - length);
            length += read;
            if (length < buffer.length) {
                // The whole file
                return Arrays.copyOf(buffer, length);
            }
            if (buffer.length == MAX_READ) {
                break;
            }
            buffer = Arrays.copyOf(buffer, buffer.length * 2);
        }
        // Not a page cut short at the end, which the detector would warn about
        return Arrays.copyOf(buffer, getWholePages(buffer));
    }

    /**
     * @return where the last whole page of the start of an Ogg file ends, or its
     *         length if something else than pages is found in it: the detector
     *         skips that as the rest of the file would be.
     */
    private static int getWholePages(byte[] start) {
        int end = 0;
        while (true) {
            if (end + PAGE_HEADER > start.length) {
                return end;
            }
            if (start[end] != 'O' || start[end + 1] != 'g' || start[end + 2] != 'g' || start[end + 3] != 'S') {
                return start.length;
            }
            int segments = start[end + PAGE_HEADER - 1] & 0xff;
            int next = end + PAGE_HEADER + segments;
            if (next > start.length) {
                return end;
            }
            for (int i = 0; i < segments; i++) {
                next += start[end + PAGE_HEADER + i] & 0xff;
            }
            if (next > start.length) {
                return end;
            }
            end = next;
        }
    }
}
