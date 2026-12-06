package com.loom.agent.service;

import com.loom.agent.model.ModelDef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 把<b>旧种子里写错的</b> {@code models.supports_vision} 升级成正确的值。
 *
 * <h3>为什么只改种子不够</h3>
 * 目录的种子语义是"只补缺、不覆盖"（见 {@link CatalogService}）：库里已经有
 * {@code deepseek-flash} 这一行，重启也不会把 {@code supports_vision} 从 0 换成 1。
 * 于是<b>已经部署过的环境</b>会一直停在"明明支持识图，界面却说它不支持"：
 * 上传按钮永远置灰、用户的图片永远发不出去 —— 而新装的库一切正常。
 * 这种"只有老库有问题"的缺陷，光靠改种子修不掉。
 *
 * <h3>为什么敢改库里的值：判定条件写得极窄</h3>
 * 一条 UPDATE 同时要求<b>四个条件</b>，只要有一条不成立就一个字节都不碰：
 * <ol>
 *   <li>{@code category = 'system'} —— 只碰平台模型；用户自建的模型、以及同名的手工模型
 *       与他无关，改了就是在替别人做决定；</li>
 *   <li>{@code id = <种子 id>} —— 逐字相等；</li>
 *   <li>{@code name = <种子名>} —— <b>逐字相等</b>。这是"管理员有没有动过这一行"的判据：
 *       他在后台改了显示名，说明这一行是<b>他在维护</b>，那他对
 *       {@code supports_vision} 的判断就该被尊重，哪怕他填的是 0；</li>
 *   <li>{@code supports_vision = 0} —— 已经是 1 的不重复改（幂等，重启多少次都一样）。</li>
 * </ol>
 * 换句话说：<b>只改"看起来从来没被人碰过的那几行"</b>。这与
 * {@link HarnessSandboxCommandMigration} 的"命令逐字等于旧默认值才升级"、
 * 以及 {@code EnginesKindCommandMigration} 的"只动从来没被配置过的行"是同一种谨慎。
 *
 * <h3>为什么只往 1 改，不往 0 改</h3>
 * 升级目标一律取自 {@link CatalogService#defaultModels()} 里 {@code vision = true} 的那几条。
 * 反过来（把某个模型的 1 改回 0）不做：那等于<b>替管理员收回一个已经给出的能力</b>，
 * 而且做不到"只改被我们写错的那一次"。今天种子里 {@code deepseek-v4-pro} 是
 * {@code false}（官方未开放识图），它<b>不在</b>升级清单里，因此这里也不会碰它。
 */
@Component
@DependsOnDatabaseInitialization
public class ModelVisionFlagMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ModelVisionFlagMigration.class);

    private final JdbcTemplate jdbc;

    public ModelVisionFlagMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<ModelDef> seeds = CatalogService.defaultModels();
        for (ModelDef seed : seeds) {
            if (!seed.isSupportsVision()) {
                // 种子自己就是 false 的（例如 deepseek-v4-pro）：没有"要升级成的值"可言
                continue;
            }
            // 逐字相等才动；NULL 与空串都不匹配 '='，所以"名字被清空了"也算被人动过
            int updated = jdbc.update(
                    "UPDATE models SET supports_vision = 1, updated_at = CURRENT_TIMESTAMP(3) "
                            + "WHERE id = ? AND name = ? AND category = 'system' "
                            + "AND supports_vision = 0",
                    seed.getId(), seed.getName());
            if (updated > 0) {
                log.warn("[agent] 平台模型 {}（{}）的 supports_vision 还是旧种子里的 0，已修正为 1"
                                + "（只改 id 与显示名都与种子逐字相同的行）",
                        seed.getId(), seed.getName());
            }
        }
    }
}
