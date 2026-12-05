package com.loom.agent.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ModelDef#effectiveUpstreamModel()} 的纯单元测试。
 *
 * <p>它是"发给上游的 {@code model} 参数"的唯一出口，只有两条规则：
 * 填了用填的、没填（null / 空串 / 纯空白）回退到 {@code id}。
 * 看起来简单，但错了就是线上 400 —— 所以两条规则各钉一个用例。
 */
class UpstreamModelTest {

    private static ModelDef model(String id, String upstreamModel) {
        ModelDef def = new ModelDef();
        def.setId(id);
        def.setName("显示名 " + id);
        def.setUpstreamModel(upstreamModel);
        return def;
    }

    @Test
    @DisplayName("★ 填了上游模型名：就用它，哪怕和 id 完全不同")
    void usesUpstreamModelWhenPresent() {
        ModelDef def = model("my-deepseek", "deepseek-chat");

        assertThat(def.effectiveUpstreamModel()).isEqualTo("deepseek-chat");
    }

    @Test
    @DisplayName("★ 没填（null / 空串 / 空白）：回退到 id —— 老数据的兼容路径")
    void fallsBackToIdWhenMissing() {
        assertThat(model("deepseek-flash", null).effectiveUpstreamModel())
                .isEqualTo("deepseek-flash");
        assertThat(model("deepseek-flash", "").effectiveUpstreamModel())
                .isEqualTo("deepseek-flash");
        assertThat(model("deepseek-flash", "   ").effectiveUpstreamModel())
                .isEqualTo("deepseek-flash");
    }

    @Test
    @DisplayName("上游模型名两端带空白时取 trim 后的值（不做大小写归一化：有的厂商名是大小写敏感的）")
    void trimsButKeepsCase() {
        assertThat(model("x", "  meta-llama/Llama-3-70B  ").effectiveUpstreamModel())
                .isEqualTo("meta-llama/Llama-3-70B");
    }

    @Test
    @DisplayName("id 与上游模型名是两个字段：id 不再是发给上游的名字")
    void idIsNotTheUpstreamName() {
        ModelDef def = model("my-deepseek", "deepseek-chat");

        assertThat(def.getId()).isEqualTo("my-deepseek");
        assertThat(def.effectiveUpstreamModel()).isNotEqualTo(def.getId());
    }
}
