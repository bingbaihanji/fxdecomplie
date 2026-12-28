package com.bingbaihanji.bdec;

import com.bingbaihanji.bdec.decompiler.diagnostic.DecompilerDiagnostic;
import com.bingbaihanji.bdec.decompiler.diagnostic.DiagnosticLevel;
import com.bingbaihanji.bdec.util.ClassNames;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;

/**
 * BDEC 命令行接口(CLI),提供反编译引擎的命令行交互功能.
 *
 * <p>用法示例:</p>
 * <pre>
 *   java -jar bdec.jar --help
 *   java -jar bdec.jar -class &lt;classfile&gt; [outputDir]
 *   java -jar bdec.jar -jar &lt;jarfile&gt; [outputDir]
 *   java -jar bdec.jar --warnings -jar &lt;jarfile&gt; [outputDir]
 * </pre>
 */
public final class BdecCli {

    /** 当前版本号(引用 {@link BuildInfo} 单一事实源) */
    private static final String VERSION = BuildInfo.VERSION;

    /** 命令行帮助信息模板 */
    private static final String HELP = """
                                       BDEC (Bingbaihanji Decompiler) v%s — Java 反编译引擎

                                       用法:
                                         java -jar bdec.jar [选项]

                                       选项:
                                         --help, -h               显示此帮助信息
                                         --version, -v            显示版本号
                                         --warnings               将每类警告输出到 stderr 并在结束时汇总
                                         -class <文件> [输出目录]  反编译单个 .class 文件
                                                                  输出目录默认为当前目录
                                         -jar <文件> [输出目录]    反编译 JAR 包中全部 .class 文件
                                                                  输出目录默认为当前目录

                                       示例:
                                         java -jar bdec.jar -class "D:/hello/Hello.class" "D:/hello/"
                                         java -jar bdec.jar -jar "test.jar" ./
                                         java -jar bdec.jar -jar "lib.jar" ./output/
                                         java -jar bdec.jar --warnings -jar "lib.jar" ./output/

                                       输出:
                                         对每个类 com.example.Foo,生成 输出目录/com/example/Foo.java
                                       """.formatted(VERSION);

    /**
     * 命令行主入口方法,解析参数并分派到相应的反编译处理逻辑.
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) {
        if (args.length == 0) {
            System.out.println(HELP);
            return;
        }

        // 先剥离全局 flag(--warnings 可出现在命令前后), 剩余位置参数照常分派
        boolean showWarnings = false;
        List<String> commandArgs = new ArrayList<>(args.length);
        for (String arg : args) {
            if ("--warnings".equalsIgnoreCase(arg)) {
                showWarnings = true;
            } else {
                commandArgs.add(arg);
            }
        }
        if (commandArgs.isEmpty()) {
            System.out.println(HELP);
            return;
        }

        String cmd = commandArgs.get(0).toLowerCase();
        String[] rest = commandArgs.subList(1, commandArgs.size()).toArray(new String[0]);
        switch (cmd) {
            case "--help", "-h" -> System.out.println(HELP);
            case "--version", "-v" -> System.out.println("bdec v" + VERSION);
            case "-class" -> decompileClass(rest, showWarnings);
            case "-jar" -> decompileJar(rest, showWarnings);
            default -> {
                System.err.println("Unknown option: " + commandArgs.get(0));
                System.err.println("Use --help for usage information.");
                System.exit(1);
            }
        }
    }

    /**
     * 反编译单个 .class 文件.
     *
     * <p>用法:{@code -class <classfile> [outputDir]}</p>
     *
     * @param args         命令行参数数组(已剥离全局 flag,args[0] 为 class 文件)
     * @param showWarnings 是否将 result.warnings() 输出到 stderr 并汇总
     */
    private static void decompileClass(String[] args, boolean showWarnings) {
        if (args.length < 1) {
            System.err.println("Usage: -class <classfile> [outputDir]");
            System.exit(1);
        }

        Path classFile = Path.of(args[0]);
        Path outputDir = args.length >= 2 ? Path.of(args[1]) : Path.of(".");

        if (!Files.exists(classFile)) {
            System.err.println("Error: class file not found: " + classFile);
            System.exit(1);
        }

        WarningSummary summary = showWarnings ? new WarningSummary() : null;
        try {
            byte[] bytes = Files.readAllBytes(classFile);
            BdecConfig config = BdecConfig.defaults();
            List<DecompilerDiagnostic> diags = new ArrayList<>();
            BdecEngine engine = new BdecEngine(config, diags::add);

            // 直接从 class 文件字节中读取内部名称(最可靠的方式)
            String name = readInternalName(bytes, classFile.toString());

            // 创建类字节加载器以支持内部类反编译.
            // 解析 class 文件的包目录并从 classes 根目录加载内部类.
            // 例如外部类在 target/classes/com/example/Outer.class,
            // 内部类 target/classes/com/example/Outer$Inner.class
            // 需要从 classes 根目录通过内部名称加载.
            Path classFileParent = classFile.toAbsolutePath().getParent();
            // 通过从类文件路径中移除包目录来查找 classes 根目录
            Path classesRoot = classFileParent;
            int slashIdx = name.lastIndexOf('/');
            if (slashIdx >= 0) {
                String packagePath = name.substring(0, slashIdx);
                String parentPath = classFileParent.toString().replace('\\', '/');
                if (parentPath.endsWith(packagePath)) {
                    classesRoot = Path.of(parentPath.substring(0,
                            parentPath.length() - packagePath.length()));
                }
            }
            final Path root = classesRoot;
            java.util.function.Function<String, byte[]> loader = innerName -> {
                try {
                    Path innerFile = root.resolve(innerName + ".class");
                    if (Files.exists(innerFile)) {
                        return Files.readAllBytes(innerFile);
                    }
                } catch (Exception ignored) {
                }
                return null;
            };
            DecompileContext ctx = new DecompileContext(config, loader);
            BdecResult result = engine.decompile(name, bytes, ctx);
            if (summary != null) {
                summary.record(name, result.warnings());
            }

            if (!result.success()) {
                System.err.println("Decompile failed: " +
                        (result.cause() != null ? result.cause().getMessage() : "unknown"));
                if (summary != null) {
                    summary.printSummary(1);
                }
                System.exit(1);
            }

            // 将反编译结果写入输出文件
            writeJavaFile(outputDir, name, result.decompiledCode());

            // 输出诊断信息(--warnings 开启时已由 result.warnings() 统一输出, 避免重复)
            if (!showWarnings) {
                for (var d : diags) {
                    if (d.level() == DiagnosticLevel.ERROR || d.level() == DiagnosticLevel.WARNING) {
                        System.err.println("  " + d.level() + " [" + d.phase() + "] " + d.message());
                    }
                }
            }

            System.out.println("Decompiled: " + name + " → " +
                    outputDir.resolve(ClassNames.sourceInternalName(name).replace('/', File.separatorChar) + ".java"));
            if (summary != null) {
                summary.printSummary(1);
            }

        } catch (Exception e) {
            System.err.println("Error decompiling " + classFile + ": " + e.getMessage());
            if (isDebugEnabled()) {
                e.printStackTrace(System.err);
            }
            System.exit(1);
        }
    }

