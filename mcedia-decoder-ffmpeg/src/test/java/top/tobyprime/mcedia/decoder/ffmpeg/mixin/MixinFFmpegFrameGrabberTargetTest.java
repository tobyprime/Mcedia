package top.tobyprime.mcedia.decoder.ffmpeg.mixin;

import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验 MixinFFmpegFrameGrabber 的注入目标在当前 JavaCV 版本中仍然存在。
 * <p>
 * mixins.json 设置了 defaultRequire=1，目标方法一旦被 JavaCV 改名或改签名，游戏启动时会直接失败；
 * 这里在单测阶段提前暴露。测试 classpath 不包含 Mixin 依赖，因此不加载 Mixin 类本身，只检查其字节码常量。
 */
class MixinFFmpegFrameGrabberTargetTest {
    private static final String TARGET_DESCRIPTOR = "processImage()V";
    private static final String MIXIN_CLASS_RESOURCE = "top/tobyprime/mcedia/decoder/ffmpeg/mixin/MixinFFmpegFrameGrabber.class";

    @Test
    void javacvStillDeclaresNoArgVoidProcessImage() throws Exception {
        Method method = FFmpegFrameGrabber.class.getDeclaredMethod("processImage");

        assertEquals(void.class, method.getReturnType());
        assertEquals(0, method.getParameterCount());
        assertFalse(Modifier.isStatic(method.getModifiers()));
    }

    @Test
    void mixinInjectsIntoProcessImageDescriptor() throws IOException {
        String classConstants = readResource(MIXIN_CLASS_RESOURCE);

        assertTrue(classConstants.contains(TARGET_DESCRIPTOR),
                "MixinFFmpegFrameGrabber 应注入 " + TARGET_DESCRIPTOR);
        assertTrue(classConstants.contains("org/bytedeco/javacv/FFmpegFrameGrabber"),
                "MixinFFmpegFrameGrabber 应以 FFmpegFrameGrabber 为目标");
    }

    @Test
    void mixinConfigRegistersGrabberMixin() throws IOException {
        String json = readResource("mcedia.decoder.ffmpeg.mixins.json");

        assertTrue(json.contains("\"MixinFFmpegFrameGrabber\""));
    }

    private static String readResource(String name) throws IOException {
        try (InputStream in = MixinFFmpegFrameGrabberTargetTest.class.getClassLoader().getResourceAsStream(name)) {
            assertNotNull(in, "missing resource " + name);
            // ISO_8859_1 逐字节映射，可在 class 常量池中直接搜索 ASCII 常量
            return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
