package com.bingbaihanji.fxdecomplie.service.index;

import com.bingbaihanji.fxdecomplie.bytecode.ClassFileMetadata;
import com.bingbaihanji.fxdecomplie.bytecode.ClassFileParser;
import com.bingbaihanji.fxdecomplie.model.workspace.ClassIndexEntry;
import com.bingbaihanji.fxdecomplie.model.workspace.FileTreeModel;
import com.bingbaihanji.fxdecomplie.model.workspace.FileTreeNode;
import com.bingbaihanji.fxdecomplie.model.workspace.MemberIndexEntry;
import com.bingbaihanji.fxdecomplie.model.workspace.ResourceIndexEntry;
import com.bingbaihanji.fxdecomplie.model.workspace.WorkspaceIndex;
import com.bingbaihanji.fxdecomplie.util.jvm.ClassNameUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * 工作区索引构建器:从文件树并行解析 class 元数据与可索引文本资源,
 * 最终通过 {@link WorkspaceIndex#buildFromCache(List, List)} 组装为不可变索引.
 *
 * <p>构建过程使用虚拟线程并行处理节点,进度回调可能在工作线程上执行;通知会串行化
 * 并保证单调递增,频率限制为约 100ms 一次,完成时发送一次 phase="done" 的终态通知.
 * 构建被中断时不会发布半成品索引.</p>
 *
 * @author bingbaihanji
 */
public final class WorkspaceIndexBuilder {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceIndexBuilder.class);

    private static final long MAX_INDEXED_RESOURCE_BYTES = 5L * 1024 * 1024;

    /** 进度上报间隔（纳秒），避免并行构建时高频刷新 UI */
    private static final long PROGRESS_REPORT_INTERVAL_NANOS = 100_000_000L;

    /** 中断检查间隔（每处理多少个节点检查一次） */
    private static final int INTERRUPT_CHECK_INTERVAL = 64;

    private WorkspaceIndexBuilder() {
        throw new AssertionError("utility class");
    }

    /**
     * 从文件树的根节点出发遍历并构建工作区索引
     *
     * @param root 文件树的根 FileTreeModel
     * @return 构建完成的工作区索引
     */
    public static WorkspaceIndex build(FileTreeModel root) {
        return build(root, null);
    }

    public static WorkspaceIndex build(FileTreeModel root,
                                       Consumer<WorkspaceIndex.BuildProgress> progressListener) {
        List<FileTreeNode> nodes = collectNodes(root);
        return build(nodes, progressListener);
    }

    /**
     * 按阶段构建索引:先 phase1(BOOT-INF/classes),后 phase2(BOOT-INF/lib)
     *
     * @param root 文件树根节点
     * @param phase 要构建的阶段(1 或 2)
     * @param progressListener 进度回调
     * @return 该阶段的索引
     */
    public static WorkspaceIndex buildPhase(FileTreeModel root, int phase,
                                            Consumer<WorkspaceIndex.BuildProgress> progressListener) {
        List<FileTreeNode> nodes = collectNodes(root);
        List<FileTreeNode> filtered = new ArrayList<>();
        for (FileTreeNode node : nodes) {
            if (node != null && node.getPhase() == phase) {
                filtered.add(node);
            }
        }
        return build(filtered, progressListener);
    }

    private static List<FileTreeNode> collectNodes(FileTreeModel root) {
        List<FileTreeNode> nodes = new ArrayList<>();
        ArrayDeque<FileTreeModel> queue = new ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            FileTreeModel item = queue.removeFirst();
            FileTreeNode node = item.getValue();
            if (node != null) {
                nodes.add(node);
            }
            queue.addAll(item.getChildren());
        }
        return nodes;
    }

    /**
     * 从已提取的 FileTreeNode 列表构建索引(线程安全,可在后台线程调用)
     *
     * @param nodes class 和资源 FileTreeNode 列表
     * @return 工作区索引
     */
    public static WorkspaceIndex build(List<FileTreeNode> nodes) {
        return build(nodes, null);
    }

    /**
     * 从已提取的 FileTreeNode 列表并行构建索引.
     *
     * @param nodes class 和资源 FileTreeNode 列表
     * @param progressListener 构建进度回调,可为空
     * @return 工作区索引
     */
    public static WorkspaceIndex build(List<FileTreeNode> nodes,
                                       Consumer<WorkspaceIndex.BuildProgress> progressListener) {
        List<FileTreeNode> classNodes = new ArrayList<>();
        List<FileTreeNode> resourceNodes = new ArrayList<>();
        for (FileTreeNode node : nodes) {
            if (node == null) {
                continue;
            }
            if (node.isClassFile() && node.hasByteSource()) {
                classNodes.add(node);
            } else if (node.isTextFile() && node.hasByteSource()
                    && !node.isImageFile() && shouldIndexResource(node)) {
                resourceNodes.add(node);
            }
        }

        int total = classNodes.size() + resourceNodes.size();
        if (total == 0) {
            notifyProgress(progressListener, 1, 1, "done");
            return WorkspaceIndex.buildFromCache(List.of(), List.of());
        }

        ClassIndexEntry[] classResults = new ClassIndexEntry[classNodes.size()];
        ResourceIndexEntry[] resourceResults = new ResourceIndexEntry[resourceNodes.size()];
        ProgressReporter reporter = new ProgressReporter(progressListener, total);

        int workers = Math.max(2, Math.min(16,
                Runtime.getRuntime().availableProcessors() - 1));
        boolean interrupted = false;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Void>> tasks = new ArrayList<>(workers * 2);
            tasks.addAll(strideTasks(classNodes.size(), workers, index -> {
                try {
                    classResults[index] = indexClass(classNodes.get(index));
                } catch (RuntimeException e) {
                    log.warn("索引 class 失败: {}", classNodes.get(index).getFullPath(), e);
                } finally {
                    reporter.advance("class");
                }
            }));
            tasks.addAll(strideTasks(resourceNodes.size(), workers, index -> {
                try {
                    resourceResults[index] = indexResource(resourceNodes.get(index));
                } catch (RuntimeException e) {
                    log.warn("索引资源失败: {}", resourceNodes.get(index).getFullPath(), e);
                } finally {
                    reporter.advance("resource");
                }
            }));
            List<Future<Void>> futures;
            try {
                futures = executor.invokeAll(tasks);
            } catch (InterruptedException e) {
                interrupted = true;
                futures = List.of();
            }
            for (Future<Void> future : futures) {
                try {
                    future.get();
                } catch (CancellationException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof Error error) {
                        throw error;
                    }
                    if (cause instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    throw new IllegalStateException("索引任务失败", cause);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }

        // 构建线程被中断时不要发布半成品索引;
        // 中断通过 CancellationException 上报;这里只清除可能残留的标志,
        // 避免复用 IO 线程池的线程因残留中断标志跳过后续任务
        if (interrupted || reporter.processed() < total) {
            Thread.interrupted();
            throw new CancellationException("工作区索引构建被中断");
        }

        List<ClassIndexEntry> classes = new ArrayList<>(classNodes.size());
        for (ClassIndexEntry entry : classResults) {
            if (entry != null) {
                classes.add(entry);
            }
        }
        List<ResourceIndexEntry> resources = new ArrayList<>(resourceNodes.size());
        for (ResourceIndexEntry entry : resourceResults) {
            if (entry != null) {
                resources.add(entry);
            }
        }
        reporter.finish();
        return WorkspaceIndex.buildFromCache(classes, resources);
    }

    /** 构建文本资源索引;不读取 class 节点. */
    public static List<ResourceIndexEntry> buildResources(FileTreeModel root) {
        List<ResourceIndexEntry> resources = new ArrayList<>();
        for (FileTreeNode node : collectNodes(root)) {
            if (node == null || !node.isTextFile() || !node.hasByteSource()
                    || node.isImageFile() || !shouldIndexResource(node)) {
                continue;
            }
            byte[] bytes = readNodeBytes(node);
            if (bytes != null) {
                resources.add(new ResourceIndexEntry(node.getFullPath(), bytes, true));
            }
        }
        return List.copyOf(resources);
    }

    private static List<Callable<Void>> strideTasks(int size, int maxWorkers, IntConsumer body) {
        if (size <= 0) {
            return List.of();
        }
        int workerCount = Math.min(maxWorkers, size);
        List<Callable<Void>> tasks = new ArrayList<>(workerCount);
        for (int worker = 0; worker < workerCount; worker++) {
            int start = worker;
            tasks.add(() -> {
                int sinceCheck = 0;
                for (int index = start; index < size; index += workerCount) {
                    if (++sinceCheck >= INTERRUPT_CHECK_INTERVAL) {
                        sinceCheck = 0;
                        if (Thread.currentThread().isInterrupted()) {
                            return null;
                        }
                    }
                    body.accept(index);
                }
                return null;
            });
        }
        return tasks;
    }

    private static ResourceIndexEntry indexResource(FileTreeNode node) {
        byte[] bytes = readNodeBytes(node);
        return bytes == null ? null
                : new ResourceIndexEntry(node.getFullPath(), bytes, true);
    }

    private static ClassIndexEntry indexClass(FileTreeNode node) {
        byte[] bytes = readNodeBytes(node);
        if (bytes == null) {
            return null;
        }

        String fullPath = node.getFullPath();
        String internalName = ClassNameUtil.normalizeInternalName(fullPath);
        String simpleName = ClassNameUtil.simpleName(internalName);
        String superName = null;
        List<String> interfaces = List.of();
        List<MemberIndexEntry> methods = new ArrayList<>();
        List<MemberIndexEntry> fields = new ArrayList<>();

        Optional<ClassFileMetadata> metadata = ClassFileParser.tryParse(bytes);
        if (metadata.isPresent()) {
            ClassFileMetadata meta = metadata.get();
            internalName = meta.internalName();
            simpleName = ClassNameUtil.simpleName(internalName);
            superName = meta.superName();
            interfaces = meta.interfaces();
            for (ClassFileMetadata.MemberInfo field : meta.fields()) {
                fields.add(new MemberIndexEntry(node.getFullPath(), field.name(), field.descriptor()));
            }
            for (ClassFileMetadata.MemberInfo method : meta.methods()) {
                methods.add(new MemberIndexEntry(node.getFullPath(), method.name(), method.descriptor()));
            }
        } else {
            log.warn("解析类元数据失败: {}", node.getFullPath());
        }

        // 使用 node::resolveBytes 延迟加载:索引构建时只解析元数据,
        // 字节码在首次打开 class 时才缓存到节点,避免大型 JAR 预热阶段占用过多内存
        return new ClassIndexEntry(node.getFullPath(), internalName, simpleName,
                node::resolveBytes, methods, fields, superName, interfaces, node);
    }

    private static boolean shouldIndexResource(FileTreeNode node) {
        long size = node.getSize();
        if (size <= 0) {
            log.debug("跳过大小未知的资源文件: {}", node.getFullPath());
            return false;
        }
        if (size > MAX_INDEXED_RESOURCE_BYTES) {
            log.info("跳过过大资源文件,不加入工作区索引: {} ({} 字节)",
                    node.getFullPath(), size);
            return false;
        }
        return true;
    }

    private static byte[] readNodeBytes(FileTreeNode node) {
        try {
            return node.readBytes();
        } catch (IOException e) {
            log.warn("读取索引文件失败: {}", node.getFullPath(), e);
            return null;
        }
    }

    private static void notifyProgress(Consumer<WorkspaceIndex.BuildProgress> listener, int processed,
                                       int total, String phase) {
        if (listener != null && total > 0) {
            listener.accept(new WorkspaceIndex.BuildProgress(processed, total, phase));
        }
    }

    private static final class ProgressReporter {

        private final Consumer<WorkspaceIndex.BuildProgress> listener;

        private final int total;

        private final AtomicInteger processed = new AtomicInteger();

        private final AtomicLong lastReportNanos = new AtomicLong(System.nanoTime());

        private int lastEmitted = -1;

        private ProgressReporter(Consumer<WorkspaceIndex.BuildProgress> listener, int total) {
            this.listener = listener;
            this.total = total;
        }

        private int processed() {
            return processed.get();
        }

        private void advance(String phase) {
            int done = processed.incrementAndGet();
            if (done >= total) {
                return;
            }
            long now = System.nanoTime();
            long last = lastReportNanos.get();
            if (now - last >= PROGRESS_REPORT_INTERVAL_NANOS
                    && lastReportNanos.compareAndSet(last, now)) {
                emit(done, phase);
            }
        }

        private synchronized void emit(int done, String phase) {
            if (done <= lastEmitted) {
                return;
            }
            lastEmitted = done;
            notifyProgress(listener, done, total, phase);
        }

        private void finish() {
            synchronized (this) {
                lastEmitted = total;
                notifyProgress(listener, total, total, "done");
            }
        }
    }
}
