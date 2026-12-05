package com.loom.config;

import com.loom.agent.model.ModelDef;
import com.loom.agent.service.CatalogService;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 首次启动时创建一个演示管理员，方便开箱即用；顺带把平台模型的归属补齐。
 *
 * <p>演示账号只在<b>用户表为空</b>时创建，并且可以用 {@code loom.demo-seed=false} 关掉。
 * 真实部署务必关闭，否则等于内置了一组默认凭据。
 *
 * <p>账号信息来自 {@link DemoAccountProperties}，前端也从同一个来源取（{@code GET /api/public/demo}），
 * 所以改配置就能同时改掉登录页的提示。站点上限来自设置项
 * {@code default-site-limit}（{@code app_settings} 表），不在这里硬编码。
 *
 * <h3>平台模型的归属人</h3>
 * {@code category='system'} 的模型必须有 owner（记管理员 id，不再用 NULL 表示"平台"）。
 * 但内置种子的写入时机早于本类的 {@code run()}（目录第一次被读到时就会补种子），
 * 所以这里在管理员就绪后再做一次幂等修复：{@link CatalogService#claimPlatformModels}。
 * 两个方向都成立 —— 种子先写就先修复，管理员先建则种子直接写对。
 */
@Component
public class DemoDataInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoDataInitializer.class);

    private final UserService users;
    private final CatalogService catalog;
    private final DemoAccountProperties demo;
    private final SettingsService settings;

    public DemoDataInitializer(
            UserService users, CatalogService catalog,
            DemoAccountProperties demo, SettingsService settings
    ) {
        this.users = users;
        this.catalog = catalog;
        this.demo = demo;
        this.settings = settings;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (demo.demoSeed() && users.count() == 0) {
            User admin = users.create(demo.demoEmail(), demo.demoPassword(),
                    demo.demoDisplayName(), Role.ADMIN,
                    settings.intValue(AppSetting.DEFAULT_SITE_LIMIT));
            log.warn("""

                    [boot] 已创建演示管理员（仅当用户表为空时执行一次）
                           邮箱: {}
                           密码: {}
                           生产部署请设置 loom.demo-seed=false 并改掉这个账号
                    """, admin.getEmail(), demo.demoPassword());
        }

        // 平台模型归属人 = 库里最早的管理员（幂等；没有管理员或没有无主模型时什么都不做）。
        // 这里刻意不主动 seedMissing：种子仍然在第一次读目录时补，只是补的时候
        // 管理员已经在库里了，owner_id 直接写对。本方法只负责把"早于管理员写入"的行补回来。
        Optional<User> admin = users.firstAdmin();
        if (admin.isPresent()) {
            int claimed = catalog.claimPlatformModels(admin.get().getId());
            if (claimed > 0) {
                log.info("[boot] 已把 {} 个 {} 模型归属到管理员 {}",
                        claimed, ModelDef.CATEGORY_SYSTEM, admin.get().getEmail());
            }
        }
    }
}
