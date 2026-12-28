package com.bingbaihanji.soka.ui.graph;

import com.bingbaihanji.bdec.dex.DexFrontend;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import com.bingbaihanji.soka.service.android.ApkWorkspaceLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 整类候选仍在验收阶段, 不直接覆盖宿主当前的整类转换和导航结果. */
class NativeDexCandidateTest {
    /** 两条独立解码路径对齐每条指令及精确来源, 不把结构锚点作为插件的精确位置. */
    @Test
    void crossCheckCompleteCandidatesAgainstSmaliAndCfg() throws Exception {
        for (String mode : List.of("debug", "release")) {
            int methods = 0;
            for (String owner : List.of("Typed", "Choices", "Cleanup", "Resources", "sample/Combine")) {
                var bytes = read(owner, mode);
                var whole = DexFrontend.assessClass(List.of(bytes), owner).preview().orElseThrow();
                for (var key : whole.lines().keySet()) {
                    verify(bytes, owner, key, whole);
                    methods++;
                }
            }
            assertEquals(44, methods);
        }
    }

    /** 保护表须由宿主独立解码器复核, 捕获入口不能冒充精确行. */
    @Test
    void crossCheckFastPathAndSharedCatch() throws Exception {
        String owner = "TryBeforeLoop";
        String name = "getPreferredSampleRate";
        String descriptor = "(Ljava/lang/String;[III)I";
        String key = name + descriptor;
        for (String mode : List.of("debug", "release")) {
            var bytes = read(owner, mode);
            var flow = CfgAnalyzer.dexMethod(bytes, owner, name, descriptor);
            var preview = BdecDecompiler.preview(bytes, owner, name, flow).orElseThrow();
            var fragment = DexFrontend.decompile(bytes, owner, key).orElseThrow();
            assertEquals(2, flow.handlers().size(), mode);
            verifyRows(flow, owner, key, fragment.source(), fragment.lines(), fragment.structural(), preview);
            var invalid = new MethodFlow(flow.descriptor(), flow.instructions(), flow.transfers(), List.of());
            assertTrue(BdecDecompiler.preview(bytes, owner, name, invalid).isEmpty(), mode);
        }
    }

    /** 静态初值和泛型字段声明不能改变方法位置或擦除查找键. */
    @Test
    void crossCheckEncodedStaticsAndFieldCalls() throws Exception {
        for (String mode : List.of("debug", "release")) {
            verifyCandidate("EncodedStatics", mode, Set.of("<init>()V", "<clinit>()V"));
            verifyCandidate("FieldCalls", mode, Set.of("<init>()V",
                    "choose(LFieldSource;Ljava/lang/Integer;)Ljava/lang/Integer;",
                    "find(Ljava/lang/String;)[I", "save(Ljava/lang/String;[I)V", "items()Ljava/util/Iterator;"));
        }
    }

    /** 静态读写逐条保留位置, 数组载荷和不可达的对齐字不进入 CFG. */
    @Test
    void crossCheckStaticInitializationAndPayloads() throws Exception {
        for (String mode : List.of("debug", "release")) {
            var flow = verifyCandidate("StaticFlow", mode, Set.of("<init>()V", "<clinit>()V", "size()I",
                    "putInt(I)I", "putLong(J)J", "putDouble(D)D", "putFloat(F)F", "putBoolean(Z)Z", "putByte(B)B",
                    "putChar(C)C", "putShort(S)S", "putArray([I)[I", "putObject(Ljava/lang/Object;)Ljava/lang/Object;",
                    "readTwice()I", "readAcrossCall(I)I"));
            var reads = flow.lines().get("readTwice()I");
            assertTrue(reads.get(0) < reads.get(2));
            var arrays = verifyCandidate("StaticArrays", mode, Set.of("<init>()V", "<clinit>()V"));
            var inferred = arrays.structural().get("<clinit>()V");
            assertEquals(9, inferred.size(), mode);
            assertEquals(27, arrays.lines().get("<clinit>()V").size(), mode);
        }
    }

