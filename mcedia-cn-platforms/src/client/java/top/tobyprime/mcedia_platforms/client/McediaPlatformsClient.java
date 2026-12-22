package top.tobyprime.mcedia_platforms.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import top.tobyprime.mcedia_platforms.auth.BilibiliAuthManager;
import top.tobyprime.mcedia_platforms.auth.BilibiliCookie;
import top.tobyprime.mcedia_platforms.auth.NeteaseAuthManager;
import top.tobyprime.mcedia_platforms.auth.NeteaseCookie;
import top.tobyprime.mcedia_platforms.commands.CommandBilibili;
import top.tobyprime.mcedia_platforms.commands.CommandNetease;
import top.tobyprime.mcedia_platforms.media.PlatformResolverBootstrap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;

public final class McediaPlatformsClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger(McediaPlatformsClient.class);
    private static final Path COOKIE_PATH = Path.of(System.getProperty("user.home"), ".mcedia", "cookie.properties");

    @Override
    public void onInitializeClient() {
        PlatformResolverBootstrap.init();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            CommandBilibili.register(dispatcher);
            CommandNetease.register(dispatcher);
        });
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
            loadConfig();
            BilibiliAuthManager.getInstance().checkAndUpdateLoginStatusAsync();
            NeteaseAuthManager.getInstance().checkAndUpdateLoginStatusAsync();
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> saveConfig());
    }

    private static void loadConfig() {
        try {
            if (Files.exists(COOKIE_PATH)) {
                var cookies = new Properties();
                try (var input = Files.newInputStream(COOKIE_PATH)) {
                    cookies.load(input);
                }
                BilibiliCookie.fromProperties(cookies);
                NeteaseCookie.fromProperties(cookies);
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to load platform cookies: {}", e.getMessage());
        }
    }

    // 登录回调（异步线程）与命令/退出事件可能并发保存，串行化以免争抢同一个临时文件
    public static synchronized void saveConfig() {
        Path temp = null;
        try {
            var dir = COOKIE_PATH.getParent();
            Files.createDirectories(dir);
            var cookies = new Properties();
            BilibiliCookie.writeToProperties(cookies);
            NeteaseCookie.writeToProperties(cookies);

            var posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
            if (posix) {
                try {
                    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
                } catch (IOException | UnsupportedOperationException ignored) {
                }
            }
            // 先写入仅所有者可读写的临时文件，再原子替换，避免 cookie 在落盘窗口内被其他用户读取
            temp = dir.resolve("cookie.properties.tmp");
            Files.deleteIfExists(temp);
            if (posix) {
                Files.createFile(temp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } else {
                Files.createFile(temp);
            }
            try (var output = Files.newOutputStream(temp)) {
                cookies.store(output, "Mcedia Platforms cookies");
            }
            try {
                Files.move(temp, COOKIE_PATH, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, COOKIE_PATH, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to save platform cookies: {}", e.getMessage());
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                }
            }
        }
    }
}