    /**
     * 反编译整个 JAR 包中的所有 .class 文件.
     *
     * <p>用法:{@code -jar <jarfile> [outputDir]}</p>
     *
     * @param args         命令行参数数组(已剥离全局 flag,args[0] 为 JAR 文件)
     * @param showWarnings 是否将 result.warnings() 输出到 stderr 并汇总
     */
    private static void decompileJar(String[] args, boolean showWarnings) {
        if (args.length < 1) {
            System.err.println("Usage: -jar <jarfile> [outputDir]");
            System.exit(1);
        }

        Path jarFile = Path.of(args[0]);
        Path outputDir = args.length >= 2 ? Path.of(args[1]) : Path.of(".");

        if (!Files.exists(jarFile)) {
            System.err.println("Error: JAR file not found: " + jarFile);
            System.exit(1);
        }

        BdecConfig config = BdecConfig.defaults();
        List<DecompilerDiagnostic> diags = new ArrayList<>();
        BdecEngine engine = new BdecEngine(config, diags::add);
        WarningSummary summary = showWarnings ? new WarningSummary() : null;

        int success = 0, failed = 0;

        // 第一阶段:读取 JAR 中全部 .class 字节(内部名 → 字节),跳过 module-info/package-info.
        // 参考 CFR(ClassFileSourceImpl 预扫描 class→jar 映射),Procyon(JarTypeLoader 按名
        // 回查)与 Vineflower(StructContext name→unit 映射):先建立映射,再按内部名惰性读.
        Map<String, byte[]> classBytes = new java.util.HashMap<>();
        try (JarInputStream jis = new JarInputStream(
                new BufferedInputStream(Files.newInputStream(jarFile)))
        ) {
            JarEntry entry;
            while ((entry = jis.getNextJarEntry()) != null) {
                String name = entry.getName();
                if (!name.endsWith(".class")) {
                    continue;
                }
                if (name.endsWith("module-info.class") || name.endsWith("package-info.class")) {
                    continue;
                }
                String internalName = name.substring(0, name.length() - 6);
                classBytes.put(internalName, jis.readAllBytes());
            }
        } catch (IOException e) {
            System.err.println("Error reading JAR: " + e.getMessage());
            System.exit(1);
        }

        // 第二阶段:逐顶层类反编译.内部/匿名类(名含 $)由外层反编译时经 loader
        // 内联进外层输出(InnerClassDecompiler/AnonymousClassRewriter/EnumRewriter),
        // 不再单独输出带 $ 的文件(那是非法类名).loader 从映射按内部名惰性读.
        for (Map.Entry<String, byte[]> entry : classBytes.entrySet()) {
            String internalName = entry.getKey();
            if (internalName.indexOf('$') >= 0 && !internalName.endsWith("-IA")) {
                continue; // 跳过内部/匿名类,由外层内联
            }
            try {
                java.util.function.Function<String, byte[]> loader =
                        name -> classBytes.get(name);
                DecompileContext ctx = new DecompileContext(config, loader);
                BdecResult result = engine.decompile(internalName, entry.getValue(), ctx);
                if (summary != null) {
                    summary.record(internalName, result.warnings());
                }

                if (result.success()) {
                    writeJavaFile(outputDir, internalName, result.decompiledCode());
                    success++;
                    System.out.println("  OK  " + internalName);
                } else {
                    failed++;
                    System.err.println("  FAIL " + internalName + ": " +
                            (result.cause() != null ? result.cause().getMessage() : "unknown"));
                }
            } catch (Exception e) {
                failed++;
                System.err.println("  FAIL " + internalName + ": " + e.getMessage());
            }

            // 每处理 100 个类输出一次进度
            if ((success + failed) % 100 == 0) {
                System.out.println("  ... " + success + " OK, " + failed + " failed");
            }
        }

        System.out.println("\nDone: " + success + " classes decompiled, " + failed + " failed");
        System.out.println("Output: " + outputDir.toAbsolutePath().normalize());
        if (summary != null) {
            summary.printSummary(success + failed);
        }
    }

