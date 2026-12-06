package com.loom.admin.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.loom.admin.AdminTestApplication;
import com.loom.admin.dto.CatalogAdminDtos;
import com.loom.admin.model.AdminAuditLog;
import com.loom.admin.repository.AuditLogMapper;
import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ModelDef;
import com.loom.agent.repository.EngineMapper;
import com.loom.agent.repository.ModelMapper;
import com.loom.agent.repository.SessionMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.crypto.KeyCipher;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 目录管理动作的集成测试。
 *
 * <p>目录在 {@code engines} / {@code models} 两张表，Mapper 从上下文注入，
 * 打真实 MySQL（{@code loom_test}）。{@code @Transactional} 让每个用例结束时回滚 ——
 * 用例之间互不干扰，内置种子也不会留在测试库里。
 *
 * <p>模型现在是<b>自包含的配置单元</b>：协议列表 + base_url + Key 都在一条记录里。
 * 这里额外盯住两件事：
 * <ol>
 *   <li>{@code apiKey} <b>只写不读</b> —— 请求里有，响应里只有 {@code hasApiKey}；</li>
 *   <li>协议可以多个，兼容性靠交集推导。</li>
 * </ol>
 */
@SpringBootTest(classes = AdminTestApplication.class)
@Transactional
class AdminCatalogServiceTest {

    @Autowired
    private AdminCatalogService service;

    @Autowired
    private EngineMapper engineMapper;

    @Autowired
    private ModelMapper modelMapper;

    @Autowired
    private SessionMapper sessionMapper;

    @Autowired
    private AuditLogMapper auditMapper;

    @Autowired
    private UserService userService;

    @Autowired
    private KeyCipher cipher;

    private User admin;

    @BeforeEach
    void setUp() {
        admin = userService.create("admin@loom.local", "loom123456", "站长", Role.ADMIN, 2);
    }

    // ------------------------------------------------------------ 查询

    @Test
    @DisplayName("目录返回全部引擎与模型，停用的也在，并带上协议清单")
    void overviewIncludesDisabledEntries() {
        service.updateEngine(admin, "dsh", engineUpdate(null, null, null, null, null, null, null, false));
        service.updateModel(admin, "deepseek-v4-pro",
                modelUpdate(null, null, null, null, null, null, null, null, null, false));

        CatalogAdminDtos.CatalogView view = service.overview();

        assertThat(view.engines()).extracting(CatalogAdminDtos.AdminEngineView::id)
                .containsExactly("dsh", "claude-code", "api-direct");
        assertThat(view.models()).extracting(AgentDtos.ModelView::id)
                .containsExactly("deepseek-flash", "deepseek-v4-pro");
        assertThat(view.protocols()).containsExactly("OPENAI", "ANTHROPIC");

        CatalogAdminDtos.AdminEngineView dsh = engineView(view, "dsh");
        assertThat(dsh.enabled()).isFalse();
        // 兼容模型是按协议推导出来的，不是白名单；overview 连停用的模型一起算
        assertThat(dsh.models()).containsExactly("deepseek-flash", "deepseek-v4-pro");
        assertThat(engineView(view, "claude-code").models())
                .containsExactly("deepseek-flash", "deepseek-v4-pro");
    }

    // ------------------------------------------------------------ 新建

    @Test
    @DisplayName("新建引擎：id 按名称生成 slug，协议统一存大写，留审计")
    void createEngine() {
        CatalogAdminDtos.AdminEngineView view = service.createEngine(admin, new CatalogAdminDtos.EngineCreateRequest(
                null, "Local Runner", "Loom", "0.1", "本地跑的引擎", null,
                List.of("openai", " Anthropic "), List.of("tools", "tools", "vision"), null, null, null));

        assertThat(view.id()).isEqualTo("local-runner");
        assertThat(view.name()).isEqualTo("Local Runner");
        assertThat(view.protocols()).containsExactly("OPENAI", "ANTHROPIC");
        assertThat(view.capabilities()).containsExactly("tools", "vision");
        assertThat(view.accent()).isEqualTo("#C9F06B");
        assertThat(view.enabled()).isTrue();
        // 新建后立刻能推导出兼容模型
        assertThat(view.models()).containsExactly("deepseek-flash", "deepseek-v4-pro");

        AgentDef saved = engineMapper.selectById("local-runner");
        assertThat(saved.getProtocols()).containsExactly("OPENAI", "ANTHROPIC");

        AdminAuditLog log = recentAudits().get(0);
        assertThat(log.getAction()).isEqualTo(AdminAuditLog.ACTION_CREATE_ENGINE);
        assertThat(log.getTargetType()).isEqualTo("ENGINE");
        assertThat(log.getTargetId()).isEqualTo("local-runner");
        assertThat(log.getTargetLabel()).isEqualTo("Local Runner");
        assertThat(log.getReason()).contains("OPENAI").contains("ANTHROPIC");
        assertThat(log.getActorName()).isEqualTo("站长");
    }

