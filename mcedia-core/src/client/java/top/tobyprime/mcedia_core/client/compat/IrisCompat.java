package top.tobyprime.mcedia_core.client.compat;

import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 光影（Iris / Oculus）启用状态检测。
 *
 * <p>Mcedia 的屏幕默认使用自定义 unlit 渲染管线（见 {@code McediaRenderTypes}），
 * 以规避实体光照导致的、随屏幕朝向变化的亮度。但光影包只会替换<b>原版</b>管线
 * 的着色器程序，自定义管线在光影下不会被正确 patch（表现为画面异常、全黑或
 * 完全不显示）。因此检测到光影启用时，渲染层需要回退到原版
 * {@code entityTranslucent}。
 *
 * <p>本类只依赖 FabricLoader 与反射，不直接引用 Iris 的类，因此在没有安装
 * 光影加载器时不会产生额外依赖，也不会因为版本差异导致加载失败。
 * API 在所有版本间通用（1.21.8 ~ 26.3）。
 */
public final class IrisCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger(IrisCompat.class);

    /** 光影状态轮询间隔：光影切换会触发完整重载，1 秒的粒度足够。 */
    private static final long REFRESH_INTERVAL_NANOS = 1_000_000_000L;

    private interface Probe {
        boolean isShaderPackInUse() throws Exception;
    }

    private static volatile Probe probe;
    private static volatile boolean shaderPackInUse;
    private static volatile boolean probed;
    private static volatile long lastProbeNanos;

    private IrisCompat() {
    }

    /**
     * 在客户端初始化时调用。未安装光影加载器时为空操作。
     */
    public static void init() {
        Probe resolved = resolve();
        if (resolved == null) {
            return;
        }
        probe = resolved;
        probed = false;
        // 立刻探测一次，便于在日志里确认初始状态
        isShaderPackInUse();
        LOGGER.info("已检测到光影加载器，当前光影状态：{}", shaderPackInUse ? "启用（回退原版管线）" : "关闭（使用自定义管线）");
    }

    /**
     * 当前是否启用了光影包。结果按 {@link #REFRESH_INTERVAL_NANOS} 缓存，
     * 可以在每帧渲染路径上安全调用。
     */
    public static boolean isShaderPackInUse() {
        Probe currentProbe = probe;
        if (currentProbe == null) {
            return false;
        }

        long now = System.nanoTime();
        if (!probed || now - lastProbeNanos >= REFRESH_INTERVAL_NANOS) {
            synchronized (IrisCompat.class) {
                if (!probed || now - lastProbeNanos >= REFRESH_INTERVAL_NANOS) {
                    refresh(currentProbe);
                    lastProbeNanos = now;
                    probed = true;
                }
            }
        }
        return shaderPackInUse;
    }

    private static void refresh(Probe currentProbe) {
        boolean current;
        try {
            current = currentProbe.isShaderPackInUse();
        } catch (Throwable t) {
            // 光影加载器在重载期间可能抛错，按未启用处理即可（下次轮询会重试）
            LOGGER.debug("读取光影状态失败，按未启用处理", t);
            current = false;
        }
        if (current != shaderPackInUse) {
            LOGGER.info("光影状态变更：{}", current ? "启用（回退原版管线）" : "关闭（使用自定义管线）");
        }
        shaderPackInUse = current;
    }

    private static Probe resolve() {
        if (!FabricLoader.getInstance().isModLoaded("iris")
                && !FabricLoader.getInstance().isModLoaded("oculus")) {
            return null;
        }

        // Iris API v0：Iris 与 Oculus 都提供，最稳定的入口
        try {
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Method getInstance = apiClass.getMethod("getInstance");
            Method isShaderPackInUse = apiClass.getMethod("isShaderPackInUse");
            return () -> {
                Object api = getInstance.invoke(null);
                return api != null && Boolean.TRUE.equals(isShaderPackInUse.invoke(api));
            };
        } catch (Throwable ignored) {
            // 继续尝试内部 API
        }

        // 内部 API 兜底：当前加载的光影包名（未启用时为空）
        try {
            Class<?> irisClass = Class.forName("net.irisshaders.iris.Iris");
            Method getCurrentPackName = irisClass.getMethod("getCurrentPackName");
            return () -> getCurrentPackName.invoke(null) instanceof String name && !name.isEmpty();
        } catch (Throwable ignored) {
            // 无法解析
        }

        LOGGER.warn("检测到 Iris/Oculus 但无法读取光影状态，光影兼容将不可用");
        return null;
    }
}
