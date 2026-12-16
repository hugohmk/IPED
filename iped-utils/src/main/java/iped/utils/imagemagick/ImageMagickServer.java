package iped.utils.imagemagick;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.awt.Dimension;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;

import iped.utils.ChildProcessArgs;

/**
 * Main class of the helper processes started by {@link ImageMagickHelper}: they
 * convert images with the ImageMagick library for IPED, one at a time, so a
 * crash or a hang of ImageMagick (or of a library it uses) ends a helper, not
 * IPED, which starts another one.
 * <p>
 * Protocol, on the standard input and output (DataInput/DataOutput):
 * <ul>
 * <li>start: MAGIC, PROTOCOL_VERSION, READY and the ImageMagick version, or
 * ERROR and the reason;</li>
 * <li>CMD_CONVERT: threads, maximum dimension, density, timeout (ms), size of
 * the input (-1 if unknown), input; answer: OK with width, height, alpha and
 * the pixels (ABGR or BGR), NONE if ImageMagick could not read it, TIMEOUT, or
 * ERROR and a message;</li>
 * <li>CMD_PING: timeout, size, input; answer: OK with width and height, NONE,
 * TIMEOUT or ERROR;</li>
 * <li>input: INPUT_FILE and a path, or INPUT_BLOB and chunks of bytes, each one
 * an int length and the bytes, ending with a length of 0.</li>
 * </ul>
 * The helper ends when its standard input ends, or when the process that
 * started it ends, even if it is busy (killed IPED, hung library).
 */
public final class ImageMagickServer {

    static final int MAGIC = 0x494d4748;
    static final int PROTOCOL_VERSION = 1;

    static final byte CMD_CONVERT = 1;
    static final byte CMD_PING = 2;
    static final byte CMD_EXIT = 3;
    /** Test commands, only if {@link #TEST_PROP} is true. */
    static final byte CMD_TEST_CRASH = 100;
    static final byte CMD_TEST_HANG = 101;

    static final byte INPUT_FILE = 1;
    static final byte INPUT_BLOB = 2;

    static final byte READY = 1;
    static final byte OK = 2;
    static final byte NONE = 3;
    static final byte TIMEOUT = 4;
    static final byte ERROR = 5;

    /** Settings given by IPED, see {@link ImageMagickLibrary#get}. */
    static final String DIR_PROP = "iped.imagemagick.dir";
    static final String AREA_PROP = "iped.imagemagick.area";
    static final String TEMP_PROP = "iped.imagemagick.temp";
    static final String TEST_PROP = "iped.imagemagick.testCommands";

    private ImageMagickServer() {
    }

