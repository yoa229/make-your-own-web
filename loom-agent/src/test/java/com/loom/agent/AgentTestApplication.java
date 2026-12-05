package com.loom.agent;

import com.loom.agent.client.ModelProperties;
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
 * 测试用启动类 —— 让 {@code loom-agent} 的测试能起一个<b>真实的 Spring 上下文</b>，
 * 从而注入真实 Mapper + 真实 Service + 真实 MySQL（{@code loom_test}）。
 *
 * <p>为什么需要它：{@code loom-boot} 的 {@code LoomApplication} 在 {@code com.loom} 包下，
 * 会把所有模块（含 site / admin）一起拉起来；单模块测试不该依赖别的模块。
 * 这个类只扫描 {@code com.loom.agent} 与它真正依赖的 {@code com.loom.user}
 * （{@code KeyCipher}、{@code AuthService}）。
 *
 * <p>为什么要手写几个装配：
 * <ul>
 *   <li>{@code @MapperScan}：生产环境靠 MP 按 {@code LoomApplication} 所在包
 *       （{@code com.loom}）自动扫 {@code @Mapper}，这里扫描范围只有
 *       上述两个包，所以要显式列出 Mapper 所在的包；</li>
 *   <li>{@code @EnableConfigurationProperties}：{@code @ConfigurationPropertiesScan}
 *       在主类上，这里要显式列出；</li>
 *   <li>{@code PasswordEncoder} / {@code SecurityContextRepository} /
 *       {@code AuthenticationManager}：{@code com.loom.config.SecurityConfig} 在 loom-boot 里，
 *       而 {@code com.loom.user} 的控制器与 {@code AuthService} 需要它们。
 *       这里的写法与生产装配<strong>行为等价</strong>（BCrypt 强度 4 而不是 12，只是快一点）。</li>
 * </ul>
 */
@SpringBootApplication(scanBasePackages = {
        "com.loom.agent", "com.loom.user", "com.loom.common.settings"
})
@MapperScan({
        "com.loom.agent.repository", "com.loom.user.repository",
        "com.loom.common.settings"
})
@EnableConfigurationProperties({LoomProperties.class, ModelProperties.class})
public class AgentTestApplication {

    @Bean
    WorkspaceStore workspaceStore(LoomProperties properties) {
        return new WorkspaceStore(properties);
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

    /** 与 {@code SecurityConfig} 里的写法一致 */
    @Bean
    AuthenticationManager authenticationManager(AuthenticationConfiguration configuration)
            throws Exception {
        return configuration.getAuthenticationManager();
    }
}
