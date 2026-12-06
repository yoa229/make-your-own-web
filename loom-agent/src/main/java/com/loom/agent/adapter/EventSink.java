package com.loom.agent.adapter;

import com.loom.agent.model.ToolEvent;

/**
 * 适配器往上抛事件的通道。实现方负责把事件转成 SSE 推给浏览器并累积到消息里。
 */
public interface EventSink {

    /** 阶段状态，例如"正在理解你的想法" */
    void status(String message);

    /** 一次工具调用 */
    void tool(ToolEvent event);

    /** 正文增量（打字机） */
    void delta(String text);

    /**
     * 思考内容增量（Anthropic 的 thinking 块 / DeepSeek 的 reasoning_content）。
     *
     * <p><b>只用于展示</b>：前端把它渲染成一条默认折叠的"思考过程"，绝不写进站点文件、
     * 也不算进回复正文。实现方应该<b>边收边推</b>，别攒到最后一次性发。
     *
     * <p>默认空实现：不产生思考内容的适配器不用管它。
     */
    default void thinking(String text) {
    }

    /**
     * 模型返回的真实用量（{@code ChatReply.totalTokens()}）：<b>这一次调用</b>的
     * 输入 + 输出 token 数，<b>不是</b>累计值。
     *
     * <p>为什么要强调"这一次"：它同时是<b>上下文占用</b>的度量 —— 一次调用看到的
     * 提示词 + 它产出的内容，就是这个会话此刻的上下文。所以每跑一次模型循环就回调一次，
     * 后一次覆盖前一次（用量累计是上层的事：{@code RunService} 自己把每次相加记账）。
     *
     * <p>适配器<b>在拿到上游 usage 的第一时间</b>就回调，不要等到收尾：
     * 后面的解析 / 落盘 / 校验都可能失败，但 token 已经花掉了，账还是要记。
     *
     * <p>默认空实现：不关心用量的适配器（例如纯本地实现）不用实现它。
     *
     * @param totalTokens 这一次调用的输入 + 输出 token 总数；{@code <= 0} 表示拿不到
     */
    default void usage(int totalTokens) {
    }
}
