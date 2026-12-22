/*
 * Copyright 2012-2014, Luis Filipe da Cruz Nassif
 * 
 * This file is part of Indexador e Processador de Evidências Digitais (IPED).
 *
 * IPED is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * IPED is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with IPED.  If not, see <http://www.gnu.org/licenses/>.
 */
package iped.parsers.util;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;

import javax.imageio.ImageIO;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.DefaultResourceCache;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.tika.exception.TikaException;
import org.icepdf.core.pobjects.Document;
import org.icepdf.core.pobjects.PDimension;
import org.icepdf.core.pobjects.Page;
import org.icepdf.core.util.GraphicsRenderingHints;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Classe utilitária para converter páginas de arquivos PDF para arquivos de
 * imagem.
 * 
 * @author Nassif
 *
 */
public class PDFToImage implements Closeable {
    private static Logger LOGGER = LoggerFactory.getLogger(PDFToImage.class);

    private static float RESOLUTION_SCALE_RATIO = 72f;
    private static String PDFBOX = "pdfbox"; //$NON-NLS-1$
    private static String ICEPDF = "icepdf"; //$NON-NLS-1$
    public static String EXT = "png"; //$NON-NLS-1$

    public static final String PDFLIB_PROP = "pdfToImg.pdfLib"; //$NON-NLS-1$
    public static final String RESOLUTION_PROP = "pdfToImg.resolution"; //$NON-NLS-1$
    public static final String EXTERNAL_CONV_PROP = "pdfToImg.externalConv"; //$NON-NLS-1$
    public static final String EXTERNAL_CONV_MAXMEM_PROP = "pdfToImg.maxMem"; //$NON-NLS-1$
    public static final String EXTERNAL_CONV_MAX_WORKERS_PROP = "pdfToImg.maxWorkers";
    public static final String EXTERNAL_CONV_IDLE_TIMEOUT_PROP = "pdfToImg.idleTimeout";

    private String PDFLIB = System.getProperty(PDFLIB_PROP, PDFBOX);
    private int RESOLUTION = Integer.valueOf(System.getProperty(RESOLUTION_PROP, "250")); //$NON-NLS-1$
    private boolean externalConversion = Boolean.valueOf(System.getProperty(EXTERNAL_CONV_PROP, "false")); //$NON-NLS-1$

    private int numPages;
    private int IMAGETYPE = BufferedImage.TYPE_BYTE_GRAY;

    private File input;

    private PDDocument document = null;
    private PDFRenderer pdfRenderer;

    private Document iceDoc;
    private float rotation = 0f;

    static {
        String javaVer = System.getProperty("java.version"); //$NON-NLS-1$
        if (javaVer.startsWith("1.8.0")) { //$NON-NLS-1$
            int idx = javaVer.indexOf("_"); //$NON-NLS-1$
            if (idx > 0 && Integer.valueOf(javaVer.substring(idx + 1)) < 191)
                System.setProperty("sun.java2d.cmm", "sun.java2d.cmm.kcms.KcmsServiceProvider"); //$NON-NLS-1$ //$NON-NLS-2$
        }
        // Faster rendering in some cases with a lot of images per page
        System.setProperty("org.apache.pdfbox.rendering.UsePureJavaCMYKConversion", "true"); //$NON-NLS-1$ //$NON-NLS-2$
    }

    public static class NoResourceCache extends DefaultResourceCache {
        @Override
        public void put(COSObject indirect, PDXObject xobject) {
            // do not cache images to prevent OutOfMemory
        }
    }

    public PDFToImage() {
    }

    // converter of a worker process
    PDFToImage(String pdfLib, int resolution) {
        PDFLIB = pdfLib;
        RESOLUTION = resolution;
        externalConversion = false;
    }

    public int getNumPages() {
        return numPages;
    }

    public void load(File pdfFile) throws TikaException, IOException {
        input = pdfFile;
        try {
            if (PDFLIB.equals(PDFBOX)) {
                document = Loader.loadPDF(pdfFile, MemoryUsageSetting.setupMixed(10000000).streamCache);
                document.setResourceCache(new NoResourceCache());
                pdfRenderer = new PDFRenderer(document);
                pdfRenderer.setSubsamplingAllowed(true);
                numPages = document.getNumberOfPages();

            } else {
                iceDoc = new Document();
                iceDoc.setUrl(pdfFile.toURI().toURL());
                numPages = iceDoc.getNumberOfPages();
            }

        } catch (Exception e) {
            if (document != null)
                document.close();
            if (iceDoc != null)
                iceDoc.dispose();

            throw new TikaException("Error loading PDF", e); //$NON-NLS-1$
        }

    }

