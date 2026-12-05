package com.loom.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 演示账号配置 —— 同时也是<b>生产首启时唯一的管理员来源</b>，请按这个前提读。
 *
 * <h3>这三个环境变量决定"第一个管理员是谁"</h3>
 * <ul>
 *   <li>{@code LOOM_DEMO_SEED} → {@link #demoSeed()}：要不要在<b>用户表为空</b>时
 *       创建这个账号（默认 {@code true}）；</li>
 *   <li>{@code LOOM_DEMO_EMAIL} → {@link #demoEmail()}：这个管理员的登录邮箱；</li>
 *   <li>{@code LOOM_DEMO_PASSWORD} → {@link #demoPassword()}：它的初始密码。</li>
 * </ul>
 * 名字里的 "demo" 是历史包袱（早先真的只是个演示账号）。现在它的实际角色是
 * 「{@link DemoDataInitializer} 在空库上播下的那个 {@code ROLE_ADMIN}」——
 * 自助注册默认关闭（{@code registration.enabled=false}），所以在生产里
 * <b>没有它就没有管理员</b>。
 *
 * <h3>⚠ 坑：{@code LOOM_DEMO_SEED=false} 不等于"更安全"</h3>
 * 关掉种子之后<b>一个账号都不会被创建</b>。空的用户表意味着：
 * <ul>
 *   <li>没有人能登录 —— 包括你自己；</li>
 *   <li>后台进不去，也就没法用 {@code POST /api/admin/users} 开第一个号（要先登录）；</li>
 *   <li>自助注册默认关着，前端也没有注册入口；</li>
 *   <li>唯一出路是手工往 {@code users} 表里写一行（连同 BCrypt 哈希），
 *       或者临时把 {@code LOOM_DEMO_SEED} 打开重启一次。</li>
 * </ul>
 * 所以<b>生产首启的正确姿势不是"关掉种子"，而是"把种子换成自己的"</b>：
 * <pre>
 *   LOOM_DEMO_SEED=true                  # 首启必须为 true，否则没有管理员
 *   LOOM_DEMO_EMAIL=you@your-domain.com  # 你自己的邮箱
 *   LOOM_DEMO_PASSWORD=&lt;一个强密码&gt;     # 至少 10 位（10-100）
 * </pre>
 * 部署说明里的推荐语义也是这一条：<b>用 {@code LOOM_DEMO_EMAIL} /
 * {@code LOOM_DEMO_PASSWORD} 指定首个管理员，首次登录后立刻在设置页改掉密码</b>
 * （{@code POST /api/auth/password}，改完其他会话失效、当前会话保留）。
 *
 * <p>种子只在<b>用户表为空</b>时执行一次（{@code DemoDataInitializer}），
 * 之后再改这些环境变量不会改掉已经存在的账号 —— 那时密码只能靠改密码接口来换。
 *
 * <h3>关于 {@code GET /api/public/demo}（已删除）</h3>
 * 那个接口曾经把 {@link #demoPassword()} <b>原样</b>吐给任何未登录的访客 —— 而种子账号就是
 * 管理员，等于公开管理员凭据。登录页不再展示它之后接口也一并删除了：
 * 这些属性现在<b>只用于播种</b>，不再有任何对外出口。
 */
@ConfigurationProperties(prefix = "loom")
public record DemoAccountProperties(
        @DefaultValue("true") boolean demoSeed,
        @DefaultValue("lin@loom.local") String demoEmail,
        @DefaultValue("loom1234") String demoPassword,
        @DefaultValue("林知夏") String demoDisplayName
) {
}
