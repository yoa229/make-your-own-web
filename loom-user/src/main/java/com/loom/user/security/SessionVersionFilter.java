package com.loom.user.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.common.api.ApiResponse;
import com.loom.common.api.ErrorCode;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 会话版本校验 —— "强制下线"与"封禁"能立刻生效的关键。
 *
 * <p>登录时把 {@code user.sessionVersion} 写进 session 属性；管理员改动账号
 * （封禁 / 强制下线）时把版本号 +1。此后该用户任何请求都会在这里比对失败，
 * 于是不需要广播、不需要 Redis，下一个请求就 401。
 *
 * <p>拦截范围是 {@code /api/**} 与 {@code /s/**}：前者是接口，后者包含站点预览，
 * 所以被下线的用户连自己的私有预览也会立刻断开。
 *
 * <p>本类不带 {@code @Component}：由 loom-boot 的安全装配显式注册到过滤器链里，
 * 保证它在 {@code SecurityContextHolderFilter} 之后执行。
 */
public class SessionVersionFilter extends OncePerRequestFilter {

    /** session 里存放会话版本的属性名 */
    public static final String SESSION_VERSION_ATTR = "loom.sessionVersion";

    private static final Logger log = LoggerFactory.getLogger(SessionVersionFilter.class);

    private final UserService users;
    private final ObjectMapper objectMapper;

    public SessionVersionFilter(UserService users, ObjectMapper objectMapper) {
        this.users = users;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return !uri.startsWith("/api/") && !uri.startsWith("/s/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain
    ) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                Object expected = session.getAttribute(SESSION_VERSION_ATTR);
                User user = users.byEmail(authentication.getName()).orElse(null);
                if (user == null
                        || user.isSuspended()
                        || !(expected instanceof Integer version)
                        || version != user.getSessionVersion()) {
                    SecurityContextHolder.clearContext();
                    session.invalidate();
                    log.info("[user] 会话已失效（封禁或强制下线）user={}", authentication.getName());
                    writeRevoked(response);
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }

    private void writeRevoked(HttpServletResponse response) throws IOException {
        response.setStatus(ErrorCode.SESSION_REVOKED.status().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(),
                ApiResponse.fail(ErrorCode.SESSION_REVOKED, ErrorCode.SESSION_REVOKED.defaultMessage()));
    }
}
