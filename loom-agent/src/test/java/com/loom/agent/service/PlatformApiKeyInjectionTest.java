package com.loom.agent.service;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.model.ModelDef;
import com.loom.agent.repository.ModelMapper;
import com.loom.user.crypto.KeyCipher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 平台 Key 注入的集成测试。
 *
 * <p>真实 Spring 上下文 + 真 MySQL（{@code loom_test}） + 真实 {@link KeyCipher}：
 * 这里要盯住的不是"调了哪个方法"，而是<b>库里的密文到底变成什么样了</b> ——
 * 解密回来等于我喂的那把明文，才说明注入真的可用。
 *
 * <p>每个用例由 {@code @Transactional} 回滚，测试库里不留数据。
 * 启动钩子本身（{@link PlatformApiKeyInjection#run}）不在这里跑：测试环境没有
 * {@code LOOM_PLATFORM_API_KEY}，它走"只 WARN、不写库"那条路，正好也不污染库。
 * 注入逻辑用包级方法 {@code inject(...)} 直接喂值，同一条代码路径。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class PlatformApiKeyInjectionTest {

    private static final String PLATFORM_KEY = "sk-platform-from-env-1234";
    private static final String OTHER_KEY = "sk-somebody-elses-key-9999";

    @Autowired
    private PlatformApiKeyInjection injection;

    @Autowired
    private ModelMapper modelMapper;

    @Autowired
    private KeyCipher cipher;

    // ------------------------------------------------------------ 只填空值

    @Test
    @DisplayName("★ 只给缺 Key 的平台模型注入，而且注入后能真的解密成那把明文")
    void fillsOnlyPlatformModelsWithoutKey() {
        systemModel("flash", null);
        systemModel("pro", null);

        assertThat(injection.inject(PLATFORM_KEY)).isEqualTo(2);

        assertThat(modelMapper.selectById("flash").hasApiKey()).isTrue();
        assertThat(modelMapper.selectById("pro").hasApiKey()).isTrue();
        // 落库的必须是密文，且能用同一把主密钥解回原值
        String stored = modelMapper.selectById("flash").getApiKeyCipher();
        assertThat(stored).doesNotContain(PLATFORM_KEY);
        assertThat(cipher.decrypt(stored)).isEqualTo(PLATFORM_KEY);
    }

    @Test
    @DisplayName("★ 已经有 Key 的平台模型一个字节都不动（管理员在后台改过的不许被重启冲掉）")
    void neverOverwritesExistingKey() {
        systemModel("configured", cipher.encrypt(OTHER_KEY));
        systemModel("empty", null);
        String before = modelMapper.selectById("configured").getApiKeyCipher();

        int injected = injection.inject(PLATFORM_KEY);

        assertThat(injected).isEqualTo(1);
        // 已经配好的那个：密文原样还在，解出来还是管理员当初填的那把
        assertThat(modelMapper.selectById("configured").getApiKeyCipher()).isEqualTo(before);
        assertThat(cipher.decrypt(before)).isEqualTo(OTHER_KEY);
        // 空的那个被补上了
        assertThat(cipher.decrypt(modelMapper.selectById("empty").getApiKeyCipher()))
                .isEqualTo(PLATFORM_KEY);
    }

    @Test
    @DisplayName("★ 再启动一次不会重复注入（幂等：第二次写入 0 行）")
    void secondRunWritesNothing() {
        systemModel("flash", null);

        assertThat(injection.inject(PLATFORM_KEY)).isEqualTo(1);
        String afterFirst = modelMapper.selectById("flash").getApiKeyCipher();

        // 换个 Key 再注入一次：不该覆盖，也不该被当成"注入了一个"
        assertThat(injection.inject("sk-second-run-should-be-ignored")).isZero();
        assertThat(modelMapper.selectById("flash").getApiKeyCipher()).isEqualTo(afterFirst);
        assertThat(cipher.decrypt(afterFirst)).isEqualTo(PLATFORM_KEY);
    }

    @Test
    @DisplayName("没配环境变量（值空白）时什么都不做，也不 panic")
    void blankKeyDoesNothing() {
        systemModel("flash", null);

        assertThat(injection.inject("")).isZero();
        assertThat(injection.inject("   ")).isZero();
        assertThat(injection.inject(null)).isZero();

        assertThat(modelMapper.selectById("flash").hasApiKey()).isFalse();
    }

    // ------------------------------------------------------------ 边界

    @Test
    @DisplayName("用户自建模型不碰：那把 Key 是用户自己的，平台不替他填")
    void leavesUserModelsAlone() {
        systemModel("flash", null);
        userModel("my-model");

        assertThat(injection.inject(PLATFORM_KEY)).isEqualTo(1);

        assertThat(modelMapper.selectById("my-model").hasApiKey()).isFalse();
    }

    @Test
    @DisplayName("库里一个平台模型都没有时：注入 0 个，不报错（全新库由 run() 先补种子）")
    void noPlatformModelsIsFine() {
        assertThat(injection.inject(PLATFORM_KEY)).isZero();
        assertThat(modelMapper.selectCount(null)).isZero();
    }

    // ------------------------------------------------------------ 辅助

    private void systemModel(String id, String cipherText) {
        ModelDef model = new ModelDef();
        model.setId(id);
        model.setName("平台模型 " + id);
        model.setCategory(ModelDef.CATEGORY_SYSTEM);
        model.setOwnerId("u_admin");
        model.setProtocols(new ArrayList<>(List.of("OPENAI")));
        model.setApiKeyCipher(cipherText);
        modelMapper.insert(model);
    }

    private void userModel(String id) {
        ModelDef model = new ModelDef();
        model.setId(id);
        model.setName("我的模型 " + id);
        model.setCategory(ModelDef.CATEGORY_USER);
        model.setOwnerId("u_1");
        model.setProtocols(new ArrayList<>(List.of("OPENAI")));
        modelMapper.insert(model);
    }
}
