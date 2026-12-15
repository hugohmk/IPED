package iped.utils.imagemagick;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT_UNALIGNED;

import java.awt.Dimension;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import iped.utils.imagemagick.ImageMagickLibrary.Call;

/**
 * Reads HEIF and AVIF images from memory with libheif, the library of
 * ImageMagick's HEIC coder, the same way that coder reads the first frame: it
 * only reads files, so ImageMagick would copy each image given in memory to a
 * temporary file. The pixels are then given to ImageMagick, which does the rest
 * as for other formats.
 * <p>
 * Like the coder: the files libheif recognizes as supported, the primary image,
 * decoded by libheif with its default options (transformations like rotations
 * applied) to 8 bit RGB or RGBA, or 16 bit for deeper images, shifted to use
 * all 16 bits. Image sequences are left to ImageMagick. The deadline of the
 * conversion can also stop the decoding (cancel_decoding option).
 */
final class HeifDecoder {

    private static final Logger logger = LoggerFactory.getLogger(HeifDecoder.class);

    private static final Linker LINKER = Linker.nativeLinker();

    // libheif enums
    private static final int FILETYPE_YES_SUPPORTED = 1;
    private static final int COLORSPACE_RGB = 1;
    private static final int CHROMA_INTERLEAVED_RGB = 10;
    private static final int CHROMA_INTERLEAVED_RGBA = 11;
    private static final int CHROMA_INTERLEAVED_RRGGBB_LE = 14;
    private static final int CHROMA_INTERLEAVED_RRGGBBAA_LE = 15;
    private static final int CHANNEL_INTERLEAVED = 10;

    /** Bytes given to heif_check_filetype(), more than its "ftyp" box needs. */
    private static final int MAGIC_SIZE = 4096;

    private static final StructLayout ERROR = MemoryLayout.structLayout(JAVA_INT.withName("code"),
            JAVA_INT.withName("subcode"), ADDRESS.withName("message"));

    /**
     * Start of heif_decoding_options up to cancel_decoding (version 6 of the
     * structure): its fields after "version" are set only if the library's
     * structure has them.
     */
    private static final StructLayout DECODING_OPTIONS = MemoryLayout.structLayout( //
            JAVA_BYTE.withName("version"), //
            JAVA_BYTE.withName("ignore_transformations"), //
            MemoryLayout.paddingLayout(6), //
            ADDRESS.withName("start_progress"), //
            ADDRESS.withName("on_progress"), //
            ADDRESS.withName("end_progress"), //
            ADDRESS.withName("progress_user_data"), //
            JAVA_BYTE.withName("convert_hdr_to_8bit"), //
            JAVA_BYTE.withName("strict_decoding"), //
            MemoryLayout.paddingLayout(6), //
            ADDRESS.withName("decoder_id"), //
            MemoryLayout.structLayout(JAVA_BYTE, MemoryLayout.paddingLayout(3), JAVA_INT, JAVA_INT, JAVA_BYTE,
                    MemoryLayout.paddingLayout(3)).withName("color_conversion_options"), //
            ADDRESS.withName("cancel_decoding"));
    private static final long USER_DATA_OFFSET = DECODING_OPTIONS
            .byteOffset(MemoryLayout.PathElement.groupElement("progress_user_data"));
    private static final long CANCEL_OFFSET = DECODING_OPTIONS
            .byteOffset(MemoryLayout.PathElement.groupElement("cancel_decoding"));
    private static final int CANCEL_VERSION = 6;

    private final String version;
    private final MethodHandle checkFiletype;
    private final MethodHandle contextAlloc;
    private final MethodHandle contextFree;
    private final MethodHandle readFromMemory;
    /** null before libheif 1.20, which has no sequences. */
    private final MethodHandle hasSequence;
    private final MethodHandle primaryImageId;
    private final MethodHandle imageHandle;
    private final MethodHandle handleRelease;
    private final MethodHandle handleHasAlpha;
    private final MethodHandle handleLumaBits;
    private final MethodHandle handleWidth;
    private final MethodHandle handleHeight;
    private final MethodHandle optionsAlloc;
    private final MethodHandle optionsFree;
    private final MethodHandle decodeImage;
    private final MethodHandle imageWidth;
    private final MethodHandle imageHeight;
    private final MethodHandle planeReadonly;
    private final MethodHandle imageRelease;
    private final MemorySegment cancelDecoding;