    @Test
    @DisplayName("中文名生成不了 slug 时用 engine 兜底，重名自动追加序号")
    void createEngineFallsBackToEngineId() {
        CatalogAdminDtos.AdminEngineView first = service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(null, "自研引擎", null, null, null, null,
                        List.of("OPENAI"), null, null, null, null));
        CatalogAdminDtos.AdminEngineView second = service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(null, "另一个自研引擎", null, null, null, null,
                        List.of("OPENAI"), null, null, null, null));

        assertThat(first.id()).isEqualTo("engine");
        assertThat(second.id()).isEqualTo("engine-2");
    }

    @Test
    @DisplayName("★ 新建平台模型：协议可多个 + base_url + Key 只写不读，留审计")
    void createModel() {
        AgentDtos.ModelView view = service.createModel(admin, new CatalogAdminDtos.ModelCreateRequest(
                "my-model.v2", "我的模型", "deepseek-chat", List.of("openai", "anthropic"),
                "https://api.deepseek.com/", "sk-platform-secret-1234", "deepseek", null,
                128000, 8192, true, "按官方文档填的", null));

        assertThat(view.id()).isEqualTo("my-model.v2");
        // 管理员填的上游模型名原样保存：它与站内标识是两个值
        assertThat(view.upstreamModel()).isEqualTo("deepseek-chat");
        // 管理员建的"不带 ownerId"的模型就是平台模型：category=system，owner 记创建者
        assertThat(view.category()).isEqualTo(ModelDef.CATEGORY_SYSTEM);
        assertThat(view.ownerId()).isEqualTo(admin.getId());
        assertThat(view.provider()).isEqualTo("DEEPSEEK");
        assertThat(view.protocols()).containsExactly("OPENAI", "ANTHROPIC");
        assertThat(view.baseUrl()).isEqualTo("https://api.deepseek.com");
        assertThat(view.hasApiKey()).isTrue();
        assertThat(view.contextWindow()).isEqualTo(128000);
        assertThat(view.contextWindowLabel()).isEqualTo("128K");
        assertThat(view.maxOutputTokens()).isEqualTo(8192);
        assertThat(view.supportsVision()).isTrue();
        assertThat(view.enabled()).isTrue();

        // 落库的是密文，且能被同一把主密钥解开
        ModelDef saved = modelMapper.selectById("my-model.v2");
        assertThat(saved.getApiKeyCipher()).isNotBlank().doesNotContain("sk-platform-secret-1234");
        assertThat(cipher.decrypt(saved.getApiKeyCipher())).isEqualTo("sk-platform-secret-1234");

        // 响应与审计里都没有明文/密文
        assertThat(view.toString()).doesNotContain("sk-platform-secret-1234");
        assertThat(view.toString()).doesNotContain(saved.getApiKeyCipher());
        AdminAuditLog log = recentAudits().get(0);
        assertThat(log.getAction()).isEqualTo(AdminAuditLog.ACTION_CREATE_MODEL);
        assertThat(log.getTargetId()).isEqualTo("my-model.v2");
        assertThat(log.getReason())
                .contains("DEEPSEEK").contains("OPENAI")
                .contains("Key=已配置")
                .doesNotContain("sk-platform-secret-1234");
    }

    @Test
    @DisplayName("新建模型不填 Key 时 hasApiKey=false，审计写明未配置")
    void createModelWithoutKey() {
        AgentDtos.ModelView view = service.createModel(admin, new CatalogAdminDtos.ModelCreateRequest(
                "no-key-model", "没 Key 的模型", null, List.of("OPENAI"),
                "https://api.deepseek.com", null, "DEEPSEEK", null,
                null, null, null, null, null));

        assertThat(view.hasApiKey()).isFalse();
        assertThat(modelMapper.selectById("no-key-model").getApiKeyCipher()).isNull();
        assertThat(recentAudits().get(0).getReason()).contains("Key=未配置");
    }

    @Test
    @DisplayName("★ 管理端可以把模型建成某个用户的私有模型（ownerId 非空）")
    void createModelForUser() {
        User user = userService.create("u@loom.local", "loom123456", "用户", Role.USER, 2);

        AgentDtos.ModelView view = service.createModel(admin, new CatalogAdminDtos.ModelCreateRequest(
                "user-model", "用户的模型", "deepseek-chat", List.of("OPENAI"),
                "https://api.deepseek.com", "sk-user-1234", "DEEPSEEK", user.getId(),
                null, null, null, null, null));

        assertThat(view.ownerId()).isEqualTo(user.getId());
        assertThat(view.category()).isEqualTo(ModelDef.CATEGORY_USER);
        assertThat(modelMapper.selectById("user-model").getOwnerId()).isEqualTo(user.getId());
        assertThat(modelMapper.selectById("user-model").getCategory())
                .isEqualTo(ModelDef.CATEGORY_USER);
        assertThat(recentAudits().get(0).getReason()).contains("归属=" + user.getId());
    }

    @Test
    @DisplayName("标识重复时创建冲突：409，且不落库、不写审计")
    void createWithDuplicateIdConflicts() {
        assertThatThrownBy(() -> service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest("dsh", "山寨 DSH", null, null, null, null,
                        List.of("OPENAI"), null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("dsh")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.CATALOG_ID_TAKEN);
        assertThat(ErrorCode.CATALOG_ID_TAKEN.status().value()).isEqualTo(409);

        assertThatThrownBy(() -> service.createModel(admin,
                new CatalogAdminDtos.ModelCreateRequest("deepseek-flash", "重名模型", null,
                        List.of("OPENAI"), null, null, "DEEPSEEK", null,
                        null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.CATALOG_ID_TAKEN);

        assertThat(engineMapper.selectById("dsh").getName()).isEqualTo("DSH");
        assertThat(recentAudits()).isEmpty();
    }

    // ------------------------------------------------------------ 校验

    @Test
    @DisplayName("协议不合法（或一个都不给）时给出可读的中文提示")
    void rejectUnknownProtocol() {
        assertThatThrownBy(() -> service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(null, "乱来引擎", null, null, null, null,
                        List.of("GEMINI"), null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("协议只能是 OPENAI / ANTHROPIC")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        assertThatThrownBy(() -> service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(null, "空协议引擎", null, null, null, null,
                        List.of(), null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("至少要支持一个协议");

        assertThatThrownBy(() -> service.updateEngine(admin, "dsh",
                engineUpdate(null, null, null, null, null, List.of("OPENAI", "MISTRAL"), null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("MISTRAL");
        assertThat(engineMapper.selectById("dsh").getProtocols())
                .containsExactly("OPENAI");

        // 模型侧同样校验
        assertThatThrownBy(() -> service.createModel(admin,
                new CatalogAdminDtos.ModelCreateRequest("bad-protocol", "乱来模型", null, List.of("GEMINI"),
                        null, null, "DEEPSEEK", null, null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("协议只能是 OPENAI / ANTHROPIC");
    }

    @Test
    @DisplayName("供应商必须是 Provider 枚举名（不区分大小写），但可以不填")
    void rejectUnknownProvider() {
        assertThatThrownBy(() -> service.createModel(admin,
                new CatalogAdminDtos.ModelCreateRequest("bad-provider", "坏供应商", null, List.of("OPENAI"),
                        null, null, "GOOGLE", null, null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("供应商只能是")
                .hasMessageContaining("DEEPSEEK")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        assertThatThrownBy(() -> service.updateModel(admin, "deepseek-flash",
                modelUpdate(null, "GOOGLE", null, null, null, null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("供应商只能是");
        assertThat(modelMapper.selectById("deepseek-flash").getProvider())
                .isEqualTo("DEEPSEEK");

        // 不填供应商是允许的：模型只要有 base_url 就能跑
        AgentDtos.ModelView view = service.createModel(admin,
                new CatalogAdminDtos.ModelCreateRequest("no-provider", "无供应商", null, List.of("OPENAI"),
                        "https://api.deepseek.com", null, null, null, null, null, null, null, null));
        assertThat(view.provider()).isNull();
        assertThat(view.baseUrl()).isEqualTo("https://api.deepseek.com");
    }

    @Test
    @DisplayName("Base URL 必须是 http(s) 绝对地址")
    void rejectBadBaseUrl() {
        assertThatThrownBy(() -> service.createModel(admin,
                new CatalogAdminDtos.ModelCreateRequest("bad-url", "坏地址", null, List.of("OPENAI"),
                        "ftp://example.com", null, "DEEPSEEK", null,
                        null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("Base URL")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);
    }

    @Test
    @DisplayName("标识形态不对时拒绝：必须是小写字母数字开头，可含 . _ -")
    void rejectMalformedId() {
        assertThatThrownBy(() -> service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest("Bad Id", "大写加空格", null, null, null, null,
                        List.of("OPENAI"), null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("标识");
        assertThat(engineMapper.selectById("Bad Id")).isNull();

        assertThatThrownBy(() -> service.createModel(admin,
                new CatalogAdminDtos.ModelCreateRequest("-bad", "连字符开头", null, List.of("OPENAI"),
                        null, null, "DEEPSEEK", null, null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("标识");
    }

    // ------------------------------------------------------------ 局部更新

    @Test
    @DisplayName("改引擎只动传了的字段，其余保持原值")
    void updateEngineOnlyTouchesProvidedFields() {
        service.updateEngine(admin, "dsh",
                engineUpdate("DSH 2.0", null, null, null, null, null, null, null));

        AgentDef after = engineMapper.selectById("dsh");
        assertThat(after.getName()).isEqualTo("DSH 2.0");
        assertThat(after.getVendor()).isEqualTo("DeepSeek Harness");
        assertThat(after.getVersion()).isEqualTo("1.0");
        assertThat(after.getAccent()).isEqualTo("#C9F06B");
        assertThat(after.getProtocols()).containsExactly("OPENAI");
        assertThat(after.getCapabilities()).containsExactly("long_task", "tools", "vision");
        assertThat(after.isEnabled()).isTrue();

        AdminAuditLog log = recentAudits().get(0);
        assertThat(log.getAction()).isEqualTo(AdminAuditLog.ACTION_UPDATE_ENGINE);
        assertThat(log.getTargetLabel()).isEqualTo("DSH 2.0");
        assertThat(log.getReason()).contains("DSH 2.0");
        assertThat(log.getReason()).doesNotContain("vendor");
    }

    @Test
    @DisplayName("改模型只动传了的字段；enabled 用包装类型，传 false 才生效")
    void updateModelOnlyTouchesProvidedFields() {
        AgentDtos.ModelView view = service.updateModel(admin, "deepseek-flash",
                modelUpdate(null, null, null, null, 64000, null, null, null, null, false));

        assertThat(view.name()).isEqualTo("DeepSeek Flash");
        assertThat(view.provider()).isEqualTo("DEEPSEEK");
        assertThat(view.protocols()).containsExactly("OPENAI", "ANTHROPIC");
        assertThat(view.baseUrl()).isEqualTo("https://api.deepseek.com");
        assertThat(view.contextWindow()).isEqualTo(64000);
        // supportsVision 这次没传（null）= 不改，保持种子里的值。
        // 种子里 deepseek-flash 现在是 **true**（官方《图像理解》指南说明它支持图片输入），
        // 这条断言验的正是"没传的字段不动" —— 值本身由 CatalogServiceTest 把关
        assertThat(view.supportsVision()).isTrue();
        assertThat(view.note()).isEqualTo("响应快，适合日常改版，支持识图");
        assertThat(view.enabled()).isFalse();

        ModelDef after = modelMapper.selectById("deepseek-flash");
        assertThat(after.isEnabled()).isFalse();
        assertThat(after.getContextWindow()).isEqualTo(64000);
    }

    @Test
    @DisplayName("★ 管理端能改上游模型名：改完落库、进审计；不传=不改，空串=清空回退 id")
    void updateUpstreamModel() {
        // 先走一次管理端的读路径，让目录种子落进这次事务
        AgentDtos.ModelView before = service.updateModel(admin, "deepseek-flash",
                modelUpdate(null, null, null, null, null, null, null, null, null, null));
        // 内置平台模型的 id 本身就是上游模型名，种子里写的就是同一个值
        assertThat(before.upstreamModel()).isEqualTo("deepseek-flash");

        AgentDtos.ModelView changed = service.updateModel(admin, "deepseek-flash",
                modelUpdateWithUpstream(null, "deepseek-chat", null));
        assertThat(changed.upstreamModel()).isEqualTo("deepseek-chat");
        assertThat(modelMapper.selectById("deepseek-flash").getUpstreamModel())
                .isEqualTo("deepseek-chat");
        // 审计里要能看出改的是"上游模型名"这一项（不按 get(0) 取，避免同一毫秒内顺序不稳）
        assertThat(recentAudits()).anySatisfy(log -> assertThat(log.getReason()).contains("upstreamModel"));

        // 不传 = 不改
        AgentDtos.ModelView untouched = service.updateModel(admin, "deepseek-flash",
                modelUpdate(null, null, null, null, null, null, null, null, null, null));
        assertThat(untouched.upstreamModel()).isEqualTo("deepseek-chat");

        // 传空串 = 清空：落库 null，取值回退到 id
        AgentDtos.ModelView cleared = service.updateModel(admin, "deepseek-flash",
                modelUpdateWithUpstream(null, "", null));
        assertThat(cleared.upstreamModel()).isNull();
        assertThat(modelMapper.selectById("deepseek-flash").effectiveUpstreamModel())
                .isEqualTo("deepseek-flash");
    }

    @Test
    @DisplayName("上游模型名格式不合法（带空格）时拒绝，且不改动已存的值")
    void rejectMalformedUpstreamModel() {
        assertThatThrownBy(() -> service.createModel(admin,
                new CatalogAdminDtos.ModelCreateRequest("bad-upstream", "带空格", "deepseek chat",
                        List.of("OPENAI"), null, null, "DEEPSEEK", null,
                        null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("上游模型名")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);
        assertThat(modelMapper.selectById("bad-upstream")).isNull();

        // 空白是「清空」而不是非法值：清空 = 回到用 id
        assertThatCode(() -> service.updateModel(admin, "deepseek-flash",
                modelUpdateWithUpstream(null, "   ", null)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("★ 管理员填 Key 后再改别的字段，不会把 Key 冲掉")
    void updateModelKeepsKeyWhenApiKeyOmitted() {
        service.updateModel(admin, "deepseek-flash",
                modelUpdate(null, null, null, null, null, null, null, "sk-platform-9999", null, null));

        String storedCipher = modelMapper.selectById("deepseek-flash").getApiKeyCipher();
        assertThat(storedCipher).isNotBlank();

        // 只改备注：apiKey 不传
        AgentDtos.ModelView view = service.updateModel(admin, "deepseek-flash",
                modelUpdate("新的名字", null, null, null, null, null, null, null, null, null));

        assertThat(view.hasApiKey()).isTrue();
        assertThat(modelMapper.selectById("deepseek-flash").getApiKeyCipher()).isEqualTo(storedCipher);

        // 只改备注：apiKey 传空串（前端表单没改 Key 时就是这样）
        AgentDtos.ModelView again = service.updateModel(admin, "deepseek-flash",
                modelUpdate("再改一次", null, null, null, null, null, null, "", null, null));
        assertThat(again.hasApiKey()).isTrue();
        assertThat(modelMapper.selectById("deepseek-flash").getApiKeyCipher()).isEqualTo(storedCipher);

        // 传新值 = 替换
        service.updateModel(admin, "deepseek-flash",
                modelUpdate(null, null, null, null, null, null, null, "sk-platform-8888", null, null));
        assertThat(cipher.decrypt(modelMapper.selectById("deepseek-flash").getApiKeyCipher()))
                .isEqualTo("sk-platform-8888");
        assertThat(recentAudits().get(0).getReason()).contains("apiKey: 已更新");
    }

    @Test
    @DisplayName("contextWindow 传 0 表示清空成「未填写」")
    void clearContextWindowWithZero() {
        service.updateModel(admin, "deepseek-flash",
                modelUpdate(null, null, null, null, 64000, null, null, null, null, null));
        AgentDtos.ModelView view = service.updateModel(admin, "deepseek-flash",
                modelUpdate(null, null, null, null, 0, null, null, null, null, null));

        assertThat(view.contextWindow()).isNull();
        assertThat(view.contextWindowLabel()).isNull();
        assertThat(modelMapper.selectById("deepseek-flash").getContextWindow()).isNull();
    }

    @Test
    @DisplayName("改协议让原本兼容的会话失效时仍然保存（自愈交给下次启动）")
    void protocolChangeThatBreaksSessionsIsStillSaved() {
        session("s_old", "dsh", "deepseek-flash");
        session("s_other", "dsh", "deepseek-v4-pro");

        CatalogAdminDtos.AdminEngineView view = service.updateEngine(admin, "dsh",
                engineUpdate(null, null, null, null, null, List.of("ANTHROPIC"), null, null));

        assertThat(view.protocols()).containsExactly("ANTHROPIC");
        // dsh 改成只认 ANTHROPIC 之后，仍然带得动两种协议的 DeepSeek 模型
        assertThat(view.models()).containsExactly("deepseek-flash", "deepseek-v4-pro");
        assertThat(engineMapper.selectById("dsh").getProtocols()).containsExactly("ANTHROPIC");
        // 会话数据不动，等 SessionCatalogMigration 在下次启动时改派
        assertThat(sessionMapper.selectById("s_old").getModelId()).isEqualTo("deepseek-flash");
        assertThat(sessionMapper.selectById("s_other").getModelId()).isEqualTo("deepseek-v4-pro");
    }

    @Test
    @DisplayName("改模型的协议同样允许保存")
    void modelProtocolChangeIsStillSaved() {
        session("s_old", "dsh", "deepseek-flash");

        AgentDtos.ModelView view = service.updateModel(admin, "deepseek-flash",
                modelUpdate(null, null, List.of("anthropic"), null, null, null, null, null, null, null));

        assertThat(view.protocols()).containsExactly("ANTHROPIC");
        assertThat(modelMapper.selectById("deepseek-flash").getProtocols())
                .containsExactly("ANTHROPIC");
        assertThat(sessionMapper.selectById("s_old").getModelId()).isEqualTo("deepseek-flash");
    }

    // ------------------------------------------------------------ 删除保护

    @Test
    @DisplayName("引擎还被会话引用时删除返回 409，并说明被几个会话引用")
    void deleteEngineBlockedWhileInUse() {
        insertEngine("local-runner", "Local Runner");
        session("s1", "local-runner", "deepseek-flash");
        session("s2", "local-runner", "deepseek-v4-pro");

        assertThatThrownBy(() -> service.deleteEngine(admin, "local-runner", false))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("Local Runner")
                .hasMessageContaining("2 个会话")
                .hasMessageContaining("force=true")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.CATALOG_IN_USE);
        assertThat(ErrorCode.CATALOG_IN_USE.status().value()).isEqualTo(409);

        assertThat(engineMapper.selectById("local-runner")).isNotNull();
        assertThat(recentAudits()).isEmpty();
    }

    @Test
    @DisplayName("force=true 强制删除引擎，审计里写明被几个会话引用")
    void deleteEngineWithForce() {
        insertEngine("local-runner", "Local Runner");
        session("s1", "local-runner", "deepseek-flash");

        var result = service.deleteEngine(admin, "local-runner", true);

        assertThat(result.ok()).isTrue();
        assertThat(engineMapper.selectById("local-runner")).isNull();

        AdminAuditLog log = recentAudits().get(0);
        assertThat(log.getAction()).isEqualTo(AdminAuditLog.ACTION_DELETE_ENGINE);
        assertThat(log.getTargetType()).isEqualTo("ENGINE");
        assertThat(log.getTargetId()).isEqualTo("local-runner");
        assertThat(log.getTargetLabel()).isEqualTo("Local Runner");
        assertThat(log.getReason()).contains("1 个会话").contains("强制删除");
    }

    @Test
    @DisplayName("没人用的引擎可以直接删")
    void deleteUnusedEngine() {
        insertEngine("local-runner", "Local Runner");

        service.deleteEngine(admin, "local-runner", false);

        assertThat(engineMapper.selectById("local-runner")).isNull();
        assertThat(recentAudits().get(0).getReason()).contains("无会话引用");
    }

    @Test
    @DisplayName("模型被会话引用时删除返回 409，force=true 可删")
    void deleteModelBlockedThenForced() {
        session("s1", "dsh", "deepseek-flash");
        session("s2", "dsh", "deepseek-flash");

        assertThatThrownBy(() -> service.deleteModel(admin, "deepseek-flash", false))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("DeepSeek Flash")
                .hasMessageContaining("2 个会话")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.CATALOG_IN_USE);
        assertThat(modelMapper.selectById("deepseek-flash")).isNotNull();

        service.deleteModel(admin, "deepseek-flash", true);

        assertThat(modelMapper.selectById("deepseek-flash")).isNull();
        AdminAuditLog log = recentAudits().get(0);
        assertThat(log.getAction()).isEqualTo(AdminAuditLog.ACTION_DELETE_MODEL);
        assertThat(log.getTargetType()).isEqualTo("MODEL");
        assertThat(log.getReason()).contains("2 个会话").contains("强制删除");
    }

    @Test
    @DisplayName("改不存在的引擎 / 模型报未知")
    void unknownCatalogEntry() {
        assertThatThrownBy(() -> service.updateEngine(admin, "nope",
                engineUpdate("改名", null, null, null, null, null, null, null)))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.AGENT_UNKNOWN);

        assertThatThrownBy(() -> service.deleteModel(admin, "nope", true))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.MODEL_UNKNOWN);
    }

    // ------------------------------------------------------------ 审计与持久化

    @Test
    @DisplayName("每个写操作都落一条审计，最新的在前")
    void everyWriteIsAudited() {
        service.createEngine(admin, new CatalogAdminDtos.EngineCreateRequest(
                "audit-engine", "审计引擎", null, null, null, null, List.of("OPENAI"), null, null, null, null));
        service.updateEngine(admin, "audit-engine",
                engineUpdate("审计引擎 2", null, null, null, null, null, null, null));
        service.createModel(admin, new CatalogAdminDtos.ModelCreateRequest(
                "audit-model", "审计模型", null, List.of("OPENAI"), null, null, "QWEN", null,
                null, null, null, null, null));
        service.updateModel(admin, "audit-model",
                modelUpdate(null, null, List.of("ANTHROPIC"), null, null, null, null, null, null, null));
        service.deleteEngine(admin, "audit-engine", false);
        service.deleteModel(admin, "audit-model", false);

        assertThat(recentAudits())
                .extracting(AdminAuditLog::getAction)
                .containsExactly(
                        AdminAuditLog.ACTION_DELETE_MODEL,
                        AdminAuditLog.ACTION_DELETE_ENGINE,
                        AdminAuditLog.ACTION_UPDATE_MODEL,
                        AdminAuditLog.ACTION_CREATE_MODEL,
                        AdminAuditLog.ACTION_UPDATE_ENGINE,
                        AdminAuditLog.ACTION_CREATE_ENGINE);
        assertThat(recentAudits())
                .allSatisfy(log -> assertThat(log.getActorId()).isEqualTo(admin.getId()));
    }

    @Test
    @DisplayName("改动落库：重新读取仍在，且种子只补缺不覆盖")
    void changesSurviveReload() {
        service.createEngine(admin, new CatalogAdminDtos.EngineCreateRequest(
                "persist-engine", "持久化引擎", null, null, null, null, List.of("OPENAI"), null, null, null, null));
        service.updateEngine(admin, "dsh",
                engineUpdate(null, null, null, null, null, null, null, false));
        service.createModel(admin, new CatalogAdminDtos.ModelCreateRequest(
                "persist-model", "持久化模型", null, List.of("ANTHROPIC"), null, null, "OPENAI", null,
                32000, null, null, null, null));

        // 种子 3 条（dsh / claude-code / api-direct）+ 新建 1 条；
        // 管理员停用的 dsh 不能被种子覆盖回来
        assertThat(engineMapper.selectCount(null)).isEqualTo(4);
        assertThat(engine("persist-engine")).get()
                .extracting(AgentDef::getName).isEqualTo("持久化引擎");
        assertThat(engine("dsh").orElseThrow().isEnabled()).isFalse();

        assertThat(modelMapper.selectCount(null)).isEqualTo(3);
        assertThat(model("persist-model")).get()
                .extracting(ModelDef::getProtocols).isEqualTo(List.of("ANTHROPIC"));
    }

    // ------------------------------------------------------------ 引擎类型（kind / command）

    @Test
    @DisplayName("★ kind=cli 但没填命令 → 拒绝（不然会存成一条「看起来是 harness、跑起来报没装」的记录）")
    void cliEngineRequiresCommand() {
        assertThatThrownBy(() -> service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(
                        null, "没有命令的引擎", null, null, null, null,
                        List.of("OPENAI"), null, null, "cli", null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须填写启动命令")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        // 空白也算没填
        assertThatThrownBy(() -> service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(
                        null, "空白命令的引擎", null, null, null, null,
                        List.of("OPENAI"), null, null, "cli", "   ")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须填写启动命令");
    }

    @Test
    @DisplayName("kind 只认 llm / cli：别的值一律拒绝（否则会被静默当成直连模型）")
    void kindIsValidated() {
        assertThatThrownBy(() -> service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(
                        null, "乱来类型", null, null, null, null,
                        List.of("OPENAI"), null, null, "harness", null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("引擎类型只能是")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);
    }

    @Test
    @DisplayName("kind=cli + 命令 → 落库并在目录里带回 kind / available")
    void cliEngineRoundTrips() {
        CatalogAdminDtos.AdminEngineView view = service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(
                        "my-harness", "我的 Harness", null, null, null, null,
                        List.of("OPENAI"), null, null, "CLI", "git --version"));

        // 大小写被归一化
        assertThat(view.kind()).isEqualTo(AgentDef.KIND_CLI);
        // 命令解析得到 → 可用
        assertThat(view.available()).isTrue();
        // ★ 管理端能看到自己配的命令（普通目录与公开接口都没有这个字段）
        assertThat(view.command()).isEqualTo("git --version");
        assertThat(engineMapper.selectById("my-harness").getCommand())
                .isEqualTo("git --version");

        // 解析不到的命令：照样能存（管理员可能先配好、后装），但界面上必须是「不可用」
        CatalogAdminDtos.AdminEngineView missing = service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(
                        "ghost-harness", "没装的 Harness", null, null, null, null,
                        List.of("OPENAI"), null, null, "cli", "loom-绝对没装-xyz --flag"));
        assertThat(missing.available()).isFalse();
    }

    @Test
    @DisplayName("kind=llm 时命令被清空；把 cli 改回 llm 会把命令一起清掉")
    void switchingBackToLlmClearsCommand() {
        service.createEngine(admin, new CatalogAdminDtos.EngineCreateRequest(
                "switch-engine", "可切换引擎", null, null, null, null,
                List.of("OPENAI"), null, null, "cli", "cmd.exe /d /c exit 0"));

        CatalogAdminDtos.AdminEngineView view = service.updateEngine(admin, "switch-engine",
                new CatalogAdminDtos.EngineUpdateRequest(
                        null, null, null, null, null, null, null, null, "llm", null));

        assertThat(view.kind()).isEqualTo(AgentDef.KIND_LLM);
        assertThat(view.command()).isNull();
        assertThat(engineMapper.selectById("switch-engine").getCommand()).isNull();
        assertThat(view.available()).isTrue();
    }

    @Test
    @DisplayName("★ 只把 kind 改成 cli 而不给命令 → 拒绝，不会存下半条脏数据")
    void switchingToCliWithoutCommandIsRejected() {
        service.createEngine(admin, new CatalogAdminDtos.EngineCreateRequest(
                "plain-engine", "普通引擎", null, null, null, null,
                List.of("OPENAI"), null, null, null, null));

        assertThatThrownBy(() -> service.updateEngine(admin, "plain-engine",
                new CatalogAdminDtos.EngineUpdateRequest(
                        null, null, null, null, null, null, null, null, "cli", null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须填写启动命令");

        // 失败之后库里还是原来的样子
        assertThat(engineMapper.selectById("plain-engine").getKind()).isEqualTo(AgentDef.KIND_LLM);
    }

    @Test
    @DisplayName("命令里不许有 shell 元字符（命令是直接交给进程的）")
    void commandRejectsShellMetacharacters() {
        assertThatThrownBy(() -> service.createEngine(admin,
                new CatalogAdminDtos.EngineCreateRequest(
                        null, "注入引擎", null, null, null, null,
                        List.of("OPENAI"), null, null, "cli", "dsh && whoami")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("shell 元字符");
    }

    // ------------------------------------------------------------ 辅助

    private static CatalogAdminDtos.EngineUpdateRequest engineUpdate(
            String name, String vendor, String version, String description, String accent,
            List<String> protocols, List<String> capabilities, Boolean enabled
    ) {
        return new CatalogAdminDtos.EngineUpdateRequest(
                name, vendor, version, description, accent, protocols, capabilities, enabled, null, null);
    }

    /** 与 DTO 字段一一对应，避免每处都写一长串 null */
    private static CatalogAdminDtos.ModelUpdateRequest modelUpdate(
            String name, String provider, List<String> protocols, String baseUrl, Integer contextWindow,
            Integer maxOutputTokens, Boolean supportsVision, String apiKey, String note, Boolean enabled
    ) {
        return new CatalogAdminDtos.ModelUpdateRequest(
                name, null, protocols, baseUrl, apiKey, provider,
                contextWindow, maxOutputTokens, supportsVision, note, enabled);
    }

    /** 带上游模型名的局部更新（绝大多数用例不改它，所以单开一个重载） */
    private static CatalogAdminDtos.ModelUpdateRequest modelUpdateWithUpstream(
            String name, String upstreamModel, List<String> protocols
    ) {
        return new CatalogAdminDtos.ModelUpdateRequest(
                name, upstreamModel, protocols, null, null, null, null, null, null, null, null);
    }

    private static CatalogAdminDtos.AdminEngineView engineView(CatalogAdminDtos.CatalogView view, String id) {
        return view.engines().stream()
                .filter(engine -> id.equals(engine.id()))
                .findFirst()
                .orElseThrow();
    }

    /**
     * 直接落一条引擎，绕过管理端接口。
     *
     * <p>删除相关的用例要么断言"没有任何审计"，要么断言"最新一条审计就是这次删除"，
     * 走 {@code createEngine} 会多出一条建引擎的审计记录，把这两类断言搅乱。
     */
    private void insertEngine(String id, String name) {
        AgentDef engine = new AgentDef();
        engine.setId(id);
        engine.setName(name);
        engine.setProtocols(new ArrayList<>(List.of("OPENAI")));
        engine.setCapabilities(new ArrayList<>());
        engine.setEnabled(true);
        engine.setSortOrder(99);
        engineMapper.insert(engine);
    }

    private Optional<AgentDef> engine(String id) {
        return Optional.ofNullable(engineMapper.selectById(id));
    }

    private Optional<ModelDef> model(String id) {
        return Optional.ofNullable(modelMapper.selectById(id));
    }

    /** 最近的审计记录，最新的在前 —— 与 AdminService.auditLogs 的排序一致 */
    private List<AdminAuditLog> recentAudits() {
        return auditMapper.selectList(new LambdaQueryWrapper<AdminAuditLog>()
                .orderByDesc(AdminAuditLog::getCreatedAt)
                .orderByDesc(AdminAuditLog::getId)
                .last("LIMIT 10"));
    }

    private void session(String id, String agentId, String modelId) {
        ChatSession session = new ChatSession();
        session.setId(id);
        session.setSiteId("site_1");
        session.setOwnerId(admin.getId());
        session.setTitle("会话 " + id);
        session.setAgentId(agentId);
        session.setModelId(modelId);
        sessionMapper.insert(session);
    }
}