    /**
     * 将 Java 源代码写入输出目录中对应的文件路径.
     *
     * <p>根据内部类名自动创建目录结构并写入 .java 源文件.</p>
     *
     * @param outputDir    输出根目录
     * @param internalName 类的内部名称(如 {@code com/example/Foo})
     * @param source       Java 源代码字符串
     * @throws IOException 当文件写入失败时抛出
     */
    private static void writeJavaFile(Path outputDir, String internalName, String source) throws IOException {
        Path outPath = outputDir.resolve(ClassNames.sourceInternalName(internalName).replace('/', File.separatorChar) + ".java");
        Files.createDirectories(outPath.getParent());
        Files.writeString(outPath, source);
    }

    /**
     * 从 class 文件字节码中提取类的内部名称.
     *
     * <p>通过 {@link com.bingbaihanji.bdec.bytecode.parser.ClassFileReader}
     * 解析字节码获取内部名称,比从文件路径推导更加可靠.</p>
     *
     * <p>Class 文件布局:magic(4字节) + minor(2字节) + major(2字节) + cp_count(2字节) + cp...<br>
     * 由于常量池长度可变,不能简单从固定偏移量读取 this_class 索引,
     * 因此使用 ClassFileReader 进行完整解析.</p>
     *
     * @param bytes        class 文件的字节数组
     * @param fallbackPath 解析失败时的回退文件路径
     * @return 类的内部名称
     */
    private static String readInternalName(byte[] bytes, String fallbackPath) {
        try {
            var reader = new com.bingbaihanji.bdec.bytecode.parser.ClassFileReader();
            var model = reader.read(fallbackPath, bytes);
            return model.internalName();
        } catch (Exception e) {
            // 解析失败时的回退方案:从文件路径提取简单类名
            String fileName = java.nio.file.Path.of(fallbackPath).getFileName().toString();
            return fileName.endsWith(".class")
                    ? fileName.substring(0, fileName.length() - 6) : fileName;
        }
    }

    /**
     * 警告逐条输出与汇总统计(--warnings 模式).
     *
     * <p>将每个类的 {@link BdecResult#warnings()} 逐条打印到 stderr, 并统计
     * SourceCleanup 兜底警告:按级别(compile-safety-net / semantic-repair)
     * 与规则名计数, 其余无法归类的警告计入 other. SourceCleanup 的逐方法
     * 摘要行是聚合信息, 单独计数而不重复计入规则次数.</p>
     */
    private static final class WarningSummary {

        /** 固定的 source-cleanup 级别顺序. */
        private static final String[] CLEANUP_LEVELS = {"compile-safety-net", "semantic-repair"};

        /** source-cleanup 单条 warning 前缀. */
        private static final String CLEANUP_WARNING_PREFIX = "source-cleanup[";

        /** source-cleanup 逐方法摘要 warning 前缀. */
        private static final String CLEANUP_SUMMARY_PREFIX = "source-cleanup summary";

