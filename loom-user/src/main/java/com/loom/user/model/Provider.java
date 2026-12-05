package com.loom.user.model;

/**
 * 上游模型供应商。
 *
 * <p>现在它只是一个<b>标签</b>：模型记录里的 {@code provider} 用它做校验与展示，
 * 模型的 {@code base_url} 没填时也可以用它取内置默认地址。
 *
 * <p>它<b>不再</b>与 Key 的存储绑定 —— Key 跟着模型走（{@code models.api_key_cipher}），
 * 不再有"按供应商配一把 Key"的那套东西。具体某个模型支持哪些协议，
 * 由模型自己声明（{@code models.protocols}），不在这里耦合。
 */
public enum Provider {

    DEEPSEEK("DeepSeek"),
    QWEN("阿里云百炼"),
    ANTHROPIC("Anthropic"),
    OPENAI("OpenAI");

    private final String displayName;

    Provider(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }
}