    /** 普通强转与类型判断必须保留独立的精确位置, 不能提前合入读取或上一次调用. */
    @Test
    void crossCheckReferenceChecksAndIteratorConsumption() throws Exception {
        for (String mode : List.of("debug", "release")) {
            var whole = verifyCandidate("ReferenceFlow", mode, Set.of("<init>()V", "castString(Ljava/lang/Object;)Ljava/lang/String;",
                    "castArray(Ljava/lang/Object;)[I", "isString(Ljava/lang/Object;)Z", "isArray(Ljava/lang/Object;)Z",
                    "sameSlot(Ljava/util/Iterator;)Z", "ordered(Ljava/lang/Object;)Ljava/lang/String;",
                    "pick(Ljava/lang/Object;)I", "pick(Ljava/lang/String;)I", "choose(Ljava/lang/Object;)I",
                    "totalLength(Ljava/util/Iterator;)I"));
            var rows = whole.lines().get("sameSlot(Ljava/util/Iterator;)Z");
            assertEquals(rows.get(0), rows.get(3));
            assertTrue(rows.get(3) < rows.get(4));
        }
    }

    /** 数组构造与结果指令可以成对, 但错误结果类型或可独立跳入的 move-result 必须拒绝. */
    @Test
    void crossCheckFilledArrayResults() throws Exception {
        for (String mode : List.of("debug", "release")) {
            verifyCandidate("FilledArrays", mode, Set.of("<init>()V", "pair(II)[I", "range(IIIIII)[I",
                    "refs(Ljava/lang/Object;Ljava/lang/Object;)[Ljava/lang/Object;"));
            var bytes = read("FilledArrays", mode);
            var flow = CfgAnalyzer.dexMethod(bytes, "FilledArrays", "pair", "(II)[I");
            var instructions = new java.util.ArrayList<>(flow.instructions());
            var result = instructions.get(1);
            instructions.set(1, new MethodFlow.Instruction("move-result", result.text(), result.dexOffset(), result.debugLine()));
            var invalid = new MethodFlow(flow.descriptor(), instructions, flow.transfers(), flow.handlers());
            assertTrue(BdecDecompiler.preview(bytes, "FilledArrays", "pair", invalid).isEmpty());
            var jump = new MethodFlow(flow.descriptor(), flow.instructions(), Map.of(2, MethodFlow.jump(2, 1, false)), List.of());
            assertTrue(BdecDecompiler.preview(bytes, "FilledArrays", "pair", jump).isEmpty());
        }
    }

    /** 对照两版 Scalar 的整类候选, 逐条校验 10 个静态方法的源码和 CFG 映射. */
    @Test
    void crossCheckScalarMappings() throws Exception {
        String owner = "Scalar";
        // 固定完整签名, 避免遗漏的方法随候选一起被跳过, 也不把构造器计入样本.
        var methods = List.of("add(FF)F", "subtract(DD)D", "toFloat(I)F", "scale(F)F", "divide(D)D", "offset(J)J",
                "passTrue()Z", "echoBoolean(Z)Z", "passNull()Ljava/lang/Object;",
                "echoObject(Ljava/lang/Object;)Ljava/lang/Object;");
        for (String mode : List.of("debug", "release")) {
            var bytes = read(owner, mode);
            var whole = DexFrontend.assessClass(List.of(bytes), owner).preview().orElseThrow();
            for (String key : methods) {
                assertTrue(whole.lines().containsKey(key), mode + ": " + key);
                verify(bytes, owner, key, whole);
            }
        }
    }

