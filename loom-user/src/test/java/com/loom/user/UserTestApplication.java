package com.loom.user;

import com.loom.common.config.LoomProperties;
import com.loom.common.workspace.WorkspaceStore;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * 测试用启动类 —— 让 {@code loom-user} 的测试能起一个<b>真实的 Spring 上下文</b>，
 * 从而注入真实仓储 + 真实 Service + 真实 MySQL。
 *
 * <p>为什么需要它：{@code loom-boot} 的 {@code LoomApplication} 在
 * {@code com.loom} 包下，会把<b>所有</b>模块（含 agent / deploy / site）一起拉起来；
 * 单模块测试不该依赖别的模块。这个类只扫描 {@code com.loom.user}。
 *
 * <p>为什么还要手写几个 {@code @Bean}：{@code com.loom.config.SecurityConfig}
 * 和 {@code com.loom.common.*} 不在 {@code com.loom.user} 包下，扫不到。
 * 这里只补测试真正需要的、并且与生产装配<strong>行为等价</strong>的那几个
 * （密码编码器、认证管理器、会话上下文仓库、数据目录）。
 *
 * <p>生产环境不需要 {@code @MapperScan}：{@code LoomApplication} 在 {@code com.loom}
 * 包下，MyBatis-Plus 的自动扫描会把 {@code @Mapper} 接口全都注册上。
 */
@SpringBootApplication(scanBasePackages = {"com.loom.user", "com.loom.common.settings"})
@MapperScan({"com.loom.user.repository", "com.loom.common.settings"})
@EnableConfigurationProperties(LoomProperties.class)
public class UserTestApplication {

    /** 测试用低强度 BCrypt：强度 4 而不是生产的 12，快一个数量级 */
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(4);
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    /** 与 {@code SecurityConfig} 里的写法一致 */
    @Bean
    AuthenticationManager authenticationManager(AuthenticationConfiguration configuration)
            throws Exception {
        return configuration.getAuthenticationManager();
    }

    @Bean
    WorkspaceStore workspaceStore(LoomProperties properties) {
        return new WorkspaceStore(properties);
    }
}
