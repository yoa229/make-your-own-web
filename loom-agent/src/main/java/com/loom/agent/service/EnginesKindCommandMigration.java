package com.loom.agent.service;

import com.loom.agent.model.AgentDef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 给已经存在的库补上 {@code engines.kind} / {@code engines.command} 两列。
 *
 * <h3>为什么不能只改 schema.sql</h3>
 * {@code schema.sql} 全是 {@code CREATE TABLE IF NOT EXISTS}：新库直接带上新列，
 * <b>旧库不会被改动</b>，而 MyBatis-Plus 会把两列写进每一条 SELECT，
 * 于是升级后的第一次查询就是 {@code Unknown column 'kind'}。
 *
 * <h3>为什么是"先查 information_schema 再 ALTER"</h3>
 * MySQL 8 没有 {@code ADD COLUMN IF NOT EXISTS}（那是 MariaDB 的语法），
 * 而 {@code spring.sql.init} 是 {@code continue-on-error: false}，脚本重复执行会直接启动失败。
 * 所以升级逻辑放在代码里：<b>只补缺的列，补过就什么也不做</b>。
 *
 * <h3>为什么要回填两条内置引擎</h3>
 * 加列之后老数据里 {@code dsh} / {@code claude-code} 的 {@code kind} 是默认值 {@code 'llm'}
 * —— 那正是这次要修的东西（它们是 Harness 引擎，{@code kind=cli}，不是直接调 API）。
 * 回填<b>只在刚添加列的那一次</b>发生：之后再有人把某个引擎改回 {@code llm}，
 * 重启不会把它改回来（{@code CatalogService.seedMissing} 也遵循同样的"只补缺、不覆盖"）。
 *
 * <p>{@link DependsOnDatabaseInitialization} 保证它在 {@code schema.sql} 之后跑；
 * {@code @Order(HIGHEST_PRECEDENCE)} 保证它比 {@code SessionCatalogMigration} 早
 * —— 后者读目录，会撞上不存在的列。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@DependsOnDatabaseInitialization
public class EnginesKindCommandMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(EnginesKindCommandMigration.class);

    private static final String TABLE = "engines";

    private static final String ADD_KIND = "ALTER TABLE engines ADD COLUMN kind VARCHAR(16) NOT NULL "
            + "DEFAULT 'llm' COMMENT 'llm=直接调模型 API; cli=启动外部 harness 进程'";

    private static final String ADD_COMMAND = "ALTER TABLE engines ADD COLUMN command VARCHAR(500) NULL "
            + "COMMENT 'harness 启动命令（仅 kind=cli）；含 {prompt} 时提示词作为单个参数传入，否则走 stdin'";

    private final JdbcTemplate jdbc;

    public EnginesKindCommandMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!tableExists()) {
            // 全新库：schema.sql 已经带上两列（也可能还没建，建的时候自然就有）
            return;
        }
        List<String> columns = columns();
        boolean added = false;
        if (!columns.contains("kind")) {
            jdbc.execute(ADD_KIND);
            added = true;
            log.info("[agent] engines 表补上 kind 列");
        }
        if (!columns.contains("command")) {
            jdbc.execute(ADD_COMMAND);
            added = true;
            log.info("[agent] engines 表补上 command 列");
        }
        if (added) {
            backfillBuiltIns();
        }
    }

    /**
     * 把两条内置引擎从"协议标识"升级成 Harness 引擎（{@code kind=cli}）。
     *
     * <p>判定条件刻意写得很窄：{@code kind='llm' AND command IS NULL}
     * —— 只动"从来没被配置过命令"的行，管理员填过的值一个字节都不碰。
     */
    private void backfillBuiltIns() {
        for (AgentDef seed : CatalogService.defaultEngines()) {
            if (!AgentDef.KIND_CLI.equals(seed.getKind()) || seed.getCommand() == null) {
                continue;
            }
            int updated = jdbc.update(
                    "UPDATE engines SET kind = ?, command = ?, updated_at = CURRENT_TIMESTAMP(3) "
                            + "WHERE id = ? AND kind = ? AND command IS NULL",
                    AgentDef.KIND_CLI, seed.getCommand(), seed.getId(), AgentDef.KIND_LLM);
            if (updated > 0) {
                log.info("[agent] 内置引擎 {} 升级为 Harness（kind=cli）：{}",
                        seed.getId(), seed.getCommand());
            }
        }
    }

    private boolean tableExists() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                Integer.class, TABLE);
        return count != null && count > 0;
    }

    private List<String> columns() {
        return jdbc.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                String.class, TABLE);
    }
}
