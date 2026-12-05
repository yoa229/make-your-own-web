package com.loom.common.port;

/**
 * Agent 运行成功后对站点模块的回调。
 *
 * <p><b>为什么需要这个接口</b>：模块依赖是单向的 {@code site → agent}（站点创建时要建主会话），
 * 但"一次运行结束要更新站点状态"是反方向。直接让 agent 依赖 site 会形成环，
 * 所以把这对交互抽象成一个端口，由站点模块实现、Spring 注入。
 *
 * <p>实现方应当：把 {@code DRAFT} 推进到 {@code READY}、刷新统计，并按站点配置决定是否自动发布。
 * 站点模块尚未装配时，agent 侧通过 {@code ObjectProvider} 拿到空值并跳过。
 */
public interface SiteRunHook {

    /**
     * @param siteId     站点 ID
     * @param sessionId  本次运行的会话 ID（用于生成可读的提交信息）
     * @param tokenDelta 本次运行消耗的 token（用于统计）
     * @return 最新的站点视图对象，会原样放进 SSE 的 {@code done} 事件；返回 null 表示没有站点模块
     */
    Object onRunSucceeded(String siteId, String sessionId, int tokenDelta);

    /** 运行失败时回调，用于把站点标记为失败（可选） */
    default void onRunFailed(String siteId, String reason) {
        // 默认什么都不做
    }

    /**
     * 站点的展示信息 —— 让 Agent 知道"自己在给谁干活"。
     *
     * <p>{@code cli} 引擎把站名与分类写进 harness 的提示词里（{@code LlmAgentAdapter}
     * 用的是自己那套文件块协议，不需要）。这是一条<b>只读</b>的旁路：
     * 站点模块没装配时返回 null，适配器就只用 {@code siteId}。
     *
     * <p>默认实现返回 null：历史实现（以及只看站点的调用方）不需要改动。
     */
    default SiteBrief siteBrief(String siteId) {
        return null;
    }

    /**
     * @param name     站点名
     * @param category 气质分类（可能为空）
     */
    record SiteBrief(String name, String category) {
    }
}
