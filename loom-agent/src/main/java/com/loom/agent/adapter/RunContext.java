package com.loom.agent.adapter;

import com.loom.agent.model.AgentDef;
import com.loom.agent.model.AttachmentFile;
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
 * @param contextUsed 会话上一次模型调用花掉的 token 数（上下文占用）；{@code 0} = 还没跑过。
 *                    自研 loop 用它和 {@code model.contextWindow()} 的比例决定提示词要不要更激进地裁剪
 * @param cancelled   取消信号；适配器应在每个耗时步骤前后检查
 * @param images      这一轮用户随消息附上的图片（已落盘、已过格式与数量校验）；空 = 纯文字一轮。
 *                    <b>只属于这一轮</b>：历史轮次的图片不会被重新塞进请求 ——
 *                    每张图最多 1024 token，把旧图一路带下去很快就会把上下文吃光
 *                    （历史里的文字已经够表达"之前聊过什么"了）。
 *                    两种适配器的用法不同：{@code llm}（自研 loop）把它们编成
 *                    {@code image_url} / {@code image} 块发给模型 API；
 *                    {@code cli}（harness）把它们<b>复制进站点工作区的 {@code _ref/}</b>，
 *                    提示词里给出相对路径 —— 不能只给上传目录的绝对路径：harness 的沙箱边界
 *                    就是它的工作目录，读站外文件会被它自己的权限系统拒掉
 *                    （见 {@code CliAgentAdapter#stageImages}）。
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
        int contextUsed,
        BooleanSupplier cancelled,
        List<AttachmentFile> images
) {

    public RunContext {
        images = images == null ? List.of() : List.copyOf(images);
    }

    /**
     * 不带图片的老签名（{@code contextUsed = 0}）。
     *
     * <p>保留它是因为"这一次运行的上下文压力"对多数调用方（测试、单模块）没有意义：
     * 0 表示"还没有量过"，提示词就按正常档组装，不做更激进的裁剪。
     */
    public RunContext(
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
        this(userId, siteId, siteName, siteCategory, publicDir, agent, model,
                systemPrompt, history, userContent, 0, cancelled, List.of());
    }

    /**
     * 带上下文用量、不带图片的老签名。
     *
     * <p>图片加上之后，绝大多数既有调用点（测试、只跑文字的路径）仍然走这个签名，
     * 于是"没有图片的一轮"在代码里就是<b>字面上的</b>{@code images = List.of()}，
     * 不需要每个调用点都补一个 {@code List.of()}。
     */
    public RunContext(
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
            int contextUsed,
            BooleanSupplier cancelled
    ) {
        this(userId, siteId, siteName, siteCategory, publicDir, agent, model,
                systemPrompt, history, userContent, contextUsed, cancelled, List.of());
    }

    public boolean isCancelled() {
        return cancelled != null && cancelled.getAsBoolean();
    }

    /** 这一轮带图了吗 */
    public boolean hasImages() {
        return !images.isEmpty();
    }
}
