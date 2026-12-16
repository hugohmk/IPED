package iped.parsers.ocr;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_CHAR;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;

/** Windows path helpers for native libraries that take ANSI file names. */
final class WindowsPaths {

    private WindowsPaths() {
    }

    /**
     * The short (8.3) form of an existing path, which has only ASCII characters if
     * the volume keeps short names, or null if it could not be found.
     */
    static String getShortPath(String path) {
        try (Arena arena = Arena.ofConfined()) {
            Linker linker = Linker.nativeLinker();
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", arena);
            MethodHandle getShortPathName = linker.downcallHandle(kernel32.find("GetShortPathNameW").orElseThrow(),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
            MemorySegment longPath = arena.allocateFrom(path, StandardCharsets.UTF_16LE);
            int length = (int) getShortPathName.invokeExact(longPath, MemorySegment.NULL, 0);
            if (length <= 0) {
                return null;
            }
            MemorySegment buffer = arena.allocate(JAVA_CHAR, length);
            int written = (int) getShortPathName.invokeExact(longPath, buffer, length);
            if (written <= 0 || written >= length) {
                return null;
            }
            char[] chars = new char[written];
            MemorySegment.copy(buffer, JAVA_CHAR, 0, chars, 0, written);
            return new String(chars);
        } catch (Throwable t) {
            return null;
        }
    }
}
