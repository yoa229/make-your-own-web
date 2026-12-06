package com.loom.admin.service;

import com.fasterxml.jackson.databind.node.NullNode;
import com.loom.admin.AdminTestApplication;
import com.loom.admin.dto.AdminDtos;
import com.loom.admin.model.AdminAuditLog;
import com.loom.admin.repository.AuditLogMapper;
import com.loom.agent.model.ModelUsage;
import com.loom.agent.repository.ModelUsageMapper;
import com.loom.agent.service.CatalogService;
import com.loom.agent.service.ModelUsageService;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.api.PageQuery;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.IdGen;
import com.loom.common.util.Timestamps;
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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 管理员给<b>单个用户</b>加 token 额度。
 *
 * <p>真 Spring 上下文 + 真 MySQL（{@code loom_test}），{@code @Transactional} 每个用例回滚。
 *
 * <h3>盯住四件事</h3>
 * <ol>
 *   <li><b>额度只是「可覆盖的取值」</b>：写 {@code users.quota_limit} 一个数就够，
 *       不碰 {@code model_usage} 里的任何一行（那是只追加的消耗账本）；</li>
 *   <li>{@code null} 与"没传"是两件事：前者恢复全局默认，后者不动；</li>
 *   <li>设额度不能低于<b>该用户已在平台模型上用掉的量</b>（否则一保存就超限）；</li>
 *   <li>grant 是<b>加法</b>：从当前有效额度起步，落 {@code GRANT_QUOTA} 审计，
 *       审计文案里同时有"加了多少、原来多少、现在多少"。</li>
 * </ol>
 */
@SpringBootTest(classes = AdminTestApplication.class)
@Transactional
class AdminQuotaTest {

    /** 全局默认额度（{@code app_settings.free-token-quota} 的出厂值） */
    private static final long GLOBAL = 500_000L;

    @Autowired
    private AdminService admin;

    @Autowired
    private UserService userService;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private ModelUsageMapper usageMapper;

    @Autowired
    private AuditLogMapper auditMapper;

    @Autowired
    private ModelUsageService modelUsage;

    @Autowired
    private CatalogService catalog;

    @Autowired
    private SettingsService settings;

    private User boss;
    private User member;

    @BeforeEach
    void setUp() {
        boss = userService.create("boss@loom.local", "loom123456", "站长", Role.ADMIN, 2);
        member = userService.create("member@loom.local", "loom123456", "普通成员", Role.USER, 2);
        // 平台模型的目录要先在库里（maxPlatformTokensUsed 只算 category='system' 的模型）
        catalog.seedMissing();
    }

    @AfterEach
    void forgetSettingsCache() {
        // 事务会回滚，但 SettingsService 的进程内缓存不会 —— 不清掉会污染后面的用例
        settings.invalidate();
    }

    // ------------------------------------------------------------ 设成某个绝对值

