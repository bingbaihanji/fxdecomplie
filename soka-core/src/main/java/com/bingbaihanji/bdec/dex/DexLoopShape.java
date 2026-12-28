package com.bingbaihanji.bdec.dex;

import java.util.Set;

/** 按原型和指令前缀筛选循环候选, 不凭方法名接管同签名的普通方法. */
enum DexLoopShape {
    NONE,
    COMBINE,
    FLOAT_SEARCH,
    OBJECT_SEARCH;

    // 候选仍需通过相应识别器的全部寄存器, 跳转和返回检查.
    static DexLoopShape detect(short[] words, String descriptor) {
        if (words.length < 2 || (words[0] & 255) != 0x12) {
            return NONE;
        }
        return switch (words[1] & 255) {
            case 0x21 -> descriptor.endsWith(")V") && words.length > 8 && (words[4] & 255) == 0x44
                    && (words[6] & 255) == 0x44 && (words[8] & 255) == 0x71 ? COMBINE : NONE;
            case 0x35 -> descriptor.equals("([FIF)I") && words.length > 3 && (words[3] & 255) == 0x44
                    ? FLOAT_SEARCH : NONE;
            case 0x39 -> descriptor.equals("([Ljava/lang/CharSequence;Ljava/lang/CharSequence;)I")
                    && words.length > 5 && (words[5] & 255) == 0x21 ? OBJECT_SEARCH : NONE;
            default -> NONE;
        };
    }

    // 参数名确定前保留循环局部变量, 避免声明冲突.
    Set<String> reserved() {
        return switch (this) {
            case COMBINE -> Set.of("index", "firstValue", "secondValue", "combined");
            case OBJECT_SEARCH -> Set.of("index", "element", "matched");
            case NONE, FLOAT_SEARCH -> Set.of();
        };
    }

    DexFrontend.Preview emit(DexCode code, DexTypedRegisters slots, String owner, String header) {
        return switch (this) {
            case COMBINE -> DexArrayLoop.emit(code, slots, owner, header);
            case FLOAT_SEARCH -> DexArraySearch.emit(code, slots, header);
            case OBJECT_SEARCH -> DexObjectSearch.emit(code, slots, header);
            case NONE -> throw new IllegalArgumentException();
        };
    }
}
