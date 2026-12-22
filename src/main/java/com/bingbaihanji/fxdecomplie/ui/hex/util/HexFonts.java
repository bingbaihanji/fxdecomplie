package com.bingbaihanji.fxdecomplie.ui.hex.util;

import com.bingbaihanji.fxdecomplie.ui.theme.EditorFonts;
import javafx.scene.text.Font;

/**
 * 十六进制视图字体加载工具,统一委托 {@link EditorFonts},失败时回退到 Monospaced
 */
public final class HexFonts {

    public static final String FIRA_CODE_LIGHT_RESOURCE = EditorFonts.FIRA_CODE_LIGHT_RESOURCE;

    private static final double DEFAULT_SIZE = 13.0;

    private static final String MONOSPACE_FALLBACK_FAMILY = "Monospaced";

    private HexFonts() {
    }

    public static Font defaultHexFont() {
        return firaCodeLight(DEFAULT_SIZE);
    }

    public static Font firaCodeLight(double size) {
        return EditorFonts.load(size, null, MONOSPACE_FALLBACK_FAMILY);
    }
}
