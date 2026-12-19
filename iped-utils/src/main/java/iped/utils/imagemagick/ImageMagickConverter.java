package iped.utils.imagemagick;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

import java.awt.Dimension;
import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferByte;
import java.awt.image.WritableRaster;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import java.util.Arrays;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import iped.utils.imagemagick.ImageMagickLibrary.Call;

/**
 * Converts images with the ImageMagick library in-process. The result is the
 * one of the command it replaces, "magick convert -density D -sample 2Mx2M>
 * -resize MxM> input png:-", decoded by ImageIO: the same pixels, and the same
 * kind of BufferedImage for grayscale images (see
 * {@link #toBufferedImage(byte[], int, int, boolean)}).
 * <p>
 * Only the first frame is read: the command converted all of them, but only the
 * first one was decoded from its output.
 */
public final class ImageMagickConverter {

    private static final Logger logger = LoggerFactory.getLogger(ImageMagickConverter.class);

    /**
     * Inputs larger than this are given to ImageMagick in a temporary file instead
     * of memory.
     */
    static final long MAX_MEMORY_INPUT = Long.getLong("iped.imagemagick.maxMemoryInput", 256L << 20);

    /** Selects the first frame, appended to the file name. */
    private static final String FIRST_FRAME = "[0]";

    /**
     * Magic of QOI images: their decoder reports its progress for each pixel, which
     * makes the progress monitor (a Java upcall) slower than the decoding.
     */
    private static final byte[] QOI_MAGIC = { 'q', 'o', 'i', 'f' };

    /** Magics of TIFF and BigTIFF images, in little and big endian. */
    private static final byte[][] TIFF_MAGICS = { { 'I', 'I', 42, 0 }, { 'M', 'M', 0, 42 }, { 'I', 'I', 43, 0 },
            { 'M', 'M', 0, 43 } };

    private final ImageMagickLibrary library;
    private final File tempDir;

    /**
     * @param tempDir
     *            folder for the temporary copies of large inputs
     */
    public ImageMagickConverter(ImageMagickLibrary library, File tempDir) {
        this.library = library;
        this.tempDir = tempDir;
    }

    /**
     * Pixels of a converted image, in ABGR order if it has alpha, else in BGR
     * order, see {@link #toBufferedImage()}.
     */
    public static final class Pixels {

        public final int width;
        public final int height;
        public final boolean alpha;
        public final byte[] data;

        public Pixels(int width, int height, boolean alpha, byte[] data) {
            if (width <= 0 || height <= 0 || data.length != (long) width * height * (alpha ? 4 : 3)) {
                throw new IllegalArgumentException("Invalid pixels: " + width + "x" + height + ", " + data.length);
            }
            this.width = width;
            this.height = height;
            this.alpha = alpha;
            this.data = data;
        }

        /** @see ImageMagickConverter#toBufferedImage(byte[], int, int, boolean) */
        public BufferedImage toBufferedImage() {
            return ImageMagickConverter.toBufferedImage(data, width, height, alpha);
        }
    }

    /**
     * Reads the first frame of an image and reduces it to fit in maxDimension x
     * maxDimension pixels, if it is larger.
     *
     * @param size
     *            size of the input if known, to allocate memory once
     * @param density
     *            density (DPI) used to render vector formats
     * @return the image, or null if ImageMagick could not read it
     * @throws TimeoutException
     *             if the timeout passed or the thread was interrupted
     */
    public BufferedImage getImage(InputStream in, Long size, int maxDimension, int density, long timeoutMillis)
            throws IOException, TimeoutException {
        Pixels pixels = getPixels(in, size, maxDimension, density, timeoutMillis);
        return pixels != null ? pixels.toBufferedImage() : null;
    }

