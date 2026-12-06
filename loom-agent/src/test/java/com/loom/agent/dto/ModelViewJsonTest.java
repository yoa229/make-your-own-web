package com.loom.agent.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.agent.model.ModelDef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /api/models} 与 {@code GET /api/users/me/usage} 的契约：
 * <b>{@code hasApiKey} 出去，Key 本身绝不出去</b>。
 *
 * <p>为什么 {@code hasApiKey} 必须出现在模型投影里：平台模型没配 Key 时，
 * 用户把它选进建站弹窗、说完一句话才收到 {@code 60001} —— 这是"点了才知道不行"。
 * 有了这个布尔值，界面可以提前把按钮置灰并写清「未配置 Key」。
 *
 * <p>它同时是"只回布尔值"这条铁律的守门测试：密文/明文字段名一个都不能出现在 JSON 里。
 */
class ModelViewJsonTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private static ModelDef model(boolean withKey) {
        ModelDef def = new ModelDef();
        def.setId("deepseek-flash");
        def.setName("DeepSeek Flash");
        def.setUpstreamModel("deepseek-chat");
        def.setCategory(ModelDef.CATEGORY_SYSTEM);
        def.setOwnerId("u_admin");
        def.setProtocols(new ArrayList<>(List.of("OPENAI")));
        def.setBaseUrl("https://api.deepseek.com");
        def.setApiKeyCipher(withKey ? "aXY=.Y2lwaGVydGV4dA==" : null);
        return def;
    }

    @Test
    @DisplayName("★ ModelView 带 hasApiKey=true/false，两种状态都序列化出来（前端据此置灰）")
    void modelViewCarriesHasApiKey() throws Exception {
        assertThat(mapper.writeValueAsString(AgentDtos.ModelView.of(model(true))))
                .contains("\"hasApiKey\":true");
        assertThat(mapper.writeValueAsString(AgentDtos.ModelView.of(model(false))))
                .contains("\"hasApiKey\":false");
    }

    @Test
    @DisplayName("★ 密文与明文都不在 JSON 里：只有一个布尔值")
    void neverLeaksTheKey() throws Exception {
        String json = mapper.writeValueAsString(AgentDtos.ModelView.of(model(true)));

        assertThat(json)
                .doesNotContain("apiKeyCipher")
                .doesNotContain("aXY=")
                .doesNotContain("Y2lwaGVydGV4dA==")
                // 只有 hasApiKey 这个布尔值，没有 apiKey 这样的字段名
                .doesNotContain("\"apiKey\"");
    }

    @Test
    @DisplayName("★ UsageView 也带 hasApiKey：设置页要能说清「这个平台模型现在跑不了」")
    void usageViewCarriesHasApiKey() throws Exception {
        AgentDtos.UsageView noKey = new AgentDtos.UsageView(
                "deepseek-flash", "DeepSeek Flash", ModelDef.CATEGORY_SYSTEM, false,
                0L, 500_000L, 500_000L, false, null,
                AgentDtos.UsageView.QUOTA_SOURCE_GLOBAL);

        assertThat(mapper.writeValueAsString(noKey))
                .contains("\"hasApiKey\":false")
                .contains("\"category\":\"system\"")
                .contains("\"quotaTokens\":500000")
                // 前端据此把「给你的专属额度」和「全平台默认」分开显示
                .contains("\"quotaSource\":\"global\"");
    }

    @Test
    @DisplayName("★ 没有额度数字时 quotaSource 也要出现（null），前端判的是值不是键")
    void usageViewKeepsNullQuotaSource() throws Exception {
        AgentDtos.UsageView mine = new AgentDtos.UsageView(
                "my-model", "我的模型", ModelDef.CATEGORY_USER, true,
                120L, null, null, true, AgentDtos.UsageView.REASON_USER_MODEL, null);

        assertThat(mapper.writeValueAsString(mine))
                .contains("\"quotaTokens\":null")
                .contains("\"quotaSource\":null");
    }
}
