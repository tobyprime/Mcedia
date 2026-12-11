package top.tobyprime.mcedia.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.ARCHIVE;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.PLATFORM;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.VERSION;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.sha256;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.validArchive;

class NativeRuntimeTest {
    @TempDir
    Path gameDir;
    private NativeTestSupport.TestServer server;
    private final AtomicInteger loads = new AtomicInteger();
    private final List<Path> loadedFrom = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() throws IOException {
        NativeRuntime.resetForTesting();
        server = new NativeTestSupport.TestServer();
        NativeRuntime.libraryLoader = directory -> {
            loads.incrementAndGet();
            loadedFrom.add(directory);
        };
    }

    @AfterEach
    void tearDown() {
        server.close();
        NativeRuntime.resetForTesting();
    }

    private void configure(String sha) {
        NativeRuntime.configure(gameDir, VERSION, List.of(server.base("/primary"), server.base("/mirror")), sha, PLATFORM, false);
    }

    private static NativeRuntime.State await(CompletableFuture<NativeRuntime.State> future) throws Exception {
        return future.get(20, TimeUnit.SECONDS);
    }

    @Test
    void bundledPlatformIsBuiltin() throws Exception {
        NativeRuntime.configure(gameDir, VERSION, List.of(), "", "windows-x86_64", true);

        assertEquals(NativeRuntime.State.BUILTIN, NativeRuntime.state());
        assertTrue(NativeRuntime.isAvailable());
        assertTrue(NativeRuntime.ensureLoaded());
        assertEquals(NativeRuntime.State.BUILTIN, await(NativeRuntime.downloadAsync()));
        assertNull(NativeRuntime.installDirectory());
        assertEquals(0, loads.get());
    }

    @Test
    void unsupportedPlatformNeverDownloads() throws Exception {
        NativeRuntime.configure(gameDir, VERSION, List.of(server.base("/primary")), "", NativePlatform.UNSUPPORTED, false);

        assertEquals(NativeRuntime.State.UNSUPPORTED, NativeRuntime.state());
        assertFalse(NativeRuntime.isAvailable());
        assertFalse(NativeRuntime.ensureLoaded());
        assertEquals(NativeRuntime.State.UNSUPPORTED, await(NativeRuntime.downloadAsync()));
    }

