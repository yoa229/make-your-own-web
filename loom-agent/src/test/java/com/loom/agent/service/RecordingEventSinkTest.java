package com.loom.agent.service;

import com.loom.agent.adapter.EventSink;
import com.loom.agent.model.ToolEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * recording sink（记录 + 转发）的契约测试。
 *
 * <p>它是"切走页面再回来能看到现场"的<b>唯一</b>写入方：适配器抛出的事件必须同时
 * 到达 SSE 和运行快照。两条路径断一条，用户要么看不到实时输出、要么回来看到空白。
 */
class RecordingEventSinkTest {

    /** 假装是 SSE 那一侧：把收到的每个事件按顺序记下来 */
    private static final class Downstream implements EventSink {

        private final List<String> calls = new ArrayList<>();
        private int usage;

        @Override
        public void status(String message) {
            calls.add("status:" + message);
        }

        @Override
        public void tool(ToolEvent event) {
            calls.add("tool:" + (event == null ? "null" : event.id()));
        }

        @Override
        public void delta(String text) {
            calls.add("delta:" + text);
        }

        @Override
        public void thinking(String text) {
            calls.add("thinking:" + text);
        }

        @Override
        public void usage(int totalTokens) {
            usage += totalTokens;
        }
    }

    private static ToolEvent event(String id) {
        return new ToolEvent(id, ToolEvent.KIND_WRITE, "写入 " + id, "index.html", "done", 60);
    }

    @Test
    @DisplayName("★ 阶段 / 正文 / 思考 / 工具四项都进快照，且照样转发给下游")
    void recordsAndForwards() {
        RunRegistry.ActiveRun run = new RunRegistry().register("ses_1");
        Downstream downstream = new Downstream();
        EventSink sink = new RecordingEventSink(downstream, run);

        sink.status("正在让 DeepSeek Flash 生成");
        sink.delta("好的，");
        sink.delta("我来做一个花房。");
        sink.thinking("先想清楚版式");
        sink.thinking("再写 styles.css");
        sink.tool(event("e_1"));
        sink.usage(1234);

        // 快照侧：阶段是最新的、正文与思考是累积的、工具按顺序留着
        RunRegistry.Snapshot snapshot = run.snapshot();
        assertThat(snapshot.running()).isTrue();
        assertThat(snapshot.phase()).isEqualTo("正在让 DeepSeek Flash 生成");
        assertThat(snapshot.text()).isEqualTo("好的，我来做一个花房。");
        assertThat(snapshot.thinking()).isEqualTo("先想清楚版式再写 styles.css");
        assertThat(snapshot.tools()).extracting(ToolEvent::id).containsExactly("e_1");
        assertThat(snapshot.error()).isNull();
        assertThat(snapshot.elapsedSeconds()).isGreaterThanOrEqualTo(0);
        // usage 要进快照：它是"上下文占用"的实时值，页面回来接续时靠它刷新指示
        assertThat(snapshot.contextUsed()).isEqualTo(1234);

        // 下游侧：一个事件都没被吞掉，顺序与原样都保持
        assertThat(downstream.calls).containsExactly(
                "status:正在让 DeepSeek Flash 生成",
                "delta:好的，",
                "delta:我来做一个花房。",
                "thinking:先想清楚版式",
                "thinking:再写 styles.css",
                "tool:e_1");
        // usage 与别的事件不同：快照里存的是"最近一次"，下游拿到的是"这一次"。
        // 两个不同的量，各自都对（额度靠累加、上下文靠覆盖，见 RunService）
        assertThat(downstream.usage).isEqualTo(1234);
    }

    @Test
    @DisplayName("★ usage 覆盖式写入快照：两个 turn 报两次，快照只留最后一次")
    void usageOverwritesSnapshot() {
        RunRegistry.ActiveRun run = new RunRegistry().register("ses_1");
        Downstream downstream = new Downstream();
        EventSink sink = new RecordingEventSink(downstream, run);

        sink.usage(4_200);
        sink.usage(8_600);

        assertThat(run.snapshot().contextUsed())
                .as("上下文是「这一次调用有多大」，不是累加")
                .isEqualTo(8_600);
        assertThat(downstream.usage)
                .as("下游（SSE / 额度记账）两次都收到了")
                .isEqualTo(12_800);
    }

    @Test
    @DisplayName("★ 工具事件只留最后 50 条：塞 60 条，最早 10 条被丢掉")
    void keepsOnlyLastFiftyTools() {
        RunRegistry.ActiveRun run = new RunRegistry().register("ses_1");
        EventSink sink = new RecordingEventSink(new Downstream(), run);

        for (int i = 0; i < 60; i++) {
            sink.tool(event("e_" + i));
        }

        List<ToolEvent> tools = run.snapshot().tools();
        assertThat(tools).hasSize(RunRegistry.ActiveRun.MAX_TOOLS).hasSize(50);
        // 丢的是最早的：剩下的是 e_10 … e_59，顺序不变
        assertThat(tools.get(0).id()).isEqualTo("e_10");
        assertThat(tools.get(49).id()).isEqualTo("e_59");
    }

    @Test
    @DisplayName("空 / null 增量不进快照，也不会炸")
    void ignoresNullAndBlank() {
        RunRegistry.ActiveRun run = new RunRegistry().register("ses_1");
        EventSink sink = new RecordingEventSink(new Downstream(), run);

        sink.status(null);
        sink.delta(null);
        sink.thinking(null);
        sink.tool(null);
        sink.status("   ");

        RunRegistry.Snapshot snapshot = run.snapshot();
        assertThat(snapshot.phase()).isNull();
        assertThat(snapshot.text()).isEmpty();
        assertThat(snapshot.thinking()).isEmpty();
        assertThat(snapshot.tools()).isEmpty();
    }
}
