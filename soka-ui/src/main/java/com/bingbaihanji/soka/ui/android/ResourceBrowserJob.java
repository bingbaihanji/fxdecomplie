package com.bingbaihanji.soka.ui.android;

import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.service.task.BackgroundTasks.PoolType;
import javafx.application.Platform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** 资源窗口内一类可替换的后台任务, 提交和取消均在界面线程执行. */
final class ResourceBrowserJob {
    // 任务失败日志
    private static final Logger LOG = LoggerFactory.getLogger(ResourceBrowserJob.class);
    // 已排入界面队列的旧结果也需要失效
    private long generation;
    // 当前线程池任务
    private Future<?> work;

    // 仅把最近一次请求的结果或异常交给界面
    <T> void run(PoolType pool, Callable<T> action, Consumer<T> success, Consumer<Exception> failure) {
        cancel();
        long request = generation;
        Consumer<Exception> failed = error -> Platform.runLater(() -> {
            if (request == generation) {
                LOG.warn("资源浏览器任务失败", error);
                failure.accept(error);
            }
        });
        work = BackgroundTasks.run(pool, "resource-browser", () -> {
            try {
                T result = action.call();
                Platform.runLater(() -> {
                    if (request == generation) {
                        success.accept(result);
                    }
                });
            } catch (Exception error) {
                failed.accept(error);
            }
        }, failed::accept);
    }

    // 中断后台工作并丢弃尚未展示的结果
    void cancel() {
        generation++;
        BackgroundTasks.cancel(work);
        work = null;
    }
}
