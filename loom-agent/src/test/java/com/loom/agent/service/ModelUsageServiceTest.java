package com.loom.agent.service;

import com.loom.agent.AgentTestApplication;
import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.ModelUsage;
import com.loom.agent.repository.ModelUsageMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.repository.UserMapper;
import com.loom.user.service.UserService;
import org.junit.jupiter.api.AfterEach;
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
 * 平台免费额度的集成测试。
 *
 * <p>真实 Spring 上下文 + 真 MySQL（{@code loom_test}），{@code @Transactional} 让每个用例
 * 结束时回滚，{@code model_usage} 里不留数据。
 *
 * <p>额度<b>不再来自 yml</b>：它是 {@code app_settings} 里的一行
 * （{@code free-token-quota}），所以这里用 {@link SettingsService#update} 把它压到 1000，
 * 这样"刚好够 / 超一点"都能用很小的数字讲清楚（生产值是 50 万，逻辑完全一样）。
 * 用例结束（事务回滚 + {@link SettingsService#invalidate()}）后值回到默认的 500000。
 *
 * <p>盯住四件事：
 * <ol>
 *   <li>额度只对 {@code category='system'} 的平台模型生效；</li>
 *   <li>用量是<b>原子累加</b>：一行一个 {@code (user, model)} 账本；</li>
 *   <li>执行前校验用的是"已用 + 预计"，边界上取等号（正好用完）仍然允许；</li>
 *   <li>平台模型归调用者本人（{@code owner_id == 我}，也就是这把 Key 是他自己出的）
 *       时不限额 —— 花自己的钱，平台不该拦。</li>
 * </ol>
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class ModelUsageServiceTest {

    private static final String USER = "u_1";
    private static final String OTHER = "u_2";
    /** 平台模型的 owner：创建它、并且出的就是这把 Key 的管理员 */
    private static final String ADMIN = "u_admin";
    private static final String PLATFORM_MODEL = "deepseek-flash";
    /** 用例里的额度（比 50 万小得多，便于讲清边界） */
    private static final String TEST_QUOTA = "1000";

    @Autowired
    private ModelUsageService usage;

    @Autowired
    private ModelUsageMapper usageMapper;

    @Autowired
    private SettingsService settings;

    @Autowired
    private UserService userService;

    @Autowired
    private UserMapper userMapper;

    @BeforeEach
    void useSmallQuota() {
        // update 会同时让缓存失效，所以后面的读一定是 1000 而不是上下文里缓存住的 500000
        settings.update(AppSetting.FREE_TOKEN_QUOTA.key(), TEST_QUOTA);
    }

    @AfterEach
    void forgetQuota() {
        // 事务回滚后库里这行回到默认值，缓存也要跟着丢掉（上下文在同一次构建里被复用）
        settings.invalidate();
    }

    // ------------------------------------------------------------ 校验

    @Test
    @DisplayName("★ 额度够：已用 0 + 预计 900 ≤ 1000，允许执行")
    void allowsWhenQuotaRemains() {
        usage.ensureQuota(USER, platformModel(), 900);

        // 边界：正好用完也算够（不会因为差 1 个 token 就拒绝）
        usage.addTokens(USER, PLATFORM_MODEL, 800);
        usage.ensureQuota(USER, platformModel(), 200);
    }

    @Test
    @DisplayName("★ 额度不够：已用 + 预计 超过免费额度 → FREE_QUOTA_EXHAUSTED")
    void rejectsWhenQuotaExhausted() {
        usage.addTokens(USER, PLATFORM_MODEL, 900);

        assertThatThrownBy(() -> usage.ensureQuota(USER, platformModel(), 200))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("平台免费额度已用完")
                .hasMessageContaining("1000 tokens")
                .hasMessageContaining("添加自己的模型")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.FREE_QUOTA_EXHAUSTED);
    }

    @Test
    @DisplayName("★ 额度按「用户 + 模型」结算：别人的用量不算在我头上")
    void quotaIsPerUserAndModel() {
        usage.addTokens(OTHER, PLATFORM_MODEL, 1000);

        // 别人用光了，我还能跑
        usage.ensureQuota(USER, platformModel(), 900);
        assertThat(usage.tokensUsed(USER, PLATFORM_MODEL)).isZero();
        assertThat(usage.tokensUsed(OTHER, PLATFORM_MODEL)).isEqualTo(1000);

        // 同一个用户换一个平台模型，是另一本账
        usage.ensureQuota(USER, platformModel("deepseek-v4-pro"), 900);
    }

    @Test
    @DisplayName("★ 用户自建模型不受平台额度限制")
    void userModelsAreUnlimited() {
        usage.addTokens(USER, PLATFORM_MODEL, 1000);

        // 自己的模型：一分钱额度都不用，跑多大都行
        usage.ensureQuota(USER, userModel("my-model"), 999_999);
        assertThat(usage.tokensUsed(USER, "my-model")).isZero();
    }

    @Test
    @DisplayName("★ 平台模型归调用者自己（owner_id == 我）：花自己的钱，不限额，但额度照样显示")
    void platformModelOwnedByCallerIsUnlimited() {
        // 账本先把 1000 额度用光：换成别的用户，下一轮一定被拦
        usage.addTokens(ADMIN, PLATFORM_MODEL, 1000);

        // 出这把 Key 的管理员自己调用：不该被自己付过费的额度挡住
        usage.ensureQuota(ADMIN, platformModel(), 999_999);

        AgentDtos.UsageView view = usage.viewsFor(ADMIN, List.of(platformModel())).get(0);
        // ★ 不限额，但它仍然是"系统模型"，不是"我的模型"
        assertThat(view.unlimited()).isTrue();
        assertThat(view.unlimitedReason()).isEqualTo(AgentDtos.UsageView.REASON_MODEL_OWNER);
        assertThat(view.category()).isEqualTo(ModelDef.CATEGORY_SYSTEM);
        // ★ 缺陷 2 的修复点：额度必须回填，否则界面上一辈子看不见平台那 50 万
        assertThat(view.quotaTokens()).isEqualTo(1000);
        assertThat(view.remainingTokens()).isZero();
    }

    @Test
    @DisplayName("★ 平台模型归别人：其他用户照常按 50 万额度拦")
    void platformModelOwnedBySomeoneElseIsLimited() {
        usage.addTokens(USER, PLATFORM_MODEL, 1000);

        assertThatThrownBy(() -> usage.ensureQuota(USER, platformModel(), 1))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.FREE_QUOTA_EXHAUSTED);

        AgentDtos.UsageView view = usage.viewsFor(USER, List.of(platformModel())).get(0);
        assertThat(view.unlimited()).isFalse();
        assertThat(view.unlimitedReason()).isNull();
        assertThat(view.category()).isEqualTo(ModelDef.CATEGORY_SYSTEM);
        assertThat(view.quotaTokens()).isEqualTo(1000);
    }

    @Test
    @DisplayName("额度配成负数 = 不限（运维开关）：不拦截，视图里 unlimited + byok")
    void negativeQuotaMeansUnlimited() {
        assertThat(usage.quotaTokens()).isEqualTo(1000);

        // 同一条路径、同一个 Service：只是把设置项改成 -1（运维开关）
        settings.update(AppSetting.FREE_TOKEN_QUOTA.key(), "-1");
        try {
            assertThat(usage.quotaTokens()).isEqualTo(-1);

            usage.addTokens(USER, PLATFORM_MODEL, 999_999);
            usage.ensureQuota(USER, platformModel(), 999_999);

            AgentDtos.UsageView view = usage.viewsFor(USER, List.of(platformModel())).get(0);
            assertThat(view.tokensUsed()).isEqualTo(999_999);
            assertThat(view.unlimited()).isTrue();
            assertThat(view.unlimitedReason()).isEqualTo(AgentDtos.UsageView.REASON_BYOK);
            assertThat(view.quotaTokens()).isNull();
            assertThat(view.remainingTokens()).isNull();
        } finally {
            settings.update(AppSetting.FREE_TOKEN_QUOTA.key(), TEST_QUOTA);
        }
    }

    // ------------------------------------------------------------ 记账

    @Test
    @DisplayName("★ 累加是原子的那种累加：多次记账合并成一行，last_used_at 更新")
    void accumulatesInSingleRow() {
        usage.addTokens(USER, PLATFORM_MODEL, 120);
        usage.addTokens(USER, PLATFORM_MODEL, 30);
        usage.addTokens(USER, PLATFORM_MODEL, 50);

        assertThat(usage.tokensUsed(USER, PLATFORM_MODEL)).isEqualTo(200);
        assertThat(usageMapper.selectList(null)).hasSize(1);

        ModelUsage row = usageMapper.selectList(null).get(0);
        assertThat(row.getUserId()).isEqualTo(USER);
        assertThat(row.getModelId()).isEqualTo(PLATFORM_MODEL);
        assertThat(row.getTokensUsed()).isEqualTo(200L);
        assertThat(row.getLastUsedAt()).isNotNull();
        assertThat(row.getCreatedAt()).isNotNull();
        assertThat(row.getUpdatedAt()).isNotNull();
    }

    @Test
    @DisplayName("没有用量时读出来是 0；<= 0 的用量与空 ids 一律忽略")
    void ignoresInvalidWrites() {
        assertThat(usage.tokensUsed(USER, PLATFORM_MODEL)).isZero();

        usage.addTokens(USER, PLATFORM_MODEL, 0);
        usage.addTokens(USER, PLATFORM_MODEL, -10);
        usage.addTokens(null, PLATFORM_MODEL, 10);
        usage.addTokens(USER, " ", 10);

        assertThat(usageMapper.selectList(null)).isEmpty();
    }

    // ------------------------------------------------------------ 用量视图

    @Test
    @DisplayName("★ GET /api/users/me/usage 的数据：平台模型带额度，自建模型 unlimited")
    void usageViews() {
        usage.addTokens(USER, PLATFORM_MODEL, 250);

        List<ModelDef> visible = new ArrayList<>();
        visible.add(platformModel(PLATFORM_MODEL));
        visible.add(platformModel("deepseek-v4-pro"));
        visible.add(userModel("my-model"));

        List<AgentDtos.UsageView> views = usage.viewsFor(USER, visible);

        assertThat(views).hasSize(3);

        AgentDtos.UsageView flash = views.get(0);
        assertThat(flash.modelId()).isEqualTo(PLATFORM_MODEL);
        assertThat(flash.modelName()).isEqualTo("平台模型 " + PLATFORM_MODEL);
        assertThat(flash.category()).isEqualTo(ModelDef.CATEGORY_SYSTEM);
        // 平台模型没配 Key 时要把这件事带出来：界面据此置灰，而不是让用户点了才失败
        assertThat(flash.hasApiKey()).isFalse();
        assertThat(flash.tokensUsed()).isEqualTo(250);
        assertThat(flash.quotaTokens()).isEqualTo(1000);
        assertThat(flash.remainingTokens()).isEqualTo(750);
        assertThat(flash.unlimited()).isFalse();
        assertThat(flash.unlimitedReason()).isNull();

        // 没跑过的平台模型：0 / 1000
        AgentDtos.UsageView pro = views.get(1);
        assertThat(pro.tokensUsed()).isZero();
        assertThat(pro.remainingTokens()).isEqualTo(1000);

        // 自建模型：不占平台额度；★ category 才是"这是我的模型"的依据
        AgentDtos.UsageView mine = views.get(2);
        assertThat(mine.category()).isEqualTo(ModelDef.CATEGORY_USER);
        assertThat(mine.unlimited()).isTrue();
        assertThat(mine.unlimitedReason()).isEqualTo(AgentDtos.UsageView.REASON_USER_MODEL);
        assertThat(mine.quotaTokens()).isNull();
        assertThat(mine.remainingTokens()).isNull();
    }

    @Test
    @DisplayName("★ 没用过的平台模型也要出现在列表里（0 用量），否则平台额度永远看不见")
    void unusedSystemModelsStillAppear() {
        // 一次都没跑过：账本里没有任何行
        assertThat(usageMapper.selectList(null)).isEmpty();

        List<ModelDef> visible = List.of(platformModel(PLATFORM_MODEL),
                platformModel("deepseek-v4-pro"), userModel("my-model"));

        List<AgentDtos.UsageView> views = usage.viewsFor(USER, visible);

        // 三个模型三条账，一条都不能少
        assertThat(views).extracting(AgentDtos.UsageView::modelId)
                .containsExactly(PLATFORM_MODEL, "deepseek-v4-pro", "my-model");
        // 平台模型：0 已用，整份额度可用 —— 这就是界面上的「系统额度 1000，已用 0，剩余 1000」
        AgentDtos.UsageView flash = views.get(0);
        assertThat(flash.tokensUsed()).isZero();
        assertThat(flash.quotaTokens()).isEqualTo(1000);
        assertThat(flash.remainingTokens()).isEqualTo(1000);
        assertThat(flash.unlimited()).isFalse();
        // 自建模型照样在（unlimited），但它是 user_model，不是"平台额度"
        assertThat(views.get(2).category()).isEqualTo(ModelDef.CATEGORY_USER);
    }

    @Test
    @DisplayName("★ unlimitedReason 三种取值各就各位（user_model / model_owner / byok）")
    void unlimitedReasons() {
        List<ModelDef> visible = List.of(platformModel(PLATFORM_MODEL), userModel("my-model"));

        // 1) 普通用户看平台模型：受限，reason 为空
        assertThat(usage.viewsFor(USER, visible).get(0).unlimitedReason()).isNull();

        // 2) 平台模型的 owner 本人：不限额，但仍然是 system
        AgentDtos.UsageView owned = usage.viewsFor(ADMIN, visible).get(0);
        assertThat(owned.unlimitedReason()).isEqualTo(AgentDtos.UsageView.REASON_MODEL_OWNER);
        assertThat(owned.category()).isEqualTo(ModelDef.CATEGORY_SYSTEM);

        // 3) 自建模型：user_model
        assertThat(usage.viewsFor(USER, visible).get(1).unlimitedReason())
                .isEqualTo(AgentDtos.UsageView.REASON_USER_MODEL);

        // 4) 额度被运维关掉：byok
        settings.update(AppSetting.FREE_TOKEN_QUOTA.key(), "-1");
        try {
            AgentDtos.UsageView disabled = usage.viewsFor(USER, visible).get(0);
            assertThat(disabled.unlimitedReason()).isEqualTo(AgentDtos.UsageView.REASON_BYOK);
        } finally {
            settings.update(AppSetting.FREE_TOKEN_QUOTA.key(), TEST_QUOTA);
        }

        // 三种取值互不相同，前端可以按它显示不同的文案
        assertThat(List.of(AgentDtos.UsageView.REASON_USER_MODEL,
                        AgentDtos.UsageView.REASON_MODEL_OWNER, AgentDtos.UsageView.REASON_BYOK))
                .containsExactly("user_model", "model_owner", "byok");
    }

    @Test
    @DisplayName("额度用完后剩余额度是 0，不会出现负数")
    void remainingNeverNegative() {
        usage.addTokens(USER, PLATFORM_MODEL, 1200);

        AgentDtos.UsageView view = usage.viewsFor(USER, List.of(platformModel(PLATFORM_MODEL))).get(0);

        assertThat(view.tokensUsed()).isEqualTo(1200);
        assertThat(view.remainingTokens()).isZero();
    }

    // ------------------------------------------------------------ 额度覆盖（users.quota_limit）

    /**
     * 管理员给单个用户"开小灶"：{@code users.quota_limit} 一旦有值，
     * 就<b>完全接管</b>这个用户的额度，全局默认值对他就失效了。
     *
     * <p>这是任务的核心断言：额度来自用户行而不是又被抄一份到别处，
     * 所以"加额度"只需要改一个数字，已用量与扣减口径一个字节都不动。
     */
    @Test
    @DisplayName("★ 专属额度覆盖全局默认：全局 1000 不够，他自己的 3000 够")
    void userQuotaLimitOverridesGlobal() {
        User somebody = userService.create("quota1@loom.local", "loom123456", "开小灶的人", Role.USER, 2);
        userService.setQuotaLimit(somebody.getId(), 3000L);

        // 已经用掉 2500：超过全局默认（1000），但在专属额度（3000）之内
        usage.addTokens(somebody.getId(), PLATFORM_MODEL, 2500);

        usage.ensureQuota(somebody.getId(), platformModel(), 400);
        assertThatThrownBy(() -> usage.ensureQuota(somebody.getId(), platformModel(), 600))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("3000 tokens")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.FREE_QUOTA_EXHAUSTED);

        AgentDtos.UsageView view =
                usage.viewsFor(somebody.getId(), List.of(platformModel())).get(0);
        assertThat(view.quotaTokens()).isEqualTo(3000);
        assertThat(view.remainingTokens()).isEqualTo(500);
        // 前端要能标出"这是给你的专属额度"
        assertThat(view.quotaSource()).isEqualTo(AgentDtos.UsageView.QUOTA_SOURCE_USER);
        assertThat(usage.quotaOf(somebody.getId()).source())
                .isEqualTo(AgentDtos.UsageView.QUOTA_SOURCE_USER);
    }

    @Test
    @DisplayName("★ 额度为 NULL 时回落到全局默认：数字与来源都对得上")
    void nullQuotaLimitFallsBackToGlobal() {
        User somebody = userService.create("quota2@loom.local", "loom123456", "普通用户", Role.USER, 2);
        // 新建用户没有任何覆盖值
        assertThat(userMapper.selectById(somebody.getId()).getQuotaLimit()).isNull();

        usage.addTokens(somebody.getId(), PLATFORM_MODEL, 1000);
        assertThatThrownBy(() -> usage.ensureQuota(somebody.getId(), platformModel(), 1))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("1000 tokens");

        AgentDtos.UsageView view =
                usage.viewsFor(somebody.getId(), List.of(platformModel())).get(0);
        assertThat(view.quotaTokens()).isEqualTo(1000);
        assertThat(view.quotaSource()).isEqualTo(AgentDtos.UsageView.QUOTA_SOURCE_GLOBAL);

        // 用户不存在（或已删除）时同样按全局默认：一次 selectById 落空不该把人拦住
        assertThat(usage.quotaOf("u_不存在").source())
                .isEqualTo(AgentDtos.UsageView.QUOTA_SOURCE_GLOBAL);
    }

    @Test
    @DisplayName("★ 专属额度为 0：一个 token 都不给（0 是合法值，不是「没设」）")
    void zeroQuotaLimitMeansNothingFree() {
        User somebody = userService.create("quota0@loom.local", "loom123456", "零额度", Role.USER, 2);
        userService.setQuotaLimit(somebody.getId(), 0L);

        // 已用 0 + 预计 0 ≤ 0：只判断"是否已经用完"时仍然放行（不会因为边界误伤）
        usage.ensureQuota(somebody.getId(), platformModel(), 0);
        assertThatThrownBy(() -> usage.ensureQuota(somebody.getId(), platformModel(), 1))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("0 tokens");

        AgentDtos.UsageView view =
                usage.viewsFor(somebody.getId(), List.of(platformModel())).get(0);
        assertThat(view.quotaTokens()).isZero();
        assertThat(view.remainingTokens()).isZero();
        assertThat(view.quotaSource()).isEqualTo(AgentDtos.UsageView.QUOTA_SOURCE_USER);
    }

    @Test
    @DisplayName("★ 别的用户拿到专属额度，不会顺带把我的额度也改掉")
    void userQuotaLimitIsPerUser() {
        User generous = userService.create("quota3@loom.local", "loom123456", "额度多的人", Role.USER, 2);
        User normal = userService.create("quota4@loom.local", "loom123456", "额度少的人", Role.USER, 2);
        userService.setQuotaLimit(generous.getId(), 3000L);

        assertThat(usage.quotaOf(generous.getId()).limit()).isEqualTo(3000);
        assertThat(usage.quotaOf(normal.getId()).limit()).isEqualTo(1000);
        assertThat(usage.quotaOf(normal.getId()).source())
                .isEqualTo(AgentDtos.UsageView.QUOTA_SOURCE_GLOBAL);
    }

    // ------------------------------------------------------------ 辅助

    private static ModelDef platformModel() {
        return platformModel(PLATFORM_MODEL);
    }

    private static ModelDef platformModel(String id) {
        ModelDef model = new ModelDef();
        model.setId(id);
        model.setName("平台模型 " + id);
        model.setCategory(ModelDef.CATEGORY_SYSTEM);
        model.setOwnerId("u_admin");
        model.setProtocols(new ArrayList<>(List.of("OPENAI")));
        return model;
    }

    private static ModelDef userModel(String id) {
        ModelDef model = new ModelDef();
        model.setId(id);
        model.setName("我的模型 " + id);
        model.setCategory(ModelDef.CATEGORY_USER);
        model.setOwnerId(USER);
        model.setProtocols(new ArrayList<>(List.of("OPENAI")));
        return model;
    }
}
