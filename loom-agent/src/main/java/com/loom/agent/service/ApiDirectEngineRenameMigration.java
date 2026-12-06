package com.loom.agent.service;

import com.loom.agent.model.AgentDef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 把已经部署过的库里的 {@code api-direct} 引擎显示名升级成「自研 Loop」。
 *
 * <h3>为什么不能只改 {@link CatalogService#defaultEngines()}</h3>
 * 目录的种子语义是"只补缺、不覆盖"：库里已经有 {@code api-direct} 这一行，
 * 重启也不会把 {@code name} 换成新默认值。于是已经部署过的环境会一直显示旧名字
 * 「API 直连」—— 而这个名字现在不准确了：它不再是"一次性把提示词发过去、把文本收回来"，
 * 而是平台自己的<b>工具循环</b>（{@code list_files} / {@code read_file} / {@code write_file}）。
 *
 * <h3>为什么敢改库里的值</h3>
 * 判定条件写得极窄：<b>名字逐字等于「API 直连」</b>才改
 * （{@code WHERE id = 'api-direct' AND name = 'API 直连'}）。
 * 管理员只要把名字改成别的一个字，就不再符合条件 —— 那一行一个字节都不碰。
 * 这与 {@link HarnessSandboxCommandMigration} 的"只动仍然是当年默认值的行"
 * 是同一种谨慎，也和 {@link CatalogService#seedMissing} 的"只补缺、不覆盖"一致。
 *
 * <p>迁移成功后写一条 WARN 级日志：这类"悄悄改了别人的库"的动作必须留痕，
 * 出事时能一眼看出是哪一版把它改掉的。
 */
@Component
@DependsOnDatabaseInitialization
public class ApiDirectEngineRenameMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ApiDirectEngineRenameMigration.class);

    /** 内置引擎 id：稳定值，管理员改不了（能改的是名字与描述） */
    static final String ENGINE_ID = "api-direct";

    /** 历史显示名：只有逐字等于它的行才升级 */
    static final String LEGACY_NAME = "API 直连";

    /** 升级目标：直接从种子取，避免"默认值两处各写一份然后慢慢跑偏" */
    static final String UPDATE_SQL =
            "UPDATE engines SET name = ?, updated_at = CURRENT_TIMESTAMP(3) "
                    + "WHERE id = ? AND name = ?";

    private final JdbcTemplate jdbc;

    public ApiDirectEngineRenameMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 目标名字只从种子读：种子改了这条迁移跟着改，不会有第二个出处
        AgentDef seed = null;
        for (AgentDef def : CatalogService.defaultEngines()) {
            if (ENGINE_ID.equals(def.getId())) {
                seed = def;
                break;
            }
        }
        if (seed == null || seed.getName() == null || seed.getName().isBlank()) {
            return;
        }
        if (LEGACY_NAME.equals(seed.getName())) {
            // 新默认值就是旧名字：没有可升的（不该发生，但别让迁移在空转时报警）
            return;
        }
        int updated = jdbc.update(UPDATE_SQL, seed.getName(), ENGINE_ID, LEGACY_NAME);
        if (updated > 0) {
            log.warn("[agent] 内置引擎 {} 的显示名仍是旧的「{}」，已升级为「{}」",
                    ENGINE_ID, LEGACY_NAME, seed.getName());
        }
    }
}
