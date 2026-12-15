package iped.utils.imagemagick;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;

import org.junit.Test;

/** Tests of the parts of ImageMagickConverter that do not need ImageMagick. */
public class ImageMagickConverterTest {

    @Test
    public void testFitLikeImageMagickGeometry() {
        // not larger: unchanged
        assertNull(ImageMagickConverter.fit(512, 512, 512));
        assertNull(ImageMagickConverter.fit(100, 30, 512));
        // sizes of "-sample 512x512> -resize 256x256>" computed by ImageMagick
        assertArrayEquals(new long[] { 384, 512 }, ImageMagickConverter.fit(3024, 4032, 512));
        assertArrayEquals(new long[] { 192, 256 }, ImageMagickConverter.fit(384, 512, 256));
        assertArrayEquals(new long[] { 512, 288 }, ImageMagickConverter.fit(5333, 3000, 512));
        assertArrayEquals(new long[] { 256, 144 }, ImageMagickConverter.fit(512, 288, 256));
        assertNull(ImageMagickConverter.fit(500, 342, 512));
        assertArrayEquals(new long[] { 256, 175 }, ImageMagickConverter.fit(500, 342, 256));
        assertArrayEquals(new long[] { 512, 175 }, ImageMagickConverter.fit(639, 218, 512));
        assertArrayEquals(new long[] { 256, 88 }, ImageMagickConverter.fit(512, 175, 256));
        // rounding to the nearest pixel, at least one
        assertArrayEquals(new long[] { 51, 512 }, ImageMagickConverter.fit(100, 1000, 512));
        assertArrayEquals(new long[] { 256, 1 }, ImageMagickConverter.fit(10000, 1, 256));
    }

    private static byte[] pixels(boolean alpha, int[]... values) {
        int bands = alpha ? 4 : 3;
        byte[] data = new byte[values.length * bands];
        for (int i = 0; i < values.length; i++) {
            for (int j = 0; j < bands; j++) {
                data[i * bands + j] = (byte) values[i][j];
            }
        }
        return data;
    }

    private static boolean isLinearGray(BufferedImage image) {
        return image.getColorModel().getColorSpace().getType() == ColorSpace.TYPE_GRAY;
    }

    @Test
    public void testGrayImagesKeepTheTypesImageIODecodes() {
        // gray levels that need 8 bits: TYPE_BYTE_GRAY, as ImageIO decodes a gray PNG
        BufferedImage image = ImageMagickConverter
                .toBufferedImage(pixels(false, new int[] { 100, 100, 100 }, new int[] { 3, 3, 3 }), 2, 1, false);
        assertEquals(BufferedImage.TYPE_BYTE_GRAY, image.getType());
        assertEquals(100, image.getRaster().getSample(0, 0, 0));
        assertEquals(3, image.getRaster().getSample(1, 0, 0));

        // an opaque alpha channel is dropped from gray images
        image = ImageMagickConverter.toBufferedImage(
                pixels(true, new int[] { 255, 100, 100, 100 }, new int[] { 255, 3, 3, 3 }), 2, 1, true);
        assertEquals(BufferedImage.TYPE_BYTE_GRAY, image.getType());

        // gray with transparency: gray+alpha, like a PNG of color type 4
        image = ImageMagickConverter.toBufferedImage(
                pixels(true, new int[] { 128, 100, 100, 100 }, new int[] { 255, 3, 3, 3 }), 2, 1, true);
        assertTrue(isLinearGray(image));
        assertTrue(image.getColorModel().hasAlpha());
        assertEquals(2, image.getRaster().getNumBands());
        assertEquals(100, image.getRaster().getSample(0, 0, 0));
        assertEquals(128, image.getRaster().getSample(0, 0, 1));

        // multiples of 17 (1, 2 or 4 bit gray PNGs, decoded with an sRGB palette)
        image = ImageMagickConverter.toBufferedImage(
                pixels(false, new int[] { 0, 0, 0 }, new int[] { 255, 255, 255 }, new int[] { 102, 102, 102 }), 3, 1,
                false);
        assertEquals(BufferedImage.TYPE_3BYTE_BGR, image.getType());
        assertEquals(0xFF666666, image.getRGB(2, 0));
        image = ImageMagickConverter.toBufferedImage(
                pixels(true, new int[] { 255, 0, 0, 0 }, new int[] { 255, 255, 255, 255 }), 2, 1, true);
        assertEquals(BufferedImage.TYPE_3BYTE_BGR, image.getType());
        assertEquals(0xFFFFFFFF, image.getRGB(1, 0));
    }

    @Test
    public void testColorImages() {
        // pixels in BGR order
        BufferedImage image = ImageMagickConverter
                .toBufferedImage(pixels(false, new int[] { 1, 2, 3 }, new int[] { 3, 3, 3 }), 2, 1, false);
        assertEquals(BufferedImage.TYPE_3BYTE_BGR, image.getType());
        assertEquals(0xFF030201, image.getRGB(0, 0));

        // ABGR, the alpha channel of a color image is kept even if opaque
        image = ImageMagickConverter.toBufferedImage(pixels(true, new int[] { 255, 1, 2, 3 }, new int[] { 0, 3, 3, 3 }),
                2, 1, true);
        assertEquals(BufferedImage.TYPE_4BYTE_ABGR, image.getType());
        assertEquals(0xFF030201, image.getRGB(0, 0));
        assertEquals(0x00030303, image.getRGB(1, 0));
    }
}
