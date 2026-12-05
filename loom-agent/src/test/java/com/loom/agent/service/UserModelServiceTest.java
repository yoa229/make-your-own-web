package com.loom.agent.service;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.dto.AgentDtos;
import com.loom.agent.dto.UserModelDtos;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ModelDef;
import com.loom.agent.repository.ModelMapper;
import com.loom.agent.repository.SessionMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.crypto.KeyCipher;
import org.junit.jupiter.api.BeforeEach;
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
 * 「我的模型」的集成测试。
 *
 * <p>用户模型与平台模型同构、同一张表，区别只有 {@code owner_id}。
 * 这里盯住四件事：
 * <ol>
 *   <li>Key <b>只写不读</b>：落库是密文，响应里只有 {@code hasApiKey}；</li>
 *   <li>局部更新：{@code apiKey} 传空串 = 不改；</li>
 *   <li>隔离：改不了、删不了、也看不到别人的模型；</li>
 *   <li>删除保护：被会话引用时 409，{@code force=true} 才删。</li>
 * </ol>
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class UserModelServiceTest {

    private static final String OWNER = "u_1";
    private static final String OTHER = "u_2";
    private static final String PLAINTEXT = "sk-user-own-key-4321";

    @Autowired
    private UserModelService service;

    @Autowired
    private CatalogService catalog;

    @Autowired
    private ModelMapper modelMapper;

    @Autowired
    private SessionMapper sessionMapper;

    @Autowired
    private KeyCipher cipher;

    private UserModelDtos.CreateModelRequest request;

    @BeforeEach
    void setUp() {
        request = new UserModelDtos.CreateModelRequest(
                null, "我的 DeepSeek", "deepseek-chat", List.of("OPENAI", "ANTHROPIC"),
                "https://api.deepseek.com/", PLAINTEXT, "DEEPSEEK",
                65536, 4096, false, "自己买的 Key");
    }

    // ------------------------------------------------------------ 新建 / 读

    @Test
    @DisplayName("★ 新建用户模型：category=user，自包含（协议 + base_url + Key），Key 只回 hasApiKey")
    void createUserModel() {
        AgentDtos.ModelView view = service.create(OWNER, request);

        assertThat(view.ownerId()).isEqualTo(OWNER);
        assertThat(view.category()).isEqualTo(ModelDef.CATEGORY_USER);
        assertThat(view.name()).isEqualTo("我的 DeepSeek");
        // 站内标识按名字生成，上游模型名来自表单：两者是两回事
        assertThat(view.id()).isEqualTo("deepseek");
        assertThat(view.upstreamModel()).isEqualTo("deepseek-chat");
        assertThat(view.protocols()).containsExactly("OPENAI", "ANTHROPIC");
        assertThat(view.baseUrl()).isEqualTo("https://api.deepseek.com");
        assertThat(view.hasApiKey()).isTrue();
        // 65536 不再是"原样数字"：千级以上统一按 K 显示（最多 1 位小数）
        assertThat(view.contextWindowLabel()).isEqualTo("65.5K");
        assertThat(view.enabled()).isTrue();

        // 落库的是密文，且能解开
        ModelDef saved = modelMapper.selectById(view.id());
        assertThat(saved.getOwnerId()).isEqualTo(OWNER);
        assertThat(saved.getCategory()).isEqualTo(ModelDef.CATEGORY_USER);
        assertThat(saved.isPlatform()).isFalse();
        assertThat(saved.getApiKeyCipher()).isNotBlank().doesNotContain(PLAINTEXT);
        assertThat(cipher.decrypt(saved.getApiKeyCipher())).isEqualTo(PLAINTEXT);

        // 响应里既没有明文也没有密文
        assertThat(view.toString()).doesNotContain(PLAINTEXT);
        assertThat(view.toString()).doesNotContain(saved.getApiKeyCipher());
    }

    @Test
    @DisplayName("不传 id 时按名称生成标识；重名自动追加序号")
    void allocateIdFromName() {
        String first = service.create(OWNER, request).id();
        String second = service.create(OWNER, new UserModelDtos.CreateModelRequest(
                null, "我的 DeepSeek", null, List.of("OPENAI"), "https://api.deepseek.com",
                "sk-b", null, null, null, null, null)).id();

        assertThat(first).isEqualTo("deepseek");
        assertThat(second).isEqualTo("deepseek-2");
    }

    @Test
    @DisplayName("显式传 id 时用它；已被占用（哪怕属于别人）就拒绝")
    void explicitIdMustBeFree() {
        service.create(OTHER, new UserModelDtos.CreateModelRequest(
                "shared-name", "别人的模型", null, List.of("OPENAI"), "https://api.deepseek.com",
                "sk-a", null, null, null, null, null));

        assertThatThrownBy(() -> service.create(OWNER, new UserModelDtos.CreateModelRequest(
                "shared-name", "抢名字", null, List.of("OPENAI"), "https://api.deepseek.com",
                "sk-b", null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.CATALOG_ID_TAKEN);
    }

    @Test
    @DisplayName("列表只返回自己的模型；目录（平台 + 自己）能看到它")
    void listIsScopedToOwner() {
        AgentDtos.ModelView mine = service.create(OWNER, request);
        service.create(OTHER, new UserModelDtos.CreateModelRequest(
                null, "别人的模型", null, List.of("OPENAI"), "https://api.deepseek.com",
                "sk-b", null, null, null, null, null));

        assertThat(service.list(OWNER)).extracting(AgentDtos.ModelView::id)
                .containsExactly(mine.id());
        assertThat(service.list(OTHER)).hasSize(1);

        assertThat(catalog.visibleModels(OWNER)).extracting(ModelDef::getId)
                .containsExactly("deepseek-flash", "deepseek-v4-pro", mine.id());
        // 公开目录（未登录）只列平台模型
        assertThat(catalog.platformModels()).extracting(ModelDef::getId)
                .doesNotContain(mine.id());
    }

    // ------------------------------------------------------------ 局部更新

    @Test
    @DisplayName("★ 局部更新：apiKey 传空串 = 不改，传新值 = 替换")
    void updateKeepsKeyUnlessReplaced() {
        AgentDtos.ModelView created = service.create(OWNER, request);
        String storedCipher = modelMapper.selectById(created.id()).getApiKeyCipher();

        AgentDtos.ModelView renamed = service.update(OWNER, created.id(),
                new UserModelDtos.UpdateModelRequest(
                        "改过的名字", null, null, null, "", null, null, null, null, null, null));

        assertThat(renamed.name()).isEqualTo("改过的名字");
        assertThat(renamed.hasApiKey()).isTrue();
        assertThat(modelMapper.selectById(created.id()).getApiKeyCipher()).isEqualTo(storedCipher);
        assertThat(modelMapper.selectById(created.id()).getUpdatedAt()).isNotNull();

        AgentDtos.ModelView replaced = service.update(OWNER, created.id(),
                new UserModelDtos.UpdateModelRequest(
                        null, null, null, null, "sk-replaced-9999", null, null, null, null, null, null));

        assertThat(replaced.hasApiKey()).isTrue();
        assertThat(cipher.decrypt(modelMapper.selectById(created.id()).getApiKeyCipher()))
                .isEqualTo("sk-replaced-9999");
    }

    @Test
    @DisplayName("局部更新还可以改协议 / base_url / 停用")
    void updateOtherFields() {
        AgentDtos.ModelView created = service.create(OWNER, request);

        AgentDtos.ModelView updated = service.update(OWNER, created.id(),
                new UserModelDtos.UpdateModelRequest(
                        null, null, List.of("anthropic"), "https://api.deepseek.com/anthropic", null, null,
                        null, null, null, null, false));

        assertThat(updated.protocols()).containsExactly("ANTHROPIC");
        assertThat(updated.baseUrl()).isEqualTo("https://api.deepseek.com/anthropic");
        assertThat(updated.enabled()).isFalse();
        // 停用后不出现在目录里，但仍在自己的列表里
        assertThat(catalog.visibleModels(OWNER)).extracting(ModelDef::getId)
                .doesNotContain(created.id());
        assertThat(service.list(OWNER)).extracting(AgentDtos.ModelView::id).contains(created.id());
    }

    @Test
    @DisplayName("非法协议 / 非法 Base URL 被拒绝")
    void rejectsInvalidInput() {
        assertThatThrownBy(() -> service.create(OWNER, new UserModelDtos.CreateModelRequest(
                null, "乱来", null, List.of("GEMINI"), "https://api.deepseek.com", "sk-a",
                null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("协议只能是 OPENAI / ANTHROPIC");

        assertThatThrownBy(() -> service.create(OWNER, new UserModelDtos.CreateModelRequest(
                null, "乱来", null, List.of("OPENAI"), "api.deepseek.com", "sk-a",
                null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("http://");
    }

    // ------------------------------------------------------------ 上游模型名

    @Test
    @DisplayName("★ 上游模型名留空：回显 null，真正发请求时回退到自动生成的 id")
    void blankUpstreamModelFallsBackToId() {
        AgentDtos.ModelView view = service.create(OWNER, new UserModelDtos.CreateModelRequest(
                null, "我的 DeepSeek", "  ", List.of("OPENAI"), "https://api.deepseek.com",
                PLAINTEXT, null, null, null, null, null));

        // 留空 = 没填，回显 null（不是空串，也不替用户编一个）
        assertThat(view.upstreamModel()).isNull();
        // ★ 但请求体里的 model 永远有内容：有效值回退到站内标识
        assertThat(modelMapper.selectById(view.id()).effectiveUpstreamModel())
                .isEqualTo(view.id());
    }

    @Test
    @DisplayName("★ 上游模型名非空：原样保存原样回显，且不被自动生成的 id 覆盖")
    void explicitUpstreamModelIsKept() {
        AgentDtos.ModelView view = service.create(OWNER, request);

        assertThat(view.upstreamModel()).isEqualTo("deepseek-chat");
        ModelDef saved = modelMapper.selectById(view.id());
        assertThat(saved.getUpstreamModel()).isEqualTo("deepseek-chat");
        // id 与上游模型名是两个不同的值：这正是这次修复的核心
        assertThat(saved.getId()).isEqualTo("deepseek").isNotEqualTo(saved.getUpstreamModel());
        assertThat(saved.effectiveUpstreamModel()).isEqualTo("deepseek-chat");
    }

    @Test
    @DisplayName("上游模型名可以改，也可以清空（清空 = 回到用 id）")
    void upstreamModelCanBeUpdatedAndCleared() {
        AgentDtos.ModelView created = service.create(OWNER, request);

        AgentDtos.ModelView changed = service.update(OWNER, created.id(),
                new UserModelDtos.UpdateModelRequest(
                        null, "deepseek-reasoner", null, null, null, null, null, null, null, null, null));
        assertThat(changed.upstreamModel()).isEqualTo("deepseek-reasoner");

        // 不传 = 不改
        AgentDtos.ModelView untouched = service.update(OWNER, created.id(),
                new UserModelDtos.UpdateModelRequest(
                        null, null, null, null, null, null, null, null, null, null, null));
        assertThat(untouched.upstreamModel()).isEqualTo("deepseek-reasoner");

        // 传空串 = 清空：落库为 null，取值回退到 id
        AgentDtos.ModelView cleared = service.update(OWNER, created.id(),
                new UserModelDtos.UpdateModelRequest(
                        null, "", null, null, null, null, null, null, null, null, null));
        assertThat(cleared.upstreamModel()).isNull();
        assertThat(modelMapper.selectById(created.id()).getUpstreamModel()).isNull();
        assertThat(modelMapper.selectById(created.id()).effectiveUpstreamModel())
                .isEqualTo(created.id());
    }

    @Test
    @DisplayName("上游模型名不能含空格；带斜杠/冒号/点的厂商名要放行")
    void rejectsInvalidUpstreamModel() {
        assertThatThrownBy(() -> service.create(OWNER, new UserModelDtos.CreateModelRequest(
                null, "带空格", "deepseek chat", List.of("OPENAI"), "https://api.deepseek.com",
                PLAINTEXT, null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("上游模型名")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        // 有些厂商的模型名就是带斜杠 / 冒号 / 点，这些都要能存
        for (String name : List.of("meta-llama/Llama-3-70B", "qwen2.5:7b", "gpt-4o-mini",
                "us.anthropic.claude-3-5-sonnet")) {
            AgentDtos.ModelView view = service.create(OWNER, new UserModelDtos.CreateModelRequest(
                    null, "厂商 " + name, name, List.of("OPENAI"),
                    "https://api.deepseek.com", PLAINTEXT, null, null, null, null, null));
            assertThat(view.upstreamModel()).isEqualTo(name);
        }
    }

    // ------------------------------------------------------------ 隔离

    @Test
    @DisplayName("★ 改不了别人的模型：与「不存在」同一个错误码")
    void cannotTouchSomeoneElsesModel() {
        AgentDtos.ModelView others = service.create(OTHER, new UserModelDtos.CreateModelRequest(
                null, "别人的模型", null, List.of("OPENAI"), "https://api.deepseek.com",
                "sk-b", null, null, null, null, null));

        assertThatThrownBy(() -> service.update(OWNER, others.id(),
                new UserModelDtos.UpdateModelRequest(
                        "劫持", null, null, null, "sk-hacked", null, null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNKNOWN);

        assertThatThrownBy(() -> service.delete(OWNER, others.id(), true))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNKNOWN);

        assertThat(modelMapper.selectById(others.id())).isNotNull();
    }

    // ------------------------------------------------------------ 删除保护

    @Test
    @DisplayName("★ 平台模型不在「我的模型」里，也不能被当成用户模型改/删")
    void cannotTouchPlatformModels() {
        // owner 恰好是"我"，但 category=system：判据是 category，不是 owner
        ModelDef platform = new ModelDef();
        platform.setId("platform-owned-by-me");
        platform.setName("平台模型");
        platform.setCategory(ModelDef.CATEGORY_SYSTEM);
        platform.setOwnerId(OWNER);
        platform.setProtocols(new ArrayList<>(List.of("OPENAI")));
        modelMapper.insert(platform);

        assertThat(service.list(OWNER)).isEmpty();

        assertThatThrownBy(() -> service.update(OWNER, "platform-owned-by-me",
                new UserModelDtos.UpdateModelRequest(
                        "劫持", null, null, null, "sk-hacked", null, null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNKNOWN);

        assertThatThrownBy(() -> service.delete(OWNER, "platform-owned-by-me", true))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNKNOWN);

        assertThat(modelMapper.selectById("platform-owned-by-me").getName()).isEqualTo("平台模型");
    }
    @Test
    @DisplayName("被会话引用时删除返回 409，force=true 可删")
    void deleteGuardedBySessions() {
        AgentDtos.ModelView created = service.create(OWNER, request);
        session("ses_1", created.id());

        assertThatThrownBy(() -> service.delete(OWNER, created.id(), false))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("1 个会话")
                .hasMessageContaining("force=true")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.CATALOG_IN_USE);

        assertThat(modelMapper.selectById(created.id())).isNotNull();

        service.delete(OWNER, created.id(), true);
        assertThat(modelMapper.selectById(created.id())).isNull();
    }

    @Test
    @DisplayName("没人用的模型可以直接删")
    void deleteUnusedModel() {
        AgentDtos.ModelView created = service.create(OWNER, request);

        service.delete(OWNER, created.id(), false);

        assertThat(modelMapper.selectById(created.id())).isNull();
        assertThat(service.list(OWNER)).isEmpty();
    }

    private void session(String id, String modelId) {
        ChatSession session = new ChatSession();
        session.setId(id);
        session.setSiteId("site_1");
        session.setOwnerId(OWNER);
        session.setTitle("会话");
        session.setAgentId("dsh");
        session.setModelId(modelId);
        sessionMapper.insert(session);
    }
}
