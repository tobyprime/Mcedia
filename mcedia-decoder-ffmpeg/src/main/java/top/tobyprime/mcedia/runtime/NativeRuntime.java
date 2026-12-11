package top.tobyprime.mcedia.runtime;

import org.bytedeco.ffmpeg.global.avcodec;
import org.bytedeco.ffmpeg.global.avdevice;
import org.bytedeco.ffmpeg.global.avfilter;
import org.bytedeco.ffmpeg.global.avformat;
import org.bytedeco.ffmpeg.global.avutil;
import org.bytedeco.ffmpeg.global.postproc;
import org.bytedeco.ffmpeg.global.swresample;
import org.bytedeco.ffmpeg.global.swscale;
import org.bytedeco.javacpp.Loader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Downloads and loads platform native libraries on demand without changing the Mod distribution.
 *
 * <p>Platforms whose natives ship inside the Mod jar report {@link State#BUILTIN}; every other
 * supported platform downloads {@code mcedia-native-<platform>-<version>.zip} from the configured
 * sources (primary first, then mirrors), verifies it with SHA-256 and loads it from
 * {@code <game>/config/mcedia/native/<version>/<platform>}.
 */
public final class NativeRuntime {
    public enum State {
        /** Natives ship inside the Mod jar; nothing to download. */
        BUILTIN,
        /** The current OS/architecture has no native build. */
        UNSUPPORTED,
        /** Natives are not installed yet; call {@link #downloadAsync()}. */
        MISSING,
        /** The archive is being downloaded; see {@link Status#progress()}. */
        DOWNLOADING,
        /** The downloaded archive is being verified and extracted. */
        VERIFYING,
        /** Natives are installed and verified (loaded once {@link #isAvailable()} is true). */
        READY,
        /** Download, verification or loading failed; see {@link Status#error()}. */
        FAILED
    }

    /**
     * Immutable runtime snapshot.
     *
     * @param totalBytes archive size, or -1 when unknown
     * @param source     URL currently (or last) used for download, may be null
     * @param error      failure reason when {@code state == FAILED}, otherwise null
     */
    public record Status(State state, String platform, long downloadedBytes, long totalBytes, String source, String error) {
        /** Download fraction in [0, 1], or -1 when the total size is unknown. */
        public double progress() {
            if (state == State.READY || state == State.BUILTIN) return 1.0;
            if (totalBytes <= 0) return -1.0;
            return Math.min(1.0, (double) downloadedBytes / totalBytes);
        }

        public boolean busy() {
            return state == State.DOWNLOADING || state == State.VERIFYING;
        }
    }

    @FunctionalInterface
    interface LibraryLoader {
        void load(Path directory) throws Exception;
    }

    /** Extra download sources (comma separated) tried before the configured ones. */
    public static final String MIRRORS_PROPERTY = "mcedia.native.mirrors";

    private static final Logger LOGGER = LoggerFactory.getLogger(NativeRuntime.class);
    private static final long PROGRESS_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final LibraryLoader DEFAULT_LOADER = NativeRuntime::loadExtracted;

    /** Lazily created so builtin, unsupported and already-installed runtimes never start HTTP threads. */
    private static final class Http {
        static final HttpClient CLIENT = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    private static final Object LOCK = new Object();
    private static final List<Consumer<Status>> LISTENERS = new CopyOnWriteArrayList<>();
    private static final AtomicReference<Status> STATUS = new AtomicReference<>();
    private static volatile NativeInstaller installer;
    private static volatile String platform;
    /** True once natives were loaded into this JVM; they can never be unloaded. */
    private static volatile boolean loaded;
    /** Directory and archive checksum the loaded natives came from. Guarded by {@link #LOCK}. */
    private static Path loadedRoot;
    private static String loadedArchiveSha256;
    /** Installer whose files were hash-verified against the loaded natives. */
    private static volatile NativeInstaller verifiedInstaller;
    private static volatile long lastNotifyNanos;
    /**
     * Internal download future, never handed out (callers get copies) so cancelling a caller's
     * future cannot end de-duplication while the worker is still running. Guarded by {@link #LOCK}.
     */
    private static CompletableFuture<State> inFlight;
    private static Thread worker;
    static volatile LibraryLoader libraryLoader = DEFAULT_LOADER;

    private NativeRuntime() {
    }

    /**
     * @param downloadBaseUrl one or more sources separated by comma/semicolon/whitespace; the first is
     *                        the primary source, the rest are mirrors. {@code {version}} and
     *                        {@code {platform}} placeholders are substituted.
     * @param sha256          pinned archive checksum for this platform, or blank to use the published
     *                        {@code SHA256SUMS-<platform>} file
     */
    public static void configure(Path gameDirectory, String version, String downloadBaseUrl, String sha256) {
        configure(gameDirectory, version, NativeInstaller.parseSources(downloadBaseUrl), sha256);
    }

    public static void configure(Path gameDirectory, String version, List<String> downloadSources, String sha256) {
        List<String> sources = new ArrayList<>(NativeInstaller.parseSources(System.getProperty(MIRRORS_PROPERTY)));
        sources.addAll(Objects.requireNonNull(downloadSources, "downloadSources"));
        String detected = NativePlatform.detect();
        configure(gameDirectory, version, sources, sha256, detected, NativePlatform.hasBundledNatives(detected));
    }

    static void configure(Path gameDirectory, String version, List<String> downloadSources, String sha256,
                          String targetPlatform, boolean bundled) {
        Objects.requireNonNull(gameDirectory, "gameDirectory");
        synchronized (LOCK) {
            if (inFlight != null && !inFlight.isDone()) {
                throw new IllegalStateException("native runtime download in progress");
            }
            platform = targetPlatform;
            installer = null;
            if (bundled) {
                publish(new Status(State.BUILTIN, targetPlatform, 0, -1, null, null));
                return;
            }
            if (!NativePlatform.isSupported(targetPlatform)) {
                publish(new Status(State.UNSUPPORTED, targetPlatform, 0, -1, null, null));
                return;
            }
            NativeInstaller next;
            try {
                String safeVersion = NativeInstaller.requireVersion(version);
                List<String> rejected = new ArrayList<>();
                List<String> sources = NativeInstaller.normalizeSources(downloadSources, targetPlatform, safeVersion, rejected);
                if (!rejected.isEmpty()) LOGGER.warn("Ignoring invalid native download sources: {}", rejected);
                Path root = gameDirectory.resolve("config").resolve("mcedia").resolve("native")
                        .resolve(safeVersion).resolve(targetPlatform);
                next = new NativeInstaller(() -> Http.CLIENT, root, targetPlatform, safeVersion, sources, sha256);
            } catch (IllegalArgumentException error) {
                LOGGER.error("Invalid native runtime configuration", error);
                publish(new Status(State.FAILED, targetPlatform, 0, -1, null, error.getMessage()));
                return;
            }
            installer = next;
            // Loaded natives do not vouch for a new configuration: READY needs a valid installation,
            // and ensureLoaded() re-hashes it before reporting availability.
            publish(new Status(next.isInstalled() ? State.READY : State.MISSING, targetPlatform, 0, -1, null, null));
        }
    }

    public static String platform() {
        String current = platform;
        return current == null ? NativePlatform.detect() : current;
    }

    public static State state() {
        return status().state();
    }

    public static Status status() {
        Status current = STATUS.get();
        if (current != null) return current;
        String detected = platform();
        State initial;
        if (NativePlatform.hasBundledNatives(detected)) initial = State.BUILTIN;
        else if (!NativePlatform.isSupported(detected)) initial = State.UNSUPPORTED;
        else initial = State.MISSING;
        STATUS.compareAndSet(null, new Status(initial, detected, 0, -1, null, null));
        return STATUS.get();
    }

    /** Directory the natives are installed to, or null for builtin/unsupported/unconfigured runtimes. */
    public static Path installDirectory() {
        NativeInstaller current = installer;
        return current == null ? null : current.root();
    }

    /** Listener receives status changes (progress is throttled); called on the changing thread. */
    public static void addListener(Consumer<Status> listener) {
        LISTENERS.add(Objects.requireNonNull(listener, "listener"));
    }

    public static void removeListener(Consumer<Status> listener) {
        LISTENERS.remove(listener);
    }

    /**
     * True when the FFmpeg natives are usable. A {@link State#READY} installation (for example after a
     * restart) is verified and loaded on first call; missing natives are never downloaded here.
     */
    public static boolean isAvailable() {
        State current = state();
        if (current == State.BUILTIN) return true;
        if (isVerifiedAndLoaded()) return true;
        return current == State.READY && ensureLoaded();
    }

    /** Loads already-installed natives after re-verifying them; never downloads. */
    public static boolean ensureLoaded() {
        State current = state();
        if (current == State.BUILTIN || isVerifiedAndLoaded()) return true;
        if (current != State.READY && current != State.MISSING) return false;
        synchronized (LOCK) {
            if (inFlight != null && !inFlight.isDone()) return false;
            NativeInstaller target = installer;
            return target != null && loadInstalled(target);
        }
    }

    private static boolean isVerifiedAndLoaded() {
        NativeInstaller current = installer;
        return loaded && current != null && current == verifiedInstaller;
    }

    /**
     * Downloads, verifies and loads the natives. Concurrent calls share one download; each caller
     * gets its own future, so cancelling it only detaches that caller and never aborts or duplicates
     * the shared download. A failed download can be retried by calling this again.
     */
    public static CompletableFuture<State> downloadAsync() {
        synchronized (LOCK) {
            if (inFlight != null && !inFlight.isDone()) return inFlight.copy();
            State current = state();
            if (current == State.BUILTIN || current == State.UNSUPPORTED) return CompletableFuture.completedFuture(current);
            if (isVerifiedAndLoaded()) return CompletableFuture.completedFuture(State.READY);
            NativeInstaller target = installer;
            if (target == null) {
                if (current != State.FAILED) fail("native runtime is not configured");
                return CompletableFuture.completedFuture(State.FAILED);
            }
            if (current == State.READY && loadInstalled(target)) return CompletableFuture.completedFuture(State.READY);

            CompletableFuture<State> future = new CompletableFuture<>();
            inFlight = future;
            lastNotifyNanos = 0;
            publish(new Status(State.DOWNLOADING, platform(), 0, -1, null, null));
            Thread thread = new Thread(() -> runDownload(target, future), "Mcedia-NativeRuntime-Download");
            thread.setDaemon(true);
            worker = thread;
            try {
                thread.start();
            } catch (Throwable error) {
                inFlight = null;
                worker = null;
                fail("failed to start native download: " + error);
                future.complete(State.FAILED);
            }
            return future.copy();
        }
    }

    private static void runDownload(NativeInstaller target, CompletableFuture<State> future) {
        String failure = null;
        try {
            target.install(NativeRuntime::onProgress);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            failure = "native download interrupted";
        } catch (Throwable error) {
            LOGGER.warn("Native runtime download failed", error);
            failure = describe(error);
        }
        State result = State.FAILED;
        synchronized (LOCK) {
            // Only the current download may change the runtime (resetForTesting abandons workers).
            if (inFlight == future) {
                if (failure == null) result = loadInstalled(target) ? State.READY : State.FAILED;
                else fail(failure);
                inFlight = null;
                worker = null;
            }
        }
        // Completed outside the lock so caller callbacks cannot run while holding it.
        future.complete(result);
    }

    /**
     * Must hold {@link #LOCK}. Re-verifies the installation (hashing every file) and loads it. When
     * natives are already loaded the installation must still verify and be the one they came from.
     */
    private static boolean loadInstalled(NativeInstaller target) {
        if (loaded && target == verifiedInstaller) return true;
        if (!target.isInstalled()) {
            if (state() == State.READY) transition(State.MISSING, null);
            return false;
        }
        NativeInstaller.Manifest manifest;
        try {
            manifest = target.verifyInstalled(true);
        } catch (IOException error) {
            LOGGER.warn("Installed native libraries failed verification", error);
            fail("installed native libraries failed verification: " + describe(error));
            return false;
        }
        if (loaded) {
            if (!target.root().equals(loadedRoot) || !manifest.archiveSha256().equals(loadedArchiveSha256)) {
                fail("different native libraries are already loaded from " + loadedRoot + "; restart to use " + target.root());
                return false;
            }
        } else {
            try {
                libraryLoader.load(target.root());
            } catch (Throwable error) {
                LOGGER.error("Failed to load native libraries from {}", target.root(), error);
                fail("failed to load native libraries: " + describe(error));
                return false;
            }
            loaded = true;
            loadedRoot = target.root();
            loadedArchiveSha256 = manifest.archiveSha256();
        }
        verifiedInstaller = target;
        transition(State.READY, null);
        return true;
    }

    private static void onProgress(State state, long downloaded, long total, String source) {
        Status next = new Status(state, platform(), downloaded, total, source, null);
        STATUS.set(next);
        long now = System.nanoTime();
        boolean force = state != State.DOWNLOADING || downloaded == 0 || (total > 0 && downloaded >= total);
        if (force || now - lastNotifyNanos >= PROGRESS_INTERVAL_NANOS) {
            lastNotifyNanos = now;
            notifyListeners(next);
        }
    }

    private static void fail(String error) {
        transition(State.FAILED, error);
    }

    /** Changes state while keeping the last progress fields for display. */
    private static void transition(State state, String error) {
        Status previous = status();
        publish(new Status(state, platform(), previous.downloadedBytes(), previous.totalBytes(), previous.source(), error));
    }

    private static void publish(Status status) {
        STATUS.set(status);
        notifyListeners(status);
    }

    private static void notifyListeners(Status status) {
        for (Consumer<Status> listener : LISTENERS) {
            try {
                listener.accept(status);
            } catch (RuntimeException error) {
                LOGGER.warn("Native runtime listener failed", error);
            }
        }
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    /** Test hook: forget all configuration and state. */
    static void resetForTesting() {
        synchronized (LOCK) {
            if (worker != null) worker.interrupt();
            if (inFlight != null) inFlight.cancel(true);
            inFlight = null;
            worker = null;
            installer = null;
            platform = null;
            loaded = false;
            loadedRoot = null;
            loadedArchiveSha256 = null;
            verifiedInstaller = null;
            lastNotifyNanos = 0;
            STATUS.set(null);
            LISTENERS.clear();
            libraryLoader = DEFAULT_LOADER;
        }
    }

    private static void loadExtracted(Path directory) throws Exception {
        String searchPath;
        try (Stream<Path> walk = Files.walk(directory)) {
            searchPath = walk.filter(Files::isRegularFile)
                    .filter(path -> NativePlatform.isNativeLibraryFile(path.getFileName().toString()))
                    .map(path -> path.getParent().toAbsolutePath().toString())
                    .distinct()
                    .sorted()
                    .collect(Collectors.joining(File.pathSeparator));
        }
        if (searchPath.isEmpty()) throw new IOException("no native libraries in " + directory);
        // Loader.load(cls, ...) first initializes the preset class, whose static block calls
        // Loader.load() with JavaCPP's shared (cached) platform properties, so the search path must
        // be added there; a private Properties copy would be ignored. linkpath/preloadpath make
        // JavaCPP resolve every library and its preloads from the extracted directory.
        Properties properties = Loader.loadProperties();
        synchronized (properties) {
            prependPath(properties, "platform.linkpath", searchPath);
            prependPath(properties, "platform.preloadpath", searchPath);
        }
        for (Class<?> library : List.of(avutil.class, swresample.class, swscale.class, avcodec.class,
                avformat.class, avfilter.class, avdevice.class)) {
            Loader.load(library, properties, true);
        }
        try {
            Loader.load(postproc.class, properties, true);
        } catch (Throwable error) {
            LOGGER.debug("Optional postproc native library unavailable", error);
        }
    }

    private static void prependPath(Properties properties, String key, String paths) {
        String existing = properties.getProperty(key, "");
        List<String> merged = new ArrayList<>();
        for (String path : (paths + File.pathSeparator + existing).split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (!path.isEmpty() && !merged.contains(path)) merged.add(path);
        }
        properties.setProperty(key, String.join(File.pathSeparator, merged));
    }
}
