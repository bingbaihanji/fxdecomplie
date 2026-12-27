import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.service.workspace.WorkspaceClassBytecodeProvider;
import com.bingbaihanji.soka.service.workspace.WorkspaceSessionRegistry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** 通过正式工作区转换链路导出指定包的审计输入, 不执行 APK. */
public final class AndroidQuality {
    // 每次使用独立的缓存和输出目录, 禁止复用上轮残留的类文件.
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !args[1].matches("[\\p{L}\\p{N}_$]+(?:/[\\p{L}\\p{N}_$]+)*/")) {
            throw new IllegalArgumentException("<apk> <package/prefix/> <new-directory>");
        }
        Path out = Files.createDirectory(Path.of(args[2]).toAbsolutePath());
        System.setProperty("soka.appDir", out.toString());
        var sessions = new WorkspaceSessionRegistry();
        var workspace = sessions.open(Path.of(args[0]).toRealPath()).join().workspace();
        int count = 0;
        int failed = 0;
        try {
            var provider = new WorkspaceClassBytecodeProvider(workspace);
            for (var node : workspace.androidClasses()) {
                String owner = DecompilerContext.normalizeInternalName(node.fullPath());
                if (!owner.startsWith(args[1])) {
                    continue;
                }
                try {
                    if (!owner.matches("[\\p{L}\\p{N}_$-]+(?:/[\\p{L}\\p{N}_$-]+)*")) {
                        throw new IllegalArgumentException("Invalid class path");
                    }
                    var bytes = provider.getClassBytes(owner);
                    var file = out.resolve("classes").resolve(owner + ".class");
                    Files.createDirectories(file.getParent());
                    Files.write(file, bytes, StandardOpenOption.CREATE_NEW);
                    count++;
                } catch (Exception failure) {
                    System.err.println("FAIL " + owner + " " + failure);
                    failed++;
                }
            }
            System.out.printf("TOTAL %d extracted=%d failed=%d%n", workspace.androidClasses().size(), count, failed);
            if (failed > 0 || count == 0) {
                throw new IllegalStateException("Incomplete sample");
            }
        } finally {
            sessions.unregister(workspace);
            workspace.close();
        }
    }
}
