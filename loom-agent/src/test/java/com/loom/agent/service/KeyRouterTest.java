package com.loom.agent.service;

import com.loom.agent.model.ModelDef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「这个模型没配 Key」的错误文案测试。
 *
 * <p>两条规则，都是<b>可执行性</b>要求而不是措辞偏好：
 * <ul>
 *   <li>平台模型 → 用户没有权限也没有义务去填，文案必须指向管理员 / 部署环境变量；</li>
 *   <li>自建模型 → 是他自己的模型，文案必须指向设置页。</li>
 * </ul>
 * 纯单元测试：{@link KeyRouter#missingKeyMessage(ModelDef)} 是静态的，不需要 Spring。
 * 真正的 {@code resolve()} 走同一句话，由 {@code LlmAgentAdapterTest} 的集成用例盯住。
 */
class KeyRouterTest {

    private static ModelDef model(String name, String category) {
        ModelDef def = new ModelDef();
        def.setId("some-model");
        def.setName(name);
        def.setCategory(category);
        return def;
    }

    @Test
    @DisplayName("★ 平台模型没 Key：指引管理员 / LOOM_PLATFORM_API_KEY，而不是让用户去设置页")
    void platformModelPointsToAdmin() {
        String message = KeyRouter.missingKeyMessage(model("DeepSeek Flash", ModelDef.CATEGORY_SYSTEM));

        assertThat(message)
                .contains("平台模型「DeepSeek Flash」")
                .contains("管理台")
                .contains(PlatformApiKeyInjection.ENV_NAME)
                .doesNotContain("请到设置页填写");
    }

    @Test
    @DisplayName("★ 自建模型没 Key：指引设置页（那是用户自己能改的地方）")
    void userModelPointsToSettings() {
        String message = KeyRouter.missingKeyMessage(model("我的 DeepSeek", ModelDef.CATEGORY_USER));

        assertThat(message)
                .contains("模型「我的 DeepSeek」")
                .contains("请到设置页填写")
                .doesNotContain(PlatformApiKeyInjection.ENV_NAME);
    }

    @Test
    @DisplayName("两档文案不一样：平台模型与自建模型的下一步是两件不同的事")
    void twoTiersAreDistinct() {
        String platform = KeyRouter.missingKeyMessage(model("X", ModelDef.CATEGORY_SYSTEM));
        String mine = KeyRouter.missingKeyMessage(model("X", ModelDef.CATEGORY_USER));

        assertThat(platform).isNotEqualTo(mine);
        // 都点明了"没有配置 Key"这件事，也都不回显任何 Key 值
        assertThat(platform).contains("还没有配置 Key");
        assertThat(mine).contains("还没有配置 Key");
    }
}
