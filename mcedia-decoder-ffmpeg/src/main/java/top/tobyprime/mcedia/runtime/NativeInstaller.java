package top.tobyprime.mcedia.runtime;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Downloads, verifies and installs one platform native archive.
 *
 * <p>Every archive must match a SHA-256 checksum (pinned at configure time or published as
 * {@code SHA256SUMS-<platform>} next to the archive). The extracted files are recorded in a
 * manifest so that the installation can be re-verified before the libraries are loaded.
 */
final class NativeInstaller {
    static final String MANIFEST_FILE = ".verified";
    static final String MANIFEST_HEADER = "mcedia-native-manifest v1";
    static final long MAX_ARCHIVE_BYTES = 512L * 1024 * 1024;
    static final long MAX_EXTRACTED_BYTES = 2L * 1024 * 1024 * 1024;
    static final int MAX_ENTRIES = 4096;

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]*");
    private static final Pattern SOURCE_SEPARATOR = Pattern.compile("[,;\\s]+");
    private static final String USER_AGENT = "Mcedia-NativeRuntime";
    private static final Duration ARCHIVE_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration CHECKSUM_TIMEOUT = Duration.ofSeconds(20);
    private static final int BUFFER_SIZE = 64 * 1024;

    /** Receives download/verification progress. {@code total} is -1 when unknown. */
    @FunctionalInterface
    interface ProgressListener {
        void onProgress(NativeRuntime.State state, long downloaded, long total, String source);
    }

    record FileRecord(String sha256, long size) {
    }

    record Manifest(String archiveSha256, Map<String, FileRecord> files) {
    }

    /** Resolved only when downloading, so verifying/loading an installation never creates a client. */
    private final Supplier<HttpClient> http;
    private final Path root;
    private final String platform;
    private final String version;
    private final List<String> sources;
    private final String pinnedSha256;

    NativeInstaller(HttpClient http, Path root, String platform, String version, List<String> sources, String pinnedSha256) {
        this(() -> http, root, platform, version, sources, pinnedSha256);
    }

    NativeInstaller(Supplier<HttpClient> http, Path root, String platform, String version, List<String> sources, String pinnedSha256) {
        if (!NativePlatform.isSupported(platform)) throw new IllegalArgumentException("unsupported native platform: " + platform);
        this.http = Objects.requireNonNull(http, "http");
        this.root = root.toAbsolutePath().normalize();
        this.platform = platform;
        this.version = requireVersion(version);
        this.sources = List.copyOf(sources);
        for (String source : this.sources) {
            requireSource(source, platform, this.version);
        }
        this.pinnedSha256 = normalizeSha256(pinnedSha256);
    }

    Path root() {
        return root;
    }

    List<String> sources() {
        return sources;
    }

    String archiveName() {
        return archiveName(platform, version);
    }

    static String archiveName(String platform, String version) {
        return "mcedia-native-" + platform + "-" + version + ".zip";
    }

    static String checksumsName(String platform) {
        return "SHA256SUMS-" + platform;
    }

    static String requireVersion(String version) {
        if (version == null || !VERSION.matcher(version).matches()) {
            throw new IllegalArgumentException("invalid native runtime version: " + version);
        }
        return version;
    }

    /** Returns "" for a blank value, the lower-case checksum when valid, or throws. */
    static String normalizeSha256(String sha256) {
        if (sha256 == null || sha256.isBlank()) return "";
        String normalized = sha256.trim().toLowerCase(Locale.ROOT);
        if (!SHA256.matcher(normalized).matches()) throw new IllegalArgumentException("invalid SHA-256 checksum: " + sha256);
        return normalized;
    }

    /** Splits a comma/semicolon/whitespace separated list of download sources. */
    static List<String> parseSources(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> result = new ArrayList<>();
        for (String part : SOURCE_SEPARATOR.split(raw.trim())) {
            if (!part.isEmpty()) result.add(part);
        }
        return result;
    }

    /** Trims, de-duplicates and keeps only valid sources, preserving order. */
    static List<String> normalizeSources(Collection<String> raw, String platform, String version, List<String> rejected) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String source : raw) {
            if (source == null || source.isBlank()) continue;
            String trimmed = source.trim();
            try {
                requireSource(trimmed, platform, version);
                result.add(trimmed);
            } catch (IllegalArgumentException error) {
                if (rejected != null) rejected.add(trimmed);
            }
        }
        return List.copyOf(result);
    }

    /**
     * Resolves {@code fileName} below {@code source}. {@code {platform}} and {@code {version}}
     * placeholders in the source are substituted.
     */
    static URI resolve(String source, String fileName, String platform, String version) {
        String base = source.replace("{platform}", platform).replace("{version}", version).replaceAll("/+$", "");
        return URI.create(base + "/" + fileName);
    }

    private static void requireSource(String source, String platform, String version) {
        URI uri;
        try {
            uri = resolve(source, "probe", platform, version);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("invalid native download source: " + source, error);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isEmpty()) throw new IllegalArgumentException("native download source has no host: " + source);
        if (scheme.equals("https")) return;
        if (scheme.equals("http") && isLoopback(host)) return;
        throw new IllegalArgumentException("native download source must use https: " + source);
    }

    private static boolean isLoopback(String host) {
        String value = host.toLowerCase(Locale.ROOT);
        return value.equals("localhost") || value.equals("127.0.0.1") || value.equals("[::1]") || value.equals("::1");
    }

    /** Fast check: manifest and file sizes match. Does not hash the files. */
    boolean isInstalled() {
        try {
            verifyInstalled(false);
            return true;
        } catch (IOException error) {
            return false;
        }
    }

    /** Verifies the installation against its manifest; {@code deep} also re-hashes every file. */
    Manifest verifyInstalled(boolean deep) throws IOException {
        if (!Files.isDirectory(root)) throw new NoSuchFileException(root.toString());
        Manifest manifest = readManifest(root);
        if (!pinnedSha256.isEmpty() && !pinnedSha256.equals(manifest.archiveSha256())) {
            throw new IOException("installed native archive does not match the pinned checksum");
        }
        requireLibraries(manifest.files().keySet());
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (!Files.isRegularFile(path) || path.getFileName().toString().equals(MANIFEST_FILE)) continue;
                String relative = relativeName(root, path);
                if (NativePlatform.isNativeLibraryFile(path.getFileName().toString()) && !manifest.files().containsKey(relative)) {
                    throw new IOException("unexpected native file: " + relative);
                }
            }
        }
        for (Map.Entry<String, FileRecord> entry : manifest.files().entrySet()) {
            Path file = root.resolve(entry.getKey()).normalize();
            if (!file.startsWith(root) || !Files.isRegularFile(file)) throw new IOException("missing native file: " + entry.getKey());
            if (Files.size(file) != entry.getValue().size()) throw new IOException("native file size changed: " + entry.getKey());
            if (deep && !entry.getValue().sha256().equals(sha256(file))) {
                throw new IOException("native file checksum mismatch: " + entry.getKey());
            }
        }
        return manifest;
    }

    /** Downloads the archive from the first source that serves bytes matching the checksum and installs it. */
    String install(ProgressListener listener) throws IOException, InterruptedException {
        if (sources.isEmpty()) throw new IOException("no native download sources configured");
        Files.createDirectories(root.getParent());
        String expected = pinnedSha256.isEmpty() ? fetchChecksum() : pinnedSha256;
        if (expected.isEmpty()) throw new IOException("native archive checksum unavailable from all sources");

        Path temp = root.resolveSibling(root.getFileName() + ".download");
        List<IOException> failures = new ArrayList<>();
        for (String source : sources) {
            URI uri = resolve(source, archiveName(), platform, version);
            try {
                String actual = download(uri, temp, listener);
                if (!expected.equals(actual)) {
                    throw new IOException("checksum mismatch from " + uri.getHost() + " (expected " + expected + ", got " + actual + ")");
                }
                listener.onProgress(NativeRuntime.State.VERIFYING, Files.size(temp), Files.size(temp), uri.toString());
                installArchive(temp, expected);
                return expected;
            } catch (IOException error) {
                failures.add(error);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        IOException last = failures.get(failures.size() - 1);
        IOException failure = new IOException("native download failed from all " + sources.size()
                + " source(s); last error: " + last.getMessage());
        failures.forEach(failure::addSuppressed);
        throw failure;
    }

    private String fetchChecksum() throws InterruptedException {
        for (String source : sources) {
            URI uri = resolve(source, checksumsName(platform), platform, version);
            try {
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .timeout(CHECKSUM_TIMEOUT)
                        .header("User-Agent", USER_AGENT)
                        .GET().build();
                HttpResponse<String> response = http.get().send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() / 100 != 2) continue;
                String checksum = parseChecksum(response.body(), archiveName());
                if (!checksum.isEmpty()) return checksum;
            } catch (IOException ignored) {
                // try the next source
            }
        }
        return "";
    }

    /** Parses a {@code sha256sum} style listing and returns the checksum for {@code fileName}, or "". */
    static String parseChecksum(String listing, String fileName) {
        if (listing == null) return "";
        for (String line : listing.split("\\R")) {
            String[] parts = line.trim().split("\\s+", 2);
            if (parts.length != 2) continue;
            String name = parts[1].trim();
            if (name.startsWith("*")) name = name.substring(1);
            int slash = name.lastIndexOf('/');
            if (slash >= 0) name = name.substring(slash + 1);
            if (!name.equals(fileName)) continue;
            String checksum = parts[0].toLowerCase(Locale.ROOT);
            if (SHA256.matcher(checksum).matches()) return checksum;
        }
        return "";
    }

    private String download(URI uri, Path temp, ProgressListener listener) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(ARCHIVE_TIMEOUT)
                .header("User-Agent", USER_AGENT)
                .GET().build();
        HttpResponse<InputStream> response = http.get().send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() / 100 != 2) throw new IOException("HTTP " + response.statusCode() + " from " + uri);
            long total = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
            if (total > MAX_ARCHIVE_BYTES) throw new IOException("native archive too large: " + total + " bytes");
            MessageDigest digest = newDigest();
            long downloaded = 0;
            listener.onProgress(NativeRuntime.State.DOWNLOADING, 0, total, uri.toString());
            try (OutputStream out = Files.newOutputStream(temp, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = body.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("native download interrupted");
                    if (read == 0) continue;
                    downloaded += read;
                    if (downloaded > MAX_ARCHIVE_BYTES) throw new IOException("native archive exceeds " + MAX_ARCHIVE_BYTES + " bytes");
                    digest.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                    listener.onProgress(NativeRuntime.State.DOWNLOADING, downloaded, total, uri.toString());
                }
            }
            if (total >= 0 && downloaded != total) {
                throw new IOException("native archive truncated: " + downloaded + " of " + total + " bytes");
            }
            return HexFormat.of().formatHex(digest.digest());
        }
    }

    private void installArchive(Path archive, String archiveSha256) throws IOException {
        Path staging = root.resolveSibling(root.getFileName() + ".staging");
        deleteTree(staging);
        Files.createDirectories(staging);
        try {
            Map<String, FileRecord> files = extract(archive, staging);
            requireLibraries(files.keySet());
            writeManifest(staging, new Manifest(archiveSha256, files));
            deleteTree(root);
            try {
                Files.move(staging, root, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(staging, root, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            try {
                deleteTree(staging);
            } catch (IOException cleanup) {
                error.addSuppressed(cleanup);
            }
            throw error;
        }
    }

    static Map<String, FileRecord> extract(Path archive, Path destination) throws IOException {
        Path base = destination.toAbsolutePath().normalize();
        Map<String, FileRecord> files = new TreeMap<>();
        int entries = 0;
        long extracted = 0;
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(Files.newInputStream(archive)))) {
            ZipEntry entry;
            byte[] buffer = new byte[BUFFER_SIZE];
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES) throw new IOException("native archive has too many entries");
                String name = entry.getName();
                if (name.isEmpty() || name.startsWith("/") || name.contains("\\") || name.contains(":")) {
                    throw new IOException("invalid native archive path: " + name);
                }
                Path target = base.resolve(name).normalize();
                if (!target.startsWith(base) || target.equals(base)) throw new IOException("invalid native archive path: " + name);
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                if (target.getFileName().toString().equals(MANIFEST_FILE)) {
                    throw new IOException("native archive must not contain " + MANIFEST_FILE);
                }
                Files.createDirectories(target.getParent());
                MessageDigest digest = newDigest();
                long size = 0;
                try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    int read;
                    while ((read = zip.read(buffer)) != -1) {
                        size += read;
                        extracted += read;
                        if (extracted > MAX_EXTRACTED_BYTES) throw new IOException("native archive expands beyond the size limit");
                        digest.update(buffer, 0, read);
                        out.write(buffer, 0, read);
                    }
                } catch (java.nio.file.FileAlreadyExistsException duplicate) {
                    throw new IOException("duplicate native archive entry: " + name, duplicate);
                }
                files.put(relativeName(base, target), new FileRecord(HexFormat.of().formatHex(digest.digest()), size));
            }
        }
        if (files.keySet().stream().noneMatch(path -> NativePlatform.isNativeLibraryFile(fileNameOf(path)))) {
            throw new IOException("native archive contains no libraries");
        }
        return files;
    }

    private void requireLibraries(Collection<String> relativePaths) throws IOException {
        List<String> missing = new ArrayList<>();
        for (String library : NativePlatform.REQUIRED_JNI_LIBRARIES) {
            String expected = NativePlatform.libraryFileName(platform, library);
            if (relativePaths.stream().noneMatch(path -> fileNameOf(path).equals(expected))) missing.add(expected);
        }
        if (!missing.isEmpty()) throw new IOException("native archive is missing " + String.join(", ", missing));
    }

    static void writeManifest(Path directory, Manifest manifest) throws IOException {
        StringBuilder text = new StringBuilder(MANIFEST_HEADER).append('\n');
        text.append("archive\t").append(manifest.archiveSha256()).append('\n');
        for (Map.Entry<String, FileRecord> entry : manifest.files().entrySet()) {
            text.append("file\t").append(entry.getValue().sha256()).append('\t')
                    .append(entry.getValue().size()).append('\t').append(entry.getKey()).append('\n');
        }
        Files.writeString(directory.resolve(MANIFEST_FILE), text, StandardCharsets.UTF_8);
    }

    static Manifest readManifest(Path directory) throws IOException {
        List<String> lines = Files.readAllLines(directory.resolve(MANIFEST_FILE), StandardCharsets.UTF_8);
        if (lines.isEmpty() || !lines.get(0).equals(MANIFEST_HEADER)) throw new IOException("unrecognized native manifest");
        String archiveSha = "";
        Map<String, FileRecord> files = new TreeMap<>();
        for (String line : lines.subList(1, lines.size())) {
            if (line.isEmpty()) continue;
            String[] parts = line.split("\t", 4);
            if (parts[0].equals("archive") && parts.length == 2 && SHA256.matcher(parts[1]).matches()) {
                archiveSha = parts[1];
            } else if (parts[0].equals("file") && parts.length == 4 && SHA256.matcher(parts[1]).matches()) {
                try {
                    files.put(parts[3], new FileRecord(parts[1], Long.parseLong(parts[2])));
                } catch (NumberFormatException error) {
                    throw new IOException("corrupt native manifest", error);
                }
            } else {
                throw new IOException("corrupt native manifest line: " + line);
            }
        }
        if (archiveSha.isEmpty() || files.isEmpty()) throw new IOException("incomplete native manifest");
        return new Manifest(archiveSha, Collections.unmodifiableMap(files));
    }

    static String sha256(Path path) throws IOException {
        MessageDigest digest = newDigest();
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(path)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path item : paths) Files.deleteIfExists(item);
    }

    private static String relativeName(Path base, Path file) {
        return base.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
    }

    private static String fileNameOf(String relativePath) {
        int slash = relativePath.lastIndexOf('/');
        return slash >= 0 ? relativePath.substring(slash + 1) : relativePath;
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
