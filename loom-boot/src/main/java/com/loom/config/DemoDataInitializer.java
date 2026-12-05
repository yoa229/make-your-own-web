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
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 首次启动时播下<b>第一个管理员</b>；顺带把平台模型的归属补齐。
 *
 * <h3>这个类决定了生产环境"谁第一个能登录"</h3>
 * 只在 <b>用户表为空</b>时执行一次，账号来自 {@link DemoAccountProperties}：
 * <ul>
 *   <li>{@code LOOM_DEMO_SEED}（{@code loom.demo-seed}）：要不要播这个种子，默认 {@code true}；</li>
 *   <li>{@code LOOM_DEMO_EMAIL}（{@code loom.demo-email}）：登录邮箱；</li>
 *   <li>{@code LOOM_DEMO_PASSWORD}（{@code loom.demo-password}）：初始密码。</li>
 * </ul>
 * 角色固定是 {@link Role#ADMIN} —— 名字里的 "demo" 是历史包袱，它的真实职责是
 * "空库上的那个管理员"。自助注册默认关闭（{@code registration.enabled=false}），
 * 所以在生产里<b>这是唯一能长出管理员的路径</b>。
 *
 * <h3>⚠ {@code LOOM_DEMO_SEED=false} 的坑：不是"更安全"，而是"没人能登录"</h3>
 * 关掉之后<b>一个账号都不会被创建</b>：用户表是空的 → 登录不了 → 后台进不去 →
 * 连 {@code POST /api/admin/users} 也调不了（它要先登录）。而自助注册默认关着、
 * 登录页也没有注册入口。出路只有两条：手工往 {@code users} 表里写一行（含 BCrypt 哈希），
 * 或者临时把种子打开重启一次。
 *
 * <p>所以生产首启的<b>正确语义</b>是「换成自己的种子」而不是「关掉种子」：
 * <pre>
 *   LOOM_DEMO_SEED=true                  # 首启必须为 true
 *   LOOM_DEMO_EMAIL=you@your-domain.com
 *   LOOM_DEMO_PASSWORD=&lt;强密码，10-100 位&gt;
 * </pre>
 * <b>首次登录后立刻在设置页改密码</b>（{@code POST /api/auth/password}）——
 * 因为初始密码来自环境变量，可能还留在部署脚本 / CI 变量 / 聊天记录里；
 * 改密码会让其他会话失效，所以即使那组初始凭据泄漏也已经没用了。
 *
 * <p>种子只执行一次：用户表非空时整段跳过，之后改环境变量不会改掉已有账号的密码。
 *
 * <h3>平台模型的归属人</h3>
 * {@code category='system'} 的模型必须有 owner（记管理员 id，不再用 NULL 表示"平台"）。
 * 但内置种子的写入时机早于本类的 {@code run()}（目录第一次被读到时就会补种子），
 * 所以这里在管理员就绪后再做一次幂等修复：{@link CatalogService#claimPlatformModels}。
 * 两个方向都成立 —— 种子先写就先修复，管理员先建则种子直接写对。
 *
 * <p>{@code @Order(LOWEST_PRECEDENCE - 100)}：本类要跑在
 * {@code PlatformApiKeyInjection}（它排在 {@code LOWEST_PRECEDENCE}）<b>之前</b> ——
 * 后者配了 {@code LOOM_PLATFORM_API_KEY} 时会补平台模型种子，
 * 那时管理员已经在这里建好了，种子的 {@code owner_id} 就直接写对，
 * 不必等到下一个重启再由 {@code claimPlatformModels} 补齐。
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 100)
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
        long existing = users.count();
        if (existing == 0 && demo.demoSeed()) {
            User admin = users.create(demo.demoEmail(), demo.demoPassword(),
                    demo.demoDisplayName(), Role.ADMIN,
                    settings.intValue(AppSetting.DEFAULT_SITE_LIMIT));
            // 只报"建了谁"：密码来自 LOOM_DEMO_PASSWORD，操作员自己就是那个值的主人，
            // 没有理由再把它抄进日志（生产日志常被收集到中心化存储，抄一遍等于多一个泄漏面）。
            log.warn("""

                    [boot] 已创建首个管理员（仅当用户表为空时执行一次）
                           邮箱: {}
                           密码: 取自 LOOM_DEMO_PASSWORD（未写日志）
                           请立刻登录并在设置页改掉它 —— 改完其他会话会失效
                    """, admin.getEmail());
        } else if (existing == 0) {
            // 空库 + 关掉种子 = 没有任何账号。这不是"更安全"，是"谁也别想登录"，
            // 必须显式喊出来，否则运维会对着一个登录不进去的系统找半天原因。
            log.error("""
                    [boot] 用户表是空的，但 loom.demo-seed=false —— 没有创建任何账号！
                           现在没有任何账号能登录，自助注册也是关闭的。
                           二选一：把 LOOM_DEMO_SEED 设为 true 重启（用 LOOM_DEMO_EMAIL /
                           LOOM_DEMO_PASSWORD 指定首个管理员），或手工往 users 表写一个管理员。
                    """);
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
