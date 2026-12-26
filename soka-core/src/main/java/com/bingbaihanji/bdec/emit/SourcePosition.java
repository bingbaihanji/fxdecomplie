package com.bingbaihanji.bdec.emit;

/** 原始类内部名, 方法名及描述符, JVM 字节偏移, 最终 Java 源码行号(从 1 开始). */
public record SourcePosition(String owner, String method, int offset, int line) { }
