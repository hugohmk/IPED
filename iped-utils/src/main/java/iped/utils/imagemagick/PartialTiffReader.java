package iped.utils.imagemagick;

import static iped.utils.imagemagick.ImageMagickLibrary.function;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemoryLayout.PathElement;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import iped.utils.imagemagick.ImageMagickLibrary.Call;

/**
 * Reads what can be decoded of the first page of a damaged TIFF image, like a
 * scan that was cut off. The part that is missing is black.
 * <p>
 * Since 7.1.2-36 ImageMagick discards an image if there was any error reading
 * it, because some of its decoders do not clear the memory of the image, whose
 * missing part could show what was there before (GHSA-rm4h-gcc3-55wx). The TIFF
 * decoder clears it first. So, only for TIFF and only after ImageMagick failed
 * to read the image, that decoder is called here directly, as ImageMagick does
 * before it looks at the errors.
 */
final class PartialTiffReader {

    private static final Logger logger = LoggerFactory.getLogger(PartialTiffReader.class);

    // MagickBooleanType
    private static final int MAGICK_TRUE = 1;

    // ExceptionType
    private static final int CORRUPT_IMAGE_ERROR = 425;
    private static final int CODER_ERROR = 450;

    /** Start of the public structure ImageInfo, the same in all ImageMagick 7. */
    private static final StructLayout IMAGE_INFO = MemoryLayout.structLayout( //
            JAVA_INT.withName("compression"), //
            JAVA_INT.withName("orientation"), //
            JAVA_INT.withName("temporary"), //
            JAVA_INT.withName("adjoin"), //
            JAVA_INT.withName("affirm"), //
            JAVA_INT.withName("antialias"), //
            ADDRESS.withName("size"), //
            ADDRESS.withName("extract"), //
            ADDRESS.withName("page"), //
            ADDRESS.withName("scenes"), //
            JAVA_LONG.withName("scene"), //
            JAVA_LONG.withName("number_scenes"));
    private static final long ADJOIN_OFFSET = IMAGE_INFO.byteOffset(PathElement.groupElement("adjoin"));
    private static final long ANTIALIAS_OFFSET = IMAGE_INFO.byteOffset(PathElement.groupElement("antialias"));
    private static final long NUMBER_SCENES_OFFSET = IMAGE_INFO.byteOffset(PathElement.groupElement("number_scenes"));

    private final MemorySegment progressMonitor;

    private final MethodHandle acquireExceptionInfo;
    private final MethodHandle destroyExceptionInfo;
    private final MethodHandle acquireImageInfo;
    private final MethodHandle destroyImageInfo;
    private final MethodHandle setImageInfoBlob;
    private final MethodHandle setImageInfoProgressMonitor;
    private final MethodHandle getMagickInfo;
    private final MethodHandle getImageDecoder;
    /** Calls the decoder given as first argument. */
    private final MethodHandle decodeImage;
    private final MethodHandle destroyImageList;
    private final MethodHandle newMagickWandFromImage;
    private final MethodHandle magickAddImage;
    private final MethodHandle magickGetExceptionType;

    /**
     * @param wandLookup
     *            functions of MagickWand, already initialized
     * @param coreLookup
     *            functions of MagickCore
     * @param progressMonitor
     *            stops ImageMagick when the {@link Call} of its id must stop
     * @return null if it can't be used with this ImageMagick
     */
    static PartialTiffReader load(SymbolLookup wandLookup, SymbolLookup coreLookup, MemorySegment progressMonitor) {
        try {
            return new PartialTiffReader(wandLookup, coreLookup, progressMonitor);
        } catch (Throwable t) {
            logger.info("Damaged TIFF images will not be read in part: {}", t.toString());
            return null;
        }
    }

