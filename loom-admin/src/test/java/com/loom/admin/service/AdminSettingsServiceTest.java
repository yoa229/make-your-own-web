package com.loom.admin.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.loom.admin.AdminTestApplication;
import com.loom.admin.dto.AdminDtos;
import com.loom.admin.model.AdminAuditLog;
import com.loom.admin.repository.AuditLogMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.Setting;
import com.loom.common.settings.SettingMapper;
import com.loom.common.settings.SettingType;
import com.loom.common.settings.SettingsService;
import com.loom.user.model.Role;
import com.loom.user.model.User;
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
 * 可调业务参数（{@code app_settings}）的集成测试。
 *
 * <p>真实 Spring 上下文 + 真 MySQL（{@code loom_test}），{@code @Transactional} 让每个用例
 * 结束时回滚 —— 包括<b>补种</b>写进去的那 10 行，所以测试库跑完还是空的。
 *
 * <p>盯住五件事：
 * <ol>
 *   <li>种子<b>只补缺、不覆盖</b>：管理员改过的值不能因为一次补种/重启被冲回默认值；</li>
 *   <li>写入口按类型校验：INT/LONG 必须是数字，BOOLEAN 只收 true/false；</li>
 *   <li>未知键 404，不会把这张表变成通用键值存储；</li>
 *   <li>读有进程内缓存，<b>改完立刻失效</b>（否则管理员改了后台却不生效）；</li>
 *   <li>每次改都落审计，能回答"从多少改到多少、谁改的"。</li>
 * </ol>
 */
@SpringBootTest(classes = AdminTestApplication.class)
@Transactional
class AdminSettingsServiceTest {

    @Autowired
    private AdminSettingsService service;

    @Autowired
    private SettingsService settings;

    @Autowired
    private SettingMapper settingMapper;

    @Autowired
    private AuditLogMapper auditMapper;

    @Autowired
    private UserService userService;

    private User admin;

    @BeforeEach
    void setUp() {
        admin = userService.create("admin@loom.local", "loom123456", "站长", Role.ADMIN, 2);
    }

    @AfterEach
    void forgetCache() {
        // 事务会回滚，但进程内缓存不会 —— 不清掉会让后面的用例读到已经不在库里的值
        settings.invalidate();
    }

    // ------------------------------------------------------------ 种子

    @Test
    @DisplayName("★ 11 项种子：键名、类型、默认值都对，模型输出上限默认 65536，思考强度默认 low，自助注册默认关闭")
    void seedsAllSettings() {
        List<AdminDtos.SettingView> views = service.list();

        assertThat(views).extracting(AdminDtos.SettingView::key).containsExactly(
                "model.max-output-tokens",
                "model.timeout-seconds",
                "model.connect-timeout-seconds",
                // 自研 Loop（api-direct）的思考强度（默认 low：它有工具循环，想清楚能少走几轮）
                "model.reasoning-effort",
                "free-token-quota",
                "run-timeout-seconds",
                // 外部 harness 的站外改动核查（默认开；开发时可关）
                "harness.outside-check",
                "max-site-files",
                "max-site-size-mb",
                "default-site-limit",
                // 自助注册开关（默认关：账号由管理员创建）
                "registration.enabled");

        AdminDtos.SettingView output = views.get(0);
        assertThat(output.value()).isEqualTo("65536");
        assertThat(output.defaultValue()).isEqualTo("65536");
        assertThat(output.valueType()).isEqualTo("INT");
        assertThat(output.description()).isNotBlank();
        assertThat(output.updatedAt()).isNotBlank();

        assertThat(views).extracting(AdminDtos.SettingView::value).containsExactly(
                "65536", "300", "15", "low", "500000", "900", "true", "1000", "50", "2", "false");
        assertThat(views.get(4).valueType()).isEqualTo("LONG");

        // 思考强度这一项：STRING、默认 low，说明里要写清"自研 Loop（api-direct）有工具循环、
        // 思考能换来更少的轮数"，否则管理员只会看到一个叫 model.reasoning-effort 的输入框，
        // 不知道该往哪调
        AdminDtos.SettingView effort = views.get(3);
        assertThat(effort.valueType()).isEqualTo("STRING");
        assertThat(effort.defaultValue()).isEqualTo("low");
        assertThat(effort.description()).contains("api-direct").contains("工具循环");

        // 自助注册这一项：BOOLEAN、默认 false，而且说明里必须写清"关闭后账号由管理员创建"，
        // 否则管理员在后台只会看到一个叫 registration.enabled 的开关，不知道该不该关
        AdminDtos.SettingView registration = views.get(10);
        assertThat(registration.valueType()).isEqualTo("BOOLEAN");
        assertThat(registration.defaultValue()).isEqualTo("false");
        assertThat(registration.description()).contains("管理员");
    }