    public static void main(String[] args) {
        // A helper hung in a library would not see its input end
        ProcessHandle.current().parent()
                .ifPresent(parent -> parent.onExit().thenRun(() -> Runtime.getRuntime().halt(3)));
        ChildProcessArgs.decodeSystemProperties(DIR_PROP, TEMP_PROP);
        // The standard output carries the protocol: what is printed goes to the
        // standard error, which IPED logs
        DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1 << 16));
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.err), true));
        DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(FileDescriptor.in), 1 << 16));
        int exitCode = 0;
        try {
            out.writeInt(MAGIC);
            out.writeInt(PROTOCOL_VERSION);
            String dir = System.getProperty(DIR_PROP, "");
            String temp = System.getProperty(TEMP_PROP, "");
            File tempDir = temp.isEmpty() ? null : new File(temp);
            ImageMagickLibrary library = ImageMagickLibrary.get(dir.isEmpty() ? null : new File(dir),
                    Long.getLong(AREA_PROP, 0), tempDir);
            if (library == null) {
                out.writeByte(ERROR);
                String reason = ImageMagickLibrary.getLoadError();
                writeString(out, reason != null ? reason : "ImageMagick library not found");
                out.flush();
                exitCode = 1;
                return;
            }
            out.writeByte(READY);
            HeifDecoder heif = library.getHeifDecoder();
            writeString(out, library.getVersion()
                    + (heif != null ? ", HEIF read from memory by libheif " + heif.getVersion() : ""));
            out.flush();
            serve(in, out, library, new ImageMagickConverter(library, tempDir));

        } catch (EOFException e) {
            // IPED closed the standard input
        } catch (Throwable e) {
            e.printStackTrace();
            exitCode = 1;
        } finally {
            System.exit(exitCode);
        }
    }

    private static void serve(DataInputStream in, DataOutputStream out, ImageMagickLibrary library,
            ImageMagickConverter converter) throws IOException, InterruptedException {
        boolean tests = Boolean.getBoolean(TEST_PROP);
        while (true) {
            int command = in.read();
            if (command == -1 || command == CMD_EXIT) {
                return;
            }
            if (command == CMD_CONVERT) {
                int threads = in.readInt();
                int maxDimension = in.readInt();
                int density = in.readInt();
                long timeout = in.readLong();
                long size = in.readLong();
                library.setThreadLimit(threads);
                try (Input input = readInput(in)) {
                    try {
                        // the answer is written when the pixels are ready, from native memory:
                        // all the input was read by then
                        Boolean written = converter.convert(input.blob, size >= 0 ? size : null, input.file,
                                maxDimension, density, timeout, (width, height, alpha, pixels) -> {
                                    input.drain();
                                    out.writeByte(OK);
                                    out.writeInt(width);
                                    out.writeInt(height);
                                    out.writeBoolean(alpha);
                                    byte[] chunk = new byte[1 << 16];
                                    for (long offset = 0; offset < pixels.byteSize(); offset += chunk.length) {
                                        int length = (int) Math.min(chunk.length, pixels.byteSize() - offset);
                                        MemorySegment.copy(pixels, JAVA_BYTE, offset, chunk, 0, length);
                                        out.write(chunk, 0, length);
                                    }
                                    return Boolean.TRUE;
                                });
                        if (written == null) {
                            input.drain();
                            out.writeByte(NONE);
                        }
                    } catch (TimeoutException e) {
                        input.drain();
                        out.writeByte(TIMEOUT);
                    } catch (RuntimeException | IOException e) {
                        input.drain();
                        out.writeByte(ERROR);
                        writeString(out, e.toString());
                    }
                }
            } else if (command == CMD_PING) {
                long timeout = in.readLong();
                long size = in.readLong();
                library.setThreadLimit(1);
                try (Input input = readInput(in)) {
                    try {
                        Dimension dimension = input.file != null ? null
                                : converter.getDimension(input.blob, size >= 0 ? size : null, timeout);
                        input.drain();
                        if (dimension == null) {
                            out.writeByte(NONE);
                        } else {
                            out.writeByte(OK);
                            out.writeInt(dimension.width);
                            out.writeInt(dimension.height);
                        }
                    } catch (TimeoutException e) {
                        input.drain();
                        out.writeByte(TIMEOUT);
                    } catch (RuntimeException | IOException e) {
                        input.drain();
                        out.writeByte(ERROR);
                        writeString(out, e.toString());
                    }
                }
            } else if (tests && command == CMD_TEST_CRASH) {
                // an invalid memory access, like a bug in a native library
                MemorySegment.ofAddress(8).reinterpret(8).get(JAVA_LONG, 0);
            } else if (tests && command == CMD_TEST_HANG) {
                Thread.sleep(Long.MAX_VALUE);
            } else {
                throw new IOException("Unknown command " + command);
            }
            out.flush();
        }
    }

    private static Input readInput(DataInputStream in) throws IOException {
        byte kind = in.readByte();
        if (kind == INPUT_FILE) {
            return new Input(new File(readString(in)), null);
        }
        if (kind == INPUT_BLOB) {
            return new Input(null, new ChunkedInputStream(in));
        }
        throw new IOException("Unknown input " + kind);
    }

    /** A request's input: a file, or the chunks that follow the request. */
    private static final class Input implements AutoCloseable {

        private final File file;
        private final ChunkedInputStream blob;

        private Input(File file, ChunkedInputStream blob) {
            this.file = file;
            this.blob = blob;
        }

        /** Reads what is left of the input, to answer after all of it. */
        void drain() throws IOException {
            if (blob != null) {
                blob.skipToEnd();
            }
        }

        @Override
        public void close() throws IOException {
            drain();
        }
    }

    /** Reads chunks written by {@link ImageMagickHelper}, until a length of 0. */
    static final class ChunkedInputStream extends InputStream {

        private final DataInputStream in;
        private int remaining;
        private boolean ended;

        ChunkedInputStream(DataInputStream in) {
            this.in = in;
        }

        private boolean nextChunk() throws IOException {
            while (remaining == 0 && !ended) {
                remaining = in.readInt();
                if (remaining < 0) {
                    throw new IOException("Invalid chunk length " + remaining);
                }
                if (remaining == 0) {
                    ended = true;
                }
            }
            return !ended;
        }

        @Override
        public int read() throws IOException {
            if (!nextChunk()) {
                return -1;
            }
            remaining--;
            return in.readUnsignedByte();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (!nextChunk()) {
                return -1;
            }
            int read = in.read(buffer, offset, Math.min(length, remaining));
            if (read < 0) {
                throw new EOFException();
            }
            remaining -= read;
            return read;
        }

        void skipToEnd() throws IOException {
            while (nextChunk()) {
                in.skipNBytes(remaining);
                remaining = 0;
            }
        }
    }

    static void writeString(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static String readString(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > 1 << 20) {
            throw new IOException("Invalid string length " + length);
        }
        return new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }
}