    /** 泛型方法仍按擦除原型反查, 数组访问和浮点比较必须能区分源码行. */
    @Test
    void crossCheckGenericPhisAndBranchLoops() throws Exception {
        for (String mode : List.of("debug", "release")) {
            for (String owner : List.of("GenericPhi", "BranchLoops")) {
                byte[] bytes = read(owner, mode);
                var candidate = DexFrontend.assessClass(List.of(bytes), owner);
                var whole = candidate.preview().orElseThrow(() -> new AssertionError(mode + ": " + candidate));
                assertEquals(6, whole.lines().size());
                for (String key : whole.lines().keySet()) {
                    verify(bytes, owner, key, whole);
                }
                if (owner.equals("GenericPhi")) {
                    assertTrue(whole.source().contains("<T> T choose("));
                    assertTrue(whole.source().contains("java.util.List<java.lang.String> list("));
                } else {
                    var rows = whole.lines().get("search([FIF)I");
                    assertTrue(rows.get(1) < rows.get(3) && rows.get(3) < rows.get(5));
                    assertEquals(Set.of(7, 11), whole.structural().get("search([FIF)I"));
                }
            }
        }
    }

    /** 两版数组循环都要区分读取, 格式化调用, 写回和步长, 仅回跳属于结构位置. */
    @Test
    void crossCheckArrayFlowMappings() throws Exception {
        String labels = "labels([FLjava/text/DecimalFormat;)[Ljava/lang/String;";
        var methods = Set.of("<init>()V", "format(FLjava/text/DecimalFormat;)Ljava/lang/String;", labels,
                "copy([I[I)V", "scale([FF)[F", "reverseStep([II)V");
        for (String mode : List.of("debug", "release")) {
            var whole = verifyCandidate("ArrayFlow", mode, methods);
            var rows = whole.lines().get(labels);
            var source = whole.source().lines().toList();
            // aget, invoke-direct 和 aput-object 不能共行, 只有 move-result-object 与调用共享精确行.
            assertEquals(Set.of(17), whole.structural().get(labels), mode);
            assertTrue(rows.get(5) < rows.get(7) && rows.get(7) < rows.get(9), mode);
            assertTrue(rows.get(12) < rows.get(13) && rows.get(13) < rows.get(15), mode);
            assertEquals(rows.get(9), rows.get(12), mode);
            assertTrue(source.get(rows.get(7) - 1).strip().endsWith("];"), mode);
            assertTrue(source.get(rows.get(9) - 1).contains(".format("), mode);
            assertTrue(source.get(rows.get(13) - 1).contains("] = "), mode);
            assertTrue(source.get(rows.get(15) - 1).strip().endsWith("++;"), mode);
        }
    }

    /** 泛型擦除后的 check-cast 必须独占精确行, 不能归到 get 调用或返回语句. */
    @Test
    void crossCheckGenericCallMappings() throws Exception {
        String text = "text(Ljava/util/List;I)Ljava/lang/String;";
        var methods = Set.of("<init>()V", "first(Ljava/util/List;I)Ljava/lang/Object;", text,
                "upper(Ljava/util/List;I)Ljava/lang/Number;", "wrap(Ljava/lang/Object;)Ljava/util/List;",
                "lookup(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;",
                "next(Ljava/util/List;)Ljava/lang/Object;");
        for (String mode : List.of("debug", "release")) {
            var whole = verifyCandidate("GenericCalls", mode, methods);
            var rows = whole.lines().get(text);
            var source = whole.source().lines().toList();
            assertTrue(whole.structural().get(text).isEmpty(), mode);
            assertEquals(rows.get(0), rows.get(3), mode);
            assertTrue(rows.get(3) < rows.get(4) && rows.get(4) < rows.get(6), mode);
            assertTrue(source.get(rows.get(0) - 1).contains(".get("), mode);
            assertTrue(source.get(rows.get(4) - 1).contains("(java.lang.String)"), mode);
            assertTrue(source.get(rows.get(6) - 1).strip().startsWith("return "), mode);
        }
    }