    @Test
    void downloadsVerifiesAndLoadsMissingNatives() throws Exception {
        byte[] archive = validArchive();
        server.serve("/mirror/" + ARCHIVE, archive);
        configure(sha256(archive));
        List<NativeRuntime.Status> seen = Collections.synchronizedList(new ArrayList<>());
        NativeRuntime.addListener(seen::add);

        assertEquals(NativeRuntime.State.MISSING, NativeRuntime.state());
        assertFalse(NativeRuntime.ensureLoaded(), "nothing installed yet");
        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));

        assertTrue(NativeRuntime.isAvailable());
        assertEquals(1, loads.get());
        Path expectedRoot = gameDir.resolve("config/mcedia/native").resolve(VERSION).resolve(PLATFORM).toAbsolutePath().normalize();
        assertEquals(expectedRoot, NativeRuntime.installDirectory());
        assertEquals(List.of(expectedRoot), loadedFrom);

        NativeRuntime.Status status = NativeRuntime.status();
        assertEquals(NativeRuntime.State.READY, status.state());
        assertEquals(archive.length, status.downloadedBytes());
        assertEquals(archive.length, status.totalBytes());
        assertEquals(1.0, status.progress());
        assertNull(status.error());

        List<NativeRuntime.State> states = seen.stream().map(NativeRuntime.Status::state).distinct().toList();
        assertEquals(List.of(NativeRuntime.State.DOWNLOADING, NativeRuntime.State.VERIFYING, NativeRuntime.State.READY), states);
        assertTrue(seen.stream().anyMatch(s -> s.state() == NativeRuntime.State.DOWNLOADING
                && s.downloadedBytes() == archive.length && s.progress() == 1.0
                && s.source().equals(server.base("/mirror") + "/" + ARCHIVE)));

        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));
        assertEquals(1, server.hits("/mirror/" + ARCHIVE), "loaded runtime must not download again");
    }

    @Test
    void concurrentRequestsShareOneDownloadEvenWhenACallerCancels() throws Exception {
        byte[] archive = validArchive();
        server.serve("/primary/" + ARCHIVE, archive);
        configure(sha256(archive));
        CountDownLatch release = server.holdArchives();

        CompletableFuture<NativeRuntime.State> first = NativeRuntime.downloadAsync();
        CompletableFuture<NativeRuntime.State> second = NativeRuntime.downloadAsync();
        assertNotSame(first, second, "each caller gets its own future");
        assertTrue(NativeRuntime.status().busy());
        assertFalse(NativeRuntime.ensureLoaded(), "must not load while downloading");
        assertThrows(IllegalStateException.class, () -> configure(sha256(archive)));

        assertTrue(first.cancel(true));
        CompletableFuture<NativeRuntime.State> third = NativeRuntime.downloadAsync();
        assertTrue(NativeRuntime.status().busy(), "cancelling one caller must not end the shared download");
        assertThrows(IllegalStateException.class, () -> configure(sha256(archive)));

        release.countDown();
        assertEquals(NativeRuntime.State.READY, await(second));
        assertEquals(NativeRuntime.State.READY, await(third));
        assertTrue(first.isCancelled());
        assertEquals(1, server.hits("/primary/" + ARCHIVE));
        assertEquals(1, loads.get());
    }

    @Test
    void failedDownloadReportsErrorAndCanRetry() throws Exception {
        byte[] archive = validArchive();
        configure(sha256(archive));

        assertEquals(NativeRuntime.State.FAILED, await(NativeRuntime.downloadAsync()));
        NativeRuntime.Status failed = NativeRuntime.status();
        assertEquals(NativeRuntime.State.FAILED, failed.state());
        assertNotNull(failed.error());
        assertTrue(failed.error().contains("all 2 source(s)"), failed.error());
        assertFalse(NativeRuntime.isAvailable());
        assertFalse(NativeRuntime.ensureLoaded());

        server.serve("/primary/" + ARCHIVE, archive);
        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));
        assertTrue(NativeRuntime.isAvailable());
        assertNull(NativeRuntime.status().error());
    }

    @Test
    void loaderFailureMarksRuntimeFailed() throws Exception {
        byte[] archive = validArchive();
        server.serve("/primary/" + ARCHIVE, archive);
        configure(sha256(archive));
        NativeRuntime.libraryLoader = directory -> {
            throw new UnsatisfiedLinkError("boom");
        };

        assertEquals(NativeRuntime.State.FAILED, await(NativeRuntime.downloadAsync()));

        assertFalse(NativeRuntime.isAvailable());
        assertTrue(NativeRuntime.status().error().contains("failed to load native libraries"), NativeRuntime.status().error());
    }

    @Test
    void existingInstallationIsAvailableAfterRestartAndLoadedOnce() throws Exception {
        byte[] archive = validArchive();
        server.serve("/primary/" + ARCHIVE, archive);
        configure(sha256(archive));
        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));

        // Simulates a game restart: fresh runtime, natives already installed on disk.
        NativeRuntime.resetForTesting();
        NativeRuntime.libraryLoader = directory -> loads.incrementAndGet();
        loads.set(0);
        configure(sha256(archive));

        assertEquals(NativeRuntime.State.READY, NativeRuntime.state());
        assertEquals(0, loads.get(), "configure must not load eagerly");
        assertTrue(NativeRuntime.isAvailable(), "READY installation must become available after restart");
        assertEquals(1, loads.get());
        assertTrue(NativeRuntime.isAvailable());
        assertTrue(NativeRuntime.ensureLoaded());
        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));
        assertEquals(1, loads.get());
        assertEquals(1, server.hits("/primary/" + ARCHIVE));
    }

    @Test
    void reconfigureAfterLoadReverifiesInstallation() throws Exception {
        byte[] archive = validArchive();
        server.serve("/primary/" + ARCHIVE, archive);
        configure(sha256(archive));
        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));
        Path avutil = NativeRuntime.installDirectory().resolve(PLATFORM).resolve("libjniavutil.so");
        byte[] bytes = Files.readAllBytes(avutil);
        bytes[0] ^= 0x7f;
        Files.write(avutil, bytes);

        configure(sha256(archive));

        assertEquals(NativeRuntime.State.READY, NativeRuntime.state(), "fast check only compares sizes");
        assertFalse(NativeRuntime.isAvailable(), "loaded natives must not bypass re-hashing a new configuration");
        assertEquals(NativeRuntime.State.FAILED, NativeRuntime.state());
        assertTrue(NativeRuntime.status().error().contains("failed verification"), NativeRuntime.status().error());

        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));
        assertTrue(NativeRuntime.isAvailable());
        assertEquals(1, loads.get(), "natives already in the JVM are not loaded twice");
        assertEquals(2, server.hits("/primary/" + ARCHIVE));
    }

    @Test
    void reconfigureToDifferentInstallationAfterLoadRequiresRestart() throws Exception {
        byte[] archive = validArchive();
        server.serve("/primary/" + ARCHIVE, archive);
        configure(sha256(archive));
        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));
        String nextVersion = "2.0.0";
        server.serve("/primary/" + NativeInstaller.archiveName(PLATFORM, nextVersion), archive);

        NativeRuntime.configure(gameDir, nextVersion, List.of(server.base("/primary")), sha256(archive), PLATFORM, false);

        assertEquals(NativeRuntime.State.MISSING, NativeRuntime.state(), "loaded natives must not mark a new installation READY");
        assertFalse(NativeRuntime.isAvailable());
        assertEquals(NativeRuntime.State.FAILED, await(NativeRuntime.downloadAsync()));
        assertTrue(NativeRuntime.status().error().contains("restart"), NativeRuntime.status().error());
        assertFalse(NativeRuntime.isAvailable());
        assertEquals(1, loads.get());
    }

    @Test
    void tamperedInstallationFailsVerificationAndIsRedownloaded() throws Exception {
        byte[] archive = validArchive();
        server.serve("/primary/" + ARCHIVE, archive);
        configure(sha256(archive));
        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));
        Path avutil = NativeRuntime.installDirectory().resolve(PLATFORM).resolve("libjniavutil.so");

        NativeRuntime.resetForTesting();
        NativeRuntime.libraryLoader = directory -> loads.incrementAndGet();
        loads.set(0);
        byte[] bytes = Files.readAllBytes(avutil);
        bytes[0] ^= 0x7f;
        Files.write(avutil, bytes);
        configure(sha256(archive));

        assertEquals(NativeRuntime.State.READY, NativeRuntime.state(), "fast check only compares sizes");
        assertFalse(NativeRuntime.ensureLoaded());
        assertEquals(NativeRuntime.State.FAILED, NativeRuntime.state());
        assertTrue(NativeRuntime.status().error().contains("failed verification"), NativeRuntime.status().error());
        assertEquals(0, loads.get());

        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));
        assertEquals(1, loads.get());
        assertEquals(2, server.hits("/primary/" + ARCHIVE));
    }

    @Test
    void invalidConfigurationFailsWithoutThrowing() {
        NativeRuntime.configure(gameDir, VERSION, List.of(server.base("/primary")), "bad-checksum", PLATFORM, false);
        assertEquals(NativeRuntime.State.FAILED, NativeRuntime.state());
        assertTrue(NativeRuntime.status().error().contains("invalid SHA-256"), NativeRuntime.status().error());

        NativeRuntime.configure(gameDir, "../escape", List.of(server.base("/primary")), "", PLATFORM, false);
        assertEquals(NativeRuntime.State.FAILED, NativeRuntime.state());
    }

    @Test
    void downloadWithoutSourcesFails() throws Exception {
        NativeRuntime.configure(gameDir, VERSION, List.of(), "", PLATFORM, false);
        assertEquals(NativeRuntime.State.MISSING, NativeRuntime.state());

        assertEquals(NativeRuntime.State.FAILED, await(NativeRuntime.downloadAsync()));
        assertTrue(NativeRuntime.status().error().contains("no native download sources"), NativeRuntime.status().error());
    }

    @Test
    void listenerFailuresDoNotBreakDownload() throws Exception {
        byte[] archive = validArchive();
        server.serve("/primary/" + ARCHIVE, archive);
        configure(sha256(archive));
        NativeRuntime.addListener(status -> {
            throw new IllegalStateException("listener bug");
        });

        assertEquals(NativeRuntime.State.READY, await(NativeRuntime.downloadAsync()));
    }

    @Test
    void progressIsUnknownWithoutTotal() {
        NativeRuntime.Status status = new NativeRuntime.Status(NativeRuntime.State.DOWNLOADING, PLATFORM, 10, -1, null, null);
        assertEquals(-1.0, status.progress());
        assertEquals(0.5, new NativeRuntime.Status(NativeRuntime.State.DOWNLOADING, PLATFORM, 5, 10, null, null).progress());
        assertTrue(status.busy());
    }
}
