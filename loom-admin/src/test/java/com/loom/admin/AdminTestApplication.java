package com.loom.admin;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.loom.agent.client.ModelProperties;
import com.loom.common.config.LoomProperties;
import com.loom.common.repository.MybatisPaging;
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
 * 测试用启动类 —— 让 {@code loom-admin} 的测试能起一个<b>真实的 Spring 上下文</b>，
 * 从而注入真实 Mapper + 真实 Service + 真实 MySQL（{@code loom_test}）。
 *
 * <p>管理模块是聚合层：{@code admin → site → agent → user}、{@code admin → deploy}，
 * 所以这五个包都要扫描。生产环境靠 {@code LoomApplication}（在 {@code com.loom} 包下）一次搞定。
 */
@SpringBootApplication(scanBasePackages = {
        "com.loom.admin", "com.loom.site", "com.loom.agent", "com.loom.user", "com.loom.deploy",
        "com.loom.common.settings"
})
@MapperScan({
        "com.loom.admin.repository", "com.loom.site.repository", "com.loom.agent.repository",
        "com.loom.user.repository", "com.loom.deploy.repository",
        "com.loom.common.settings"
})
@EnableConfigurationProperties({LoomProperties.class, ModelProperties.class})
public class AdminTestApplication {

    @Bean
    WorkspaceStore workspaceStore(LoomProperties properties) {
        return new WorkspaceStore(properties);
    }

    /**
     * 分页插件：生产由 {@code loom-boot} 的 {@code MybatisPlusConfig} 注册，
     * 但本测试上下文只扫 {@code com.loom.admin / site / agent / user / deploy}，看不到那个类。
     * 不注册的话 {@code selectPage} 会静默忽略分页参数，测试就测不到真实行为。
     */
    @Bean
    MybatisPlusInterceptor mybatisPlusInterceptor() {
        return MybatisPaging.interceptor();
    }

    /** 测试用低强度 BCrypt：强度 4 而不是生产的 12，快一个数量级 */
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(4);
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    AuthenticationManager authenticationManager(AuthenticationConfiguration configuration)
            throws Exception {
        return configuration.getAuthenticationManager();
    }
}