    /** Same as {@link #getImage(InputStream, Long, int, int, long)}, for a file. */
    public BufferedImage getImage(File file, int maxDimension, int density, long timeoutMillis)
            throws TimeoutException {
        Pixels pixels = getPixels(file, maxDimension, density, timeoutMillis);
        return pixels != null ? pixels.toBufferedImage() : null;
    }

    /** Same as {@link #getImage(InputStream, Long, int, int, long)}, as pixels. */
    public Pixels getPixels(InputStream in, Long size, int maxDimension, int density, long timeoutMillis)
            throws IOException, TimeoutException {
        return convert(in, size, null, maxDimension, density, timeoutMillis, TO_PIXELS);
    }

    /** Same as {@link #getImage(File, int, int, long)}, as pixels. */
    public Pixels getPixels(File file, int maxDimension, int density, long timeoutMillis) throws TimeoutException {
        try {
            return convert(null, null, file, maxDimension, density, timeoutMillis, TO_PIXELS);
        } catch (IOException e) {
            // TO_PIXELS does not throw it
            throw new IllegalStateException(e);
        }
    }

    /** Receives the pixels of a conversion while they are in native memory. */
    interface PixelsConsumer<T> {
        /**
         * @param pixels
         *            in ABGR order if alpha is true, else in BGR order
         */
        T accept(int width, int height, boolean alpha, MemorySegment pixels) throws IOException;
    }

    private static final PixelsConsumer<Pixels> TO_PIXELS = (width, height, alpha, pixels) -> new Pixels(width, height,
            alpha, pixels.toArray(JAVA_BYTE));

    /**
     * Converts an image, the stream or else the file, and gives its pixels to the
     * consumer, see {@link #getImage(InputStream, Long, int, int, long)}.
     *
     * @return what the consumer returned, or null if ImageMagick could not read the
     *         image
     */
    <T> T convert(InputStream in, Long size, File file, int maxDimension, int density, long timeoutMillis,
            PixelsConsumer<T> consumer) throws IOException, TimeoutException {
        try (Input input = file != null ? new Input(file, false) : readInput(in, size)) {
            if (input.isEmpty()) {
                return null;
            }
            return convert(input, maxDimension, density, timeoutMillis, consumer);
        }
    }

    /**
     * Returns the dimensions of the first frame of an image, reading only its
     * attributes, or null if ImageMagick could not read them.
     */
    public Dimension getDimension(InputStream in, Long size, long timeoutMillis) throws IOException, TimeoutException {
        try (Input input = readInput(in, size)) {
            if (input.isEmpty()) {
                return null;
            }
            HeifDecoder heif = library.getHeifDecoder();
            if (heif != null && input.blob != null && heif.isHeif(input.blob)) {
                try {
                    Dimension dimension = heif.ping(input.blob);
                    if (dimension != null) {
                        return dimension;
                    }
                } catch (IllegalArgumentException e) {
                    logger.debug("HEIF ping failed: {}", e.getMessage());
                    return null;
                }
            }
            try (Call call = library.startCall(timeoutMillis)) {
                MemorySegment wand = library.newWand();
                try {
                    if (input.monitor) {
                        library.setProgressMonitor(wand, call);
                    }
                    boolean ok = read(wand, input, true, call);
                    call.check();
                    if (!ok || library.getNumberImages(wand) == 0) {
                        logFailure(wand, "ping");
                        return null;
                    }
                    library.setIteratorIndex(wand, 0);
                    return new Dimension((int) library.getWidth(wand), (int) library.getHeight(wand));
                } finally {
                    library.destroyWand(wand);
                }
            }
        }
    }

