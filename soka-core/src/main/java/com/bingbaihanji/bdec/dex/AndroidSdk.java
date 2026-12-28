package com.bingbaihanji.bdec.dex;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/** 仅从宿主指定的 SDK 和用户常规安装目录定位 Android 平台, 不读取项目配置. */
public final class AndroidSdk {
    // 只接受数字平台和正式小版本, 排除开发代号和扩展包.
    private static final Pattern PLATFORM = Pattern.compile("android-([1-9][0-9]{0,3})(?:\\.(0|[1-9][0-9]{0,3}))?");

    // 禁止实例化.
    private AndroidSdk() {
        throw new AssertionError();
    }

    /** 查找可读的 android.jar. 正数只匹配对应基础 API, 0 选择最新稳定版, 负数或缺失返回空. */
    public static Optional<Path> platform(int targetApi) {
        Set<Path> roots = new LinkedHashSet<>();
        addRoot(roots, System.getProperty("bdec.android.sdk"));
        addRoot(roots, System.getenv("ANDROID_HOME"));
        addRoot(roots, System.getenv("ANDROID_SDK_ROOT"));
        addRoot(roots, System.getenv("LOCALAPPDATA"), "Android", "Sdk");
        String home = System.getProperty("user.home");
        addRoot(roots, home, "AppData", "Local", "Android", "Sdk");
        addRoot(roots, home, "Library", "Android", "sdk");
        addRoot(roots, home, "Android", "Sdk");
        return platform(targetApi, roots);
    }

    // 忽略非法路径和相对路径, 避免从当前项目目录加载平台.
    private static void addRoot(Set<Path> roots, String base, String... parts) {
        if (base == null || base.isBlank()) {
            return;
        }
        try {
            Path root = Path.of(base, parts);
            if (root.isAbsolute()) {
                roots.add(root.normalize());
            }
        } catch (InvalidPathException ignored) {
            // 单个配置错误不影响其余 SDK 的发现.
        }
    }

    // 按传入顺序搜索, 同版本保留首个匹配结果.
    static Optional<Path> platform(int targetApi, Iterable<Path> roots) {
        if (targetApi < 0) {
            return Optional.empty();
        }
        Path best = null;
        int bestMajor = 0;
        int bestMinor = 0;
        for (Path root : roots) {
            try (var platforms = Files.newDirectoryStream(root.resolve("platforms"), "android-*")) {
                for (Path directory : platforms) {
                    var match = PLATFORM.matcher(directory.getFileName().toString());
                    if (!match.matches()) {
                        continue;
                    }
                    int major = Integer.parseInt(match.group(1));
                    int minor = match.group(2) == null ? 0 : Integer.parseInt(match.group(2));
                    // 整数目标可匹配 37.0, 但不能用 36.1 推断 36 的成员.
                    if (targetApi > 0 && (targetApi != major || minor != 0)) {
                        continue;
                    }
                    if (major < bestMajor || (major == bestMajor && minor <= bestMinor)) {
                        continue;
                    }
                    Path jar = directory.resolve("android.jar");
                    if (!Files.isRegularFile(jar) || !Files.isReadable(jar) || !stable(directory, major, minor)) {
                        continue;
                    }
                    if (targetApi > 0) {
                        return Optional.of(jar);
                    }
                    best = jar;
                    bestMajor = major;
                    bestMinor = minor;
                }
            } catch (IOException | DirectoryIteratorException ignored) {
                // 缺失或不可读的 SDK 不阻断后续查找.
                continue;
            }
        }
        return Optional.ofNullable(best);
    }

    // 若 SDK 附带平台元数据, 排除数字目录下的预览版和版本不一致的安装.
    private static boolean stable(Path directory, int major, int minor) {
        Path source = directory.resolve("source.properties");
        if (Files.notExists(source)) {
            return true;
        }
        Properties info = new Properties();
        try (var input = Files.newInputStream(source)) {
            info.load(input);
        } catch (IOException | IllegalArgumentException ignored) {
            return false;
        }
        String version = major + "." + minor;
        String api = info.getProperty("AndroidVersion.ApiLevel", version).trim();
        return (api.equals(version) || (minor == 0 && api.equals(Integer.toString(major))))
                && info.getProperty("Platform.CodeName", "").isBlank()
                && info.getProperty("AndroidVersion.CodeName", "").isBlank()
                && info.getProperty("AndroidVersion.PreviewSdkInt", "0").trim().equals("0")
                && info.getProperty("AndroidVersion.BetaVersion", "").isBlank()
                && info.getProperty("Pkg.Revision", "1").trim().matches("[0-9]+(\\.[0-9]+)*");
    }
}
