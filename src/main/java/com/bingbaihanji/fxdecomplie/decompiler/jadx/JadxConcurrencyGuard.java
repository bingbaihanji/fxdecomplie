package com.bingbaihanji.fxdecomplie.decompiler.jadx;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JADX 内核进程级单许可守卫.
 *
 * <p>JADX 使用共享临时目录，类反编译与 APK 清单解码必须共用同一把许可，
 * 避免一方关闭时删除另一方的临时目录.</p>
 *
 * @author bingbaihanji
 */
public final class JadxConcurrencyGuard {

    private static final Logger log = LoggerFactory.getLogger(JadxConcurrencyGuard.class);

    private static final Semaphore JADX_CONCURRENCY = new Semaphore(1, true);

    private static final AtomicReference<Thread> JADX_OWNER = new AtomicReference<>();

    private static final AtomicLong JADX_LEASE_START_NANOS = new AtomicLong();

    private static final long ACQUIRE_ROUND_SECONDS = 5;

    private static final long ACQUIRE_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(20);

    private static final long LEASE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(120);

    private JadxConcurrencyGuard() {
        throw new AssertionError("utility class");
    }

    /** 获取 JADX 许可;超时或中断返回 false. */
    public static boolean acquire() {
        long deadline = System.nanoTime() + ACQUIRE_BUDGET_NANOS;
        try {
            while (System.nanoTime() < deadline) {
                if (JADX_CONCURRENCY.tryAcquire(ACQUIRE_ROUND_SECONDS, TimeUnit.SECONDS)) {
                    JADX_OWNER.set(Thread.currentThread());
                    JADX_LEASE_START_NANOS.set(System.nanoTime());
                    return true;
                }
                forceReleaseExpiredLease();
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 释放当前线程持有的 JADX 许可. */
    public static void release() {
        if (JADX_OWNER.compareAndSet(Thread.currentThread(), null)) {
            JADX_LEASE_START_NANOS.set(0);
            JADX_CONCURRENCY.release();
        }
    }

    private static void forceReleaseExpiredLease() {
        Thread holder = JADX_OWNER.get();
        long leaseStart = JADX_LEASE_START_NANOS.get();
        if (holder == null || leaseStart <= 0
                || System.nanoTime() - leaseStart <= LEASE_TIMEOUT_NANOS) {
            return;
        }
        if (JADX_OWNER.compareAndSet(holder, null)) {
            log.warn("JADX 单许可持有超过 {}s,强制释放",
                    TimeUnit.NANOSECONDS.toSeconds(LEASE_TIMEOUT_NANOS));
            JADX_LEASE_START_NANOS.set(0);
            JADX_CONCURRENCY.release();
        }
    }
}
