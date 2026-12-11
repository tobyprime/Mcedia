package top.tobyprime.mcedia.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativePlatformTest {
    @Test
    void detectsEverySupportedPlatform() {
        assertEquals("windows-x86_64", NativePlatform.detect("Windows 11", "amd64"));
        assertEquals("linux-x86_64", NativePlatform.detect("Linux", "x86_64"));
        assertEquals("linux-arm64", NativePlatform.detect("Linux", "aarch64"));
        assertEquals("macosx-x86_64", NativePlatform.detect("Mac OS X", "x86_64"));
        assertEquals("macosx-arm64", NativePlatform.detect("Mac OS X", "aarch64"));
        assertEquals("macosx-arm64", NativePlatform.detect("Darwin", "arm64"));
        for (String platform : NativePlatform.SUPPORTED) assertTrue(NativePlatform.isSupported(platform));
    }

    @Test
    void reportsUnsupportedPlatforms() {
        assertEquals(NativePlatform.UNSUPPORTED, NativePlatform.detect("Windows 10", "aarch64"));
        assertEquals(NativePlatform.UNSUPPORTED, NativePlatform.detect("Linux", "x86"));
        assertEquals(NativePlatform.UNSUPPORTED, NativePlatform.detect("FreeBSD", "amd64"));
        assertEquals(NativePlatform.UNSUPPORTED, NativePlatform.detect(null, null));
        assertFalse(NativePlatform.isSupported(NativePlatform.UNSUPPORTED));
    }

    @Test
    void usesJavaCppLibraryFileNames() {
        assertEquals("jniavutil.dll", NativePlatform.libraryFileName("windows-x86_64", "jniavutil"));
        assertEquals("libjniavutil.so", NativePlatform.libraryFileName("linux-arm64", "jniavutil"));
        assertEquals("libjniavutil.dylib", NativePlatform.libraryFileName("macosx-arm64", "jniavutil"));
    }

    @Test
    void recognisesVersionedNativeFiles() {
        assertTrue(NativePlatform.isNativeLibraryFile("avutil-59.dll"));
        assertTrue(NativePlatform.isNativeLibraryFile("libavutil.so.59"));
        assertTrue(NativePlatform.isNativeLibraryFile("libavcodec.so.61.19.100"));
        assertTrue(NativePlatform.isNativeLibraryFile("libavutil.59.dylib"));
        assertFalse(NativePlatform.isNativeLibraryFile("README.so.txt"));
        assertFalse(NativePlatform.isNativeLibraryFile(".verified"));
    }

    @Test
    void detectsBundledNativesFromClasspathResources(@TempDir Path dir) throws Exception {
        try (URLClassLoader empty = new URLClassLoader(new URL[]{dir.toUri().toURL()}, null)) {
            assertFalse(NativePlatform.hasBundledNatives("linux-x86_64", empty));
        }
        Path javacpp = dir.resolve("org/bytedeco/javacpp/linux-x86_64/libjnijavacpp.so");
        Path avutil = dir.resolve("org/bytedeco/ffmpeg/linux-x86_64/libjniavutil.so");
        Files.createDirectories(javacpp.getParent());
        Files.createDirectories(avutil.getParent());
        Files.write(javacpp, new byte[]{1});
        try (URLClassLoader onlyJavacpp = new URLClassLoader(new URL[]{dir.toUri().toURL()}, null)) {
            assertFalse(NativePlatform.hasBundledNatives("linux-x86_64", onlyJavacpp));
        }
        Files.write(avutil, new byte[]{1});
        try (URLClassLoader bundled = new URLClassLoader(new URL[]{dir.toUri().toURL()}, null)) {
            assertTrue(NativePlatform.hasBundledNatives("linux-x86_64", bundled));
            assertFalse(NativePlatform.hasBundledNatives("linux-arm64", bundled));
            assertFalse(NativePlatform.hasBundledNatives(NativePlatform.UNSUPPORTED, bundled));
        }
    }
}
