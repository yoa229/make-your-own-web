package com.loom.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 演示账号配置。
 *
 * <p>之前种子账号的邮箱和密码写死在 {@link DemoDataInitializer} 里，前端又复制了一份；
 * 现在统一从这里出：后端用它创建账号，前端通过 {@code GET /api/public/demo} 拿到同一份，
 * 双方不再各写一遍。
 *
 * <p>生产环境请把 {@code loom.demo-seed} 设为 false，或者改成自己的账号。
 */
@ConfigurationProperties(prefix = "loom")
public record DemoAccountProperties(
        @DefaultValue("true") boolean demoSeed,
        @DefaultValue("lin@loom.local") String demoEmail,
        @DefaultValue("loom1234") String demoPassword,
        @DefaultValue("林知夏") String demoDisplayName
) {
}