    @Test
    @DisplayName("★ 种子只补缺不覆盖：改过的值不会被补种冲回默认值")
    void seedMissingNeverOverwrites() {
        service.update(admin, AppSetting.MAX_SITE_FILES.key(), "7");
        assertThat(settings.intValue(AppSetting.MAX_SITE_FILES)).isEqualTo(7);

        assertThat(settings.seedMissing())
                .as("11 项都在库里，补种不该插入任何一行")
                .isZero();
        assertThat(settings.intValue(AppSetting.MAX_SITE_FILES)).isEqualTo(7);

        // 就算整表重新装载（相当于重启后第一次读），值也还是管理员改过的那个
        settings.invalidate();
        assertThat(settings.intValue(AppSetting.MAX_SITE_FILES)).isEqualTo(7);
    }

    @Test
    @DisplayName("种子补缺：被删掉的那一项会被补回来，别的项不受影响")
    void seedMissingRestoresDeletedKey() {
        service.update(admin, AppSetting.FREE_TOKEN_QUOTA.key(), "12345");
        settingMapper.deleteById(AppSetting.RUN_TIMEOUT_SECONDS.key());

        assertThat(settings.seedMissing()).isEqualTo(1);

        assertThat(settings.intValue(AppSetting.RUN_TIMEOUT_SECONDS)).isEqualTo(900);
        assertThat(settings.longValue(AppSetting.FREE_TOKEN_QUOTA))
                .as("已经存在的项不该被覆盖")
                .isEqualTo(12_345L);
    }

    // ------------------------------------------------------------ 校验

