package com.loom.config;

import com.loom.admin.service.AdminService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动时核查<b>发布漂移</b>：库里是 {@code PUBLISHED} 的站点，磁盘上是否真有产物。
 *
 * <h3>为什么这件事得在启动时做一次</h3>
 * 站点状态在 MySQL（{@code sites.status = 'PUBLISHED'}），产物在磁盘
 * （{@code {data}/deploy/s/{slug}/index.html}），两者之间没有任何事务保证：
 * <ul>
 *   <li>排查问题时手工删过 {@code deploy/s/} 里的目录；</li>
 *   <li>换机器 / 从备份恢复，只恢复了数据库，没恢复产物目录；</li>
 *   <li>卷挂了但挂错了一层，目录在、文件不在。</li>
 * </ul>
 * 这时站点中心里它还是"已公开"，用户点进去是 404/403 —— 如果没人主动说，
 * 平台自己永远发现不了。启动时扫一遍是成本最低的发现手段。
 *
 * <p><b>只报告，不自动修复</b>：自动重新发布要重读站点工作区，很可能把用户
 * 还没准备好的新内容推上线（一次"自动修复"变成一次内容事故）。这里只打
 * WARN（每条一个），运维据此决定重新发布还是下线。
 *
 * <p>{@code @Order(LOWEST_PRECEDENCE)}：跑在 {@link SettingsInitializer} /
 * {@link DemoDataInitializer} 之后 —— 用户表与设置项都就绪了再核查数据库。
 * 这里<b>不改任何状态</b>，顺序其实不影响正确性，只是让日志顺序符合直觉。
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class PublicationDriftInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PublicationDriftInitializer.class);

    private final AdminService admin;

    public PublicationDriftInitializer(AdminService admin) {
        this.admin = admin;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<AdminService.PublishedDrift> drifted = admin.auditPublishedDrift();
        if (drifted.isEmpty()) {
            log.info("[boot] 发布产物核查通过：PUBLISHED 站点的 deploy/s/<slug>/index.html 都存在");
            return;
        }
        // 每条漂移已经在 AdminService 里单独 WARN 过（带站点与原因），这里只留一行汇总
        log.warn("[boot] 发布产物核查发现 {} 个 PUBLISHED 站点在磁盘上没有产物；"
                + "不会自动修复，请人工确认后重新发布或下线（详见上面的逐条 WARN）", drifted.size());
    }
}
