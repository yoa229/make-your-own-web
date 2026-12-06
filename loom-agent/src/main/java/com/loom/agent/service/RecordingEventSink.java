package com.loom.agent.service;

import com.loom.agent.adapter.EventSink;
import com.loom.agent.model.ToolEvent;

/**
 * 记录 + 转发的事件通道：每个事件<b>既推给 SSE，也写进运行快照</b>。
 *
 * <p>为什么是一层装饰器而不是在两处各写一遍：适配器只管往 {@link EventSink} 上抛，
 * 它<b>不该知道</b>有没有人在记录（更不该知道 {@link RunRegistry} 存在）——
 * 换一个适配器、写一个测试用假适配器，都不需要额外接线。
 *
 * <p><b>先记录、再转发</b>：SSE 那边可能已经断开（{@code clientGone}）或抛异常，
 * 但"它说过什么"是页面回来时要看的东西，不能因为一次推送失败就丢。
 *
 * <p>装饰 {@code status / tool / delta / thinking} 四类事件（它们就是快照的内容），
 * 外加 {@code usage}：它记的是"最近一次模型调用的 token 数"。后者从前是无所谓的
 * （用量在收尾时统一记账），现在它是<b>上下文占用</b>的实时值 —— 页面回来接续时
 * 必须能从快照里读到，否则用户会看到一个停在上一轮的旧数字。
 */
final class RecordingEventSink implements EventSink {

    private final EventSink delegate;
    private final RunRegistry.ActiveRun run;

    RecordingEventSink(EventSink delegate, RunRegistry.ActiveRun run) {
        this.delegate = delegate;
        this.run = run;
    }

    @Override
    public void status(String message) {
        run.phase(message);
        delegate.status(message);
    }

    @Override
    public void tool(ToolEvent event) {
        run.addTool(event);
        delegate.tool(event);
    }

    @Override
    public void delta(String text) {
        run.appendText(text);
        delegate.delta(text);
    }

    @Override
    public void thinking(String text) {
        run.appendThinking(text);
        delegate.thinking(text);
    }

    @Override
    public void usage(int totalTokens) {
        run.usage(totalTokens);
        delegate.usage(totalTokens);
    }
}
