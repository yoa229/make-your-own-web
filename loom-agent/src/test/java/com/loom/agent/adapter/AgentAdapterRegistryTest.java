package com.loom.agent.adapter;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ModelDef;
import com.loom.agent.service.PlatformApiKeyInjection;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.crypto.KeyCipher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 选适配器那道闸的文案。
 *
 * <p>为什么单独测它：真正跑一轮时，<b>这道闸先拦</b>（{@code resolve()} 在适配器之前），
 * 用户看到的错误消息来自这里，而不是 {@code KeyRouter#resolve}。这道闸以前自己写了一份
 * 「请去设置页填写」，于是平台模型没 Key 时也把用户往设置页指 —— 那里根本改不了平台模型。
 * 现在两处引用同一份文案，这个用例就是防它们再次分叉的钉子。
 *
 * <p>用真实上下文里的 {@link AgentAdapterRegistry}（不手搭）：这样"文案源只有一个"
 * 这件事是靠注入关系保证的，不是靠测试里复制一遍实现。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class AgentAdapterRegistryTest {

    @Autowired
    private AgentAdapterRegistry registry;

    @Autowired
    private KeyCipher cipher;

    private static AgentDef llmEngine() {
        AgentDef agent = new AgentDef();
        agent.setId("api-direct");
        agent.setName("自研 Loop");
        agent.setProtocols(new ArrayList<>(List.of("OPENAI")));
        agent.setKind(AgentDef.KIND_LLM);
        return agent;
    }

    private static ModelDef model(String name, String category) {
        ModelDef def = new ModelDef();
        def.setId("some-" + category);
        def.setName(name);
        def.setCategory(category);
        def.setOwnerId("u_1");
        def.setProtocols(new ArrayList<>(List.of("OPENAI")));
        return def;
    }

    @Test
    @DisplayName("★ 平台模型没 Key：拦下时的文案指向管理员 / 环境变量，不是「请到设置页填写」")
    void platformModelMessagePointsToAdmin() {
        assertThatThrownBy(() -> registry.resolve(
                llmEngine(), model("DeepSeek Flash", ModelDef.CATEGORY_SYSTEM), "u_1"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("平台模型「DeepSeek Flash」")
                .hasMessageContaining("管理台")
                .hasMessageContaining(PlatformApiKeyInjection.ENV_NAME)
                .hasMessageNotContaining("请到设置页填写")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.KEY_NOT_CONFIGURED);
    }

    @Test
    @DisplayName("★ 自建模型没 Key：拦下时的文案指向设置页")
    void userModelMessagePointsToSettings() {
        assertThatThrownBy(() -> registry.resolve(
                llmEngine(), model("我的 DeepSeek", ModelDef.CATEGORY_USER), "u_1"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("模型「我的 DeepSeek」")
                .hasMessageContaining("请到设置页填写")
                .hasMessageNotContaining(PlatformApiKeyInjection.ENV_NAME);
    }

    @Test
    @DisplayName("配了 Key 的模型照常放行（这道闸不该误伤能跑的模型）")
    void picksLlmAdapterWhenModelHasKey() {
        ModelDef configured = model("平台模型", ModelDef.CATEGORY_SYSTEM);
        configured.setApiKeyCipher(cipher.encrypt("sk-platform-some-key"));

        AgentAdapter adapter = registry.resolve(llmEngine(), configured, "u_1");

        assertThat(adapter.id()).isEqualTo(LlmAgentAdapter.ADAPTER_ID);
    }
}
