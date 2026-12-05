package com.loom.agent.adapter;

import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ChatMessage;
import com.loom.agent.model.ModelDef;

import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 一次运行所需的全部上下文。适配器只依赖这个对象，不直接碰仓储与安全上下文。
 *
 * @param userId      发起运行的用户（用于解析他自己的 API Key）
 * @param siteId      站点 ID
 * @param siteName    站点名（可为 null；cli 适配器拼提示词时带上，让 harness 知道自己在给谁干活）
 * @param siteCategory 站点的气质分类（可为 null）
 * @param publicDir   AI 唯一被允许写入的目录
 * @param agent       本次使用的 Agent 定义
 * @param model       本次使用的模型定义
 * @param systemPrompt 系统提示词
 * @param history     历史消息（不含本轮用户输入）
 * @param userContent 本轮用户输入
 * @param cancelled   取消信号；适配器应在每个耗时步骤前后检查
 */
public record RunContext(
        String userId,
        String siteId,
        String siteName,
        String siteCategory,
        Path publicDir,
        AgentDef agent,
        ModelDef model,
        String systemPrompt,
        List<ChatMessage> history,
        String userContent,
        BooleanSupplier cancelled
) {
    public boolean isCancelled() {
        return cancelled != null && cancelled.getAsBoolean();
    }
}
