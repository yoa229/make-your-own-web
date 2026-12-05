package com.loom.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.common.api.ApiResponse;
import com.loom.common.api.ErrorCode;
import com.loom.user.security.SessionVersionFilter;
import com.loom.user.service.UserService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;

/**
 * 安全装配。
 *
 * <p>认证：HttpSession + HttpOnly Cookie；授权：URL 级 + 各业务模块的对象级归属校验。
 * <p>前端由 Nginx 同源提供（{@code /api} 反代到本服务），所以不需要 CORS。
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    AuthenticationManager authenticationManager(AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            SecurityContextRepository securityContextRepository,
            UserService users,
            ObjectMapper objectMapper
    ) throws Exception {
        CsrfTokenRequestAttributeHandler csrfHandler = new CsrfTokenRequestAttributeHandler();
        csrfHandler.setCsrfRequestAttributeName("_csrf");

        http
                .securityContext(context -> context
                        .securityContextRepository(securityContextRepository)
                        .requireExplicitSave(true))
                .csrf(csrf -> csrf
                        .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                        .csrfTokenRequestHandler(csrfHandler)
                        // 登录类接口在拿到 token 之前就要能调，故豁免 —— 但<b>逐个列出</b>，
                        // 不写 /api/auth/**：那个通配符会把 POST /api/auth/password
                        // （改已登录账号的凭据）也一起豁免掉。新加的认证接口默认
                        // 受 CSRF 保护，是安全的那一侧。
                        .ignoringRequestMatchers(
                                "/api/auth/login", "/api/auth/register", "/api/auth/logout",
                                "/api/auth/magic-link", "/api/auth/magic-link/consume")
                        // /api/public/**：匿名公开接口（网站中心、Nginx mirror 的访问计数），
                        // 没有会话可被 CSRF 借用，豁免不会削弱任何已登录用户的防护
                        .ignoringRequestMatchers("/api/public/**"))
                .authorizeHttpRequests(auth -> auth
                        // 改密码要登录态 —— 必须写在 /api/auth/** 的 permitAll 之前
                        // （同一个 URL 多条规则时先匹配先生效）。服务层还会再
                        // requireCurrent() 一次，URL 级只是第一道。
                        .requestMatchers("/api/auth/password").authenticated()
                        .requestMatchers("/api/auth/**", "/api/public/**", "/error").permitAll()
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, e) ->
                                writeError(response, objectMapper, ErrorCode.UNAUTHORIZED))
                        .accessDeniedHandler((request, response, e) ->
                                writeError(response, objectMapper, ErrorCode.FORBIDDEN)))
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .logout(logout -> logout.disable())
                // 站点预览要用 iframe 嵌在同源页面里
                .headers(headers -> headers.frameOptions(frame -> frame.sameOrigin()))
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                // 强制下线 / 封禁：每个 /api 与 /s 请求比对会话版本
                .addFilterAfter(new SessionVersionFilter(users, objectMapper),
                        SecurityContextHolderFilter.class);

        return http.build();
    }

    private static void writeError(
            HttpServletResponse response, ObjectMapper mapper, ErrorCode errorCode
    ) throws java.io.IOException {
        response.setStatus(errorCode.status().value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        mapper.writeValue(response.getWriter(),
                ApiResponse.fail(errorCode, errorCode.defaultMessage()));
    }
}
