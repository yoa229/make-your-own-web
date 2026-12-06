package com.loom.user.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.util.IdGen;
import com.loom.common.util.Timestamps;
import com.loom.user.dto.UserDtos;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.repository.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 用户的创建、资料、角色与账号状态。
 *
 * <p>持久层只有两层：{@link User} 实体 + {@link UserMapper}。查询直接写在这里
 * （{@code LambdaQueryWrapper}），不再有 {@code UserRepository} 这一层。
 */
@Service
public class UserService {

    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    /**
     * 密码长度规则：<b>全平台唯一的一份</b>。
     *
     * <p>注册（{@code RegisterRequest}）、管理员建用户（{@code CreateUserRequest}）、
     * 自己改密码（{@code ChangePasswordRequest}）、管理员重置密码
     * （{@code ResetPasswordRequest}）四个入口的 {@code @Size} 都直接引用这两个常量 ——
     * 以前 10/100 在两个 DTO 里各写了一遍，多一个改密码入口就多一份"可以试着改改看"的规则。
     */
    public static final int MIN_PASSWORD_LENGTH = 10;
    public static final int MAX_PASSWORD_LENGTH = 100;

    /**
     * 昵称长度上限（去首尾空格之后数）。
     *
     * <p>与 {@code users.nickname VARCHAR(60)} 不是一回事：库里给的是<b>物理</b>余量，
     * 这里是<b>产品规则</b>。注册 / 管理员建用户 / 管理员改资料 / 用户改自己的资料
     * 四处都用这一个常量，不各写一个 40。
     */
    public static final int MAX_NICKNAME_LENGTH = 40;

    /** 注入的是 Mapper，不是 Repository —— 全平台没有 Repository 层了 */
    private final UserMapper users;

    private final PasswordEncoder passwordEncoder;