    /** 多计数器, 共享更新点, 嵌套归约和分支合流的行表必须与 Smali 一致. */
    @Test
    void crossCheckLoopCarriedValues() throws Exception {
        var methods = Set.of("<init>()V", "sum([I)I", "sumFloat([F)F", "fill([I)V", "clamp([I)V",
                "sumNested([[I)I", "adjust([I)V");
        for (String mode : List.of("debug", "release")) {
            var whole = verifyCandidate("LoopCarry", mode, methods);
            assertFalse(whole.structural().get("sumNested([[I)I").isEmpty(), mode);
        }
    }

    /** 工作区按需加载第二个 DEX. 不向单文件预览泄漏依赖或借用整类候选的行号. */
    @Test
    void crossCheckGenericWorkspaceMappings(@TempDir Path dir) throws Exception {
        String owner = "example/GenericClient";
        String text = "text(Lexample/GenericBox;)Ljava/lang/String;";
        var methods = Set.of("<init>()V", "read(Lexample/GenericBox;)Ljava/lang/Object;", text,
                "identity(Ljava/lang/Object;)Ljava/lang/Object;", "wrap(Ljava/lang/Object;)Ljava/util/List;",
                "first(Ljava/util/List;)Ljava/lang/Object;", "chain(Ljava/lang/Object;)Ljava/lang/Object;");
        for (String mode : List.of("debug", "release")) {
            byte[] client = read(owner, mode);
            byte[] box = read("GenericBox", mode);
            var files = List.of(client, box);
            var whole = DexFrontend.assessClass(files, owner).preview().orElseThrow();
            assertEquals(methods, whole.lines().keySet());
            // 第二个文件的泛型声明已能独立还原, 但方法地址仍然只能取自它自己的指令表.
            String boxOwner = "example/GenericBox";
            var generic = DexFrontend.assessClass(files, boxOwner).preview().orElseThrow();
            assertTrue(generic.source().contains("class GenericBox<E>"));
            assertTrue(generic.source().contains("public E value()"));
            assertEquals(Set.of("<init>()V", "value()Ljava/lang/Object;", "identity(Ljava/lang/Object;)Ljava/lang/Object;",
                    "wrap(Ljava/lang/Object;)Ljava/util/List;", "first(Ljava/util/List;)Ljava/lang/Object;"),
                    generic.lines().keySet());
            for (String key : generic.lines().keySet()) {
                verify(box, boxOwner, key, generic);
            }
            assertEquals(DexFrontend.Status.DUPLICATE, DexFrontend.assessClass(List.of(client, box, box), boxOwner).status());
            var apk = dir.resolve(mode + ".apk");
            writeApk(apk, files);
            try (var workspace = ApkWorkspaceLoader.load(apk.toFile(), mode)) {
                for (String key : methods) {
                    String name = key.substring(0, key.indexOf('('));
                    var flow = CfgAnalyzer.dexMethod(client, owner, name, key.substring(name.length()));
                    if (!name.equals("<init>")) {
                        assertTrue(BdecDecompiler.preview(client, owner, name, flow).isEmpty(), key);
                    }
                    var fragment = DexFrontend.decompileWorkspace(files, owner, key).orElseThrow();
                    var preview = BdecDecompiler.previewWorkspace(workspace, client, owner, name, flow).orElseThrow();
                    assertEquals(fragment.source().lines().toList(), preview.lines(), key);
                    verify(flow, owner, key, whole, preview);
                }
            }
            var rows = whole.lines().get(text);
            assertEquals(rows.get(0), rows.get(3));
            assertTrue(rows.get(3) < rows.get(4) && rows.get(4) < rows.get(6));
            assertTrue(whole.source().lines().toList().get(rows.get(4) - 1).contains("(java.lang.String)"));
        }
    }

