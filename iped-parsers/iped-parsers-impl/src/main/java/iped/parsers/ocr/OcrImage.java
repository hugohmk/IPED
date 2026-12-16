package iped.parsers.ocr;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import javax.imageio.ImageIO;

/**
 * An image to recognize with the Tesseract library: an image file (a file, or
 * its bytes or stream) that Leptonica reads like the tesseract executable does,
 * or raw pixels of a BufferedImage. Sent to a helper process (see
 * {@link TesseractHelper}) or copied into native memory for the library in this
 * process.
 */
abstract class OcrImage {

    static final int CHUNK = 1 << 16;

    /** Thrown when the image could not be read from its source. */
    static final class SourceException extends IOException {
        private static final long serialVersionUID = 1L;

        SourceException(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** An image file on disk. */
    static OcrImage ofFile(File file) {
        return new FileImage(file);
    }

    /** The bytes of an image file. */
    static OcrImage ofBytes(byte[] bytes) {
        return new StreamImage(null, bytes, bytes.length);
    }

    /**
     * The bytes of an image file, read from a stream.
     *
     * @param size
     *            the size of the file, or -1 if unknown
     */
    static OcrImage ofStream(InputStream in, long size) {
        return new StreamImage(in, null, size);
    }

    /**
     * An image rendered or converted by IPED. 8 bit gray and opaque 8 bit RGB
     * images are sent as raw pixels, the others as a PNG, as the tesseract
     * executable gets them: Leptonica treats some of them in its own way (alpha,
     * palette, 1 or 16 bit samples).
     *
     * @return the image, or null if it can't be encoded as PNG
     */
    static OcrImage ofImage(BufferedImage image) throws IOException {
        switch (image.getType()) {
            case BufferedImage.TYPE_BYTE_GRAY:
                return new RawImage(image, 1);
            case BufferedImage.TYPE_3BYTE_BGR:
            case BufferedImage.TYPE_INT_RGB:
            case BufferedImage.TYPE_INT_BGR:
                return new RawImage(image, 3);
            default:
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                if (!ImageIO.write(image, "png", png)) {
                    return null;
                }
                return ofBytes(png.toByteArray());
        }
    }

    /**
     * Writes the input part of a request to a helper, see {@link TesseractServer}.
     */
    abstract void writeTo(DataOutputStream out) throws IOException;

    /**
     * Copies the image into native memory, for the library in this process.
     *
     * @return the bytes of the image file or the raw pixels, null if empty
     */
    abstract MemorySegment toNative(Arena arena) throws IOException;

    /**
     * The image file on disk, which Leptonica reads like the tesseract executable
     * does (see {@link TesseractLibrary.Engine#recognizeFile}), or null.
     */
    File getFile() {
        return null;
    }

    /** Width of raw pixels, 0 for an image file. */
    int getWidth() {
        return 0;
    }

    int getHeight() {
        return 0;
    }

    int getBytesPerPixel() {
        return 0;
    }

    private static final class FileImage extends OcrImage {

        private final File file;

        FileImage(File file) {
            this.file = file;
        }

        @Override
        void writeTo(DataOutputStream out) throws IOException {
            out.writeByte(TesseractServer.INPUT_FILE);
            TesseractServer.writeString(out, file.getAbsolutePath());
        }

        @Override
        File getFile() {
            return file;
        }

        @Override
        MemorySegment toNative(Arena arena) throws IOException {
            // null, like the tesseract executable with a file it can't read
            return TesseractLibrary.readFile(file.toPath(), arena);
        }
    }

    private static final class StreamImage extends OcrImage {

        private final InputStream in;
        private final byte[] bytes;
        private final long size;

        StreamImage(InputStream in, byte[] bytes, long size) {
            this.in = in;
            this.bytes = bytes;
            this.size = size;
        }

        @Override
        void writeTo(DataOutputStream out) throws IOException {
            out.writeByte(TesseractServer.INPUT_BLOB);
            if (bytes != null) {
                out.writeLong(bytes.length);
                for (int offset = 0; offset < bytes.length; offset += CHUNK) {
                    int length = Math.min(CHUNK, bytes.length - offset);
                    out.writeInt(length);
                    out.write(bytes, offset, length);
                }
            } else {
                // the size may be wrong: unknown for the helper, which reads all chunks
                out.writeLong(-1);
                byte[] buffer = new byte[CHUNK];
                while (true) {
                    int read;
                    try {
                        read = in.read(buffer);
                    } catch (IOException e) {
                        throw new SourceException(e);
                    }
                    if (read == -1) {
                        break;
                    }
                    if (read > 0) {
                        out.writeInt(read);
                        out.write(buffer, 0, read);
                    }
                }
            }
            out.writeInt(0);
        }

        @Override
        MemorySegment toNative(Arena arena) throws IOException {
            if (bytes != null) {
                if (bytes.length == 0) {
                    return null;
                }
                MemorySegment data = arena.allocate(bytes.length);
                MemorySegment.copy(bytes, 0, data, JAVA_BYTE, 0, bytes.length);
                return data;
            }
            long capacity = size > 0 ? size : 1 << 20;
            MemorySegment data = arena.allocate(capacity);
            long length = 0;
            byte[] buffer = new byte[CHUNK];
            while (true) {
                int read;
                try {
                    read = in.read(buffer);
                } catch (IOException e) {
                    throw new SourceException(e);
                }
                if (read == -1) {
                    break;
                }
                if (length + read > capacity) {
                    long newCapacity = Math.max(capacity * 2, length + read);
                    MemorySegment bigger = arena.allocate(newCapacity);
                    MemorySegment.copy(data, 0, bigger, 0, length);
                    data = bigger;
                    capacity = newCapacity;
                }
                MemorySegment.copy(buffer, 0, data, JAVA_BYTE, length, read);
                length += read;
            }
            return length > 0 ? data.asSlice(0, length) : null;
        }
    }

    /** Gray or RGB samples of a BufferedImage, as a PNG of it would have them. */
    private static final class RawImage extends OcrImage {

        private final BufferedImage image;
        private final int bytesPerPixel;

        RawImage(BufferedImage image, int bytesPerPixel) {
            this.image = image;
            this.bytesPerPixel = bytesPerPixel;
        }

        @Override
        int getWidth() {
            return image.getWidth();
        }

        @Override
        int getHeight() {
            return image.getHeight();
        }

        @Override
        int getBytesPerPixel() {
            return bytesPerPixel;
        }

        /** Gets the rows, a few at a time, as bytes. */
        private interface RowsConsumer {
            void accept(byte[] rows, int length) throws IOException;
        }

        private void forEachRows(RowsConsumer consumer) throws IOException {
            Raster raster = image.getRaster();
            int width = image.getWidth();
            int rowBytes = width * bytesPerPixel;
            int rowsPerChunk = Math.max(1, CHUNK / rowBytes);
            int[] samples = new int[rowBytes * rowsPerChunk];
            byte[] bytes = new byte[rowBytes * rowsPerChunk];
            for (int y = 0; y < image.getHeight(); y += rowsPerChunk) {
                int rows = Math.min(rowsPerChunk, image.getHeight() - y);
                int length = rows * rowBytes;
                // the samples of the bands, gray or R, G, B: those a PNG writer stores
                raster.getPixels(0, y, width, rows, samples);
                for (int i = 0; i < length; i++) {
                    bytes[i] = (byte) samples[i];
                }
                consumer.accept(bytes, length);
            }
        }

        @Override
        void writeTo(DataOutputStream out) throws IOException {
            out.writeByte(TesseractServer.INPUT_RAW);
            out.writeInt(getWidth());
            out.writeInt(getHeight());
            out.writeInt(bytesPerPixel);
            forEachRows((rows, length) -> {
                out.writeInt(length);
                out.write(rows, 0, length);
            });
            out.writeInt(0);
        }

        @Override
        MemorySegment toNative(Arena arena) throws IOException {
            MemorySegment data = arena.allocate((long) getWidth() * getHeight() * bytesPerPixel);
            long[] offset = new long[1];
            forEachRows((rows, length) -> {
                MemorySegment.copy(rows, 0, data, JAVA_BYTE, offset[0], length);
                offset[0] += length;
            });
            return data;
        }
    }
}
