package top.tobyprime.mcedia.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.ARCHIVE;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.CHECKSUMS;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.PLATFORM;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.VERSION;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.sha256;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.validArchive;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.validEntries;
import static top.tobyprime.mcedia.runtime.NativeTestSupport.zip;

class NativeInstallerTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private NativeTestSupport.TestServer server;
    @TempDir
    Path dir;
    private Path root;

    @BeforeEach
    void setUp() throws IOException {
        server = new NativeTestSupport.TestServer();
        root = dir.resolve("native").resolve(VERSION).resolve(PLATFORM);
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private NativeInstaller installer(List<String> sources, String sha) {
        return new NativeInstaller(http, root, PLATFORM, VERSION, sources, sha);
    }

    private static NativeInstaller.ProgressListener ignoreProgress() {
        return (state, downloaded, total, source) -> { };
    }

    @Test
    void installsArchiveMatchingPinnedChecksum() throws Exception {
        byte[] archive = validArchive();
        server.serve("/primary/" + ARCHIVE, archive);
        NativeInstaller installer = installer(List.of(server.base("/primary")), sha256(archive));

        assertFalse(installer.isInstalled());
        assertEquals(sha256(archive), installer.install(ignoreProgress()));

        assertTrue(installer.isInstalled());
        NativeInstaller.Manifest manifest = installer.verifyInstalled(true);
        assertEquals(sha256(archive), manifest.archiveSha256());
        assertEquals(validEntries().size(), manifest.files().size());
        assertTrue(Files.isRegularFile(root.resolve(PLATFORM).resolve("libjniavutil.so")));
        assertEquals(0, server.hits("/primary/" + CHECKSUMS), "pinned checksum must not fetch SHA256SUMS");
        assertNoLeftovers();
    }

    @Test
    void fallsBackToMirrorAndReportsProgress() throws Exception {
        byte[] archive = validArchive();
        server.serve("/mirror/" + ARCHIVE, archive);
        String mirror = server.base("/mirror");
        NativeInstaller installer = installer(List.of(server.base("/primary"), mirror), sha256(archive));
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        long[] last = new long[2];

        installer.install((state, downloaded, total, source) -> {
            events.add(state + " " + source);
            if (state == NativeRuntime.State.DOWNLOADING) {
                last[0] = downloaded;
                last[1] = total;
            }
        });

        assertEquals(1, server.hits("/primary/" + ARCHIVE));
        assertEquals(archive.length, last[0]);
        assertEquals(archive.length, last[1]);
        assertTrue(events.contains("DOWNLOADING " + mirror + "/" + ARCHIVE));
        assertEquals("VERIFYING " + mirror + "/" + ARCHIVE, events.get(events.size() - 1));
        assertTrue(installer.isInstalled());
    }

    @Test
    void skipsSourceServingTamperedArchive() throws Exception {
        byte[] archive = validArchive();
        Map<String, byte[]> tamperedEntries = validEntries();
        tamperedEntries.put(PLATFORM + "/libjniavutil.so", "malicious".getBytes(StandardCharsets.UTF_8));
        server.serve("/evil/" + ARCHIVE, zip(tamperedEntries));
        server.serve("/good/" + ARCHIVE, archive);
        NativeInstaller installer = installer(List.of(server.base("/evil"), server.base("/good")), sha256(archive));

        installer.install(ignoreProgress());

        installer.verifyInstalled(true);
        assertEquals("fake jniavutil", Files.readString(root.resolve(PLATFORM).resolve("libjniavutil.so")));
    }

    @Test
    void failsWhenEverySourceServesWrongChecksum() {
        byte[] archive = validArchive();
        server.serve("/a/" + ARCHIVE, archive);
        NativeInstaller installer = installer(List.of(server.base("/a")), "0".repeat(64));

        IOException error = assertThrows(IOException.class, () -> installer.install(ignoreProgress()));

        assertTrue(error.getMessage().contains("checksum mismatch"), error.getMessage());
        assertFalse(Files.exists(root));
        assertNoLeftovers();
    }

    @Test
    void usesPublishedChecksumWhenNotPinned() throws Exception {
        byte[] archive = validArchive();
        server.serve("/a/" + ARCHIVE, archive);
        server.serve("/a/" + CHECKSUMS, "deadbeef  other.zip\n" + sha256(archive).toUpperCase() + " *" + ARCHIVE + "\n");
        NativeInstaller installer = installer(List.of(server.base("/a")), "");

        assertEquals(sha256(archive), installer.install(ignoreProgress()));
        assertTrue(installer.isInstalled());
    }

    @Test
    void refusesToDownloadWithoutAnyChecksum() {
        server.serve("/a/" + ARCHIVE, validArchive());
        NativeInstaller installer = installer(List.of(server.base("/a")), "");

        IOException error = assertThrows(IOException.class, () -> installer.install(ignoreProgress()));

        assertTrue(error.getMessage().contains("checksum unavailable"), error.getMessage());
        assertEquals(0, server.hits("/a/" + ARCHIVE));
    }

    @Test
    void failsWithoutSources() {
        IOException error = assertThrows(IOException.class, () -> installer(List.of(), "").install(ignoreProgress()));
        assertTrue(error.getMessage().contains("no native download sources"), error.getMessage());
    }

    @Test
    void rejectsPathTraversalEntries() {
        Map<String, byte[]> entries = validEntries();
        entries.put("../escaped.so", new byte[]{1});
        byte[] archive = zip(entries);
        server.serve("/a/" + ARCHIVE, archive);
        NativeInstaller installer = installer(List.of(server.base("/a")), sha256(archive));

        IOException error = assertThrows(IOException.class, () -> installer.install(ignoreProgress()));

        assertTrue(error.getMessage().contains("invalid native archive path"), error.getMessage());
        assertFalse(Files.exists(root.resolveSibling("escaped.so")));
        assertFalse(Files.exists(root));
        assertNoLeftovers();
    }

    @Test
    void rejectsArchiveMissingRequiredLibraries() {
        Map<String, byte[]> entries = validEntries();
        entries.remove(PLATFORM + "/libjniavcodec.so");
        byte[] archive = zip(entries);
        server.serve("/a/" + ARCHIVE, archive);
        NativeInstaller installer = installer(List.of(server.base("/a")), sha256(archive));

        IOException error = assertThrows(IOException.class, () -> installer.install(ignoreProgress()));

        assertTrue(error.getMessage().contains("libjniavcodec.so"), error.getMessage());
        assertFalse(Files.exists(root));
    }

    @Test
    void rejectsArchiveSmugglingManifest() {
        Map<String, byte[]> entries = validEntries();
        entries.put(NativeInstaller.MANIFEST_FILE, "forged".getBytes(StandardCharsets.UTF_8));
        byte[] archive = zip(entries);
        server.serve("/a/" + ARCHIVE, archive);
        NativeInstaller installer = installer(List.of(server.base("/a")), sha256(archive));

        assertThrows(IOException.class, () -> installer.install(ignoreProgress()));
        assertFalse(Files.exists(root));
    }

    @Test
    void detectsTamperingAfterInstall() throws Exception {
        byte[] archive = validArchive();
        server.serve("/a/" + ARCHIVE, archive);
        NativeInstaller installer = installer(List.of(server.base("/a")), sha256(archive));
        installer.install(ignoreProgress());
        Path avutil = root.resolve(PLATFORM).resolve("libjniavutil.so");

        byte[] original = Files.readAllBytes(avutil);
        byte[] sameSize = original.clone();
        sameSize[0] ^= 0x7f;
        Files.write(avutil, sameSize);
        assertTrue(installer.isInstalled(), "fast check only compares sizes");
        assertThrows(IOException.class, () -> installer.verifyInstalled(true));

        Files.write(avutil, original);
        installer.verifyInstalled(true);
        Files.write(root.resolve(PLATFORM).resolve("libinjected.so"), new byte[]{1});
        assertFalse(installer.isInstalled(), "unlisted native files must be rejected");
        Files.delete(root.resolve(PLATFORM).resolve("libinjected.so"));

        Files.delete(avutil);
        assertFalse(installer.isInstalled());
    }

    @Test
    void httpClientIsOnlyRequestedForDownloads() throws Exception {
        byte[] archive = validArchive();
        server.serve("/a/" + ARCHIVE, archive);
        AtomicInteger requested = new AtomicInteger();
        Supplier<HttpClient> lazy = () -> {
            requested.incrementAndGet();
            return http;
        };
        NativeInstaller installer = new NativeInstaller(lazy, root, PLATFORM, VERSION, List.of(server.base("/a")), sha256(archive));

        assertFalse(installer.isInstalled());
        assertEquals(0, requested.get());
        installer.install(ignoreProgress());
        assertTrue(requested.get() > 0);

        requested.set(0);
        NativeInstaller restarted = new NativeInstaller(lazy, root, PLATFORM, VERSION, List.of(server.base("/a")), sha256(archive));
        assertTrue(restarted.isInstalled());
        restarted.verifyInstalled(true);
        assertEquals(0, requested.get(), "verifying an installation must not create an HTTP client");
    }

    @Test
    void installedArchiveMustMatchPinnedChecksum() throws Exception {
        byte[] archive = validArchive();
        server.serve("/a/" + ARCHIVE, archive);
        installer(List.of(server.base("/a")), sha256(archive)).install(ignoreProgress());

        assertTrue(installer(List.of(), "").isInstalled());
        assertFalse(installer(List.of(), "1".repeat(64)).isInstalled());
    }

    @Test
    void reinstallReplacesPreviousInstallation() throws Exception {
        byte[] first = validArchive();
        server.serve("/a/" + ARCHIVE, first);
        installer(List.of(server.base("/a")), sha256(first)).install(ignoreProgress());
        Files.write(root.resolve("stale.txt"), new byte[]{1});

        Map<String, byte[]> entries = validEntries();
        entries.put(PLATFORM + "/libavcodec.so.61", new byte[]{2});
        byte[] second = zip(entries);
        server.serve("/a/" + ARCHIVE, second);
        NativeInstaller installer = installer(List.of(server.base("/a")), sha256(second));
        installer.install(ignoreProgress());

        assertEquals(sha256(second), installer.verifyInstalled(true).archiveSha256());
        assertFalse(Files.exists(root.resolve("stale.txt")));
    }

    @Test
    void validatesSourcesChecksumsAndVersions() {
        assertThrows(IllegalArgumentException.class, () -> installer(List.of("http://example.com/natives"), ""));
        assertThrows(IllegalArgumentException.class, () -> installer(List.of("ftp://example.com"), ""));
        assertThrows(IllegalArgumentException.class, () -> installer(List.of(), "not-a-checksum"));
        assertThrows(IllegalArgumentException.class,
                () -> new NativeInstaller(http, root, PLATFORM, "../1.0", List.of(), ""));
        assertThrows(IllegalArgumentException.class,
                () -> new NativeInstaller(http, root, NativePlatform.UNSUPPORTED, VERSION, List.of(), ""));

        List<String> rejected = new ArrayList<>();
        List<String> sources = NativeInstaller.normalizeSources(List.of(
                " https://example.com/a ", "http://example.com/b", "https://example.com/a", "http://localhost:8080/c", ""),
                PLATFORM, VERSION, rejected);
        assertEquals(List.of("https://example.com/a", "http://localhost:8080/c"), sources);
        assertEquals(List.of("http://example.com/b"), rejected);
        assertEquals("a".repeat(64), NativeInstaller.normalizeSha256(" " + "A".repeat(64) + " "));
    }

    @Test
    void resolvesPlaceholdersAndParsesSourceLists() {
        assertEquals("https://h.example/releases/download/v1.0.0/linux-x86_64/x.zip",
                NativeInstaller.resolve("https://h.example/releases/download/v{version}/{platform}//", "x.zip", PLATFORM, VERSION)
                        .toString());
        assertEquals(List.of("https://a", "https://b", "https://c"),
                NativeInstaller.parseSources(" https://a, https://b;\nhttps://c "));
        assertEquals(List.of(), NativeInstaller.parseSources("  "));
    }

    @Test
    void parsesChecksumListings() {
        String sha = "ab".repeat(32);
        assertEquals(sha, NativeInstaller.parseChecksum("zz  " + ARCHIVE + "\n" + sha + "  ./dist/" + ARCHIVE, ARCHIVE));
        assertEquals("", NativeInstaller.parseChecksum("zz  " + ARCHIVE, ARCHIVE));
        assertEquals("", NativeInstaller.parseChecksum(sha + "  other.zip", ARCHIVE));
    }

    private void assertNoLeftovers() {
        Path parent = root.getParent();
        if (!Files.exists(parent)) return;
        try (Stream<Path> children = Files.list(parent)) {
            List<String> names = children.map(path -> path.getFileName().toString()).toList();
            assertFalse(names.stream().anyMatch(name -> name.endsWith(".download") || name.endsWith(".staging")), names.toString());
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }
}