    private PartialTiffReader(SymbolLookup wandLookup, SymbolLookup coreLookup, MemorySegment progressMonitor)
            throws Throwable {
        this.progressMonitor = progressMonitor;
        acquireExceptionInfo = function(coreLookup, "AcquireExceptionInfo", FunctionDescriptor.of(ADDRESS));
        destroyExceptionInfo = function(coreLookup, "DestroyExceptionInfo", FunctionDescriptor.of(ADDRESS, ADDRESS));
        acquireImageInfo = function(coreLookup, "AcquireImageInfo", FunctionDescriptor.of(ADDRESS));
        destroyImageInfo = function(coreLookup, "DestroyImageInfo", FunctionDescriptor.of(ADDRESS, ADDRESS));
        setImageInfoBlob = function(coreLookup, "SetImageInfoBlob",
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_LONG));
        setImageInfoProgressMonitor = function(coreLookup, "SetImageInfoProgressMonitor",
                FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        getMagickInfo = function(coreLookup, "GetMagickInfo", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
        getImageDecoder = function(coreLookup, "GetImageDecoder", FunctionDescriptor.of(ADDRESS, ADDRESS));
        decodeImage = Linker.nativeLinker().downcallHandle(FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
        destroyImageList = function(coreLookup, "DestroyImageList", FunctionDescriptor.of(ADDRESS, ADDRESS));
        newMagickWandFromImage = function(wandLookup, "NewMagickWandFromImage",
                FunctionDescriptor.of(ADDRESS, ADDRESS));
        magickAddImage = function(wandLookup, "MagickAddImage", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
        magickGetExceptionType = function(wandLookup, "MagickGetExceptionType",
                FunctionDescriptor.of(JAVA_INT, ADDRESS));

        // The field set in it must be where it is expected: these have known values
        MemorySegment info = (MemorySegment) acquireImageInfo.invokeExact();
        MemorySegment fields = info.reinterpret(IMAGE_INFO.byteSize());
        boolean known = fields.get(JAVA_INT, ADJOIN_OFFSET) == MAGICK_TRUE
                && fields.get(JAVA_INT, ANTIALIAS_OFFSET) == MAGICK_TRUE
                && fields.get(JAVA_LONG, NUMBER_SCENES_OFFSET) == 0;
        MemorySegment ignored = (MemorySegment) destroyImageInfo.invokeExact(info);
        if (!known) {
            throw new IllegalStateException("unknown ImageInfo structure");
        }
    }

    /**
     * Adds to the wand what can be decoded of a TIFF image.
     *
     * @param wand
     *            the one ImageMagick failed to read the image into
     * @param call
     *            the conversion, whose deadline also stops this decoding
     * @return false if nothing could be decoded, or if the reading did not fail for
     *         an error in the image, e.g. if the configuration of ImageMagick does
     *         not allow it
     */
    boolean read(ImageMagickLibrary library, MemorySegment wand, MemorySegment blob, Call call) {
        try (Arena arena = Arena.ofConfined()) {
            int error = (int) magickGetExceptionType.invokeExact(wand);
            if (error != CODER_ERROR && error != CORRUPT_IMAGE_ERROR) {
                return false;
            }
            MemorySegment exception = (MemorySegment) acquireExceptionInfo.invokeExact();
            MemorySegment info = (MemorySegment) acquireImageInfo.invokeExact();
            MemorySegment image = MemorySegment.NULL;
            try {
                MemorySegment format = (MemorySegment) getMagickInfo.invokeExact(arena.allocateFrom("TIFF"),
                        exception);
                if (format.equals(MemorySegment.NULL)) {
                    return false;
                }
                MemorySegment decoder = (MemorySegment) getImageDecoder.invokeExact(format);
                if (decoder.equals(MemorySegment.NULL)) {
                    return false;
                }
                // Only the first page
                info.reinterpret(IMAGE_INFO.byteSize()).set(JAVA_LONG, NUMBER_SCENES_OFFSET, 1);
                setImageInfoBlob.invokeExact(info, blob, blob.byteSize());
                MemorySegment previous = (MemorySegment) setImageInfoProgressMonitor.invokeExact(info, progressMonitor,
                        MemorySegment.ofAddress(call.getId()));
                image = (MemorySegment) decodeImage.invokeExact(decoder, info, exception);
                if (image.equals(MemorySegment.NULL)) {
                    return false;
                }
                MemorySegment partial = (MemorySegment) newMagickWandFromImage.invokeExact(image);
                try {
                    return (int) magickAddImage.invokeExact(wand, partial) == MAGICK_TRUE;
                } finally {
                    library.destroyWand(partial);
                }
            } finally {
                if (!image.equals(MemorySegment.NULL)) {
                    MemorySegment noImage = (MemorySegment) destroyImageList.invokeExact(image);
                }
                MemorySegment noInfo = (MemorySegment) destroyImageInfo.invokeExact(info);
                MemorySegment noException = (MemorySegment) destroyExceptionInfo.invokeExact(exception);
            }
        } catch (Throwable t) {
            throw ImageMagickLibrary.rethrow(t);
        }
    }
}