    private <T> T convert(Input input, int maxDimension, int density, long timeoutMillis, PixelsConsumer<T> consumer)
            throws IOException, TimeoutException {
        try (Call call = library.startCall(timeoutMillis)) {
            MemorySegment wand = library.newWand();
            try {
                if (input.monitor) {
                    library.setProgressMonitor(wand, call);
                }
                library.setDensity(wand, density);
                boolean ok = read(wand, input, false, call);
                call.check();
                if (!ok || library.getNumberImages(wand) == 0) {
                    logFailure(wand, "read");
                    return null;
                }
                library.setIteratorIndex(wand, 0);

                // "-sample" to twice the size first, it is much faster than "-resize"
                long[] size = fit(library.getWidth(wand), library.getHeight(wand), 2L * maxDimension);
                if (size != null) {
                    ok = library.sample(wand, size[0], size[1]);
                    call.check();
                    if (!ok) {
                        logFailure(wand, "sample");
                        return null;
                    }
                }
                size = fit(library.getWidth(wand), library.getHeight(wand), maxDimension);
                if (size != null) {
                    ok = library.resize(wand, size[0], size[1]);
                    call.check();
                    if (!ok) {
                        logFailure(wand, "resize");
                        return null;
                    }
                }
                ok = library.toSRGB(wand);
                call.check();
                if (!ok) {
                    logFailure(wand, "colorspace");
                    return null;
                }

                long width = library.getWidth(wand);
                long height = library.getHeight(wand);
                boolean alpha = library.hasAlpha(wand);
                long length = width * height * (alpha ? 4 : 3);
                if (width <= 0 || height <= 0 || length > Integer.MAX_VALUE - 16) {
                    logger.debug("Image too large to export: {}x{}", width, height);
                    return null;
                }
                try (Arena arena = Arena.ofConfined()) {
                    MemorySegment pixels = arena.allocate(length);
                    ok = library.exportPixels(wand, width, height, alpha ? "ABGR" : "BGR", pixels);
                    call.check();
                    if (!ok) {
                        logFailure(wand, "export");
                        return null;
                    }
                    return consumer.accept((int) width, (int) height, alpha, pixels);
                }
            } finally {
                library.destroyWand(wand);
            }
        }
    }

    private boolean read(MemorySegment wand, Input input, boolean ping, Call call) {
        HeifDecoder heif = library.getHeifDecoder();
        if (!ping && heif != null && input.blob != null && heif.isHeif(input.blob)) {
            try {
                if (heif.read(library, wand, input.blob, call)) {
                    return true;
                }
                // a sequence: ImageMagick reads it
            } catch (IllegalArgumentException e) {
                logger.debug("HEIF read failed: {}", e.getMessage());
                return false;
            }
        }
        if (input.blob != null) {
            library.setFilename(wand, FIRST_FRAME);
            return ping ? library.pingImageBlob(wand, input.blob)
                    : library.readImageBlob(wand, input.blob) || readPartialTiff(wand, input, call);
        }
        String path = input.file.getAbsolutePath() + FIRST_FRAME;
        return ping ? library.pingImage(wand, path)
                : library.readImage(wand, path) || readPartialTiff(wand, input, call);
    }

    /**
     * Reads what can be decoded of the image if it is a damaged TIFF, which
     * ImageMagick failed to read, see {@link PartialTiffReader}.
     */
    private boolean readPartialTiff(MemorySegment wand, Input input, Call call) {
        PartialTiffReader reader = library.getPartialTiffReader();
        if (reader == null || !call.proceed() || !input.isTiff()) {
            return false;
        }
        if (input.blob != null) {
            return reader.read(library, wand, input.blob, call);
        }
        if (!input.deleteFile) {
            // An error reading a file mapped in memory ends the process: only the
            // temporary copies of large images are mapped
            return false;
        }
        try (Arena arena = Arena.ofConfined(); FileChannel channel = FileChannel.open(input.file.toPath())) {
            return reader.read(library, wand, channel.map(MapMode.READ_ONLY, 0, channel.size(), arena), call);
        } catch (IOException e) {
            logger.debug("Error mapping {}", input.file, e);
            return false;
        }
    }

    private void logFailure(MemorySegment wand, String step) {
        if (logger.isDebugEnabled()) {
            logger.debug("ImageMagick {} failed: {}", step, library.getException(wand));
        }
    }

