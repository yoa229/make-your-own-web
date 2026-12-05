package com.loom.agent.adapter;

import com.loom.agent.model.ModelDef;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 选择适配器。
 *
 * <p>优先级：
 * <ol>
 *   <li>目录里的 {@code agentId} 有专门实现 → 用它；</li>
 *   <li>否则若该模型自带 API Key → 用 {@link LlmAgentAdapter} 走真实大模型；</li>
 *   <li>再否则<b>直接失败</b>。</li>
 * </ol>
 *
 * <p>也就是说：<b>模型没配 Key 就跑不了</b>。这里刻意没有"离线模拟"的兜底 ——
 * 假装成 AI 生成页面，比明确报错更糟：用户会以为站点是模型做的。
 */
@Component
public class AgentAdapterRegistry {

    private final Map<String, AgentAdapter> byId = new HashMap<>();
    private final LlmAgentAdapter llm;

    public AgentAdapterRegistry(List<AgentAdapter> adapters, LlmAgentAdapter llm) {
        this.llm = llm;
        for (AgentAdapter adapter : adapters) {
            byId.put(adapter.id(), adapter);
        }
    }

    /**
     * @throws BizException {@link ErrorCode#KEY_NOT_CONFIGURED} 当既没有专门适配器、
     *                      模型也没配 API Key
     */
    public AgentAdapter resolve(String agentId, ModelDef model, String userId) {
        AgentAdapter explicit = byId.get(agentId);
        if (explicit != null) {
            return explicit;
        }
        if (model != null && llm.available(userId, model)) {
            return llm;
        }
        throw new BizException(ErrorCode.KEY_NOT_CONFIGURED,
                "模型「" + (model == null ? agentId : model.getName())
                        + "」还没有配置 API Key，请在设置页填写");
    }
}