    /** 逐指令核对循环提前退出、异常快照、双层清理和引用回边. */
    @Test
    void crossCheckProtectedAndReferenceLoops() throws Exception {
        for (String mode : List.of("debug", "release")) {
            verifyCandidate("GuardedLoop", mode, Set.of("<init>()V", "partial([II)I", "first([II)I", "fallback([III)I"));
            var nested = verifyCandidate("NestedLoopExit", mode, Set.of("<init>()V", "until(II)I", "checked(II)I"));
            var lines = nested.source().lines().toList();
            for (String name : List.of("until", "checked")) {
                String key = name + "(II)I";
                var flow = CfgAnalyzer.dexMethod(read("NestedLoopExit", mode), "NestedLoopExit", name, "(II)I");
                var rows = nested.lines().get(key);
                for (String action : List.of("inner", "outer")) {
                    // debug 的 nop 也可共用清理行, 只按原始调用统计副本数目.
                    var calls = flow.instructions().stream().filter(i -> i.opcode().startsWith("invoke-static")
                            && i.text().contains(action)).map(MethodFlow.Instruction::dexOffset).toList();
                    assertEquals(3, calls.size(), mode + key + action);
                    assertTrue(nested.structural().get(key).containsAll(calls));
                    assertEquals(1, calls.stream().map(rows::get).distinct().count());
                    assertTrue(lines.get(rows.get(calls.getFirst()) - 1).contains("NestedLoopProbe." + action + "("));
                }
            }
            verifyCandidate("example/ReferenceLoop", mode, Set.of("<init>()V", "row([[I[I)[I",
                    "last([Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    "mixed([Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/Object;",
                    "present([Ljava/lang/String;)Ljava/lang/String;"));
        }
    }

    /** 同元数重载阻止整类发布时, 其他独立方法仍可从四个 DEX 精确定位. */
    @Test
    void crossCheckInheritedGenericMappings(@TempDir Path dir) throws Exception {
        String owner = "example/InheritedClient";
        String unary = "(Lexample/GenericChild;Ljava/lang/Object;)Ljava/lang/Object;";
        var methods = List.of("read(Lexample/GenericChild;)Ljava/lang/Object;", "choose" + unary, "fallback" + unary,
                "text(Lexample/GenericChild;)Ljava/lang/String;", "number(Lexample/GenericChild;)Ljava/lang/Number;",
                "bounded(Lexample/GenericChild;)Ljava/lang/Integer;");
        for (String mode : List.of("debug", "release")) {
            byte[] client = read(owner, mode);
            var files = List.of(client, read("GenericChild", mode), read("GenericMiddle", mode), read("GenericBase", mode));
            var assessment = DexFrontend.assessClass(files, owner);
            assertTrue(assessment.preview().isEmpty());
            assertEquals(List.of("ambiguous" + unary), assessment.unsupported());
            var apk = dir.resolve(mode + ".apk");
            writeApk(apk, files);
            try (var workspace = ApkWorkspaceLoader.load(apk.toFile(), mode)) {
                var ambiguous = CfgAnalyzer.dexMethod(client, owner, "ambiguous", unary);
                assertTrue(BdecDecompiler.previewWorkspace(workspace, client, owner, "ambiguous", ambiguous).isEmpty());
                for (String key : methods) {
                    String name = key.substring(0, key.indexOf('('));
                    var flow = CfgAnalyzer.dexMethod(client, owner, name, key.substring(name.length()));
                    assertTrue(BdecDecompiler.preview(client, owner, name, flow).isEmpty(), key);
                    var fragment = DexFrontend.decompileWorkspace(files, owner, key).orElseThrow();
                    var preview = BdecDecompiler.previewWorkspace(workspace, client, owner, name, flow).orElseThrow();
                    assertEquals(fragment.source().lines().toList(), preview.lines(), key);
                    verifyRows(flow, owner, key, fragment.source(), fragment.lines(), fragment.structural(), preview);
                }
            }
        }
    }

    // 先核对整类的全部擦除原型, 再逐条对照宿主独立解码的指令和 CFG.
    private static DexFrontend.ClassPreview verifyCandidate(String owner, String mode, Set<String> methods)
            throws Exception {
        byte[] bytes = read(owner, mode);
        var candidate = DexFrontend.assessClass(List.of(bytes), owner);
        var whole = candidate.preview().orElseThrow(() -> new AssertionError(owner + "-" + mode + ": " + candidate));
        assertEquals(methods, whole.lines().keySet(), owner + "-" + mode);
        for (String key : methods) {
            verify(bytes, owner, key, whole);
        }
        return whole;
    }

    private static void verify(byte[] bytes, String owner, String key, DexFrontend.ClassPreview whole) throws Exception {
        String name = key.substring(0, key.indexOf('('));
        var flow = CfgAnalyzer.dexMethod(bytes, owner, name, key.substring(name.length()));
        var preview = BdecDecompiler.preview(bytes, owner, name, flow).orElseThrow(() -> new AssertionError(key));
        verify(flow, owner, key, whole, preview);
    }

    // 工作区预览走索引读取, 整类候选走完整文件列表, 两条路径共享独立的 CFG 校验.
    private static void verify(MethodFlow flow, String owner, String key, DexFrontend.ClassPreview whole,
                               BdecDecompiler.MethodPreview preview) {
        verifyRows(flow, owner, key, whole.source(), whole.lines().get(key), whole.structural().get(key), preview);
    }

    // 只把精确来源传给行号反查, 折叠的结构指令仍应在 CFG 中找到所属基本块.
    private static void verifyRows(MethodFlow flow, String owner, String key, String text, Map<Integer, Integer> rows,
                                   Set<Integer> inferred, BdecDecompiler.MethodPreview preview) {
        String name = key.substring(0, key.indexOf('('));
        var graph = CfgAnalyzer.analyzeDex(owner, name, flow);
        var links = new CfgSourceMap(graph);
        var source = text.lines().toList();
        var exact = rows.entrySet().stream().filter(e -> !inferred.contains(e.getKey()))
                .map(e -> new DexDecompiler.Position(owner, key, e.getKey(), e.getValue() - 1)).toList();
        links.addPositions(flow, owner, key, text, text, exact);
        assertEquals(rows.size(), flow.instructions().size(), key);
        for (int i = 0; i < flow.instructions().size(); i++) {
            int pc = flow.instructions().get(i).dexOffset();
            int row = rows.get(pc) - 1;
            assertEquals(preview.lines().get(preview.rows().get(i)).strip(), source.get(row).strip(), key);
            assertEquals(preview.structural().contains(i), inferred.contains(pc), key);
            assertFalse(links.atInstruction(i).isEmpty(), key);
            if (!inferred.contains(pc)) {
                assertTrue(links.atRow(row).containsAll(links.atInstruction(i)), key);
            }
        }
    }

    /** 共享的清理调用只能作为多个出口的结构位置, 不能默认选择一个精确块. */
    @Test
    void sharedCleanupDoesNotInventAnExactBlock() throws Exception {
        for (String mode : List.of("debug", "release")) {
            var bytes = read("Cleanup", mode);
            var flow = CfgAnalyzer.dexMethod(bytes, "Cleanup", "multi", "(I)I");
            var preview = BdecDecompiler.preview(bytes, "Cleanup", "multi", flow).orElseThrow();
            var links = new CfgSourceMap(CfgAnalyzer.analyzeDex("Cleanup", "multi", flow));
            var blocks = new HashSet<CfgAnalyzer.Range>();
            var offsets = new HashSet<Integer>();
            for (int i = 0; i < preview.rows().size(); i++) {
                int row = preview.rows().get(i);
                if (preview.lines().get(row).contains("Actions.clean(")) {
                    assertTrue(preview.structural().contains(i));
                    assertTrue(flow.instructions().get(i).text().contains("LActions;->clean(I)V"));
                    offsets.add(flow.instructions().get(i).dexOffset());
                    blocks.addAll(links.atInstruction(i));
                }
            }
            // 两个正常出口和异常重抛前的清理副本均对应同一动作, 不是 finally 头.
            assertEquals(Set.of(6, 15, 20), offsets);
            assertEquals(3, blocks.size());
        }
    }

    /** 无法证明匿名类捕获槽的源码名称时, 保留 CFG 和 Smali, 不生成不可编译的片段. */
    @Test
    void capturedLocalKeepsOnlyTheVerifiedGraph() throws Exception {
        for (String mode : List.of("debug", "release")) {
            var bytes = read("Capture", mode);
            var flow = CfgAnalyzer.dexMethod(bytes, "Capture$1", "hasNext", "()Z");
            assertFalse(CfgAnalyzer.analyzeDex("Capture$1", "hasNext", flow).blocks().isEmpty());
            assertTrue(BdecDecompiler.preview(bytes, "Capture$1", "hasNext", flow).isEmpty());
        }
    }

    /** 用真实 APK 工作区的延迟读取路径校验分离 DEX, 同名类冲突和关闭后的回退. */
    @Test
    void resolveAcrossDexOnlyInUniqueActiveWorkspace(@TempDir Path dir) throws Exception {
        String owner = "sample/Across";
        String descriptor = "(Lsample/AcrossChild;)I";
        for (String mode : List.of("debug", "release")) {
            byte[] main = read("Across", mode);
            byte[] deps = read("AcrossDeps", mode);
            var flow = CfgAnalyzer.dexMethod(main, owner, "viaTag", descriptor);
            for (int count : List.of(2, 3)) {
                var apk = dir.resolve(mode + count + ".apk");
                writeApk(apk, count == 2 ? List.of(main, deps) : List.of(main, deps, deps));
                var workspace = ApkWorkspaceLoader.load(apk.toFile(), mode);
                try (workspace) {
                    var result = BdecDecompiler.previewWorkspace(workspace, main, owner, "viaTag", flow);
                    assertEquals(count == 2, result.isPresent());
                    if (result.isPresent()) {
                        assertTrue(result.get().lines().stream().anyMatch(line -> line.contains("(sample.AcrossTag)")));
                        assertEquals(flow.instructions().size(), result.get().rows().size());
                    }
                }
                assertTrue(BdecDecompiler.previewWorkspace(workspace, main, owner, "viaTag", flow).isEmpty());
            }
        }
    }

    /** 让宿主独立解码异常区间, 捕获回调和各类清理出口, 不依赖同一套编解码自证. */
    @Test
    void crossCheckExceptionAndCaptureMappings() throws Exception {
        for (String mode : List.of("debug", "release")) {
            for (String owner : List.of("Guarded", "Recover", "LoopExit", "sample/Deferred")) {
                byte[] bytes = read(owner, mode);
                var whole = DexFrontend.assessClass(List.of(bytes), owner).preview().orElseThrow();
                for (String key : whole.lines().keySet()) {
                    verify(bytes, owner, key, whole);
                }
            }
        }
    }

    // 按 APK 的实际命名顺序写入单独的 DEX 条目.
    private static void writeApk(Path apk, List<byte[]> files) throws Exception {
        try (var zip = new ZipOutputStream(Files.newOutputStream(apk))) {
            for (int i = 0; i < files.size(); i++) {
                zip.putNextEntry(new ZipEntry(i == 0 ? "classes.dex" : "classes" + (i + 1) + ".dex"));
                zip.write(files.get(i));
                zip.closeEntry();
            }
        }
    }

    // 加载受控 DEX 样本.
    private static byte[] read(String owner, String mode) throws Exception {
        String simple = owner.substring(owner.lastIndexOf('/') + 1);
        try (var input = NativeDexCandidateTest.class.getResourceAsStream("/dex/" + simple + "-" + mode + ".dex")) {
            return input.readAllBytes();
        }
    }
}