    @Test
    @DisplayName("★ 设专属额度：落库 + 返回体带 quotaLimit/effectiveQuotaLimit + 审计「全局默认(500000) → 2,000,000」")
    void setAbsoluteQuota() {
        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, quota(2_000_000L)));

        assertThat(view.quotaLimit()).isEqualTo(2_000_000L);
        assertThat(view.effectiveQuotaLimit()).isEqualTo(2_000_000L);
        assertThat(userMapper.selectById(member.getId()).getQuotaLimit()).isEqualTo(2_000_000L);

        var logs = admin.auditLogs(PageQuery.of(0, 10)).items();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).action()).isEqualTo(AdminAuditLog.ACTION_UPDATE_USER);
        // 左边写"全局默认(500000)"而不是 null：事后看审计的人要知道当时默认值是多少
        assertThat(logs.get(0).reason()).isEqualTo("额度 全局默认(500000) → 2,000,000");
        assertThat(logs.get(0).targetId()).isEqualTo(member.getId());
    }

    @Test
    @DisplayName("★ 额度传 null = 恢复全局默认：列清空，有效额度回到 500000，审计记「→ 全局默认(500000)」")
    void clearQuotaRestoresGlobalDefault() {
        userService.setQuotaLimit(member.getId(), 1_000_000L);

        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, NullNode.getInstance()));

        assertThat(view.quotaLimit()).isNull();
        assertThat(view.effectiveQuotaLimit()).isEqualTo(GLOBAL);
        assertThat(userMapper.selectById(member.getId()).getQuotaLimit()).isNull();
        assertThat(admin.auditLogs(PageQuery.of(0, 10)).items().get(0).reason())
                .isEqualTo("额度 1,000,000 → 全局默认(500000)");
    }

    @Test
    @DisplayName("★ 没传 quotaLimit（只改昵称）= 额度不动：PATCH 的「不传就不改」也适用于它")
    void absentQuotaLimitIsNotTouched() {
        userService.setQuotaLimit(member.getId(), 1_000_000L);

        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, "阿萝", null));

        assertThat(view.nickname()).isEqualTo("阿萝");
        assertThat(view.quotaLimit()).isEqualTo(1_000_000L);
        assertThat(userMapper.selectById(member.getId()).getQuotaLimit()).isEqualTo(1_000_000L);
        // 审计里不该冒出额度那一项
        assertThat(admin.auditLogs(PageQuery.of(0, 10)).items().get(0).reason())
                .isEqualTo("昵称 普通成员 → 阿萝");
    }

    @Test
    @DisplayName("★ 额度低于已用量被拒：提示「已用 N tokens，额度不能低于它」，库里与审计都没动")
    void quotaBelowUsageIsRejected() {
        insertUsage(member, "deepseek-flash", 800_000L);

        assertThatThrownBy(() -> admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, quota(700_000L))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已用 800,000 tokens")
                .hasMessageContaining("额度不能低于它")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        assertThat(userMapper.selectById(member.getId()).getQuotaLimit()).isNull();
        assertThat(auditMapper.selectCount(null)).isZero();
    }

    @Test
    @DisplayName("额度刚好等于已用量是允许的（不超额就是合法）；比它大一点也允许")
    void quotaEqualToUsageIsAllowed() {
        insertUsage(member, "deepseek-flash", 800_000L);

        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, quota(800_000L)));
        assertThat(view.quotaLimit()).isEqualTo(800_000L);

        view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, quota(900_000L)));
        assertThat(view.quotaLimit()).isEqualTo(900_000L);
    }

    @Test
    @DisplayName("★ 已用量只看平台模型：用户自建模型用得再多，也不会把额度下限抬高")
    void usageOnOwnModelsDoesNotRaiseTheFloor() {
        insertUsage(member, "deepseek-flash", 100_000L);
        // 自建模型：不在 models 表里（更不是 category='system'），不占平台额度
        insertUsage(member, "my-own-model", 9_000_000L);

        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, quota(200_000L)));

        assertThat(view.quotaLimit()).isEqualTo(200_000L);
        assertThat(modelUsage.maxPlatformTokensUsed(member.getId())).isEqualTo(100_000L);
    }

    @Test
    @DisplayName("★ 额度 0 是合法值（冻结这个用户），负数与超过 1 亿被拒")
    void quotaRangeBoundaries() {
        AdminDtos.AdminUserView view = admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, quota(0L)));
        assertThat(view.quotaLimit()).isZero();

        assertThatThrownBy(() -> admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, quota(-1L))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("0-100,000,000");

        assertThatThrownBy(() -> admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null, quota(AdminDtos.MAX_QUOTA_LIMIT + 1))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("0-100,000,000");
    }

    @Test
    @DisplayName("额度必须是整数：传 1.5 直接 400，不会被悄悄截断成 1")
    void quotaMustBeIntegral() {
        assertThatThrownBy(() -> admin.updateUser(boss, member.getId(),
                new AdminDtos.UpdateUserRequest(null, null,
                        new com.fasterxml.jackson.databind.node.DoubleNode(1.5))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须是整数");
    }

    // ------------------------------------------------------------ 加额度（grant）

    @Test
    @DisplayName("★ grant 从全局默认起步：+500,000 → 1,000,000，审计「+500,000（原 500,000 → 1,000,000）」")
    void grantFromGlobalDefault() {
        AdminDtos.AdminUserView view = admin.grantQuota(boss, member.getId(), 500_000L, null);

        assertThat(view.quotaLimit()).isEqualTo(1_000_000L);
        assertThat(view.effectiveQuotaLimit()).isEqualTo(1_000_000L);
        assertThat(userMapper.selectById(member.getId()).getQuotaLimit()).isEqualTo(1_000_000L);

        var logs = admin.auditLogs(PageQuery.of(0, 10)).items();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).action()).isEqualTo(AdminAuditLog.ACTION_GRANT_QUOTA);
        assertThat(logs.get(0).reason()).isEqualTo("+500,000（原 500,000 → 1,000,000）");
    }

    @Test
    @DisplayName("★ grant 从专属额度叠加：300,000 + 500,000 = 800,000（不是重置成 500,000）")
    void grantStacksOnExistingQuota() {
        userService.setQuotaLimit(member.getId(), 300_000L);

        AdminDtos.AdminUserView view = admin.grantQuota(boss, member.getId(), 500_000L, null);

        assertThat(view.quotaLimit()).isEqualTo(800_000L);
        assertThat(admin.auditLogs(PageQuery.of(0, 10)).items().get(0).reason())
                .isEqualTo("+500,000（原 300,000 → 800,000）");
    }

    @Test
    @DisplayName("★ grant 的说明接在数字后面（「：」分隔），只进审计")
    void grantCarriesOptionalReason() {
        admin.grantQuota(boss, member.getId(), 200_000L, "  活动补偿  ");

        assertThat(admin.auditLogs(PageQuery.of(0, 10)).items().get(0).reason())
                .isEqualTo("+200,000（原 500,000 → 700,000）：活动补偿");
    }

    @Test
    @DisplayName("★ grant 不碰已用量：账本一行没变，改的只是上限")
    void grantDoesNotTouchUsageLedger() {
        insertUsage(member, "deepseek-flash", 120_000L);
        ModelUsage before = usageMapper.selectList(null).get(0);

        admin.grantQuota(boss, member.getId(), 500_000L, null);

        List<ModelUsage> rows = usageMapper.selectList(null);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getTokensUsed()).isEqualTo(before.getTokensUsed());
        assertThat(rows.get(0).getTokensUsed()).isEqualTo(120_000L);
    }

    @Test
    @DisplayName("★ grant 非法输入：0 / 负数 / 超过上限 / 用户不存在 都是拒绝，且不落审计")
    void grantRejectsInvalidInput() {
        assertThatThrownBy(() -> admin.grantQuota(boss, member.getId(), 0L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须大于 0");
        assertThatThrownBy(() -> admin.grantQuota(boss, member.getId(), -1L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须大于 0");
        assertThatThrownBy(() -> admin.grantQuota(boss, member.getId(), null, null))
                .isInstanceOf(BizException.class);

        // 加完会超过单个用户上限
        userService.setQuotaLimit(member.getId(), AdminDtos.MAX_QUOTA_LIMIT);
        assertThatThrownBy(() -> admin.grantQuota(boss, member.getId(), 1L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("超过单个用户上限");

        assertThatThrownBy(() -> admin.grantQuota(boss, "u_nope", 1000L, null))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.USER_NOT_FOUND);

        assertThat(auditMapper.selectCount(null)).isZero();
    }

    @Test
    @DisplayName("★ 全局额度被运维关掉（负数）时 grant 从 0 起步，不写出一个「负数额度」")
    void grantFromDisabledGlobalStartsAtZero() {
        settings.update(com.loom.common.settings.AppSetting.FREE_TOKEN_QUOTA.key(), "-1");

        AdminDtos.AdminUserView view = admin.grantQuota(boss, member.getId(), 500_000L, null);

        // -1（不限）不能被当成起点：否则 -1 + 500000 = 499999，看起来"加了"，其实是把上限降下来了
        assertThat(view.quotaLimit()).isEqualTo(500_000L);
        assertThat(admin.auditLogs(PageQuery.of(0, 10)).items().get(0).reason())
                .isEqualTo("+500,000（原 0 → 500,000）");
    }

    // ------------------------------------------------------------ 列表里的额度

    @Test
    @DisplayName("★ 用户列表带有效额度：开过小灶的一眼就能看出来（quotaLimit 非空）")
    void userListCarriesEffectiveQuota() {
        userService.setQuotaLimit(member.getId(), 3_000_000L);

        var page = admin.users(PageQuery.of(0, 20));

        AdminDtos.AdminUserView withQuota = page.items().stream()
                .filter(u -> u.id().equals(member.getId())).findFirst().orElseThrow();
        AdminDtos.AdminUserView plain = page.items().stream()
                .filter(u -> u.id().equals(boss.getId())).findFirst().orElseThrow();

        assertThat(withQuota.quotaLimit()).isEqualTo(3_000_000L);
        assertThat(withQuota.effectiveQuotaLimit()).isEqualTo(3_000_000L);
        assertThat(plain.quotaLimit()).isNull();
        assertThat(plain.effectiveQuotaLimit()).isEqualTo(GLOBAL);
    }

    // ------------------------------------------------------------ 造数据

    private static com.fasterxml.jackson.databind.JsonNode quota(long value) {
        return com.fasterxml.jackson.databind.node.LongNode.valueOf(value);
    }

    /** 直接往账本里插一行累计用量（额度校验要读它） */
    private void insertUsage(User owner, String modelId, long tokens) {
        ModelUsage row = new ModelUsage();
        row.setId(IdGen.of("usage"));
        row.setUserId(owner.getId());
        row.setModelId(modelId);
        row.setTokensUsed(tokens);
        row.setLastUsedAt(Timestamps.now());
        row.setCreatedAt(Timestamps.now());
        row.setUpdatedAt(Timestamps.now());
        usageMapper.insert(row);
    }
}