        /** 级别 → (规则名 → 次数), 使用 LinkedHashMap 保持输出顺序稳定. */
        private final Map<String, Map<String, Integer>> cleanupRules = new LinkedHashMap<>();

        /** 非 source-cleanup 警告数. */
        private int otherWarnings;

        /** source-cleanup 逐方法摘要行数(聚合信息, 不重复计入规则次数). */
        private int cleanupSummaryLines;

        /** 产生过警告的类数. */
        private int classesWithWarnings;

        /** 已分类的警告总数(规则次数 + 其他). */
        private int totalWarnings;

        /**
         * 打印一个类的全部警告到 stderr 并累计统计.
         *
         * @param className 类的内部名(用于警告前缀)
         * @param warnings  该类反编译返回的警告列表
         */
        void record(String className, List<String> warnings) {
            if (warnings == null || warnings.isEmpty()) {
                return;
            }
            classesWithWarnings++;
            for (String warning : warnings) {
                if (warning == null || warning.isEmpty()) {
                    continue;
                }
                System.err.println("  WARN [" + className + "] " + warning);
                classify(warning);
            }
        }

        /**
         * 将单条警告计入 source-cleanup 规则或 other 类别.
         *
         * @param warning 单条警告文本
         */
        private void classify(String warning) {
            if (warning.startsWith(CLEANUP_WARNING_PREFIX)) {
                int close = warning.indexOf(']');
                if (close > CLEANUP_WARNING_PREFIX.length()) {
                    String level = warning.substring(CLEANUP_WARNING_PREFIX.length(), close);
                    String rule = extractRule(warning, close + 1);
                    if (!level.isEmpty() && !rule.isEmpty()) {
                        cleanupRules.computeIfAbsent(level, k -> new LinkedHashMap<>())
                                .merge(rule, 1, Integer::sum);
                        totalWarnings++;
                        return;
                    }
                }
            }
            if (warning.startsWith(CLEANUP_SUMMARY_PREFIX)) {
                cleanupSummaryLines++;
                return;
            }
            otherWarnings++;
            totalWarnings++;
        }

        /**
         * 从 {@code source-cleanup[level] rule...} 中提取规则名.
         * 规则名以空白、冒号或左括号结束(如 {@code rule (method m): detail}).
         *
         * @param warning 警告文本
         * @param start   规则名起始位置(右方括号之后)
         * @return 规则名, 不存在时返回空串
         */
        private static String extractRule(String warning, int start) {
            int i = start;
            while (i < warning.length() && Character.isWhitespace(warning.charAt(i))) {
                i++;
            }
            int end = i;
            while (end < warning.length()) {
                char c = warning.charAt(end);
                if (Character.isWhitespace(c) || c == ':' || c == '(') {
                    break;
                }
                end++;
            }
            return warning.substring(i, end);
        }

        /**
         * 输出汇总统计到 stderr.
         *
         * @param processedClasses 本次运行处理的类总数(用于展示)
         */
        void printSummary(int processedClasses) {
            System.err.println("=== Warning Summary ===");
            System.err.println("  classes: " + processedClasses
                    + " processed, " + classesWithWarnings + " with warnings");
            for (String level : CLEANUP_LEVELS) {
                printLevel(level);
            }
            for (String level : cleanupRules.keySet()) {
                if (!CLEANUP_LEVELS[0].equals(level) && !CLEANUP_LEVELS[1].equals(level)) {
                    printLevel(level);
                }
            }
            System.err.println("  other warnings: " + otherWarnings);
            System.err.println("  total warnings: " + totalWarnings
                    + (cleanupSummaryLines > 0
                    ? " (source-cleanup summary lines excluded: " + cleanupSummaryLines + ")" : ""));
        }

        /**
         * 输出某一级别的 source-cleanup 规则计数.
         *
         * @param level 兜底级别
         */
        private void printLevel(String level) {
            Map<String, Integer> rules = cleanupRules.get(level);
            if (rules == null || rules.isEmpty()) {
                System.err.println("  source-cleanup[" + level + "]: 0 []");
                return;
            }
            int sum = 0;
            StringBuilder detail = new StringBuilder();
            for (Map.Entry<String, Integer> e : rules.entrySet()) {
                if (detail.length() > 0) {
                    detail.append(", ");
                }
                detail.append(e.getKey()).append('=').append(e.getValue());
                sum += e.getValue();
            }
            System.err.println("  source-cleanup[" + level + "]: " + sum + " [" + detail + "]");
        }
    }

    /** 是否输出调试堆栈信息. */
    private static boolean isDebugEnabled() {
        return System.getenv("BDEC_DEBUG") != null;
    }
}
