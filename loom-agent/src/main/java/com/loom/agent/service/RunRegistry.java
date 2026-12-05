package com.loom.agent.service;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 正在进行的运行登记表，用于实现"取消"。
 *
 * <p>取消 = 置标志位 + 中断工作线程。适配器在耗时步骤之间检查 {@link ActiveRun#isCancelled()}，
 * 被中断时抛 {@code RunCancelledException} 快速退出，因此能在秒级内停下来。
 */
@Component
public class RunRegistry {

    private final Map<String, ActiveRun> active = new ConcurrentHashMap<>();

    public ActiveRun register(String sessionId) {
        ActiveRun run = new ActiveRun();
        active.put(sessionId, run);
        return run;
    }

    public void remove(String sessionId) {
        active.remove(sessionId);
    }

    public boolean isRunning(String sessionId) {
        return active.containsKey(sessionId);
    }

    /** @return 是否有正在运行的任务被取消 */
    public boolean cancel(String sessionId) {
        ActiveRun run = active.get(sessionId);
        if (run == null) {
            return false;
        }
        run.cancel();
        return true;
    }

    /**
     * 一次进行中的运行。
     */
    public static final class ActiveRun {

        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile Thread worker;

        void bind(Thread worker) {
            this.worker = worker;
            // 绑定线程前可能已被取消
            if (cancelled.get()) {
                worker.interrupt();
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public void cancel() {
            cancelled.set(true);
            Thread thread = worker;
            if (thread != null) {
                thread.interrupt();
            }
        }
    }
}