    /**
     * The size of an image after a geometry like "MAXxMAX>" (fit in MAX x MAX, only
     * if larger), computed like ImageMagick's ParseMetaGeometry(), or null if the
     * size does not change.
     */
    static long[] fit(long width, long height, long max) {
        if (width <= 0 || height <= 0 || (width <= max && height <= max)) {
            return null;
        }
        double scale = Math.min((double) max / (double) width, (double) max / (double) height);
        long newWidth = Math.max((long) Math.floor(scale * width + 0.5), 1);
        long newHeight = Math.max((long) Math.floor(scale * height + 0.5), 1);
        newWidth = Math.min(newWidth, width);
        newHeight = Math.min(newHeight, height);
        if (newWidth == width && newHeight == height) {
            return null;
        }
        return new long[] { newWidth, newHeight };
    }

    /**
     * Builds the BufferedImage ImageIO would decode from the PNG ImageMagick writes
     * for these pixels. Its encoder writes grayscale images as gray PNGs, dropping
     * an alpha channel without transparency, and ImageIO decodes 8 bit gray PNGs as
     * TYPE_BYTE_GRAY and gray PNGs with alpha as a gray+alpha ComponentColorModel.
     * Java treats both as linear gray: getRGB() and some operations brighten them,
     * unlike RGB images with the same pixel values, so these types are kept. Gray
     * images with only multiples of 17 (1, 2 or 4 bit PNGs) and color images are
     * decoded with sRGB colors, the same as returned here, and an alpha channel of
     * a color image is kept as ImageIO does.
     *
     * @param data
     *            pixels in ABGR order if alpha is true, else in BGR order
     */
    static BufferedImage toBufferedImage(byte[] data, int width, int height, boolean alpha) {
        int bands = alpha ? 4 : 3;
        int b = alpha ? 1 : 0;
        boolean gray = true;
        boolean opaque = true;
        boolean fewLevels = true;
        for (int i = 0; i < data.length; i += bands) {
            byte value = data[i + b];
            if (value != data[i + b + 1] || value != data[i + b + 2]) {
                gray = false;
                break;
            }
            if (alpha && data[i] != (byte) 0xFF) {
                opaque = false;
            }
            if ((value & 0xFF) % 17 != 0) {
                fewLevels = false;
            }
        }

        if (gray && alpha && !opaque) {
            ComponentColorModel cm = new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_GRAY), true, false,
                    Transparency.TRANSLUCENT, DataBuffer.TYPE_BYTE);
            WritableRaster raster = cm.createCompatibleWritableRaster(width, height);
            byte[] grayAlpha = ((DataBufferByte) raster.getDataBuffer()).getData();
            for (int i = 0, j = 0; i < data.length; i += 4, j += 2) {
                grayAlpha[j] = data[i + 1];
                grayAlpha[j + 1] = data[i];
            }
            return new BufferedImage(cm, raster, false, null);
        }
        if (gray && !fewLevels) {
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
            byte[] grayData = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
            for (int i = b, j = 0; i < data.length; i += bands, j++) {
                grayData[j] = data[i];
            }
            return image;
        }
        if (gray && alpha) {
            // opaque gray with few levels: no alpha channel, like ImageMagick's PNG
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
            byte[] bgr = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
            for (int i = 0, j = 0; i < data.length; i += 4, j += 3) {
                bgr[j] = data[i + 1];
                bgr[j + 1] = data[i + 2];
                bgr[j + 2] = data[i + 3];
            }
            return image;
        }
        BufferedImage image = new BufferedImage(width, height,
                alpha ? BufferedImage.TYPE_4BYTE_ABGR : BufferedImage.TYPE_3BYTE_BGR);
        byte[] dest = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
        System.arraycopy(data, 0, dest, 0, data.length);
        return image;
    }

    /**
     * Copies a stream to native memory, or to a temporary file if it is larger than
     * {@link #MAX_MEMORY_INPUT}.
     */
    private Input readInput(InputStream in, Long size) throws IOException {
        if (size != null && size > MAX_MEMORY_INPUT) {
            return spool(null, 0, null, 0, in);
        }
        Arena arena = Arena.ofConfined();
        try {
            long capacity = size != null && size > 0 ? size : 1 << 20;
            MemorySegment memory = arena.allocate(capacity);
            byte[] buffer = new byte[64 * 1024];
            long position = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (position + read > memory.byteSize()) {
                    long newCapacity = Math.max(2 * memory.byteSize(), position + read);
                    if (newCapacity > MAX_MEMORY_INPUT) {
                        Input input = spool(memory, position, buffer, read, in);
                        arena.close();
                        return input;
                    }
                    MemorySegment larger = arena.allocate(newCapacity);
                    MemorySegment.copy(memory, 0, larger, 0, position);
                    memory = larger;
                }
                MemorySegment.copy(buffer, 0, memory, JAVA_BYTE, position, read);
                position += read;
            }
            Input input = new Input(arena, memory.asSlice(0, position));
            arena = null;
            return input;
        } finally {
            if (arena != null && arena.scope().isAlive()) {
                arena.close();
            }
        }
    }

    /** Writes what was read and the rest of the stream to a temporary file. */
    private Input spool(MemorySegment memory, long length, byte[] buffer, int bufferLength, InputStream in)
            throws IOException {
        File file = File.createTempFile("magick-input", ".tmp", tempDir);
        try (OutputStream out = new FileOutputStream(file)) {
            if (memory != null) {
                byte[] chunk = new byte[64 * 1024];
                for (long offset = 0; offset < length; offset += chunk.length) {
                    int n = (int) Math.min(chunk.length, length - offset);
                    MemorySegment.copy(memory, JAVA_BYTE, offset, chunk, 0, n);
                    out.write(chunk, 0, n);
                }
            }
            if (buffer != null) {
                out.write(buffer, 0, bufferLength);
            }
            in.transferTo(out);
        } catch (IOException | RuntimeException e) {
            file.delete();
            throw e;
        }
        return new Input(file, true);
    }

    /** An image to give to ImageMagick: native memory or a file. */
    private static final class Input implements AutoCloseable {

        private final Arena arena;
        private final MemorySegment blob;
        private final File file;
        private final boolean deleteFile;
        private final boolean monitor;

        private Input(Arena arena, MemorySegment blob) {
            this.arena = arena;
            this.blob = blob;
            this.file = null;
            this.deleteFile = false;
            this.monitor = !startsWith(blob, QOI_MAGIC);
        }

        private Input(File file, boolean deleteFile) {
            this.arena = null;
            this.blob = null;
            this.file = file;
            this.deleteFile = deleteFile;
            this.monitor = !startsWith(file, QOI_MAGIC);
        }

        private boolean isEmpty() {
            return blob != null ? blob.byteSize() == 0 : file.length() == 0;
        }

        private boolean isTiff() {
            for (byte[] magic : TIFF_MAGICS) {
                if (blob != null ? startsWith(blob, magic) : startsWith(file, magic)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean startsWith(File file, byte[] magic) {
            byte[] start = new byte[magic.length];
            try (InputStream in = new FileInputStream(file)) {
                return in.readNBytes(start, 0, start.length) == start.length && Arrays.equals(start, magic);
            } catch (IOException e) {
                return false;
            }
        }

        private static boolean startsWith(MemorySegment blob, byte[] magic) {
            if (blob.byteSize() < magic.length) {
                return false;
            }
            for (int i = 0; i < magic.length; i++) {
                if (blob.get(JAVA_BYTE, i) != magic[i]) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public void close() {
            if (arena != null) {
                arena.close();
            }
            if (deleteFile) {
                file.delete();
            }
        }
    }
}
