package iped.parsers.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.XMPDM;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import iped.data.IItemReader;
import iped.io.SeekableInputStream;
import iped.utils.SeekableFileInputStream;

public class MP4ParserTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private static byte[] getBytes(String name) throws IOException {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }

    private static Map<String, String> toMap(Metadata metadata) {
        Map<String, String> map = new TreeMap<>();
        for (String name : metadata.names()) {
            map.put(name, Arrays.toString(metadata.getValues(name)));
        }
        return map;
    }

    @Test
    public void testParseStream() throws Exception {
        byte[] video = getBytes("test-files/test_videoMp4.mp4");

        // Tika's parser copies a video that is not a file to a temporary file
        Metadata expected = new Metadata();
        try (TikaInputStream stream = TikaInputStream.get(new ByteArrayInputStream(video))) {
            new org.apache.tika.parser.mp4.MP4Parser().parse(stream, new BodyContentHandler(), expected,
                    new ParseContext());
            assertTrue(stream.hasFile());
        }

        // This one reads it as it comes, with the same result
        Metadata metadata = new Metadata();
        try (TikaInputStream stream = TikaInputStream.get(new ByteArrayInputStream(video))) {
            new MP4Parser().parse(stream, new BodyContentHandler(), metadata, new ParseContext());
            assertFalse(stream.hasFile());
        }
        assertEquals(toMap(expected), toMap(metadata));
        assertEquals("video/mp4", metadata.get(Metadata.CONTENT_TYPE));
        assertNotNull(metadata.get(XMPDM.DURATION));

        // Also from a stream that is not a TikaInputStream
        Metadata plain = new Metadata();
        new MP4Parser().parse(new ByteArrayInputStream(video), new BodyContentHandler(), plain, new ParseContext());
        assertEquals(toMap(expected), toMap(plain));
    }

    // Counts the bytes read from a file
    private static class CountingStream extends SeekableInputStream {
        private final SeekableFileInputStream in;
        long read;

        CountingStream(File file) throws IOException {
            in = new SeekableFileInputStream(file);
        }

        @Override
        public void seek(long pos) throws IOException {
            in.seek(pos);
        }

        @Override
        public long position() throws IOException {
            return in.position();
        }

        @Override
        public long size() throws IOException {
            return in.size();
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0) {
                read++;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                read += n;
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            return in.skip(n);
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /**
     * @return the video with 8 MB of media data before its index (moov), as
     *         cameras write them, instead of small fragments after it.
     */
    private static byte[] withBigMediaData(byte[] video) {
        ByteBuffer in = ByteBuffer.wrap(video);
        int ftyp = in.getInt(0);
        int moov = in.getInt(ftyp);
        assertEquals("ftyp", new String(video, 4, 4, StandardCharsets.ISO_8859_1));
        assertEquals("moov", new String(video, ftyp + 4, 4, StandardCharsets.ISO_8859_1));
        int mdat = 8 << 20;
        ByteBuffer out = ByteBuffer.allocate(ftyp + mdat + moov);
        out.put(video, 0, ftyp);
        out.putInt(mdat).put("mdat".getBytes(StandardCharsets.ISO_8859_1));
        out.position(ftyp + mdat);
        out.put(video, ftyp, moov);
        return out.array();
    }

    @Test
    public void testParseItem() throws Exception {
        byte[] video = withBigMediaData(getBytes("test-files/test_videoMp4.mp4"));
        File file = temporary.newFile("video.mp4");
        Files.write(file.toPath(), video);
        Metadata expected = new Metadata();
        try (TikaInputStream stream = TikaInputStream.get(file.toPath())) {
            new org.apache.tika.parser.mp4.MP4Parser().parse(stream, new BodyContentHandler(), expected,
                    new ParseContext());
        }

        // An item that is not a file, e.g. in a disk image: its own stream is
        // read, which skips the boxes not needed by seeking
        Metadata metadata = new Metadata();
        try (CountingStream itemStream = new CountingStream(file);
                TikaInputStream stream = TikaInputStream.get(new ByteArrayInputStream(video))) {
            IItemReader item = mock(IItemReader.class);
            when(item.getMetadata()).thenReturn(metadata);
            when(item.getSeekableInputStream()).thenReturn(itemStream);
            ParseContext context = new ParseContext();
            context.set(IItemReader.class, item);
            new MP4Parser().parse(stream, new BodyContentHandler(), metadata, context);
            assertFalse(stream.hasFile());
            assertTrue(itemStream.read + " of " + video.length, itemStream.read > 0 && itemStream.read < 1 << 20);
        }
        assertEquals(toMap(expected), toMap(metadata));

        // Another metadata: a stream embedded in the item, which is read itself
        Metadata embedded = new Metadata();
        try (CountingStream itemStream = new CountingStream(file);
                TikaInputStream stream = TikaInputStream.get(new ByteArrayInputStream(video))) {
            IItemReader item = mock(IItemReader.class);
            when(item.getMetadata()).thenReturn(new Metadata());
            when(item.getSeekableInputStream()).thenReturn(itemStream);
            ParseContext context = new ParseContext();
            context.set(IItemReader.class, item);
            new MP4Parser().parse(stream, new BodyContentHandler(), embedded, context);
            assertEquals(0, itemStream.read);
        }
        assertEquals(toMap(expected), toMap(embedded));
    }
}
