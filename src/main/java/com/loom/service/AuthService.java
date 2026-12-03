package com.loom.service;

import com.loom.config.LoomProperties;
import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.repo.UserAccountRepository;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class AuthService {
    private final UserAccountRepository users;
    private final PasswordEncoder encoder;
    private final AuthenticationManager authenticationManager;
    private final SecurityContextRepository contextRepository;
    private final LoomProperties properties;
    private final Map<String, MagicToken> magicTokens = new ConcurrentHashMap<>();

    public AuthService(
            UserAccountRepository users,
            PasswordEncoder encoder,
            AuthenticationManager authenticationManager,
            SecurityContextRepository contextRepository,
            LoomProperties properties
    ) {
        this.users = users;
        this.encoder = encoder;
        this.authenticationManager = authenticationManager;
        this.contextRepository = contextRepository;
        this.properties = properties;
    }

    @Transactional
    public Dtos.UserView register(String email, String password, String name, HttpServletRequest request, HttpServletResponse response) {
        String normalized = email.trim().toLowerCase();
        if (users.existsByEmailIgnoreCase(normalized)) {
            throw new IllegalArgumentException("这个邮箱已经注册过了");
        }
        UserAccount user = new UserAccount();
        user.setId("u_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        user.setEmail(normalized);
        user.setPasswordHash(encoder.encode(password));
        user.setName(name.trim());
        user.setHandle(normalized.substring(0, normalized.indexOf('@')).replaceAll("[^a-zA-Z0-9_]", ""));
        user.setInitial(user.getName().substring(0, 1).toUpperCase());
        user.setRole(UserAccount.Role.USER);
        users.save(user);
        authenticate(user, request, response);
        return toView(user);
    }

    public Dtos.UserView login(String email, String password, HttpServletRequest request, HttpServletResponse response) {
        Authentication auth = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(email.trim().toLowerCase(), password));
        save(auth, request, response);
        return toView(users.findByEmailIgnoreCase(email.trim()).orElseThrow());
    }

    public Dtos.UserView demo(HttpServletRequest request, HttpServletResponse response) {
        UserAccount user = users.findByEmailIgnoreCase(properties.demoEmail())
                .orElseThrow(() -> new IllegalStateException("演示账号不存在"));
        authenticate(user, request, response);
        return toView(user);
    }

    @Transactional(readOnly = true)
    public Dtos.UserView current(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        return users.findByEmailIgnoreCase(authentication.getName())
                .map(this::toView)
                .orElse(null);
    }

    public Dtos.UserView requireUser(Authentication authentication) {
        Dtos.UserView view = current(authentication);
        if (view == null) {
            throw new IllegalStateException("未登录");
        }
        return view;
    }

    public UserAccount requireAccount(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new IllegalStateException("未登录");
        }
        UserAccount user = users.findByEmailIgnoreCase(authentication.getName())
                .orElseThrow(() -> new IllegalStateException("账号不存在"));
        if (user.isSuspended()) {
            throw new IllegalStateException("账号已被暂停");
        }
        return user;
    }

    public void logout(HttpServletRequest request, HttpServletResponse response) {
        SecurityContextHolder.clearContext();
        contextRepository.saveContext(SecurityContextHolder.createEmptyContext(), request, response);
        if (request.getSession(false) != null) {
            request.getSession(false).invalidate();
        }
    }

    public String issueMagicLink(String email) {
        String normalized = email.trim().toLowerCase();
        users.findByEmailIgnoreCase(normalized)
                .orElseThrow(() -> new IllegalArgumentException("没有找到这个邮箱"));
        String token = UUID.randomUUID().toString().replace("-", "");
        magicTokens.put(token, new MagicToken(normalized, Instant.now().plusSeconds(900)));
        return "/magic?token=" + token;
    }

    public Dtos.UserView consumeMagicLink(String token, HttpServletRequest request, HttpServletResponse response) {
        MagicToken magic = magicTokens.remove(token);
        if (magic == null || magic.expiresAt().isBefore(Instant.now())) {
            throw new IllegalArgumentException("链接已失效，请重新获取");
        }
        UserAccount user = users.findByEmailIgnoreCase(magic.email())
                .orElseThrow(() -> new IllegalArgumentException("账号不存在"));
        authenticate(user, request, response);
        return toView(user);
    }

    public void authenticate(UserAccount user, HttpServletRequest request, HttpServletResponse response) {
        var principal = new User(
                user.getEmail(),
                user.getPasswordHash() == null ? "{noop}!" : user.getPasswordHash(),
                !user.isSuspended(),
                true, true, true,
                List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name()))
        );
        Authentication auth = new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
        save(auth, request, response);
    }

    private void save(Authentication auth, HttpServletRequest request, HttpServletResponse response) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        contextRepository.saveContext(context, request, response);
        users.findByEmailIgnoreCase(auth.getName()).ifPresent(user ->
                request.getSession(true).setAttribute(com.loom.config.SessionVersionFilter.ATTR, user.getSessionVersion()));
    }

    public Dtos.UserView toView(UserAccount user) {
        return new Dtos.UserView(
                user.getId(), user.getName(), user.getHandle(), user.getInitial(),
                user.getEmail(), user.getRole().name(), user.getSiteLimit()
        );
    }

    private record MagicToken(String email, Instant expiresAt) {}
}
