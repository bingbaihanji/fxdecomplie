package com.bingbaihanji.soka.plugin;

import com.bingbaihanji.sunsen.api.PluginDescriptor;
import com.bingbaihanji.sunsen.api.PluginLoadError;
import com.bingbaihanji.sunsen.core.DefaultPluginManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Soka 插件宿主入口: 基于项目内置 Sunsen 框架加载 {@code plugins/} 目录中的插件.
 */
public final class SokaPlugins {

    private static final System.Logger LOGGER = System.getLogger(SokaPlugins.class.getName());

    private static volatile DefaultPluginManager manager;

    private static volatile boolean started;

    private SokaPlugins() {
        throw new AssertionError("No instances");
    }

    /**
     * 启动插件运行时: 创建插件目录, 加载并启动全部插件. 幂等.
     */
    public static synchronized void start() {
        if (started && manager != null) {
            return;
        }
        Path pluginsDir = SokaPluginPaths.resolvePluginsDir();
        try {
            Files.createDirectories(pluginsDir);
        } catch (IOException e) {
            LOGGER.log(System.Logger.Level.WARNING, () -> "Failed to create plugins directory: " + pluginsDir, e);
        }
        DefaultPluginManager pluginManager = new DefaultPluginManager();
        pluginManager.setParentClassLoader(SokaPlugins.class.getClassLoader());
        pluginManager.setPluginsDir(pluginsDir);
        List<PluginLoadError> errors = java.util.List.of();
        try {
            errors = pluginManager.loadPluginsWithResult();
        } catch (RuntimeException e) {
            LOGGER.log(System.Logger.Level.ERROR, () -> "Failed to load plugins from " + pluginsDir, e);
        }
        for (PluginLoadError error : errors) {
            LOGGER.log(System.Logger.Level.WARNING,
                    () -> "Plugin load error: " + error.pluginId() + " (" + error.jarPath() + ")",
                    error.cause());
        }
        // 扩展已经在加载期注册. onStart 启动的 MCP 线程此时就需要构造完整的引擎列表.
        manager = pluginManager;
        try {
            pluginManager.startPlugins();
        } catch (RuntimeException e) {
            LOGGER.log(System.Logger.Level.ERROR, () -> "Failed to start plugins", e);
        }
        started = true;
    }

    /**
     * 停止并卸载全部插件. 幂等.
     */
    public static synchronized void stop() {
        DefaultPluginManager current = manager;
        manager = null;
        started = false;
        if (current == null) {
            return;
        }
        try {
            current.stopPlugins();
        } catch (RuntimeException e) {
            LOGGER.log(System.Logger.Level.WARNING, () -> "Failed to stop plugins", e);
        }
        try {
            current.unloadPlugins();
        } catch (RuntimeException e) {
            LOGGER.log(System.Logger.Level.WARNING, () -> "Failed to unload plugins", e);
        }
        try {
            current.close();
        } catch (RuntimeException e) {
            LOGGER.log(System.Logger.Level.WARNING, () -> "Failed to close plugin manager", e);
        }
    }

    public static boolean isStarted() {
        return started && manager != null;
    }

    public static Path pluginsDir() {
        return SokaPluginPaths.resolvePluginsDir();
    }

    public static List<PluginDescriptor> plugins() {
        DefaultPluginManager current = manager;
        return current == null ? List.of() : current.getPlugins();
    }

    public static Optional<PluginDescriptor> plugin(String pluginId) {
        DefaultPluginManager current = manager;
        return current == null ? Optional.empty() : current.getPlugin(pluginId);
    }

    public static <T> List<T> extensions(Class<T> extensionPoint) {
        DefaultPluginManager current = manager;
        if (current == null) {
            return List.of();
        }
        try {
            return current.getExtensions(extensionPoint);
        } catch (Throwable t) {
            LOGGER.log(System.Logger.Level.WARNING,
                    () -> "Failed to resolve plugin extensions: " + extensionPoint.getName(), t);
            return List.of();
        }
    }

    public static <T> Optional<T> firstExtension(Class<T> extensionPoint) {
        List<T> list = extensions(extensionPoint);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.getFirst());
    }
}
