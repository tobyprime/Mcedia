package top.tobyprime.mcedia_core.client.compat;

import net.minecraft.sounds.SoundSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class SoundPhysicsReflectionTest {

    @Test
    void prefersIdentifierOverloadAndPassesIdUnchanged() throws Exception {
        var method = SoundPhysicsReflection.findProcessSoundMethod(ModernSoundPhysics.class, FakeId.class);
        assertNotNull(method);
        assertEquals(FakeId.class, method.getParameterTypes()[5]);

        var id = new FakeId("mcedia:video_sound");
        var argument = SoundPhysicsReflection.soundIdArgumentFor(method, id);
        assertSame(id, argument);

        method.invoke(null, 7, 1.0D, 2.0D, 3.0D, SoundSource.MASTER, argument);
        assertSame(id, ModernSoundPhysics.lastId);
    }

    @Test
    void fallsBackToStringOverloadAndPassesStringId() throws Exception {
        var method = SoundPhysicsReflection.findProcessSoundMethod(LegacySoundPhysics.class, FakeId.class);
        assertNotNull(method);
        assertEquals(String.class, method.getParameterTypes()[5]);

        var argument = SoundPhysicsReflection.soundIdArgumentFor(method, new FakeId("mcedia:video_sound"));
        assertEquals("mcedia:video_sound", argument);

        // 修复前这里会传入资源 ID 对象，反射调用抛 IllegalArgumentException 并导致兼容被禁用。
        method.invoke(null, 7, 1.0D, 2.0D, 3.0D, SoundSource.MASTER, argument);
        assertEquals("mcedia:video_sound", LegacySoundPhysics.lastId);
    }

    @Test
    void returnsNullWhenNoCompatibleOverloadExists() {
        assertNull(SoundPhysicsReflection.findProcessSoundMethod(NoSoundPhysics.class, FakeId.class));
    }

    public static final class FakeId {
        private final String value;

        FakeId(String value) {
            this.value = value;
        }

        @Override
        public String toString() {
            return value;
        }
    }

    public static final class ModernSoundPhysics {
        static Object lastId;

        public static void processSound(int source, double x, double y, double z, SoundSource category, FakeId sound) {
            lastId = sound;
        }

        public static void processSound(int source, double x, double y, double z, SoundSource category, String sound) {
            throw new AssertionError("String overload must not be chosen when the id overload exists");
        }
    }

    public static final class LegacySoundPhysics {
        static Object lastId;

        public static void processSound(int source, double x, double y, double z, SoundSource category, String sound) {
            lastId = sound;
        }
    }

    public static final class NoSoundPhysics {
        public static void processSound(int source, double x, double y, double z) {
        }
    }
}
