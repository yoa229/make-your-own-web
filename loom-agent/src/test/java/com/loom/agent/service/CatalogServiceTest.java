package com.loom.agent.service;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ModelDef;
import com.loom.agent.repository.EngineMapper;
import com.loom.agent.repository.ModelMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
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
 * 目录服务的集成测试。
 *
 * <p>真实 Spring 上下文 + 真 MySQL（{@code loom_test}）。{@code @Transactional}
 * 让每个用例结束时回滚，用例之间互不干扰、库里不留数据。
 *
 * <p>"重启后只补缺不覆盖"这类断言靠的是：任何一次目录读取都会做一次
 * {@code seedMissing}，而它只插入库里不存在的 id。
 *
 * <p><b>种子只放真实存在的东西</b>：两个引擎（{@code dsh} 只认 OpenAI、
 * {@code claude-code} 只认 Anthropic），两个平台 DeepSeek 模型（两种协议都支持）。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class CatalogServiceTest {

    @Autowired
    private CatalogService catalog;

    @Autowired
    private EngineMapper engineMapper;

    @Autowired
    private ModelMapper modelMapper;

    @Autowired
    private UserService userService;

    @Test
    @DisplayName("首次启动写入种子：2 个 Harness 引擎 + 1 个自研 Loop 引擎、2 个平台模型")
    void seedsDefaults() {
        assertThat(catalog.agents()).extracting(AgentDef::getId)
                .containsExactly("dsh", "claude-code", "api-direct");
        assertThat(catalog.platformModels()).extracting(ModelDef::getId)
                .containsExactly("deepseek-flash", "deepseek-v4-pro");
    }

    @Test
    @DisplayName("引擎自带执行方式：两个 Harness 是 cli，自研 Loop 是 llm 且命令为空")
    void enginesDeclareKind() {
        AgentDef dsh = catalog.requireAgent("dsh");
        assertThat(dsh.getKind()).isEqualTo(AgentDef.KIND_CLI);
        // headless 只收位置参数（没有 stdin 通道），所以种子里必须带 {prompt}
        assertThat(dsh.getCommand()).isEqualTo("dsh --profile headless {prompt}");

        AgentDef claude = catalog.requireAgent("claude-code");
        assertThat(claude.getKind()).isEqualTo(AgentDef.KIND_CLI);
        // ★ 收紧后的形态：只给文件工具（没有 Bash）、不问人直接改、不加载用户级 MCP、
        //   受限权限设置由平台每轮下发（{settings} = 平台生成的临时 JSON 的路径）
        //
        //   为什么是 acceptEdits 而不是 dontAsk：实测（claude-code 2.1.201）
        //   dontAsk 会拒掉**所有**写操作 —— 连站点目录里都写不了，结果就是
        //   "harness 运行结束但没有改动任何文件"。acceptEdits 在站点目录内放行、
        //   对目录外照样拒绝（因为 cwd 就是站点目录），这才是想要的行为。
        assertThat(claude.getCommand())
                .contains("claude -p")
                .contains("--output-format stream-json")
                .contains("--tools \"Read,Write,Edit,Glob,Grep\"")
                .contains("--permission-mode acceptEdits")
                .contains("--strict-mcp-config")
                .contains("--settings {settings}")
                .doesNotContain("dontAsk")
                .doesNotContain("bypassPermissions");

        AgentDef direct = catalog.requireAgent("api-direct");
        assertThat(direct.getKind()).isEqualTo(AgentDef.KIND_LLM);
        assertThat(direct.getCommand()).isNull();
    }

    @Test
    @DisplayName("引擎各认一种协议：dsh 只 OPENAI，claude-code 只 ANTHROPIC")
    void enginesDeclareProtocolsOnly() {
        AgentDef dsh = catalog.requireAgent("dsh");
        assertThat(dsh.getProtocols()).containsExactly("OPENAI");
        // 引擎没有"可用模型列表"这个字段：能带谁完全由协议交集推导
        assertThat(dsh.getCapabilities()).containsExactly("long_task", "tools", "vision");

        AgentDef claudeCode = catalog.requireAgent("claude-code");
        assertThat(claudeCode.getName()).isEqualTo("Claude Code");
        assertThat(claudeCode.getProtocols()).containsExactly("ANTHROPIC");
    }

    @Test
    @DisplayName("★ 模型自包含：协议列表 + base_url + Key 都在这一行里")
    void modelIsSelfContained() {
        ModelDef deepseek = catalog.requireModel("deepseek-flash");

        // 平台模型用 category 标记，不再靠 owner_id = NULL
        assertThat(deepseek.getCategory()).isEqualTo(ModelDef.CATEGORY_SYSTEM);
        assertThat(deepseek.isPlatform()).isTrue();
        assertThat(deepseek.getProvider()).isEqualTo("DEEPSEEK");
        assertThat(deepseek.getProtocols()).containsExactly("OPENAI", "ANTHROPIC");
        assertThat(deepseek.getBaseUrl()).isEqualTo("https://api.deepseek.com");
        // 种子不写 Key：管理员还没填，就是没有
        assertThat(deepseek.getApiKeyCipher()).isNull();
        assertThat(deepseek.hasApiKey()).isFalse();
        // 上下文窗口等属性拿不准就留空，不编造
        assertThat(deepseek.getContextWindow()).isNull();
        assertThat(deepseek.contextWindowLabel()).isNull();

        assertThat(catalog.requireModel("deepseek-v4-pro").getProtocols())
                .containsExactly("OPENAI", "ANTHROPIC");
    }

    @Test
    @DisplayName("★ 兼容性由协议交集推导：两种协议各配一个引擎")
    void compatibilityDerivedFromProtocol() {
        // 模型同时支持两种协议 → 两个引擎都能带
        assertThat(catalog.modelsFor("dsh")).extracting(ModelDef::getId)
                .containsExactly("deepseek-flash", "deepseek-v4-pro");
        assertThat(catalog.modelsFor("claude-code")).extracting(ModelDef::getId)
                .containsExactly("deepseek-flash", "deepseek-v4-pro");

        // 反向：模型视角也能查到能驱动它的引擎
        // （api-direct 同时声明两种协议，所以它也在列表里 —— 排序仍按 sort_order）
        assertThat(catalog.agentsFor("deepseek-v4-pro")).extracting(AgentDef::getId)
                .containsExactly("dsh", "claude-code", "api-direct");
    }

    @Test
    @DisplayName("★ 真正发请求用哪个协议：引擎声明顺序优先")
    void resolveProtocolPrefersEngineOrder() {
        AgentDef dsh = catalog.requireAgent("dsh");
        AgentDef claudeCode = catalog.requireAgent("claude-code");
        ModelDef dual = catalog.requireModel("deepseek-flash");

        assertThat(catalog.resolveProtocol(dsh, dual)).isEqualTo("OPENAI");
        assertThat(catalog.resolveProtocol(claudeCode, dual)).isEqualTo("ANTHROPIC");

        // 只有 OpenAI 协议的模型配 claude-code → 不兼容，也就没有可用协议
        ModelDef openAiOnly = new ModelDef();
        openAiOnly.setId("openai-only-model");
        openAiOnly.setName("只支持 OpenAI 的模型");
        openAiOnly.setProtocols(new ArrayList<>(List.of("OPENAI")));
        assertThat(catalog.compatible(claudeCode, openAiOnly)).isFalse();
        assertThat(catalog.resolveProtocol(claudeCode, openAiOnly)).isNull();
    }

    @Test
    @DisplayName("★ 引擎声明多个协议时按引擎顺序取交集：OPENAI 优先")
    void resolveProtocolRespectsDeclaredOrder() {
        AgentDef legacy = new AgentDef();
        legacy.setId("legacy");
        legacy.setName("两种协议都认的引擎");
        legacy.setProtocols(new ArrayList<>(List.of("OPENAI", "ANTHROPIC")));

        assertThat(catalog.resolveProtocol(legacy, catalog.requireModel("deepseek-flash")))
                .isEqualTo("OPENAI");

        legacy.setProtocols(new ArrayList<>(List.of("ANTHROPIC", "OPENAI")));
        assertThat(catalog.resolveProtocol(legacy, catalog.requireModel("deepseek-flash")))
                .isEqualTo("ANTHROPIC");
    }

    @Test
    @DisplayName("新增一个 OPENAI 协议的模型后，dsh 立刻可用")
    void newModelImmediatelyCompatible() {
        ModelDef newModel = new ModelDef();
        newModel.setId("any-openai-model");
        newModel.setName("任意 OpenAI 兼容模型");
        newModel.setOwnerId(null);
        newModel.setProvider("OPENAI");
        newModel.setProtocols(new ArrayList<>(List.of("OPENAI")));
        modelMapper.insert(newModel);

        assertThat(catalog.modelsFor("dsh")).extracting(ModelDef::getId)
                .contains("any-openai-model");
        assertThat(catalog.modelsFor("claude-code")).extracting(ModelDef::getId)
                .doesNotContain("any-openai-model");
    }

    // ------------------------------------------------------------ 平台 / 用户模型

    @Test
    @DisplayName("★ 目录可见性：平台模型谁都能看，用户模型只有自己能看")
    void visibilitySplitsPlatformAndOwnModels() {
        ModelDef mine = userModel("u_1", "my-model");
        ModelDef others = userModel("u_2", "other-model");
        modelMapper.insert(mine);
        modelMapper.insert(others);

        assertThat(catalog.platformModels()).extracting(ModelDef::getId)
                .containsExactly("deepseek-flash", "deepseek-v4-pro");

        assertThat(catalog.visibleModels("u_1")).extracting(ModelDef::getId)
                .containsExactly("deepseek-flash", "deepseek-v4-pro", "my-model");
        assertThat(catalog.visibleModels("u_2")).extracting(ModelDef::getId)
                .containsExactly("deepseek-flash", "deepseek-v4-pro", "other-model");

        // 自己的模型列表只在 /api/users/me/models 用，含停用的
        mine.setEnabled(false);
        modelMapper.updateById(mine);
        assertThat(catalog.ownModels("u_1")).extracting(ModelDef::getId)
                .containsExactly("my-model");
        assertThat(catalog.visibleModels("u_1")).extracting(ModelDef::getId)
                .doesNotContain("my-model");
    }

    @Test
    @DisplayName("★ 别人的私有模型用不了：与「不存在」同一个错误码")
    void cannotUseSomeoneElsesModel() {
        modelMapper.insert(userModel("u_2", "other-model"));

        assertThatThrownBy(() -> catalog.validate("dsh", "other-model", "u_1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNKNOWN);

        // 主人自己可以
        catalog.validate("dsh", "other-model", "u_2");
    }

    // ------------------------------------------------------------ category（平台 / 用户）

    @Test
    @DisplayName("★ 平台模型的 owner 是管理员，不是 NULL")
    void platformModelsBelongToAdmin() {
        User admin = userService.create("admin@loom.local", "loom123456", "站长", Role.ADMIN, 2);

        assertThat(catalog.platformModels())
                .isNotEmpty()
                .allSatisfy(model -> {
                    assertThat(model.getCategory()).isEqualTo(ModelDef.CATEGORY_SYSTEM);
                    assertThat(model.isPlatform()).isTrue();
                    assertThat(model.getOwnerId()).isEqualTo(admin.getId());
                });

        // 平台模型不因为 owner 是管理员就变成"管理员的私有模型"
        assertThat(catalog.ownModels(admin.getId())).isEmpty();
        assertThat(catalog.visibleModels(admin.getId()))
                .extracting(ModelDef::getId)
                .containsExactly("deepseek-flash", "deepseek-v4-pro");
    }

    @Test
    @DisplayName("★ 迁移友好：无主的平台模型会被归属到管理员名下，且幂等")
    void claimsUnownedPlatformModels() {
        // 模拟迁移前的旧数据：category 走默认值 system，owner 为 NULL
        ModelDef legacy = new ModelDef();
        legacy.setId("legacy-platform-model");
        legacy.setName("旧平台模型");
        legacy.setOwnerId(null);
        legacy.setProtocols(new ArrayList<>(List.of("OPENAI")));
        modelMapper.insert(legacy);

        User admin = userService.create("admin@loom.local", "loom123456", "站长", Role.ADMIN, 2);

        assertThat(catalog.claimPlatformModels(admin.getId())).isEqualTo(1);
        assertThat(modelMapper.selectById("legacy-platform-model").getOwnerId())
                .isEqualTo(admin.getId());
        // 幂等：再跑一次没有可修复的行
        assertThat(catalog.claimPlatformModels(admin.getId())).isZero();
    }

    @Test
    @DisplayName("★ 可见性只看 category：owner 非空也可能是用户模型")
    void categoryDecidesVisibilityNotOwner() {
        // 同一行数据：owner 是真实用户 id，category=user → 只有他自己看得见
        modelMapper.insert(userModel("u_1", "mine"));

        assertThat(catalog.platformModels()).extracting(ModelDef::getId)
                .doesNotContain("mine");
        assertThat(catalog.visibleModels("u_1")).extracting(ModelDef::getId).contains("mine");
        assertThat(catalog.visibleModels("u_2")).extracting(ModelDef::getId)
                .doesNotContain("mine");
    }

    @Test
    @DisplayName("category 归一化：非法/空值一律按平台模型处理")
    void categoryNormalized() {
        ModelDef model = new ModelDef();
        model.setCategory("  USER ");
        assertThat(model.getCategory()).isEqualTo(ModelDef.CATEGORY_USER);
        assertThat(model.isPlatform()).isFalse();

        model.setCategory(null);
        assertThat(model.getCategory()).isEqualTo(ModelDef.CATEGORY_SYSTEM);
        assertThat(model.isPlatform()).isTrue();
    }

    @Test
    @DisplayName("停用的模型不能用于运行（存在、但已不可选）")
    void rejectsDisabledModel() {
        ModelDef model = catalog.requireModel("deepseek-flash");
        model.setEnabled(false);
        modelMapper.updateById(model);

        assertThat(catalog.platformModels()).extracting(ModelDef::getId)
                .doesNotContain("deepseek-flash");
        assertThat(catalog.allModels()).extracting(ModelDef::getId)
                .contains("deepseek-flash");

        assertThatThrownBy(() -> catalog.validate("dsh", "deepseek-flash", "u_1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNKNOWN);
    }

    @Test
    @DisplayName("未知引擎 / 未知模型分别报对应错误码")
    void rejectsUnknown() {
        assertThatThrownBy(() -> catalog.validate("nope", "deepseek-flash", "u_1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.AGENT_UNKNOWN);

        assertThatThrownBy(() -> catalog.validate("dsh", "nope", "u_1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNKNOWN);
    }

    @Test
    @DisplayName("协议对不上的组合被明确拒绝，并说清两边的协议")
    void rejectsIncompatibleCombination() {
        ModelDef claudeOnly = new ModelDef();
        claudeOnly.setId("claude-only-model");
        claudeOnly.setName("只支持 Anthropic 的模型");
        claudeOnly.setProtocols(new ArrayList<>(List.of("ANTHROPIC")));
        modelMapper.insert(claudeOnly);

        assertThatThrownBy(() -> catalog.validate("dsh", "claude-only-model", "u_1"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("OPENAI")
                .hasMessageContaining("ANTHROPIC")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNSUPPORTED);
    }

    @Test
    @DisplayName("目录落在 engines / models 两张表里")
    void catalogsArePersisted() {
        catalog.agents();
        catalog.models();

        assertThat(engineMapper.selectCount(null)).isEqualTo(3);
        assertThat(modelMapper.selectCount(null)).isEqualTo(2);
        assertThat(engineMapper.selectById("dsh").getName()).isEqualTo("DSH");
        assertThat(engineMapper.selectById("dsh").getCapabilities())
                .containsExactly("long_task", "tools", "vision");
    }

    @Test
    @DisplayName("★ 重启只补缺不覆盖：管理员改过的内容不会被冲掉")
    void restartDoesNotOverwriteAdminEdits() {
        ModelDef edited = catalog.requireModel("deepseek-flash");
        edited.setName("管理员改过的名字");
        edited.setContextWindow(131072);
        modelMapper.updateById(edited);

        // 管理员删掉一个内置模型
        modelMapper.deleteById("deepseek-v4-pro");

        // 模拟重启：任何一次目录读取都会触发"只补缺"，不会覆盖已有行
        assertThat(catalog.requireModel("deepseek-flash").getName()).isEqualTo("管理员改过的名字");
        assertThat(catalog.requireModel("deepseek-flash").getContextWindow()).isEqualTo(131072);

        // 被删掉的种子会被重新补回来（这是 seedMissing 的语义：只补缺）
        assertThat(catalog.platformModels()).extracting(ModelDef::getId).contains("deepseek-v4-pro");
    }

    @Test
    @DisplayName("停用的引擎不出现在可选列表里")
    void disabledEntriesHidden() {
        AgentDef dsh = catalog.requireAgent("dsh");
        dsh.setEnabled(false);
        engineMapper.updateById(dsh);

        assertThat(catalog.agents()).extracting(AgentDef::getId).doesNotContain("dsh");
        assertThat(catalog.allAgents()).extracting(AgentDef::getId).contains("dsh");
        assertThatThrownBy(() -> catalog.modelsFor("dsh"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.AGENT_UNKNOWN);
    }

    @Test
    @DisplayName("平台支持的协议清单由后端给出，不是前端写死")
    void exposesProtocols() {
        assertThat(CatalogService.PROTOCOLS).containsExactly("OPENAI", "ANTHROPIC");
        assertThat(List.copyOf(CatalogService.PROTOCOLS)).hasSize(2);
    }

    @Test
    @DisplayName("★ 种子的识图标记按官方文档：flash 支持、v4-pro 不支持（不是两个都标 true）")
    void seedsVisionFlagsFromOfficialDocs() {
        // DeepSeek《图像理解》指南第一句就说 deepseek-flash 支持图片输入；
        // 而《模型 & 价格》表的「图像理解」一行里，deepseek-v4-pro 明确是"不支持"。
        assertThat(catalog.requireModel("deepseek-flash").isSupportsVision())
                .as("标 false 会让上传按钮永远置灰 —— 明明能用却用不了")
                .isTrue();
        assertThat(catalog.requireModel("deepseek-v4-pro").isSupportsVision())
                .as("标 true 更糟：用户传了图，模型看不到内容却照样编一段话，平台上没有任何地方会报错")
                .isFalse();
    }

    // ------------------------------------------------------------ 辅助

    private static ModelDef userModel(String ownerId, String id) {
        ModelDef model = new ModelDef();
        model.setId(id);
        model.setOwnerId(ownerId);
        model.setCategory(ModelDef.CATEGORY_USER);
        model.setName("用户模型 " + id);
        model.setProvider("DEEPSEEK");
        model.setProtocols(new ArrayList<>(List.of("OPENAI")));
        model.setBaseUrl("https://api.deepseek.com");
        model.setSortOrder(50);
        return model;
    }
}
