package com.loom.agent.service;

import com.loom.agent.AgentTestApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 老库升级：{@code models.supports_vision} 里写错的 0 要变成 1，但<b>手改过的行一个字节都不许碰</b>。
 *
 * <p>这条迁移存在的唯一理由：目录的种子语义是"只补缺、不覆盖"，
 * 所以<b>已经部署过的库</b>不会因为改了 {@code CatalogService.defaultModels()}
 * 就跟着变。没有这条迁移，老库上 {@code deepseek-flash} 会一直是"不支持识图"，
 * 上传按钮永远置灰 —— 而新装的库一切正常，这种"只有老库有问题"的缺陷最难查。
 *
 * <p>用例就在验那条"窄条件"：
 * <ul>
 *   <li>id 与显示名<b>逐字等于种子</b> → 改；</li>
 *   <li>显示名被管理员改过 → <b>不改</b>（说明这一行他在维护，他的判断要尊重）；</li>
 *   <li>{@code category='user'}（用户自建的同名模型）→ <b>不改</b>；</li>
 *   <li>种子自己就是 {@code false} 的模型（{@code deepseek-v4-pro}）→ 永远不在升级清单里。</li>
 * </ul>
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class ModelVisionFlagMigrationTest {

    private static final String FLASH = "deepseek-flash";
    private static final String PRO = "deepseek-v4-pro";
    private static final String FLASH_NAME = "DeepSeek Flash";

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CatalogService catalog;

    private ModelVisionFlagMigration migration;

    @BeforeEach
    void setUp() {
        // 先让种子落库（任何一次目录读取都会补缺）
        catalog.seedMissing();
        migration = new ModelVisionFlagMigration(jdbc);
        // 回到"老库"的状态：种子名不变，supports_vision 是写错的 0
        jdbc.update("UPDATE models SET supports_vision = 0 WHERE id = ?", FLASH);
        jdbc.update("UPDATE models SET supports_vision = 0 WHERE id = ?", PRO);
    }

    @Test
    @DisplayName("★ 逐字等于种子名的平台模型：0 → 1，且重复执行是幂等的")
    void upgradesSeedNamedPlatformModel() {
        assertThat(visionOf(FLASH)).isZero();

        migration.run(null);
        assertThat(visionOf(FLASH)).as("deepseek-flash 官方支持识图，老库里的 0 是种子写错了").isEqualTo(1);

        // 再跑一次：已经是 1 了，不该再"更新"一次（幂等，重启多少次都一样）
        migration.run(null);
        assertThat(visionOf(FLASH)).isEqualTo(1);
    }

    @Test
    @DisplayName("★ 显示名被管理员改过的行不碰（他在维护这一行，他的判断要尊重）")
    void leavesRenamedModelAlone() {
        jdbc.update("UPDATE models SET name = ? WHERE id = ?", "我的 Flash（改过名）", FLASH);

        migration.run(null);

        assertThat(visionOf(FLASH))
                .as("名字对不上种子 = 这一行被人动过 → 一个字节都不改")
                .isZero();
    }

    @Test
    @DisplayName("★ 用户自建的同名模型不动（只碰 category='system'）")
    void leavesUserModelAlone() {
        // 造一个 id 与名字都和种子一样、但 category=user 的行（真实场景：用户把别人的模型
        // 复制成自己的，id 由显示名 slug 化的时候撞上了同一个名字）
        jdbc.update("UPDATE models SET category = 'user', supports_vision = 0 WHERE id = ?", FLASH);

        migration.run(null);

        assertThat(visionOf(FLASH)).as("用户自建的模型不归平台管").isZero();
    }

    @Test
    @DisplayName("★ deepseek-v4-pro 保持 0：官方未开放识图，不给用户一个用不了的假标记")
    void neverGrantsVisionToPro() {
        migration.run(null);

        assertThat(visionOf(PRO))
                .as("种子自己的 vision 是 false，所以它根本不在升级清单里")
                .isZero();
    }

    // ------------------------------------------------------------ 辅助

    private int visionOf(String modelId) {
        Integer value = jdbc.queryForObject(
                "SELECT supports_vision FROM models WHERE id = ?", Integer.class, modelId);
        return value == null ? -1 : value;
    }
}
