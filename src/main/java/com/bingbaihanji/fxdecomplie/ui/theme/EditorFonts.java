package com.bingbaihanji.fxdecomplie.ui.theme;

import javafx.scene.text.Font;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URL;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 编辑器字体统一加载工具
 * <p>
 * 统一各代码视图与十六进制视图的字体回退顺序:
 * 内置 FiraCode-Light → 指定字体族 → 回退字体族。
 * 对字号与字体族组合做小缓存,避免切换字号或重建视图时重复调用
 * {@link Font#loadFont(String, double)}。
 * </p>
 *
 * @author bingbaihanji
 */
public final class EditorFonts {

    private static final Logger log = LoggerFactory.getLogger(EditorFonts.class);

    /** 内置 Fira Code Light 字体资源路径 */
    public static final String FIRA_CODE_LIGHT_RESOURCE = "/ttf/FiraCode-Light.ttf";

    /** 默认回退字体族 */
    private static final String DEFAULT_FALLBACK_FAMILY = "Consolas";

    /** 字体缓存:键包含字号与最终解析出的字体族 */
    private static final Map<FontKey, Font> FONT_CACHE = new ConcurrentHashMap<>();

    private EditorFonts() {
        throw new AssertionError("utility class");
    }

    /**
     * 加载编辑器字体
     * <p>
     * 优先级:内置 FiraCode-Light → 指定字体族 → Consolas 回退
     * </p>
     *
     * @param size       字号
     * @param fontFamily 指定字体族,为空时直接使用 Consolas
     * @return 加载后的字体
     */
    public static Font load(int size, String fontFamily) {
        return load((double) size, fontFamily, DEFAULT_FALLBACK_FAMILY);
    }

    /**
     * 使用默认回退字体族加载编辑器字体
     *
     * @param size 字号
     * @return 加载后的字体
     */
    public static Font loadDefault(double size) {
        return load(size, null, DEFAULT_FALLBACK_FAMILY);
    }

    /**
     * 加载字体并指定最终回退字体族
     *
     * @param size           字号
     * @param fontFamily     指定字体族,为空时使用回退字体族
     * @param fallbackFamily 回退字体族,为空时使用 Consolas
     * @return 加载后的字体
     */
    public static Font load(double size, String fontFamily, String fallbackFamily) {
        String fallback = fallbackFamily != null && !fallbackFamily.isBlank()
                ? fallbackFamily : DEFAULT_FALLBACK_FAMILY;
        String resolvedFamily = fontFamily != null && !fontFamily.isBlank()
                ? fontFamily : fallback;
        FontKey key = new FontKey(size, resolvedFamily);
        Font cached = FONT_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        Font loaded = createFont(size, resolvedFamily);
        Font existing = FONT_CACHE.putIfAbsent(key, loaded);
        return existing != null ? existing : loaded;
    }

    /** 按优先级创建字体:内置 FiraCode-Light → 解析后的系统字体族 */
    private static Font createFont(double size, String resolvedFamily) {
        try {
            URL url = EditorFonts.class.getResource(FIRA_CODE_LIGHT_RESOURCE);
            if (url != null) {
                Font font = Font.loadFont(url.toExternalForm(), size);
                if (font != null) {
                    return font;
                }
            }
        } catch (Exception ignored) {
            log.debug("加载自定义字体失败,回退到系统字体", ignored);
        }
        return Font.font(resolvedFamily, size);
    }

    /** 字体缓存键 */
    private record FontKey(double size, String fontFamily) {
    }
}