    /**
     * Loads libheif: on Windows the DLL of the ImageMagick folder, elsewhere the
     * installed one.
     *
     * @return null if it can't be used
     */
    static HeifDecoder load(Path windowsDir) {
        try {
            SymbolLookup lookup;
            if (windowsDir != null) {
                lookup = SymbolLookup.libraryLookup(windowsDir.resolve("CORE_RL_heif_.dll"), Arena.global());
            } else {
                lookup = SymbolLookup.libraryLookup("libheif.so.1", Arena.global());
            }
            HeifDecoder decoder = new HeifDecoder(lookup);
            logger.info("HEIF images read from memory with libheif {}", decoder.version);
            return decoder;
        } catch (Throwable t) {
            logger.info("HEIF images read by ImageMagick, through a temporary file: {}", t.toString());
            return null;
        }
    }

    private HeifDecoder(SymbolLookup lookup) throws Throwable {
        MethodHandle getVersion = function(lookup, "heif_get_version", FunctionDescriptor.of(ADDRESS));
        version = ((MemorySegment) getVersion.invokeExact()).reinterpret(64).getString(0);
        checkFiletype = function(lookup, "heif_check_filetype", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        contextAlloc = function(lookup, "heif_context_alloc", FunctionDescriptor.of(ADDRESS));
        contextFree = function(lookup, "heif_context_free", FunctionDescriptor.ofVoid(ADDRESS));
        readFromMemory = function(lookup, "heif_context_read_from_memory_without_copy",
                FunctionDescriptor.of(ERROR, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
        // An ImageMagick built with an older libheif reads the primary image too
        hasSequence = lookup.find("heif_context_has_sequence")
                .map(symbol -> LINKER.downcallHandle(symbol, FunctionDescriptor.of(JAVA_INT, ADDRESS))).orElse(null);
        primaryImageId = function(lookup, "heif_context_get_primary_image_ID",
                FunctionDescriptor.of(ERROR, ADDRESS, ADDRESS));
        imageHandle = function(lookup, "heif_context_get_image_handle",
                FunctionDescriptor.of(ERROR, ADDRESS, JAVA_INT, ADDRESS));
        handleRelease = function(lookup, "heif_image_handle_release", FunctionDescriptor.ofVoid(ADDRESS));
        handleHasAlpha = function(lookup, "heif_image_handle_has_alpha_channel",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        handleLumaBits = function(lookup, "heif_image_handle_get_luma_bits_per_pixel",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));
        handleWidth = function(lookup, "heif_image_handle_get_width", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        handleHeight = function(lookup, "heif_image_handle_get_height", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        optionsAlloc = function(lookup, "heif_decoding_options_alloc", FunctionDescriptor.of(ADDRESS));
        optionsFree = function(lookup, "heif_decoding_options_free", FunctionDescriptor.ofVoid(ADDRESS));
        decodeImage = function(lookup, "heif_decode_image",
                FunctionDescriptor.of(ERROR, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS));
        imageWidth = function(lookup, "heif_image_get_width", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        imageHeight = function(lookup, "heif_image_get_height", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        planeReadonly = function(lookup, "heif_image_get_plane_readonly",
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS));
        imageRelease = function(lookup, "heif_image_release", FunctionDescriptor.ofVoid(ADDRESS));
        MethodHandle cancel = MethodHandles.lookup().findStatic(HeifDecoder.class, "cancel",
                MethodType.methodType(int.class, MemorySegment.class));
        cancelDecoding = LINKER.upcallStub(cancel, FunctionDescriptor.of(JAVA_INT, ADDRESS), Arena.global());
    }

    String getVersion() {
        return version;
    }

    private static MethodHandle function(SymbolLookup lookup, String name, FunctionDescriptor descriptor) {
        MemorySegment symbol = lookup.find(name)
                .orElseThrow(() -> new UnsatisfiedLinkError("libheif function not found: " + name));
        return LINKER.downcallHandle(symbol, descriptor);
    }

    /** cancel_decoding of libheif: 1 stops the decoding. It must never throw. */
    private static int cancel(MemorySegment userData) {
        try {
            return ImageMagickLibrary.shouldCancel(userData.address()) ? 1 : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Whether ImageMagick would read the blob with its HEIC coder. */
    boolean isHeif(MemorySegment blob) {
        if (blob.byteSize() < 12) {
            return false;
        }
        try {
            int length = (int) Math.min(blob.byteSize(), MAGIC_SIZE);
            return (int) checkFiletype.invokeExact(blob, length) == FILETYPE_YES_SUPPORTED;
        } catch (Throwable t) {
            throw ImageMagickLibrary.rethrow(t);
        }
    }

    private static boolean failed(MemorySegment error) {
        return error.get(JAVA_INT, 0) != 0;
    }

    private static String message(MemorySegment error) {
        MemorySegment message = error.get(ADDRESS, 8);
        return error.get(JAVA_INT, 0) + "." + error.get(JAVA_INT, 4) + " "
                + (message.equals(MemorySegment.NULL) ? "" : message.reinterpret(1024).getString(0));
    }

    /** The primary image of a HEIF context, or why it can't be read. */
    private final class Primary implements AutoCloseable {

        private final MemorySegment context;
        private MemorySegment handle = MemorySegment.NULL;
        private String problem;

        private Primary(Arena arena, MemorySegment blob) throws Throwable {
            context = (MemorySegment) contextAlloc.invokeExact();
            if (context.equals(MemorySegment.NULL)) {
                throw new OutOfMemoryError("heif_context_alloc failed");
            }
            MemorySegment error = (MemorySegment) readFromMemory.invokeExact((SegmentAllocator) arena, context, blob,
                    blob.byteSize(), MemorySegment.NULL);
            if (failed(error)) {
                problem = message(error);
                return;
            }
            if (hasSequence != null && (int) hasSequence.invokeExact(context) != 0) {
                // ImageMagick may read the frames of the sequence instead
                problem = "sequence";
                return;
            }
            MemorySegment id = arena.allocate(JAVA_INT);
            error = (MemorySegment) primaryImageId.invokeExact((SegmentAllocator) arena, context, id);
            if (failed(error)) {
                problem = message(error);
                return;
            }
            MemorySegment handlePointer = arena.allocate(ADDRESS);
            error = (MemorySegment) imageHandle.invokeExact((SegmentAllocator) arena, context, id.get(JAVA_INT, 0),
                    handlePointer);
            if (failed(error)) {
                problem = message(error);
                return;
            }
            handle = handlePointer.get(ADDRESS, 0);
        }

        @Override
        public void close() {
            try {
                if (!handle.equals(MemorySegment.NULL)) {
                    handleRelease.invokeExact(handle);
                }
                contextFree.invokeExact(context);
            } catch (Throwable t) {
                throw ImageMagickLibrary.rethrow(t);
            }
        }
    }

    /**
     * The size of the primary image, as ImageMagick's ping gives it, or null if it
     * is a sequence: then ImageMagick reads it.
     *
     * @throws IllegalArgumentException
     *             if libheif can't read it
     */
    Dimension ping(MemorySegment blob) {
        try (Arena arena = Arena.ofConfined(); Primary primary = new Primary(arena, blob)) {
            if ("sequence".equals(primary.problem)) {
                return null;
            }
            if (primary.problem != null) {
                throw new IllegalArgumentException("libheif: " + primary.problem);
            }
            return new Dimension((int) handleWidth.invokeExact(primary.handle),
                    (int) handleHeight.invokeExact(primary.handle));
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw ImageMagickLibrary.rethrow(t);
        }
    }

    /**
     * Decodes the primary image and adds it to the wand, like ImageMagick reading
     * the first frame of the blob.
     *
     * @return false if it is a sequence: then ImageMagick reads it
     * @throws IllegalArgumentException
     *             if libheif can't read it, or the decoding was cancelled (see
     *             {@link Call#check()})
     */
    boolean read(ImageMagickLibrary library, MemorySegment wand, MemorySegment blob, Call call) {
        try (Arena arena = Arena.ofConfined(); Primary primary = new Primary(arena, blob)) {
            if ("sequence".equals(primary.problem)) {
                return false;
            }
            if (primary.problem != null) {
                throw new IllegalArgumentException("libheif: " + primary.problem);
            }
            boolean alpha = (int) handleHasAlpha.invokeExact(primary.handle) != 0;
            int bits = (int) handleLumaBits.invokeExact(primary.handle);
            int depth = bits != -1 ? bits : 8;
            boolean deep = depth > 8;
            int chroma = alpha ? (deep ? CHROMA_INTERLEAVED_RRGGBBAA_LE : CHROMA_INTERLEAVED_RGBA)
                    : (deep ? CHROMA_INTERLEAVED_RRGGBB_LE : CHROMA_INTERLEAVED_RGB);

            MemorySegment options = (MemorySegment) optionsAlloc.invokeExact();
            MemorySegment imagePointer = arena.allocate(ADDRESS);
            MemorySegment error;
            try {
                MemorySegment fields = options.reinterpret(DECODING_OPTIONS.byteSize());
                if (fields.get(JAVA_BYTE, 0) >= CANCEL_VERSION) {
                    fields.set(ADDRESS, USER_DATA_OFFSET, MemorySegment.ofAddress(call.getId()));
                    fields.set(ADDRESS, CANCEL_OFFSET, cancelDecoding);
                }
                error = (MemorySegment) decodeImage.invokeExact((SegmentAllocator) arena, primary.handle, imagePointer,
                        COLORSPACE_RGB, chroma, options);
            } finally {
                optionsFree.invokeExact(options);
            }
            if (failed(error)) {
                throw new IllegalArgumentException("libheif: " + message(error));
            }
            MemorySegment image = imagePointer.get(ADDRESS, 0);
            try {
                int width = (int) imageWidth.invokeExact(image, CHANNEL_INTERLEAVED);
                int height = (int) imageHeight.invokeExact(image, CHANNEL_INTERLEAVED);
                MemorySegment stridePointer = arena.allocate(JAVA_INT);
                MemorySegment plane = (MemorySegment) planeReadonly.invokeExact(image, CHANNEL_INTERLEAVED,
                        stridePointer);
                if (width <= 0 || height <= 0 || plane.equals(MemorySegment.NULL)) {
                    throw new IllegalArgumentException("libheif: no pixels");
                }
                long stride = stridePointer.get(JAVA_INT, 0);
                int channels = alpha ? 4 : 3;
                long rowBytes = (long) width * channels * (deep ? 2 : 1);
                plane = plane.reinterpret(stride * (height - 1) + rowBytes);
                MemorySegment pixels;
                if (!deep && stride == rowBytes) {
                    pixels = plane;
                } else {
                    pixels = arena.allocate(rowBytes * height);
                    if (!deep) {
                        for (int y = 0; y < height; y++) {
                            MemorySegment.copy(plane, y * stride, pixels, y * rowBytes, rowBytes);
                        }
                    } else {
                        // like the coder: shifted to use all 16 bits
                        int shift = 16 - depth;
                        long samples = (long) width * channels;
                        for (int y = 0; y < height; y++) {
                            long from = y * stride;
                            long to = y * rowBytes;
                            for (long i = 0; i < samples; i++) {
                                short sample = plane.get(JAVA_SHORT_UNALIGNED, from + 2 * i);
                                pixels.set(JAVA_SHORT_UNALIGNED, to + 2 * i, (short) (sample << shift));
                            }
                        }
                    }
                }
                if (!library.constituteImage(wand, width, height, alpha ? "RGBA" : "RGB", deep, pixels)) {
                    throw new IllegalArgumentException("ImageMagick: " + library.getException(wand));
                }
                return true;
            } finally {
                imageRelease.invokeExact(image);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw ImageMagickLibrary.rethrow(t);
        }
    }
}
