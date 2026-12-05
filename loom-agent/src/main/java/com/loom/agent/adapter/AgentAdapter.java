package com.loom.agent.adapter;

/**
 * 智能体适配器。
 *
 * <p>这是"Agent 可替换"的落点：{@link #run} 负责把一次用户指令变成对站点的实际改动，
 * 并在过程中通过 {@link EventSink} 上报状态、工具调用与正文增量。
 * 上层（{@code RunService}）对具体实现无感知。
 *
 * <p>现有实现：
 * <ul>
 *   <li>{@link LlmAgentAdapter} —— 真实大模型，按约定的文件块格式产出站点代码</li>
 * </ul>
 *
 * <p><b>没有</b>"假装成 AI"的兜底实现：解析不到适配器就是明确报错，
 * 而不是用模板生成一版页面让用户以为那是模型做的。
 */
public interface AgentAdapter {

    /** 对应目录里的 {@code AgentDef.id}；兜底实现用固定值 */
    String id();

    /** 是否支持某个模型；默认全支持，由目录的白名单先行校验 */
    default boolean supports(String modelId) {
        return true;
    }

    /**
     * 执行一次运行。本方法<b>阻塞</b>直到结束，由调用方放在独立线程上跑。
     * 取消通过 {@link RunContext#isCancelled()} 与线程中断传递。
     */
    void run(RunContext context, EventSink sink) throws Exception;
}
