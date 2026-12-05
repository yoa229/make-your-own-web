package com.loom.agent.service;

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
 * 给已经存在的库补上 {@code models.upstream_model} 列，并把它回填成 {@code id}。
 *
 * <h3>为什么要补这一列</h3>
 * v0.6 之前，"上游模型名"就是 {@code models.id}。而用户新建模型时 id 是<b>按显示名自动生成</b>的
 * （「我的 DeepSeek」→ {@code my-deepseek}），于是请求体里的 {@code model} 变成了
 * {@code "my-deepseek"}，上游必然 400 —— 这是线上真实故障。
 * 现在 {@code id} 只是站内标识，{@code upstream_model} 才是发给厂商的 {@code model} 参数。
 *
 * <h3>为什么不能只改 schema.sql</h3>
 * {@code schema.sql} 全是 {@code CREATE TABLE IF NOT EXISTS}：新库直接带上新列，
 * <b>旧库不会被改动</b>，而 MyBatis-Plus 会把新列写进每一条 SELECT，
 * 于是升级后的第一次查询就是 {@code Unknown column 'upstream_model'}。
 *
 * <h3>为什么是"先查 information_schema 再 ALTER"</h3>
 * MySQL 8 没有 {@code ADD COLUMN IF NOT EXISTS}（那是 MariaDB 的语法），
 * 而 {@code spring.sql.init} 是 {@code continue-on-error: false}，脚本重复执行会直接启动失败。
 * 所以升级逻辑放在代码里：<b>只补缺的列，补过就什么也不做</b>。
 *
 * <h3>回填为什么只在"刚加列的那一次"</h3>
 * 老语义里 id 就是上游模型名，所以把那批行的 {@code upstream_model} 填成 id 是
 * <b>保持行为不变</b>的正确升级；而之后再出现的 {@code NULL} 是用户主动"留空用 id"的
 * 表达（或者管理员清空了它），重启时把它改回 id 就等于覆盖用户的输入 ——
 * 所以条件写得和 {@link EnginesKindCommandMigration} 一样窄：
 * {@code WHERE upstream_model IS NULL}，并且只在补列的那一次执行。
 *
 * <p>{@link DependsOnDatabaseInitialization} 保证它在 {@code schema.sql} 之后跑；
 * {@code @Order(HIGHEST_PRECEDENCE)} 保证它比其它启动钩子（会读模型目录的那些）都早。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@DependsOnDatabaseInitialization
public class ModelsUpstreamModelMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ModelsUpstreamModelMigration.class);

    private static final String TABLE = "models";

    private static final String COLUMN = "upstream_model";

    static final String ADD_COLUMN = "ALTER TABLE models ADD COLUMN upstream_model VARCHAR(120) NULL "
            + "COMMENT '上游模型名（发给模型厂商的 model 参数），如 deepseek-chat；为空时回退到 id'";

    /** 只动 NULL：已经有值的行一个字节都不碰 */
    static final String BACKFILL = "UPDATE models SET upstream_model = id WHERE upstream_model IS NULL";

    private final JdbcTemplate jdbc;

    public ModelsUpstreamModelMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!tableExists()) {
            // 全新库：schema.sql 已经带上这一列（也可能还没建，建的时候自然就有）
            return;
        }
        if (columns().contains(COLUMN)) {
            return;
        }
        jdbc.execute(ADD_COLUMN);
        log.info("[agent] models 表补上 upstream_model 列");
        int filled = jdbc.update(BACKFILL);
        log.info("[agent] 已把 {} 个模型的上游模型名回填为 id（老语义：id 就是上游模型名）", filled);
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
