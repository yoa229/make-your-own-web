package com.loom.user.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.UserTestApplication;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.repository.UserMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * 用户服务的集成测试。
 *
 * <p>迁移前是手工 {@code new} 仓储 + {@code @TempDir} 里的 JSON 文件；
 * 现在是真实 Spring 上下文 + 真实 MySQL（{@code loom_test}）。
 *
 * <p>{@code @Transactional} 让每个用例跑在独立事务里，方法结束由测试框架回滚，
 * 所以用例之间互不干扰，也不会在 {@code loom_test} 留下数据。
 *
 * <p>断言"写进去的东西真的在库里"时直接注入 {@link UserMapper}：
 * 业务代码里已经没有 Repository 层，Mapper 就是最底层，拿它读回来等价于"重新查库"。
 */
@SpringBootTest(classes = UserTestApplication.class)
@Transactional
class UserServiceTest {

    @Autowired
    private UserService service;

    @Autowired
    private UserMapper userMapper;

    @Test
    @DisplayName("创建用户：ID 前缀、昵称/账号标识与头像首字母自动生成，默认普通用户与 2 个站点")
    void createUser() {
        User user = service.create("Lin@Loom.local", "loom123456", "林知夏", null, 2);

        assertThat(user.getId()).startsWith("u_");
        assertThat(user.getEmail()).isEqualTo("lin@loom.local");
        assertThat(user.getNickname()).isEqualTo("林知夏");
        assertThat(user.getUsername()).isEqualTo("lin");
        assertThat(user.getInitial()).isEqualTo("林");
        assertThat(user.getRole()).isEqualTo(Role.USER);
        assertThat(user.getSiteLimit()).isEqualTo(2);
        assertThat(user.isSuspended()).isFalse();
        assertThat(user.getSessionVersion()).isZero();
        assertThat(user.getPasswordHash()).isNotBlank().isNotEqualTo("loom123456");
    }

