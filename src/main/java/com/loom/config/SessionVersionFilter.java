package com.loom.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.domain.UserAccount;
import com.loom.repo.UserAccountRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;

/**
 * Invalidates a login session as soon as the user is suspended, or an admin bumps
 * users.session_version (force logout). Preview iframe requests go through the same
 * filter, so an owner's private preview also stops immediately.
 */
public class SessionVersionFilter extends OncePerRequestFilter {
    public static final String ATTR = "loom.sessionVersion";

    private final UserAccountRepository users;
    private final ObjectMapper mapper;

    public SessionVersionFilter(UserAccountRepository users, ObjectMapper mapper) {
        this.users = users;
        this.mapper = mapper;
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
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                Object expected = session.getAttribute(ATTR);
                UserAccount user = users.findByEmailIgnoreCase(auth.getName()).orElse(null);
                if (user == null || user.isSuspended()
                        || !(expected instanceof Integer version)
                        || version != user.getSessionVersion()) {
                    SecurityContextHolder.clearContext();
                    session.invalidate();
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.setCharacterEncoding("UTF-8");
                    mapper.writeValue(response.getWriter(), Map.of(
                            "error", Map.of("code", "SESSION_REVOKED", "message", "登录状态已失效，请重新登录")
                    ));
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }
}
