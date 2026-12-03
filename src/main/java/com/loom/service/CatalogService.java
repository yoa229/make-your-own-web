package com.loom.service;

import com.loom.dto.Dtos;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class CatalogService {
    public static final String DEFAULT_SYSTEM_PROMPT = """
            你是一位克制而敏锐的独立网站设计师，在「织站」为用户造站。

            工作原则：
            1. 先理解用户真正想表达的气质，再决定版式、字体与动效，拒绝模板化的 AI 审美。
            2. 只产出静态网站：HTML、CSS、少量原生 JavaScript。不使用外部追踪脚本。
            3. 所有文件只能写入当前站点的 public/ 目录，不读取目录以外的文件。
            4. 网站必须响应式、可访问、首屏有意义，并且在没有图片素材时也能成立。
            5. 每次修改后运行构建与安全检查，说明你做了什么、为什么这样做。
            6. 完成后自动 Git 提交，并让用户预览；公开由用户或控制面决定。
            """;

    private final List<Dtos.AgentView> agents = List.of(
            new Dtos.AgentView(
                    "dsh", "DSH", "DeepSeek Harness", "1.0",
                    "长程任务、工具调用与稳定交付。适合从零把一个想法做成完整站点。",
                    "#C9F06B", "ready",
                    List.of("deepseek-v3.2", "qwen3-coder-plus", "claude-sonnet-4.5", "gpt-5.1"),
                    List.of("长程任务", "工具调用", "上下文压缩", "识图")
            ),
            new Dtos.AgentView(
                    "claude", "Claude Code", "Anthropic", "2.1",
                    "审美判断与前端的细部实现。适合改版、版式调整与交互打磨。",
                    "#F25B3D", "ready",
                    List.of("claude-sonnet-4.5"),
                    List.of("视觉审美", "前端实现", "识图")
            )
    );

    private final List<Dtos.ModelView> models = List.of(
            new Dtos.ModelView(
                    "deepseek-v3.2", "DeepSeek V3.2", "深度求索", "OpenAI",
                    "128K", "快", "平台免费额度默认模型", "推荐", false, true
            ),
            new Dtos.ModelView(
                    "qwen3-coder-plus", "Qwen3 Coder Plus", "阿里云", "OpenAI",
                    "256K", "快", "长上下文代码模型", "", false, true
            ),
            new Dtos.ModelView(
                    "claude-sonnet-4.5", "Claude Sonnet 4.5", "Anthropic", "Anthropic",
                    "200K", "均衡", "审美与长文理解", "视觉", true, false
            ),
            new Dtos.ModelView(
                    "gpt-5.1", "GPT-5.1", "OpenAI", "OpenAI",
                    "400K", "深思", "复杂工程与推理", "视觉", true, false
            )
    );

    public List<Dtos.AgentView> agents() {
        return agents;
    }

    public List<Dtos.ModelView> models() {
        return models;
    }

    public List<Dtos.ModelView> modelsFor(String agentId) {
        Dtos.AgentView agent = findAgent(agentId);
        return models.stream().filter(m -> agent.models().contains(m.id())).toList();
    }

    public Dtos.AgentView findAgent(String id) {
        return agents.stream().filter(a -> a.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知 Agent: " + id));
    }

    public Dtos.ModelView findModel(String id) {
        return models.stream().filter(m -> m.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知模型: " + id));
    }

    public void validate(String agentId, String modelId) {
        Dtos.AgentView agent = findAgent(agentId);
        if (!agent.models().contains(modelId)) {
            throw new IllegalArgumentException("这个 Agent 不支持所选模型");
        }
    }
}
