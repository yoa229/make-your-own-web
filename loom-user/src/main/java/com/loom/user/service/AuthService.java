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

    public UserDtos.UserView register(
            UserDtos.RegisterRequest request, HttpServletRequest http, HttpServletResponse response
    ) {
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