    public UserService(UserMapper users, PasswordEncoder passwordEncoder) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
    }

    // ------------------------------------------------------------ 查询

    /**
     * 按邮箱查用户，不区分大小写（库里统一存小写）。
     * <p>{@code uk_users_email} 保证唯一，所以 {@code selectOne} 不会抛
     * {@code TooManyResultsException}。
     */
    public Optional<User> byEmail(String email) {
        if (email == null || email.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(users.selectOne(
                new LambdaQueryWrapper<User>().eq(User::getEmail, normalize(email))));
    }

    public Optional<User> byId(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(users.selectById(id));
    }

    public User requireById(String id) {
        return byId(id).orElseThrow(() -> new BizException(ErrorCode.USER_NOT_FOUND));
    }

    /**
     * 库里最早的管理员。
     * <p>平台的"公共资产"（例如 {@code category='system'} 的模型）要有一个归属人，
     * 约定的归属人就是管理员：平台模型的 {@code owner_id} 记创建它的管理员 id，
     * 不再用 NULL 表示"平台"（那是 {@code models.category} 的职责）。
     */
    public Optional<User> firstAdmin() {
        return Optional.ofNullable(users.selectOne(new LambdaQueryWrapper<User>()
                .eq(User::getRole, Role.ADMIN)
                .orderByAsc(User::getCreatedAt)
                .orderByAsc(User::getId)
                .last("LIMIT 1")));
    }

    public List<User> findAll() {
        return List.copyOf(users.selectList(new LambdaQueryWrapper<User>()
                .orderByAsc(User::getCreatedAt)
                .orderByAsc(User::getId)));
    }

    public long count() {
        Long count = users.selectCount(null);
        return count == null ? 0L : count;
    }

    // ------------------------------------------------------------ 写入

    /**
     * 创建用户。邮箱唯一性 + 密码强度由调用方（Bean Validation）与本方法共同保证。
     *
     * <p>{@code @Transactional}：先查重再插入必须落在同一个事务里 —— 两个并发注册
     * 同时通过查重时，还要靠库上的 {@code uk_users_email} 兜底拒绝其中一个。
     */
    @Transactional
    public User create(String email, String rawPassword, String nickname, Role role, int siteLimit) {
        String normalizedEmail = normalize(email);
        if (emailTaken(normalizedEmail, null)) {
            throw new BizException(ErrorCode.EMAIL_TAKEN);
        }
        String trimmedNickname = normalizeNickname(nickname);

        User user = new User();
        user.setId(IdGen.of("u"));
        user.setEmail(normalizedEmail);
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        user.setNickname(trimmedNickname);
        user.setUsername(usernameOf(normalizedEmail));
        user.setInitial(initialOf(trimmedNickname));
        user.setRole(role == null ? Role.USER : role);
        user.setSiteLimit(siteLimit);
        users.insert(user);
        return user;
    }

    public User updateProfile(String userId, String nickname) {
        User user = requireById(userId);
        String trimmed = normalizeNickname(nickname);
        String before = user.getNickname();
        user.setNickname(trimmed);
        user.setInitial(initialOf(trimmed));
        users.updateById(user);
        // 用户改自己的资料不是"管理动作"，所以不落 audit_logs（那是管理员动作的账本），
        // 只按本模块惯例打一条 INFO：昵称不是凭据，写进日志不会多一个泄漏面。
        log.info("[user] {} 改了昵称：{} → {}", user.getEmail(), before, trimmed);
        return user;
    }

    /** 管理员：封禁 / 解封，并使现有会话立刻失效 */
    public User setSuspended(String userId, boolean suspended) {
        User user = requireById(userId);
        user.setSuspended(suspended);
        user.setSessionVersion(user.getSessionVersion() + 1);
        users.updateById(user);
        return user;
    }

    /**
     * 管理员：改某个用户的<b>站点数上限</b>。
     *
     * <p>只写 {@code users.site_limit} 这一列（{@code LambdaUpdateWrapper}），
     * 不整行回写：整行回写会把并发下刚被 {@link #bumpSessionVersion} 改掉的
     * {@code session_version} 覆盖回旧值 —— 那等于把一次"强制下线"撤回了。
     *
     * <p><b>不在这里校验配额与已用数</b>：那是管理端的业务规则（
     * "上限不能低于该用户当前的站点数"），会读站点表；放这里会让用户模块反向依赖站点模块。
     * 上限的取值合法性（0-1000）由请求体校验 + {@code AdminService} 保证。
     */
    public User setSiteLimit(String userId, int siteLimit) {
        User user = requireById(userId);
        users.update(null, new LambdaUpdateWrapper<User>()
                .eq(User::getId, user.getId())
                .set(User::getSiteLimit, siteLimit));
        user.setSiteLimit(siteLimit);
        return user;
    }

    /** 管理员：强制下线（只递增版本号，不动封禁状态） */
    public User bumpSessionVersion(String userId) {
        User user = requireById(userId);
        user.setSessionVersion(user.getSessionVersion() + 1);
        users.updateById(user);
        return user;
    }

    /**
     * 管理员：改某个用户的 <b>token 额度</b>（{@code users.quota_limit}）。
     *
     * <h3>★ 改的是「额度来源」，不是「余额」</h3>
     * 这一列是<b>上限</b>，不是剩余量：已用量永远在 {@code model_usage.tokens_used} 里
     * 累计（只追加的事实账本），"还剩多少"随时可以推出来。
     * 所以"给某个用户加额度"落到这里只是一个 {@code UPDATE users SET quota_limit = ?}，
     * 一行、幂等、不需要把任何账本重算一遍。
     *
     * <p>与 {@link #setSiteLimit} 同一套写法：只更一列（{@code LambdaUpdateWrapper}），
     * 不整行回写 —— 整行回写会把并发下刚被 {@link #bumpSessionVersion} 改掉的
     * {@code session_version} 覆盖回旧值（那等于把一次"强制下线"撤回了）。
     *
     * <p><b>不在这里校验</b>「不能低于已用量」：那要读 {@code model_usage}，
     * 属于管理端的业务规则（见 {@code AdminService#updateUser} /
     * {@code AdminService#grantQuota}），放这里会让用户模块反向依赖 agent 模块。
     *
     * @param quotaLimit {@code null} = 恢复"跟随全局默认"
     */
    public User setQuotaLimit(String userId, Long quotaLimit) {
        User user = requireById(userId);
        users.update(null, new LambdaUpdateWrapper<User>()
                .eq(User::getId, user.getId())
                .set(User::getQuotaLimit, quotaLimit));
        user.setQuotaLimit(quotaLimit);
        return user;
    }

    // ------------------------------------------------------------ 密码

    /**
     * 明文密码是否与库里存的哈希匹配。
     *
     * <p><b>哈希为空的账号永远匹配失败</b>：只用魔法链接登录过的用户
     * （{@link #create} 之外建出来的）{@code password_hash} 可能是空，
     * 此时"两边都是空"绝不能被当成"密码正确"。
     *
     * <p>空明文同样直接 {@code false}：{@code BCryptPasswordEncoder} 对 null 会抛
     * {@link IllegalArgumentException}，而"提交了空密码"是一件事先就能判定的事。
     */
    public boolean passwordMatches(User user, String rawPassword) {
        if (user == null || rawPassword == null || rawPassword.isEmpty()) {
            return false;
        }
        String hash = user.getPasswordHash();
        if (hash == null || hash.isBlank()) {
            return false;
        }
        return passwordEncoder.matches(rawPassword, hash);
    }

    /**
     * 换密码：重新哈希 + <b>递增会话版本号</b>。
     *
     * <p>版本号 +1 是全平台"让现有登录失效"的<b>唯一</b>机制（封禁、强制下线都用它）：
     * 每个 {@code /api/**} 请求都会拿 session 里的版本号与库里的比对
     * （{@code SessionVersionFilter}），所以写库之后，该用户所有会话的下一个请求就是 401。
     *
     * <p>副作用是<b>调用方自己也可能被踢</b>。要保住当前会话，就在调用本方法之后
     * 把返回的 {@code sessionVersion} 写回自己的 session —— 见
     * {@code AuthService#changePassword}。管理员重置别人的密码时不需要这么做
     * （把人踢下线正是目的）。
     *
     * <p>长度在本方法里再判一次（{@link #MIN_PASSWORD_LENGTH} /
     * {@link #MAX_PASSWORD_LENGTH}）：Bean Validation 只保护 HTTP 入口，
     * 服务层是第二条防线，别让"绕过 DTO 直接调 Service"变成一条改坏密码的路。
     *
     * @throws BizException {@link ErrorCode#PARAM_INVALID} 长度不合规
     */
    public User setPassword(String userId, String rawPassword) {
        if (rawPassword == null
                || rawPassword.length() < MIN_PASSWORD_LENGTH
                || rawPassword.length() > MAX_PASSWORD_LENGTH) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "密码长度需在 " + MIN_PASSWORD_LENGTH + "-" + MAX_PASSWORD_LENGTH + " 之间");
        }
        User user = requireById(userId);
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        user.setSessionVersion(user.getSessionVersion() + 1);
        users.updateById(user);
        return user;
    }

    // ------------------------------------------------------------ 视图

    public UserDtos.UserView toView(User user) {
        return new UserDtos.UserView(
                user.getId(),
                user.getEmail(),
                user.getNickname(),
                user.getUsername(),
                user.getInitial(),
                user.getRole().name(),
                user.getSiteLimit(),
                user.isSuspended(),
                // 设置页要显示"注册时间"；UTC 的 ISO-8601，与其它接口的时间字段同一口径
                user.getCreatedAt() == null ? null : user.getCreatedAt().toString()
        );
    }

    // ------------------------------------------------------------ 内部

    /**
     * 昵称的唯一归一化入口：去首尾空格、不能全空白、最长 {@value #MAX_NICKNAME_LENGTH} 字。
     *
     * <p>注册 / 建用户 / 用户改自己的资料 / 管理员改别人的昵称四条路都走这里。
     * DTO 上的 {@code @Size} 只保护 HTTP 入口，服务层是第二条防线 ——
     * 别让"绕过 DTO 直接调 Service"变成一条能把昵称写坏的路。
     *
     * @throws BizException {@link ErrorCode#PARAM_INVALID} 空 / 全空白 / 超长
     */
    static String normalizeNickname(String nickname) {
        String trimmed = nickname == null ? "" : nickname.trim();
        if (trimmed.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "昵称不能为空");
        }
        // 按码点数而不是 UTF-16 长度：emoji 之类不该被算成两个字
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_NICKNAME_LENGTH) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "昵称最长 " + MAX_NICKNAME_LENGTH + " 字");
        }
        return trimmed;
    }

    /** 邮箱唯一性检查；{@code exceptUserId} 非空时把它自己排除掉（改资料场景） */
    private boolean emailTaken(String normalizedEmail, String exceptUserId) {
        LambdaQueryWrapper<User> wrapper = new LambdaQueryWrapper<User>()
                .eq(User::getEmail, normalizedEmail);
        // 注意：`id <> NULL` 恒不成立，会变成"永不冲突"，所以只有确实有值时才能加这个条件
        if (exceptUserId != null && !exceptUserId.isBlank()) {
            wrapper.ne(User::getId, exceptUserId);
        }
        Long count = users.selectCount(wrapper);
        return count != null && count > 0;
    }

    /** 邮箱统一小写存储与查询；登录、注册、魔法链接都必须先过这一道 */
    public static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * 由邮箱前缀生成可读的<b>账号标识</b>（{@code users.username}），空则回落 user。
     * <p>它只是展示用的标签：不做唯一性校验，登录也永远不认它。
     */
    private static String usernameOf(String email) {
        int at = email.indexOf('@');
        String prefix = at > 0 ? email.substring(0, at) : email;
        String username = prefix.replaceAll("[^a-zA-Z0-9_]", "");
        return username.isBlank() ? "user" : username;
    }

    private static String initialOf(String nickname) {
        if (nickname == null || nickname.isBlank()) {
            return "?";
        }
        return nickname.substring(0, 1).toUpperCase(Locale.ROOT);
    }
}
