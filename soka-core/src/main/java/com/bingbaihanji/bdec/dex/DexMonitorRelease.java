package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexMonitorFinally.register;

import java.util.Set;

/** 同步块的异常释放证明. 仅沿真实指令边界复制捕获对象, 禁止其他值冒充原异常. */
final class DexMonitorRelease {
    // 禁止实例化.
    private DexMonitorRelease() {
        throw new AssertionError();
    }

    // handler 到 release 之间只允许 move-object 系列, 不能重新绑定锁或改变重抛身份.
    static void verify(DexCode code, DexTypedSsa ssa, Set<Integer> starts, int handler, int rethrow, int lock) {
        var words = code.units();
        int release = rethrow - 1;
        require(handler < release && starts.contains(handler) && starts.contains(release) && starts.contains(rethrow));
        int caught = register(words, handler, 0x0d);
        require(caught != lock && register(words, release, 0x1e) == lock);
        var saved = new DexTypedRegisters(code.registers());
        saved.put(caught, "Ljava/lang/Throwable;", "caught");
        for (int pc = handler + 1; pc < release;) {
            int op = words[pc] & 255;
            require(starts.contains(pc) && op >= 7 && op <= 9 && !ssa.writesSlot(pc, lock));
            pc += saved.move(words, pc);
        }
        require(saved.read(register(words, rethrow, 0x27), "Ljava/lang/Throwable;").equals("caught"));
    }
}
