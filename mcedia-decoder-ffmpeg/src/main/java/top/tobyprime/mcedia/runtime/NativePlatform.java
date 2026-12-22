package top.tobyprime.mcedia.runtime;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Platform detection and JavaCPP native naming conventions for the native runtime. */
public final class NativePlatform {
    public static final String UNSUPPORTED = "unsupported";

    /** Every platform the native runtime can be downloaded for. */
    public static final List<String> SUPPORTED = List.of(
            "windows-x86_64",
            "linux-x86_64",
            "linux-arm64",
            "macosx-x86_64",
            "macosx-arm64");

    /** JNI libraries that must exist for the FFmpeg decoder to work. */
    static final List<String> REQUIRED_JNI_LIBRARIES = List.of(
            "jnijavacpp",
            "jniavutil",
            "jniavcodec",
            "jniavformat",
            "jniavfilter",
            "jniavdevice",
            "jniswresample",
            "jniswscale");

    private static final Pattern NATIVE_FILE = Pattern.compile(".+\\.(dll|dylib|so)(\\.\\d+)*");

    private NativePlatform() {
    }

    public static String detect() {
        return detect(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
    }

    public static String detect(String osName, String archName) {
        String osValue = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String archValue = archName == null ? "" : archName.toLowerCase(Locale.ROOT);
        String os;
        if (osValue.startsWith("windows")) os = "windows";
        else if (osValue.contains("mac") || osValue.contains("darwin")) os = "macosx";
        else if (osValue.contains("linux")) os = "linux";
        else return UNSUPPORTED;

        String arch;
        if (archValue.equals("amd64") || archValue.equals("x86_64")) arch = "x86_64";
        else if (archValue.equals("aarch64") || archValue.equals("arm64")) arch = "arm64";
        else return UNSUPPORTED;
        String platform = os + "-" + arch;
        return isSupported(platform) ? platform : UNSUPPORTED;
    }

    public static boolean isSupported(String platform) {
        return platform != null && SUPPORTED.contains(platform);
    }

    /** File name JavaCPP uses for {@code library} on {@code platform}, e.g. {@code libjniavutil.so}. */
    public static String libraryFileName(String platform, String library) {
        if (platform.startsWith("windows-")) return library + ".dll";
        if (platform.startsWith("macosx-")) return "lib" + library + ".dylib";
        return "lib" + library + ".so";
    }

    /** True when the JavaCPP/FFmpeg natives for {@code platform} ship inside the Mod jar. */
    public static boolean hasBundledNatives(String platform) {
        return hasBundledNatives(platform, NativePlatform.class.getClassLoader());
    }

    static boolean hasBundledNatives(String platform, ClassLoader loader) {
        if (!isSupported(platform) || loader == null) return false;
        String javacpp = "org/bytedeco/javacpp/" + platform + "/" + libraryFileName(platform, "jnijavacpp");
        String avutil = "org/bytedeco/ffmpeg/" + platform + "/" + libraryFileName(platform, "jniavutil");
        return loader.getResource(javacpp) != null && loader.getResource(avutil) != null;
    }

    /** @deprecated natives are detected per platform; use {@link #hasBundledNatives(String)}. */
    @Deprecated
    public static boolean isWindowsBuiltin() {
        String platform = detect();
        return "windows-x86_64".equals(platform) && hasBundledNatives(platform);
    }

    static boolean isNativeLibraryFile(String fileName) {
        return fileName != null && NATIVE_FILE.matcher(fileName.toLowerCase(Locale.ROOT)).matches();
    }
}
