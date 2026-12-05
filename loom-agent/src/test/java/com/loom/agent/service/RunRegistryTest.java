package com.loom.agent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RunRegistryTest {

    @Test
    @DisplayName("登记后 isRunning 为真，移除后为假")
    void registerAndRemove() {
        RunRegistry registry = new RunRegistry();
        registry.register("ses_1");

        assertThat(registry.isRunning("ses_1")).isTrue();

        registry.remove("ses_1");
        assertThat(registry.isRunning("ses_1")).isFalse();
    }

    @Test
    @DisplayName("取消置位标志并中断工作线程；没有在跑的任务时返回 false")
    void cancelSignalsAndInterrupts() throws Exception {
        RunRegistry registry = new RunRegistry();
        RunRegistry.ActiveRun run = registry.register("ses_1");

        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicReference<Boolean> flagSeen = new AtomicReference<>(false);

        Thread worker = Thread.ofVirtual().start(() -> {
            run.bind(Thread.currentThread());
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                flagSeen.set(run.isCancelled());
                interrupted.countDown();
            }
        });
        run.bind(worker);

        assertThat(registry.cancel("ses_1")).isTrue();

        assertThat(interrupted.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(run.isCancelled()).isTrue();
        assertThat(flagSeen.get()).isTrue();
    }

    @Test
    @DisplayName("取消一个不存在的运行返回 false")
    void cancelUnknownReturnsFalse() {
        assertThat(new RunRegistry().cancel("nope")).isFalse();
    }

    @Test
    @DisplayName("取消发生在绑定线程之前，绑定后立刻生效")
    void cancelBeforeBindStillWorks() throws Exception {
        RunRegistry registry = new RunRegistry();
        RunRegistry.ActiveRun run = registry.register("ses_1");

        run.cancel();

        CountDownLatch interrupted = new CountDownLatch(1);
        Thread worker = Thread.ofVirtual().start(() -> {
            run.bind(Thread.currentThread());
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        });
        run.bind(worker);

        assertThat(interrupted.await(3, TimeUnit.SECONDS)).isTrue();
        worker.join();
    }
}
