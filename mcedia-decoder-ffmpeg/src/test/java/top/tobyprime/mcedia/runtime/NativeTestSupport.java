package top.tobyprime.mcedia.runtime;

import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class NativeTestSupport {
    static final String PLATFORM = "linux-x86_64";
    static final String VERSION = "1.0.0";
    static final String ARCHIVE = NativeInstaller.archiveName(PLATFORM, VERSION);
    static final String CHECKSUMS = NativeInstaller.checksumsName(PLATFORM);

    private NativeTestSupport() {
    }

    /** Archive with every required JNI library plus a versioned FFmpeg library. */
    static Map<String, byte[]> validEntries() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        for (String library : NativePlatform.REQUIRED_JNI_LIBRARIES) {
            String name = PLATFORM + "/" + NativePlatform.libraryFileName(PLATFORM, library);
            entries.put(name, ("fake " + library).getBytes(StandardCharsets.UTF_8));
        }
        entries.put(PLATFORM + "/libavutil.so.59", "fake avutil".getBytes(StandardCharsets.UTF_8));
        return entries;
    }

    static byte[] validArchive() {
        return zip(validEntries());
    }

    static byte[] zip(Map<String, byte[]> entries) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return bytes.toByteArray();
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    /** Minimal loopback HTTP server serving fixed bodies; unknown paths return 404. */
    static final class TestServer implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final Map<String, byte[]> bodies = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
        private volatile CountDownLatch gate;

        TestServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                hits.computeIfAbsent(path, ignored -> new AtomicInteger()).incrementAndGet();
                CountDownLatch currentGate = gate;
                if (currentGate != null && path.endsWith(".zip")) {
                    try {
                        currentGate.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    }
                }
                byte[] body = bodies.get(path);
                if (body == null) {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.setExecutor(executor);
            server.start();
        }

        String base(String prefix) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + prefix;
        }

        void serve(String path, byte[] body) {
            bodies.put(path, body);
        }

        void serve(String path, String body) {
            serve(path, body.getBytes(StandardCharsets.UTF_8));
        }

        int hits(String path) {
            AtomicInteger count = hits.get(path);
            return count == null ? 0 : count.get();
        }

        /** Holds archive responses until the returned latch is released. */
        CountDownLatch holdArchives() {
            CountDownLatch latch = new CountDownLatch(1);
            gate = latch;
            return latch;
        }

        @Override
        public void close() {
            CountDownLatch currentGate = gate;
            if (currentGate != null) currentGate.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
