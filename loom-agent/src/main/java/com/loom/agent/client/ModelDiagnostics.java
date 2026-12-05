package com.loom.agent.client;

/**
 * 模型调用失败的<b>公共诊断口径</b>：两个协议、两个适配器都说同一套话。
 *
 * <p>为什么单独一个类而不是塞在 {@code AbstractModelClient} 里：这条文案不只有客户端要用 ——
 * {@code LlmAgentAdapter}（api-direct 走的那条路）在"模型写了些文字但一个文件块都没有"
 * 时也要给出同样的诊断（它比客户端多知道一件事：文件块解析结果）。文案分两处写，
 * 用户就会看到两套措辞，事后排查也会对不上。
 *
 * <p>线上真实形态（就是这个类存在的原因）：模型把 65536 的 {@code max_tokens}
 * 整个花在思考上，正文一个字没写、或者只写了两句开场白就被截断 —— 用户在前端
 * 看到了上万条思考事件，却拿不到任何站点文件，而错误信息只说"没有按约定返回文件块"。
 */
public final class ModelDiagnostics {

    /**
     * "思考吃光预算"时给用户的可执行建议。
     *
     * <p>三条路按"改动成本"从低到高排：调低思考强度（改一个设置项就生效）→ 拆小需求 →
     * 换引擎（要求机器上装了 harness，不是谁都能立刻做）。不要只说"稍后重试"：
     * 同一个需求、同一个模型、同一个参数，重试结果不会变。
     */
    public static final String EFFORT_ADVICE = "把设置项 model.reasoning-effort 调低"
            + "（api-direct 每次请求都会带上它），或把需求拆小一点，"
            + "或换用带工具循环的引擎（dsh / claude-code）";

    private ModelDiagnostics() {
    }

    /**
     * 命名的"思考把输出预算吃光"说法（两个协议、两个适配器共用，免得用户看到两套措辞）。
     *
     * @param maxTokens     这次请求声明的输出上限
     * @param outputTokens  上游报的输出 token（0 = 没报）
     * @param thinkingChars 收到的思考内容字数
     */
    public static String thinkingBudgetExhausted(
            int maxTokens, int outputTokens, int thinkingChars
    ) {
        StringBuilder out = new StringBuilder("思考把输出预算（").append(maxTokens)
                .append(" tokens）吃光了，没有余量写正文");
        if (outputTokens > 0) {
            out.append("（上游报 output_tokens=").append(outputTokens).append("）");
        }
        out.append("；本次思考 ").append(thinkingChars).append(" 字（已在对话里展示，没有写进站点）");
        return out.toString();
    }

    /**
     * 停止原因是不是"撞上输出上限"。
     *
     * <p>两种叫法都要认：OpenAI 官方是 {@code length}，一些兼容网关（以及 Anthropic）
     * 沿用 {@code max_tokens}。只认一个的话，"预算被吃光"这条最关键的诊断会时灵时不灵。
     */
    public static boolean stoppedByLength(String finishReason) {
        return "length".equals(finishReason) || "max_tokens".equals(finishReason);
    }
}
