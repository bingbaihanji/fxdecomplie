package com.bingbaihanji.bdec.dex;

/** 保存方法的访问标志, 寄存器数量, 入参字数和未经解码的 16 位代码单元. */
record DexCode(int accessFlags, int registers, int inputs, short[] units) {
    // 隔离调用方持有的原始数组.
    DexCode {
        units = units.clone();
    }

    /** 返回副本, 避免调用方修改已读取的代码. */
    @Override
    public short[] units() {
        return units.clone();
    }
}