    @Test
    @DisplayName("邮箱唯一且不区分大小写")
    void emailIsUniqueCaseInsensitive() {
        service.create("lin@loom.local", "loom123456", "林知夏", null, 2);

        assertThatThrownBy(() -> service.create("LIN@LOOM.LOCAL", "loom123456", "另一个人", null, 2))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.EMAIL_TAKEN);
    }

    @Test
    @DisplayName("按邮箱查询不区分大小写")
    void findIsCaseInsensitive() {
        service.create("lin@loom.local", "loom123456", "林知夏", null, 2);

        assertThat(service.byEmail("LIN@LoOm.Local")).isPresent();
        assertThat(service.byEmail("nobody@loom.local")).isEmpty();
    }

    @Test
    @DisplayName("账号标识由邮箱前缀清洗而来（可空、非唯一键）；全为特殊字符时回落 user")
    void usernameIsSanitized() {
        User first = service.create("a.b-c@loom.local", "loom123456", "A", null, 2);
        User second = service.create("中文@loom.local", "loom123456", "B", null, 2);
        // 同一个邮箱前缀的两条账号只是标签重复，不参与唯一性判断（登录只认 email）
        User third = service.create("a.b.c@loom.local", "loom123456", "C", null, 2);

        assertThat(first.getUsername()).isEqualTo("abc");
        assertThat(second.getUsername()).isEqualTo("user");
        assertThat(third.getUsername()).isEqualTo("abc");
    }

    @Test
    @DisplayName("封禁会同时递增会话版本，使现有登录立刻失效")
    void suspendBumpsSessionVersion() {
        User user = service.create("lin@loom.local", "loom123456", "林知夏", null, 2);
        int before = user.getSessionVersion();

        User suspended = service.setSuspended(user.getId(), true);

        assertThat(suspended.isSuspended()).isTrue();
        assertThat(suspended.getSessionVersion()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("强制下线只递增版本号，不改变封禁状态")
    void forceLogoutOnlyBumpsVersion() {
        User user = service.create("lin@loom.local", "loom123456", "林知夏", null, 2);

        User after = service.bumpSessionVersion(user.getId());

        assertThat(after.isSuspended()).isFalse();
        assertThat(after.getSessionVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("修改昵称会同步更新头像首字母，账号标识不动")
    void updateProfileSyncsInitial() {
        User user = service.create("lin@loom.local", "loom123456", "林知夏", null, 2);

        User updated = service.updateProfile(user.getId(), "周野");

        assertThat(updated.getNickname()).isEqualTo("周野");
        assertThat(updated.getUsername()).isEqualTo("lin");
        assertThat(updated.getInitial()).isEqualTo("周");
    }

    // ------------------------------------------------------------ 改密码

    /**
     * 改密码的两件必做事项：<b>重新哈希</b>（旧哈希不能认新密码）与
     * <b>会话版本 +1</b>（让其他会话失效）。这里同时断言"旧密码确实不能用了"，
     * 因为"哈希变了"本身并不能证明它的语义。
     */
    @Test
    @DisplayName("★ 改密码：重新哈希 + 会话版本 +1；旧密码失效、新密码可用")
    void setPasswordRehashesAndBumpsSessionVersion() {
        User user = service.create("lin@loom.local", "loom123456", "林知夏", null, 2);
        String oldHash = user.getPasswordHash();
        int oldVersion = user.getSessionVersion();

        User updated = service.setPassword(user.getId(), "loom654321");

        User stored = userMapper.selectById(user.getId());
        assertThat(updated.getSessionVersion()).isEqualTo(oldVersion + 1);
        assertThat(stored.getSessionVersion()).isEqualTo(oldVersion + 1);
        // 新密码是新的 BCrypt 哈希：不是明文，也不等于旧哈希
        assertThat(stored.getPasswordHash()).isNotEqualTo(oldHash)
                .startsWith("$2")
                .doesNotContain("loom654321");
        assertThat(service.passwordMatches(stored, "loom123456")).isFalse();
        assertThat(service.passwordMatches(stored, "loom654321")).isTrue();
    }

    @Test
    @DisplayName("★ 没有密码哈希的账号永远匹配失败：'两边都空'不能被当成密码正确")
    void passwordMatchesFailsWithoutHash() {
        User user = service.create("lin@loom.local", "loom123456", "林知夏", null, 2);
        user.setPasswordHash(null);

        assertThat(service.passwordMatches(user, "loom123456")).isFalse();
        assertThat(service.passwordMatches(user, "")).isFalse();
        assertThat(service.passwordMatches(user, null)).isFalse();
    }

    @Test
    @DisplayName("★ 长度在服务层再判一次：绕过 DTO 直接调也写不进 9 位密码")
    void setPasswordRejectsTooShort() {
        User user = service.create("lin@loom.local", "loom123456", "林知夏", null, 2);

        assertThatThrownBy(() -> service.setPassword(user.getId(), "123456789"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.PARAM_INVALID);

        // 一个字节都没写：哈希与版本号都还是原样
        User stored = userMapper.selectById(user.getId());
        assertThat(stored.getPasswordHash()).isEqualTo(user.getPasswordHash());
        assertThat(stored.getSessionVersion()).isZero();
    }

    @Test
    @DisplayName("管理员角色可以显式指定")
    void canCreateAdmin() {
        User admin = service.create("admin@loom.local", "loom123456", "站长", Role.ADMIN, 2);

        assertThat(admin.isAdmin()).isTrue();
        assertThat(admin.getRole()).isEqualTo(Role.ADMIN);
    }

    @Test
    @DisplayName("★ firstAdmin：库里最早的管理员就是平台模型的归属人")
    void firstAdminIsEarliestAdmin() {
        assertThat(service.firstAdmin()).isEmpty();

        User user = service.create("u@loom.local", "loom123456", "普通用户", Role.USER, 2);
        User first = service.create("admin1@loom.local", "loom123456", "管理员一", Role.ADMIN, 2);
        service.create("admin2@loom.local", "loom123456", "管理员二", Role.ADMIN, 2);

        assertThat(service.firstAdmin()).get()
                .extracting(User::getId).isEqualTo(first.getId());
        assertThat(service.firstAdmin()).get()
                .extracting(User::getId).isNotEqualTo(user.getId());
    }

    /**
     * 迁移前的 {@code survivesRestart} 断言"新建一个仓储实例还能读回来"。
     * <p>换到数据库后这件事天然成立（Service 没有内存状态），所以改成断言
     * <b>重新查库</b>能拿回每一列的值 —— 顺带覆盖了
     * {@code DATETIME(3)} ↔ {@code Instant}、枚举、TINYINT 的读写往返。
     */
    @Test
    @DisplayName("写入后能从库里重新读回（Service 没有内存状态）")
    void survivesRestart() {
        User created = service.create("lin@loom.local", "loom123456", "林知夏", null, 2);

        assertThat(userMapper.selectList(null)).hasSize(1);

        User reloaded = userMapper.selectById(created.getId());
        assertThat(reloaded.getEmail()).isEqualTo("lin@loom.local");
        assertThat(reloaded.getNickname()).isEqualTo("林知夏");
        assertThat(reloaded.getUsername()).isEqualTo("lin");
        assertThat(reloaded.getRole()).isEqualTo(Role.USER);
        assertThat(reloaded.getSiteLimit()).isEqualTo(2);
        assertThat(reloaded.isSuspended()).isFalse();
        // DATETIME(3) 只有毫秒精度，Java 侧的 Instant 是纳秒 → 允许 1ms 内的偏差
        assertThat(reloaded.getCreatedAt())
                .isCloseTo(created.getCreatedAt(), within(1, ChronoUnit.MILLIS));
    }

    // ------------------------------------------------------------ 额度（覆盖值）

    /**
     * {@code users.quota_limit} 是<b>上限</b>而不是余额：
     * 这一列只回答"这个用户每个平台模型能用多少"，已用量永远在 {@code model_usage}。
     * 所以这里要盯住两件事：写进去能读回来、{@code null} 真的能落成 SQL NULL
     * （"恢复跟随全局默认"就是靠这个 {@code null} 表达的）。
     */
    @Test
    @DisplayName("★ 额度覆盖值：写入 / 读回，再置 null 恢复「跟随全局默认」")
    void setQuotaLimitStoresAndClears() {
        User user = service.create("lin@loom.local", "loom123456", "林知夏", null, 2);
        // 新建的用户没有任何覆盖值：额度走全局默认
        assertThat(user.getQuotaLimit()).isNull();
        assertThat(userMapper.selectById(user.getId()).getQuotaLimit()).isNull();

        service.setQuotaLimit(user.getId(), 2_000_000L);
        assertThat(userMapper.selectById(user.getId()).getQuotaLimit()).isEqualTo(2_000_000L);

        // 改额度不碰会话版本：不是凭据，也不该把人踢下线
        assertThat(userMapper.selectById(user.getId()).getSessionVersion()).isZero();

        service.setQuotaLimit(user.getId(), null);
        assertThat(userMapper.selectById(user.getId()).getQuotaLimit()).isNull();
    }
}
