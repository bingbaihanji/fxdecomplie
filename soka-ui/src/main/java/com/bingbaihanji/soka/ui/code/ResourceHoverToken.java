package com.bingbaihanji.soka.ui.code;

import jfx.incubator.scene.control.richtext.CodeArea;
import jfx.incubator.scene.control.richtext.TextPos;

import java.util.regex.Pattern;

/** 编辑器中的资源表达式, 保留原文交给资源表判定包名和歧义. */
record ResourceHoverToken(int row, int start, String text, boolean candidate) {
    // 与资源表的查询长度上限一致, 不扫描整段单行 XML.
    private static final int MAX_LENGTH = 1024;
    // 编号按 32 位有符号或无符号十进制及十六进制处理.
    private static final String NUMBER = "0[xX][0-9a-fA-F]{1,8}|-?[0-9]{1,10}";
    // 不截取更长的标识符, 浮点数或颜色值中的数字.
    private static final Pattern TOKEN = Pattern.compile("(?<![\\p{javaJavaIdentifierPart}.#@])(?:"
            + "(?:[\\w$][\\w$.]*\\.)?R\\.\\w+\\.[\\w$]+"
            + "|L[\\w$/]+/R\\$\\w+;->[\\w$]+:I"
            + "|(?:@[+*]?|\\?)(?:(?:[\\w$.]+:)?\\w+/[\\w.$-]+|" + NUMBER + ")"
            + "|(?<number>" + NUMBER + "))(?![\\p{javaJavaIdentifierPart}.])");

    // 鼠标使用字符下标, 只有键盘插入点允许落在表达式末尾后一列. 未命中时返回 null.
    static ResourceHoverToken at(CodeArea area, TextPos position, boolean keyboard) {
        if (position == null || position.index() >= area.getParagraphCount()) {
            return null;
        }
        String line = area.getPlainText(position.index());
        int column = keyboard ? position.offset() : position.charIndex();
        int from = Math.max(0, column - MAX_LENGTH);
        int to = Math.min(line.length(), column + MAX_LENGTH);
        var matcher = TOKEN.matcher(line).region(from, to).useTransparentBounds(true);
        while (matcher.find() && matcher.start() <= column) {
            if ((column < matcher.end() || keyboard && column == matcher.end())
                    && matcher.end() - matcher.start() <= MAX_LENGTH) {
                return new ResourceHoverToken(position.index(), matcher.start(), matcher.group(),
                        matcher.start("number") >= 0);
            }
        }
        return null;
    }
}
