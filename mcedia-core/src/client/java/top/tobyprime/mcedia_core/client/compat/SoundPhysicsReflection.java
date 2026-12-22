package top.tobyprime.mcedia_core.client.compat;

import net.minecraft.sounds.SoundSource;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Method;

/**
 * Sound Physics Remastered 的反射查找辅助，与 Minecraft 版本的资源 ID 类型无关。
 */
final class SoundPhysicsReflection {
    private SoundPhysicsReflection() {
    }

    /**
     * 优先查找新版 {@code processSound(int, double, double, double, SoundSource, <idType>)}，
     * 找不到时回退到旧版 {@code String} 重载。
     */
    static @Nullable Method findProcessSoundMethod(Class<?> soundPhysicsClass, Class<?> idType) {
        try {
            return soundPhysicsClass.getMethod(
                    "processSound",
                    int.class,
                    double.class,
                    double.class,
                    double.class,
                    SoundSource.class,
                    idType
            );
        } catch (NoSuchMethodException ignored) {
        }

        try {
            return soundPhysicsClass.getMethod(
                    "processSound",
                    int.class,
                    double.class,
                    double.class,
                    double.class,
                    SoundSource.class,
                    String.class
            );
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /**
     * 按解析到的重载决定声音 ID 实参：旧版 {@code String} 重载必须传字符串，否则反射调用会抛
     * {@link IllegalArgumentException} 并导致兼容被整体禁用。
     */
    static Object soundIdArgumentFor(Method processSound, Object soundId) {
        var parameterTypes = processSound.getParameterTypes();
        if (parameterTypes[parameterTypes.length - 1] == String.class) {
            return soundId.toString();
        }
        return soundId;
    }
}
