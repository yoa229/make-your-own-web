package com.loom.user.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.IdGen;
import com.loom.user.dto.UserDtos;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.security.SessionVersionFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 注册、登录、登出、当前用户。
 * <p>
 * 会话存 {@code HttpSession}，登录时必须显式 {@code saveContext}（Security 配置了
 * {@code requireExplicitSave}）。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /** 魔法链接有效期 */
    private static final Duration MAGIC_LINK_TTL = Duration.ofMinutes(15);

    private final UserService users;
    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository contextRepository;
    private final SettingsService settings;

    /** 一次性登录 token；只在内存里，重启即失效 */
    private final Map<String, MagicToken> magicTokens = new ConcurrentHashMap<>();

    public AuthService(
            UserService users,
            AuthenticationManager authenticationManager,
            SecurityContextRepository contextRepository,
            SettingsService settings
    ) {
        this.users = users;
        this.authenticationManager = authenticationManager;
        this.contextRepository = contextRepository;
        this.settings = settings;
    }

    // ------------------------------------------------------------ 注册 / 登录

    /**
     * 自助注册。
     *
     * <p><b>先看开关</b>：{@code registration.enabled}（默认 {@code false}）关闭时直接拒绝，
     * 账号一律由管理员通过 {@code POST /api/admin/users} 创建。接口<b>不删</b>——
     * 打开这一项就能立刻恢复自助注册，前端也不需要换路径。
     *
     * @throws BizException {@link ErrorCode#REGISTRATION_CLOSED} 自助注册被管理员关掉了
     */
    public UserDtos.UserView register(
            UserDtos.RegisterRequest request, HttpServletRequest http, HttpServletResponse response
    ) {
        if (!settings.booleanValue(AppSetting.REGISTRATION_ENABLED)) {
            throw new BizException(ErrorCode.REGISTRATION_CLOSED);
        }
        // 站点上限来自可调设置项（app_settings 的 default-site-limit），不在代码里硬编码
        User user = users.create(request.email(), request.password(), request.nickname(),
                Role.USER, settings.intValue(AppSetting.DEFAULT_SITE_LIMIT));
        authenticate(user, http, response);
        log.info("[user] 新用户注册 {}", user.getEmail());
        return users.toView(user);
    }

    public UserDtos.UserView login(
            UserDtos.LoginRequest request, HttpServletRequest http, HttpServletResponse response
    ) {
        String email = UserService.normalize(request.email());
        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(email, request.password()));
        } catch (BadCredentialsException e) {
            throw new BizException(ErrorCode.BAD_CREDENTIALS);
        } catch (DisabledException e) {
            throw new BizException(ErrorCode.ACCOUNT_SUSPENDED);
        }
        saveContext(authentication, http, response);
        User user = users.byEmail(email)
                .orElseThrow(() -> new BizException(ErrorCode.BAD_CREDENTIALS));
        return users.toView(user);
    }

    /**
     * 直接以某个用户身份登录（演示账号、魔法链接复用这条路径）。
     */
    public UserDtos.UserView loginAs(User user, HttpServletRequest http, HttpServletResponse response) {
        if (user.isSuspended()) {
            throw new BizException(ErrorCode.ACCOUNT_SUSPENDED);
        }
        authenticate(user, http, response);
        return users.toView(user);
    }

    public void logout(HttpServletRequest http, HttpServletResponse response) {
        SecurityContextHolder.clearContext();
        contextRepository.saveContext(SecurityContextHolder.createEmptyContext(), http, response);
        var session = http.getSession(false);
        if (session != null) {
            session.invalidate();
        }
    }

    // ------------------------------------------------------------ 改密码

    /**
     * 用户改<b>自己</b>的密码（{@code POST /api/auth/password}）。
     *
     * <p>顺序不能换，每一步挡的都是不同的事：
     * <ol>
     *   <li><b>先验当前密码</b>：光有会话不算本人 —— 一台没锁屏的电脑、
     *       一个被借走的标签页都带着会话。不验旧密码就等于"谁坐下谁能改"。</li>
     *   <li><b>再拒"新密码 == 当前密码"</b>：否则用户以为改了，实际旧密码照样能用，
     *       而其他会话已经被踢下线 —— 一次"看起来成功了"的非操作。</li>
     *   <li><b>最后才写库</b>（{@link UserService#setPassword}：重哈希 + 递增会话版本）。</li>
     * </ol>
     *
     * <h3>为什么"踢别人但不踢自己"</h3>
     * {@code sessionVersion + 1} 会让该用户<b>所有</b>会话在下一个请求时失效
     * （{@code SessionVersionFilter} 拿 session 里的版本号与库里的比对）。
     * 这正是"改了密码，别的设备必须掉线"要的效果，但当前这个会话不该被自己的操作踢掉：
     * 所以紧接着把<b>新的</b>版本号写回当前 session。此后：
     * <ul>
     *   <li>当前会话：session 里是新值，库里也是新值 → 通过；</li>
     *   <li>其他会话：session 里还是旧值，库里已经是新值 → 401，需要重新登录。</li>
     * </ul>
     * 不广播、不需要 Redis，下一个请求就见分晓。
     *
     * <p><b>不落 {@code audit_logs}</b>：那是管理员动作的账本（谁动了别人的账号）。
     * 用户改自己的密码是同一条约定里的另一半 —— 按本模块的惯例记一行应用日志
     * （{@code [user] ...}），不带任何密码内容。
     *
     * @throws BizException {@link ErrorCode#CURRENT_PASSWORD_WRONG} 当前密码不对
     * @throws BizException {@link ErrorCode#PARAM_INVALID} 新旧密码相同
     */
    public void changePassword(UserDtos.ChangePasswordRequest body, HttpServletRequest http) {
        User user = requireCurrent();
        if (!users.passwordMatches(user, body.currentPassword())) {
            throw new BizException(ErrorCode.CURRENT_PASSWORD_WRONG);
        }
        if (users.passwordMatches(user, body.newPassword())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "新密码不能与当前密码相同");
        }
        User updated = users.setPassword(user.getId(), body.newPassword());
        // 只续自己：其他会话里存的还是旧版本号，它们的下一个请求会被判 401
        http.getSession(true).setAttribute(
                SessionVersionFilter.SESSION_VERSION_ATTR, updated.getSessionVersion());
        log.info("[user] {} 修改了自己的密码，其他会话已失效", user.getEmail());
    }

    // ------------------------------------------------------------ 魔法链接

    /**
     * 签发一次性登录链接。
     *
     * <p>token 存在内存里，<b>15 分钟过期、用完即弃</b>；重启即失效、多实例不共享。
     * 本项目不发邮件，直接把链接返回给前端（开发态便利）。
     */
    public String issueMagicLink(String email) {
        String normalized = UserService.normalize(email);
        users.byEmail(normalized)
                .orElseThrow(() -> new BizException(ErrorCode.USER_NOT_FOUND, "没有找到这个邮箱"));
        String token = IdGen.randomHex(32);
        magicTokens.put(token, new MagicToken(normalized, Instant.now().plus(MAGIC_LINK_TTL)));
        log.info("[user] 已为 {} 签发魔法链接", normalized);
        return "/magic?token=" + token;
    }

    public UserDtos.UserView consumeMagicLink(
            String token, HttpServletRequest http, HttpServletResponse response
    ) {
        MagicToken magic = token == null ? null : magicTokens.remove(token);
        if (magic == null || magic.expiresAt().isBefore(Instant.now())) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "链接已失效，请重新获取");
        }
        User user = users.byEmail(magic.email())
                .orElseThrow(() -> new BizException(ErrorCode.USER_NOT_FOUND));
        return loginAs(user, http, response);
    }

    /** 定期清理过期 token，避免内存无限增长 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 600_000)
    void purgeExpiredMagicTokens() {
        Instant now = Instant.now();
        magicTokens.entrySet().removeIf(entry -> entry.getValue().expiresAt().isBefore(now));
    }

    private record MagicToken(String email, Instant expiresAt) {
    }

    // ------------------------------------------------------------ 当前用户

    public Optional<User> current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return Optional.empty();
        }
        return users.byEmail(authentication.getName());
    }

    public User requireCurrent() {
        User user = current().orElseThrow(() -> new BizException(ErrorCode.UNAUTHORIZED));
        if (user.isSuspended()) {
            throw new BizException(ErrorCode.ACCOUNT_SUSPENDED);
        }
        return user;
    }

    public boolean isAdmin() {
        return current().map(User::isAdmin).orElse(false);
    }

    // ------------------------------------------------------------ 内部

    private void authenticate(User user, HttpServletRequest http, HttpServletResponse response) {
        UserDetails principal = new org.springframework.security.core.userdetails.User(
                user.getEmail(),
                user.getPasswordHash() == null ? "{noop}!" : user.getPasswordHash(),
                !user.isSuspended(),
                true, true, true,
                List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name()))
        );
        Authentication authentication = new UsernamePasswordAuthenticationToken(
                principal, null, principal.getAuthorities());
        saveContext(authentication, http, response);
    }

    private void saveContext(
            Authentication authentication, HttpServletRequest http, HttpServletResponse response
    ) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        contextRepository.saveContext(context, http, response);

        // 把当前会话版本写进 session，供 SessionVersionFilter 比对
        users.byEmail(authentication.getName()).ifPresent(user ->
                http.getSession(true).setAttribute(
                        SessionVersionFilter.SESSION_VERSION_ATTR, user.getSessionVersion()));
    }
}