    @Test
    @DisplayName("★ 类型校验：INT 必须数字，BOOLEAN 只收 true/false")
    void rejectsWrongTypes() {
        assertThatThrownBy(() -> service.update(admin, AppSetting.MAX_SITE_FILES.key(), "五十"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("需要整数")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);
        assertThatThrownBy(() -> service.update(admin, AppSetting.MAX_SITE_FILES.key(), "1.5"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("需要整数");
        assertThatThrownBy(() -> service.update(admin, AppSetting.FREE_TOKEN_QUOTA.key(), "abc"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("需要整数");
        assertThatThrownBy(() -> service.update(admin, AppSetting.MAX_SITE_FILES.key(), "  "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能为空");

        // 失败之后库里那项仍是默认值：校验发生在落库之前
        assertThat(settings.intValue(AppSetting.MAX_SITE_FILES)).isEqualTo(1000);

        // BOOLEAN 类型的词表（harness.outside-check / registration.enabled 两项都是它）
        assertThat(SettingType.BOOLEAN.normalize("k", "TRUE")).isEqualTo("true");
        assertThat(SettingType.BOOLEAN.normalize("k", "false")).isEqualTo("false");
        assertThatThrownBy(() -> SettingType.BOOLEAN.normalize("k", "maybe"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只接受 true / false")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);
    }

    @Test
    @DisplayName("写入归一化：\"007\" 存成 \"7\"，\"+900\" 存成 \"900\"")
    void normalizesNumbers() {
        assertThat(service.update(admin, AppSetting.MAX_SITE_FILES.key(), " 007 ").value())
                .isEqualTo("7");
        assertThat(service.update(admin, AppSetting.RUN_TIMEOUT_SECONDS.key(), "+900").value())
                .isEqualTo("900");
        assertThat(settings.intValue(AppSetting.RUN_TIMEOUT_SECONDS)).isEqualTo(900);
    }

    @Test
    @DisplayName("★ 未知 key → 404（NOT_FOUND），不改库、不落审计")
    void unknownKeyIsNotFound() {
        assertThatThrownBy(() -> service.update(admin, "loom.not-a-real-key", "1"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("未知的设置项")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);

        assertThat(auditMapper.selectCount(null)).isZero();
    }

    @Test
    @DisplayName("★ 思考强度只接受 minimal/low/medium/high/max：大小写不敏感、统一存小写、非法值被拒且不改库")
    void reasoningEffortValidatesVocabulary() {
        assertThat(service.update(admin, AppSetting.MODEL_REASONING_EFFORT.key(), " LOW ").value())
                .as("存进库里的必须是小写归一化后的值")
                .isEqualTo("low");
        assertThat(settings.choiceValue(AppSetting.MODEL_REASONING_EFFORT)).isEqualTo("low");

        service.update(admin, AppSetting.MODEL_REASONING_EFFORT.key(), "Minimal");
        assertThat(settings.choiceValue(AppSetting.MODEL_REASONING_EFFORT)).isEqualTo("minimal");

        assertThatThrownBy(() -> service.update(
                admin, AppSetting.MODEL_REASONING_EFFORT.key(), "超快"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只接受 minimal / low / medium / high / max")
                .hasMessageContaining("收到「超快」")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        assertThat(settings.choiceValue(AppSetting.MODEL_REASONING_EFFORT))
                .as("校验发生在落库之前，非法值不会把已有的值改坏")
                .isEqualTo("minimal");
    }

    @Test
    @DisplayName("★ 读路径宽松：库里被手工写成非法值时退回默认值 low，不让每次模型调用都失败")
    void choiceValueFallsBackToDefaultWhenStoredValueIsInvalid() {
        settings.seedMissing();
        Setting row = settingMapper.selectById(AppSetting.MODEL_REASONING_EFFORT.key());
        row.setValue("超快");
        settingMapper.updateById(row);
        settings.invalidate();

        assertThat(settings.choiceValue(AppSetting.MODEL_REASONING_EFFORT)).isEqualTo("low");
    }

    // ------------------------------------------------------------ 缓存 / 审计

    @Test
    @DisplayName("★ 缓存：改库后读到的还是旧值，失效之后才是新值")
    void cacheServesStaleValueUntilInvalidated() {
        settings.update(AppSetting.FREE_TOKEN_QUOTA.key(), "100");
        assertThat(settings.longValue(AppSetting.FREE_TOKEN_QUOTA)).isEqualTo(100L);

        // 绕过 Service 直接改库：模拟"另一个实例/手工 SQL"改的值
        Setting row = settingMapper.selectById(AppSetting.FREE_TOKEN_QUOTA.key());
        row.setValue("777");
        settingMapper.updateById(row);

        assertThat(settings.longValue(AppSetting.FREE_TOKEN_QUOTA))
                .as("进程内缓存还在，读到的是 100 而不是 777")
                .isEqualTo(100L);

        settings.invalidate();
        assertThat(settings.longValue(AppSetting.FREE_TOKEN_QUOTA)).isEqualTo(777L);
    }

    @Test
    @DisplayName("★ 更新后立刻生效：同一个进程里的下一个请求就能读到新值")
    void updateTakesEffectImmediately() {
        service.update(admin, AppSetting.FREE_TOKEN_QUOTA.key(), "100");

        assertThat(settings.longValue(AppSetting.FREE_TOKEN_QUOTA)).isEqualTo(100L);
        assertThat(service.list()).filteredOn(view -> view.key().equals("free-token-quota"))
                .singleElement()
                .extracting(AdminDtos.SettingView::value)
                .isEqualTo("100");
    }

    @Test
    @DisplayName("★ 更新落审计：action=UPDATE_SETTING，记下从多少改到多少")
    void updateIsAudited() {
        service.update(admin, AppSetting.FREE_TOKEN_QUOTA.key(), "100");

        List<AdminAuditLog> logs = auditMapper.selectList(
                new LambdaQueryWrapper<AdminAuditLog>()
                        .eq(AdminAuditLog::getAction, AdminAuditLog.ACTION_UPDATE_SETTING));
        assertThat(logs).hasSize(1);

        AdminAuditLog log = logs.get(0);
        assertThat(log.getActorId()).isEqualTo(admin.getId());
        assertThat(log.getTargetType()).isEqualTo("SETTING");
        assertThat(log.getTargetId()).isEqualTo("free-token-quota");
        assertThat(log.getReason()).contains("500000").contains("100");
    }
}
