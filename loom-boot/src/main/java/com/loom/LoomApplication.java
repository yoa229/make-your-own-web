package com.loom;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 织站 / Loom 启动入口。
 *
 * <p>这是一个<b>模块化单体</b>：所有业务模块（user / agent / deploy / site / admin）都是同一进程内的
 * Maven 模块，通过 {@code com.loom.*} 包被组件扫描，最终由本模块聚合启动。
 * 拆模块的目的是划清边界与依赖方向，不是拆服务。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class LoomApplication {

    public static void main(String[] args) {
        SpringApplication.run(LoomApplication.class, args);
    }
}
