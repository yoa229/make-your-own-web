package com.loom.deploy;

import com.loom.common.config.LoomProperties;
import com.loom.common.workspace.WorkspaceStore;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 测试用启动类 —— 让 {@code loom-deploy} 的测试能起一个<b>真实的 Spring 上下文</b>，
 * 从而注入真实 Mapper + 真实 MySQL（{@code loom_test}）。
 *
 * <p>本模块不依赖任何业务模块，所以只要扫描 {@code com.loom.deploy}。
 * {@code @MapperScan} / {@code @EnableConfigurationProperties} 都不能省：
 * 生产环境靠 {@code LoomApplication}（在 {@code com.loom} 包下）自动扫 Mapper 与
 * {@code @ConfigurationPropertiesScan}，这里的扫描范围小得多。
 */
@SpringBootApplication(scanBasePackages = {"com.loom.deploy", "com.loom.common.settings"})
@MapperScan({"com.loom.deploy.repository", "com.loom.common.settings"})
@EnableConfigurationProperties(LoomProperties.class)
public class DeployTestApplication {

    @Bean
    WorkspaceStore workspaceStore(LoomProperties properties) {
        return new WorkspaceStore(properties);
    }
}
