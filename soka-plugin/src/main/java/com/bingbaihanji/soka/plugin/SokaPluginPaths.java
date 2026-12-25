package com.bingbaihanji.soka.plugin;

import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Soka 插件目录解析.
 * <p>优先级: 系统属性 {@code soka.plugins.dir} &gt; fat JAR 同目录 {@code plugins}
 * &gt; 开发模式项目根 {@code bin/plugins}。</p>
 */
public final class SokaPluginPaths {

    /** 可通过系统属性覆盖插件目录 */
    public static final String PLUGINS_DIR_PROPERTY = "soka.plugins.dir";

    private static final System.Logger LOGGER = System.getLogger(SokaPluginPaths.class.getName());

    private SokaPluginPaths() {
        throw new AssertionError("No instances");
    }

    /**
     * 解析插件目录绝对路径, 不会自动创建目录.
     *
     * @return 插件目录路径
     */
    public static Path resolvePluginsDir() {
        String override = System.getProperty(PLUGINS_DIR_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Paths.get(override.trim()).toAbsolutePath().normalize();
        }
        try {
            URL location = SokaPluginPaths.class.getProtectionDomain().getCodeSource().getLocation();
            if (location != null) {
                Path path = Paths.get(location.toURI()).toAbsolutePath().normalize();
                if (Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar")) {
                    return path.getParent().resolve("plugins").normalize();
                }
                Path dir = Files.isDirectory(path) ? path : path.getParent();
                Path projectRoot = findProjectRoot(dir);
                if (projectRoot != null) {
                    return projectRoot.resolve("bin").resolve("plugins").normalize();
                }
                if (dir != null) {
                    return dir.resolve("plugins").normalize();
                }
            }
        } catch (URISyntaxException | RuntimeException e) {
            LOGGER.log(System.Logger.Level.WARNING, "Failed to resolve plugins directory from code source", e);
        }
        return Paths.get("bin", "plugins").toAbsolutePath().normalize();
    }

    private static Path findProjectRoot(Path start) {
        Path current = start;
        for (int depth = 0; current != null && depth < 8; depth++, current = current.getParent()) {
            if (Files.isRegularFile(current.resolve("pom.xml"))
                    && Files.isDirectory(current.resolve("soka-core"))
                    && Files.isDirectory(current.resolve("soka-ui"))) {
                return current;
            }
        }
        return null;
    }
}
