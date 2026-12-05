package com.loom.agent.adapter;

import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ModelDef;
import com.loom.agent.service.KeyRouter;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 选择适配器。
 *
 * <h3>先按 {@code kind} 分派，再谈其它</h3>
 * <ol>
 *   <li>{@code kind='cli'} → {@link CliAgentAdapter}（起外部 harness 进程）。
 *       <b>命令解析不到就直接失败</b>（{@link ErrorCode#HARNESS_NOT_INSTALLED}），
 *       绝不回退到 LLM 适配器 —— 否则"harness 没装"会伪装成"跑成功了"；</li>
 *   <li>{@code kind='llm'} → 先看有没有按 agent id 注册的专门实现，再看
 *       {@link LlmAgentAdapter}（模型自带 Key 才可用）；</li>
 *   <li>再否则<b>直接失败</b>。</li>
 * </ol>
 *
 * <p>也就是说：<b>模型没配 Key 就跑不了</b>。这里刻意没有"离线模拟"的兜底 ——
 * 假装成 AI 生成页面，比明确报错更糟：用户会以为站点是模型做的。
 */
@Component
public class AgentAdapterRegistry {

    private static final Logger log = LoggerFactory.getLogger(AgentAdapterRegistry.class);

    private final Map<String, AgentAdapter> byId = new HashMap<>();
    private final LlmAgentAdapter llm;
    private final CliAgentAdapter cli;

    public AgentAdapterRegistry(List<AgentAdapter> adapters, LlmAgentAdapter llm, CliAgentAdapter cli) {
        this.llm = llm;
        this.cli = cli;
        for (AgentAdapter adapter : adapters) {
            // 两个内置适配器按 kind 派发，不参与"按 agent id 认领"的映射：
            // 否则某天有个引擎恰好叫 "cli"，它会被误认成 CLI 适配器
            if (LlmAgentAdapter.ADAPTER_ID.equals(adapter.id())
                    || CliAgentAdapter.ADAPTER_ID.equals(adapter.id())) {
                continue;
            }
            byId.put(adapter.id(), adapter);
        }
    }

    /**
     * 按引擎类型选适配器。
     *
     * @throws BizException {@link ErrorCode#HARNESS_NOT_INSTALLED} 当 {@code kind='cli'}
     *                      但命令解析不到；{@link ErrorCode#KEY_NOT_CONFIGURED}
     *                      当 {@code kind='llm'} 但模型没配 API Key
     */
    public AgentAdapter resolve(AgentDef agent, ModelDef model, String userId) {
        String agentId = agent == null ? null : agent.getId();

        if (agent != null && AgentDef.KIND_CLI.equals(agent.getKind())) {
            if (!cli.available(agent)) {
                throw new BizException(ErrorCode.HARNESS_NOT_INSTALLED,
                        "引擎「" + agent.getName() + "」的 harness 未安装：命令「"
                                + firstToken(agent.getCommand()) + "」找不到。"
                                + "请先安装它，或让管理员改这个引擎的命令");
            }
            log.info("[agent] 引擎 {} 是真 harness（kind=cli），使用 CliAgentAdapter", agentId);
            return cli;
        }

        AgentAdapter explicit = byId.get(agentId);
        if (explicit != null) {
            return explicit;
        }
        if (model != null && llm.available(userId, model)) {
            return llm;
        }
        throw new BizException(ErrorCode.KEY_NOT_CONFIGURED, missingKeyMessage(model, agentId));
    }

    /**
     * 老签名（只有 agentId）。
     *
     * <p>仅供 {@code kind='llm'} 的调用方：没有 {@link AgentDef} 就判断不了 {@code kind}，
     * 所以这条路径<b>永远不会</b>返回 CLI 适配器。运行链路请用
     * {@link #resolve(AgentDef, ModelDef, String)}。
     */
    public AgentAdapter resolve(String agentId, ModelDef model, String userId) {
        AgentAdapter explicit = byId.get(agentId);
        if (explicit != null) {
            return explicit;
        }
        if (model != null && llm.available(userId, model)) {
            return llm;
        }
        throw new BizException(ErrorCode.KEY_NOT_CONFIGURED, missingKeyMessage(model, agentId));
    }

    /**
     * 「这个模型没配 Key」的文案：<b>引用 KeyRouter 那一份，不在这里另写</b>。
     *
     * <p>这道闸在适配器之前就跑，所以它才是用户最常看到的那句 —— 之前这里自己写了一份
     * "请去设置页填写"，结果平台模型没 Key 时也把用户往设置页指（那里根本改不了平台模型）。
     * 现在两处共用一个文案源，平台/自建两档不会再各说各的。
     */
    private static String missingKeyMessage(ModelDef model, String fallbackName) {
        if (model == null) {
            return "模型「" + fallbackName + "」还没有配置 Key：请到设置页填写";
        }
        return KeyRouter.missingKeyMessage(model);
    }

    /** 错误信息里显示第一个 token，别把整条命令（可能很长）糊到用户脸上 */
    private static String firstToken(String command) {
        List<String> tokens = HarnessCommand.tokenize(command);
        return tokens.isEmpty() ? String.valueOf(command) : tokens.get(0);
    }
}