    @Override
    public void close() throws IOException {
        if (externalConversion && input != null) {
            PDFToImageWorkerPool.unloadFile(input);
        }
        if (document != null)
            document.close();
        if (iceDoc != null)
            iceDoc.dispose();
    }

    /**
     * A converter that renders the pages in the calling process with the given
     * library and resolution, whatever the system properties say: what a Tesseract
     * helper uses, as the workers do.
     */
    public static PDFToImage forRendering(String pdfLibrary, int resolution) {
        return new PDFToImage(pdfLibrary, resolution);
    }

    /**
     * Whether the pages are converted in another process, into image files (see
     * {@link #convert(int, File)}), instead of {@link #render(int)}.
     */
    public boolean isExternalConversion() {
        return externalConversion;
    }

    /** The library that renders the pages: pdfbox or icepdf. */
    public String getPdfLibrary() {
        return PDFLIB;
    }

    /** The resolution of the images of the pages, in dpi. */
    public int getResolution() {
        return RESOLUTION;
    }

    /** The most heap of a process that converts pages, e.g. "512M". */
    public String getExternalConversionMaxMemory() {
        return System.getProperty(EXTERNAL_CONV_MAXMEM_PROP, "512M");
    }

    /**
     * Renders a page in this process, like {@link #render(int)}.
     *
     * @return the image of the page (8 bit gray)
     * @throws IOException
     *             if the page could not be rendered (the libraries may also throw
     *             runtime exceptions)
     */
    public BufferedImage renderPage(int page) throws IOException {
        if (PDFLIB.equals(PDFBOX)) {
            return pdfRenderer.renderImageWithDPI(page, RESOLUTION, ImageType.GRAY);

        } else {
            float scale = RESOLUTION / RESOLUTION_SCALE_RATIO;
            // BufferedImage buffImage = (BufferedImage) iceDoc.getPageImage(page,
            // GraphicsRenderingHints.SCREEN, Page.BOUNDARY_CROPBOX, rotation, scale);
            PDimension pd = iceDoc.getPageDimension(page, rotation);
            int w = (int) (pd.getWidth() * scale);
            int h = (int) (pd.getHeight() * scale);
            BufferedImage buffImage = new BufferedImage(w, h, IMAGETYPE);
            Graphics2D g = buffImage.createGraphics();
            try {
                iceDoc.paintPage(page, g, GraphicsRenderingHints.PRINT, Page.BOUNDARY_CROPBOX, rotation, scale);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException(e.getMessage());
            } finally {
                g.dispose();
            }
            return buffImage;
        }
    }

    /**
     * Renders a page in this process, like {@link #convert(int, File)} does when
     * the conversion is not external, without writing it to a file.
     *
     * @return the image of the page (8 bit gray), or null if it could not be
     *         rendered (logged)
     */
    public BufferedImage render(int page) {
        try {
            return renderPage(page);
        } catch (Exception e) {
            LOGGER.warn("{} error creating image of page {} of {}: {}", Thread.currentThread().getName(), page,
                    input.getAbsolutePath(), e.toString());
            return null;
        }
    }

    public boolean convert(int page, File output) throws TikaException {

        boolean success = false;
        try {
            if (!externalConversion) {
                BufferedImage buffImage = renderPage(page);
                success = ImageIO.write(buffImage, EXT, output);
                if (!success)
                    throw new IOException("Error: no writer found for image format '" + EXT + "'"); //$NON-NLS-1$ //$NON-NLS-2$

            } else {
                try {
                    success = PDFToImageWorkerPool.get().convert(input, PDFLIB, RESOLUTION, page, output);
                    if (!success)
                        throw new IOException("External PDF to IMG conversion failed.");

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new TikaException(this.getClass().getSimpleName() + " interrupted", e); //$NON-NLS-1$
                }
            }

        } catch (TikaException e) {
            throw e;

        } catch (Exception e) {
            LOGGER.warn("{} error creating image of page {} of {}: {}", Thread.currentThread().getName(), page, //$NON-NLS-1$
                    input.getAbsolutePath(), e.toString());
        }
        return success;

    }
}