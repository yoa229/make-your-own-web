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

    // ------------------------------------------------------------ 运行快照

    @Test
    @DisplayName("★ 结束后仍能取到快照：running=false、正文还在、耗时被冻结")
    void finishedSnapshotOutlivesTheRun() throws Exception {
        RunRegistry registry = new RunRegistry();
        RunRegistry.ActiveRun run = registry.register("ses_1");
        run.phase("harness 正在处理 styles.css");
        run.appendText("先说一句");
        run.appendThinking("想一想");

        Thread.sleep(1_100);
        registry.remove("ses_1");

        RunRegistry.Snapshot snapshot = registry.latest("ses_1");
        assertThat(snapshot).isNotNull();
        // 页面回来时最要紧的就是这个 false：它表示"可以重新加载会话了"
        assertThat(snapshot.running()).isFalse();
        assertThat(snapshot.phase()).isEqualTo("harness 正在处理 styles.css");
        assertThat(snapshot.text()).isEqualTo("先说一句");
        assertThat(snapshot.thinking()).isEqualTo("想一想");
        // 冻结：再等一会儿也不该继续涨
        long frozen = snapshot.elapsedSeconds();
        assertThat(frozen).isGreaterThanOrEqualTo(1);
        Thread.sleep(150);
        assertThat(registry.latest("ses_1").elapsedSeconds()).isEqualTo(frozen);
    }

    @Test
    @DisplayName("从没跑过的会话取不到快照（接口据此回 running=false，而不是 404）")
    void neverRanHasNoSnapshot() {
        assertThat(new RunRegistry().latest("ses_nope")).isNull();
    }

    @Test
    @DisplayName("取消只认正在跑的：结束快照不是可取消对象")
    void cancelIgnoresFinishedSnapshot() {
        RunRegistry registry = new RunRegistry();
        registry.register("ses_1");
        registry.remove("ses_1");

        assertThat(registry.latest("ses_1")).isNotNull();
        assertThat(registry.cancel("ses_1")).isFalse();
        assertThat(registry.isRunning("ses_1")).isFalse();
    }

    @Test
    @DisplayName("新一轮开始会顶掉上一轮的结束快照")
    void newRunReplacesFinishedSnapshot() {
        RunRegistry registry = new RunRegistry();
        RunRegistry.ActiveRun first = registry.register("ses_1");
        first.appendText("第一轮说的话");
        registry.remove("ses_1");

        RunRegistry.ActiveRun second = registry.register("ses_1");

        RunRegistry.Snapshot snapshot = registry.latest("ses_1");
        assertThat(snapshot.running()).isTrue();
        // 拿到的必须是新一轮的空快照，不能把上一轮的正文当成本轮的现场
        assertThat(snapshot.text()).isEmpty();
        assertThat(registry.isRunning("ses_1")).isTrue();
        assertThat(second.isCancelled()).isFalse();
    }

    @Test
    @DisplayName("失败原因记在快照里，供回来晚了的页面显示")
    void failureReasonIsKept() {
        RunRegistry registry = new RunRegistry();
        RunRegistry.ActiveRun run = registry.register("ses_1");
        run.fail("harness 未安装：命令「dsh」找不到");
        registry.remove("ses_1");

        assertThat(registry.latest("ses_1").error())
                .isEqualTo("harness 未安装：命令「dsh」找不到");
    }

    // ------------------------------------------------------------ 站点级租约

    @Test
    @DisplayName("★ runningSiteIds 只报持有站点锁的那些：抢到就出现、释放就消失")
    void runningSiteIdsFollowsLeases() {
        RunRegistry registry = new RunRegistry();
        registry.register("ses_1");
        registry.register("ses_2");

        assertThat(registry.runningSiteIds()).isEmpty();

        assertThat(registry.acquireSite("site_a", "ses_1")).isNull();
        assertThat(registry.acquireSite("site_b", "ses_2")).isNull();
        assertThat(registry.runningSiteIds()).containsExactlyInAnyOrder("site_a", "site_b");

        // 只有持有者能放：别的会话放不掉
        registry.releaseSite("site_a", "ses_2");
        assertThat(registry.runningSiteIds()).contains("site_a");

        registry.releaseSite("site_a", "ses_1");
        assertThat(registry.runningSiteIds()).containsExactly("site_b");

        // 站点 id 为空 = 不跟踪（也不该污染这份清单）
        registry.acquireSite(" ", "ses_1");
        assertThat(registry.runningSiteIds()).containsExactly("site_b");
    }
}
