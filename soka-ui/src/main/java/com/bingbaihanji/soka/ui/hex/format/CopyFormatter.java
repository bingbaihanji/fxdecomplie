package com.bingbaihanji.soka.ui.hex.format;

@FunctionalInterface
public interface CopyFormatter {

    String format(byte[] data, long offset);
}
