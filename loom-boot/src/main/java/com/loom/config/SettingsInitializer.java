package com.loom.config;

import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动时把 {@code app_settings} 的缺项补齐。
 *
 * <p>必须跑在 {@link DemoDataInitializer} 之前：演示管理员要用
 * {@code default-site-limit} 决定站点上限。即便顺序变了也不会错 ——
 * {@link SettingsService} 的读路径在缓存装载时会顺手补种（与引擎/模型目录同一套自愈语义），
 * 本类只是把"启动就把表填好"变成确定的事，省得第一读者去承担写入。
 *
 * <p><b>只补缺、不覆盖</b>：管理员在后台改过的值不会因为重启被冲回默认值。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SettingsInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SettingsInitializer.class);

    private final SettingsService settings;

    public SettingsInitializer(SettingsService settings) {
        this.settings = settings;
    }

    @Override
    public void run(ApplicationArguments args) {
        int seeded = settings.seedMissing();
        log.info("[boot] 可调设置项就绪：{} 项已登记，本次补种 {} 项", AppSetting.values().length, seeded);
    }
}
