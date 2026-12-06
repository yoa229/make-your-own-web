package com.loom.agent.service;

import com.loom.agent.model.ToolEvent;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 正在进行的运行登记表：<b>取消</b>与<b>运行快照</b>两个用途。
 *
 * <p>取消 = 置标志位 + 中断工作线程。适配器在耗时步骤之间检查 {@link ActiveRun#isCancelled()}，
 * 被中断时抛 {@code RunCancelledException} 快速退出，因此能在秒级内停下来。
 *
 * <h3>为什么它还要记状态</h3>
 * 一次真 harness 运行要 60-120 秒，而 SSE 流是<b>视图组件</b>的财产：用户切到别的页面，
 * 组件卸载、流就断了，服务端的运行却还在继续。没有这份快照，他回来只能看到一个空对话 +
 * 一句「上一轮还在运行」—— 既不知道跑了多久、也不知道在做什么、更没法停。
 *
 * <p>所以运行期间由 {@code RunService} 套的 recording sink 持续把
 * 阶段 / 正文 / 思考 / 工具事件写进 {@link ActiveRun}，页面回来时一把取走
 * （{@code GET /api/sessions/{id}/run}）。<b>适配器完全不知道这个类存在</b>。
 *
 * <h3>结束之后为什么还留着</h3>
 * {@link #remove(String)} 不丢掉对象，而是把它移到"最后一次结束的快照"里：
 * 前端轮询正好卡在运行结束的间隙时，仍能拿到 {@code running=false} + 最终正文 /
 * 失败原因，而不是被误判成"这个会话从没跑过"。快照按 LRU 只保留最近
 * {@value #MAX_FINISHED} 个会话 —— 它只是缓存，不是账本（真账在 {@code messages} 表）。
 */
@Component
public class RunRegistry {

    /** 结束快照最多留几个会话（长时间运行下这个 Map 不该只增不减） */
    private static final int MAX_FINISHED = 128;

    /** 正在跑的那些（一个会话最多一条） */
    private final Map<String, ActiveRun> active = new ConcurrentHashMap<>();

    /** 最近结束的快照，LRU：只回答"刚才那一轮怎么了"，不是历史记录 */
    private final Map<String, ActiveRun> finished =
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ActiveRun> eldest) {
                    return size() > MAX_FINISHED;
                }
            });

    public ActiveRun register(String sessionId) {
        // 新一轮开始：上一轮的结束快照没有意义了（它的正文已经落进 messages 表）
        finished.remove(sessionId);
        ActiveRun run = new ActiveRun();
        active.put(sessionId, run);
        return run;
    }

    /**
     * 运行结束：从"正在跑"里移走，并留一份结束快照。
     *
     * <p>调用方（{@code RunService} 的 {@code finally}）不需要先 {@link ActiveRun#finish()} ——
     * 这里补上，保证结束时间一定被冻结。
     */
    public void remove(String sessionId) {
        ActiveRun run = active.remove(sessionId);
        if (run == null) {
            return;
        }
        run.finish();
        finished.put(sessionId, run);
    }

    public boolean isRunning(String sessionId) {
        return active.containsKey(sessionId);
    }

    /** @return 是否有正在运行的任务被取消 */
    public boolean cancel(String sessionId) {
        ActiveRun run = active.get(sessionId);
        if (run == null) {
            // 只认"正在跑"的：结束快照不是可取消的对象
            return false;
        }
        run.cancel();
        return true;
    }

    /**
     * 正在跑的，或者最近一次结束的快照；这个会话从没跑过时返回 {@code null}。
     *
     * <p>两者用 {@link Snapshot#running()} 区分 —— 前端据此决定"轮询等它跑完"
     * 还是"按正常页面加载"。
     */
    public Snapshot latest(String sessionId) {
        ActiveRun running = active.get(sessionId);
        if (running != null) {
            return running.snapshot();
        }
        ActiveRun done = finished.get(sessionId);
        return done == null ? null : done.snapshot();
    }

    /**
     * 一次进行中的运行，同时也是它跑完之后的快照载体。
     *
     * <p>并发模型：{@code cancelled} 是原子布尔（适配器在紧循环里读，不能加锁）；
     * 其余可变状态由<b>工作线程写、Tomcat 线程读</b>，统一用 {@code synchronized} 保护，
     * 保证 {@link #snapshot()} 读到的是一致的一组值（不会出现"正文更新了、工具还没"）。
     */
    public static final class ActiveRun {

        /** 工具事件最多留多少条：超了丢最早的，防止长时间运行时内存无限涨 */
        public static final int MAX_TOOLS = 50;

        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final Instant startedAt = Instant.now();

        private final StringBuilder text = new StringBuilder();
        private final StringBuilder thinking = new StringBuilder();
        private final List<ToolEvent> tools = new ArrayList<>();

        private volatile Thread worker;
        private volatile String phase;
        private volatile String error;
        private volatile Instant finishedAt;
        /**
         * 最近一次模型调用的 token 数（= 上下文占用），{@code 0} 表示这一轮还没报过。
         *
         * <p>和其余可变状态一样由工作线程写、Tomcat 线程读：{@code volatile} 就够了 ——
         * 它是单个 int，没有"读到一半"的可能，也不需要和 phase / text 保持同一时刻的快照。
         */
        private volatile int contextUsed;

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

        // -------------------------------------------------------- 运行期间写入

        /** 当前阶段（{@code sink.status(...)} 的原文），覆盖式更新 */
        public synchronized void phase(String message) {
            if (message != null && !message.isBlank()) {
                this.phase = message;
            }
        }

        /** 正文增量（{@code sink.delta(...)}） */
        public synchronized void appendText(String delta) {
            if (delta != null) {
                text.append(delta);
            }
        }

        /** 思考内容增量（{@code sink.thinking(...)}） */
        public synchronized void appendThinking(String delta) {
            if (delta != null) {
                thinking.append(delta);
            }
        }

        /** 一次工具调用；超过 {@value #MAX_TOOLS} 条时丢最早的 */
        public synchronized void addTool(ToolEvent event) {
            if (event == null) {
                return;
            }
            tools.add(event);
            while (tools.size() > MAX_TOOLS) {
                tools.remove(0);
            }
        }

        /**
         * 一次模型调用的 token 数（{@code sink.usage(...)}）。
         *
         * <p><b>覆盖</b>而不是累加：它是"最近一次调用看到的上下文有多大"，
         * 累加出来的是额度账（{@code sessions.tokens}），两者不是一回事。
         */
        public void usage(int tokens) {
            if (tokens > 0) {
                this.contextUsed = tokens;
            }
        }

        /** 记录失败原因（运行成功结束时不调用） */
        public synchronized void fail(String reason) {
            if (reason != null && !reason.isBlank()) {
                this.error = reason;
            }
        }

        /** 运行结束（幂等）：冻结耗时，此后 {@link Snapshot#running()} 恒为 false */
        public synchronized void finish() {
            if (finishedAt == null) {
                finishedAt = Instant.now();
            }
        }

        public synchronized Snapshot snapshot() {
            Instant end = finishedAt;
            long elapsed = Math.max(0,
                    Duration.between(startedAt, end == null ? Instant.now() : end).getSeconds());
            return new Snapshot(
                    end == null,
                    startedAt,
                    elapsed,
                    contextUsed,
                    phase,
                    text.toString(),
                    thinking.toString(),
                    List.copyOf(tools),
                    error);
        }
    }

    /**
     * 一份不可变的运行快照（{@code GET /api/sessions/{id}/run} 的数据来源）。
     *
     * @param running        是否还在跑；{@code false} 时其余字段是"最终状态"
     * @param elapsedSeconds 已经跑了多少秒（结束之后冻结在那个值）
     * @param contextUsed    最近一次模型调用的 token 数（上下文占用），{@code 0} = 还没报过；
     *                       轮询那条路靠它实时刷新上下文指示，不必等会话重载
     * @param tools          工具事件，最多 {@value ActiveRun#MAX_TOOLS} 条（最早的会被丢）
     * @param error          失败 / 被取消的原因；正常结束或还在跑时为 {@code null}
     */
    public record Snapshot(
            boolean running,
            Instant startedAt,
            long elapsedSeconds,
            int contextUsed,
            String phase,
            String text,
            String thinking,
            List<ToolEvent> tools,
            String error
    ) {
    }
}
