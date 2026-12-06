package com.loom.user.service;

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
 * 给已经存在的库补上 {@code users.quota_limit} 列（v0.7：额度可覆盖）。
 *
 * <h3>为什么要补这一列</h3>
 * 以前"额度"只有全平台一个值（{@code app_settings.free-token-quota}），
 * 管理员没办法给<b>某一个</b>用户加额度。现在这一列非空就表示"这个用户在每个平台模型上
 * 用他自己的额度"；为空仍走全局默认 —— 所以这是<b>增量</b>能力，老库补上这一列之后
 * 行为一个字节都没变（所有人都是 NULL = 用默认值）。
 *
 * <h3>为什么不能只改 schema.sql</h3>
 * {@code schema.sql} 全是 {@code CREATE TABLE IF NOT EXISTS}：新库直接带上新列，
 * <b>旧库不会被改动</b>，而 MyBatis-Plus 会把新列写进每一条 SELECT，
 * 于是升级后的第一次查询就是 {@code Unknown column 'quota_limit'}。
 *
 * <h3>为什么是"先查 information_schema 再 ALTER"</h3>
 * MySQL 8 没有 {@code ADD COLUMN IF NOT EXISTS}（那是 MariaDB 的语法），
 * 而 {@code spring.sql.init} 是 {@code continue-on-error: false}，脚本重复执行会直接启动失败。
 * 所以升级逻辑放在代码里：<b>只补缺的列，补过就什么也不做</b>
 * （与 {@code ModelsUpstreamModelMigration} 完全同一套做法）。
 *
 * <h3>为什么不需要回填</h3>
 * 老库补出来的列全是 {@code NULL}，而 {@code NULL} 的语义正是"用全局默认" ——
 * 那就是升级前的行为。这里<b>刻意不写 UPDATE</b>：把某一批用户钉死在
 * "当时看到的那份全局值"上，等于从此不再跟随管理员对全局默认值的调整。
 *
 * <p>{@link DependsOnDatabaseInitialization} 保证它在 {@code schema.sql} 之后跑；
 * {@code @Order(HIGHEST_PRECEDENCE)} 保证它比任何读 {@code users} 的启动钩子
 * （例如 {@code DemoDataInitializer}：用户表为空时建首个管理员）都早。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@DependsOnDatabaseInitialization
public class UserQuotaLimitMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(UserQuotaLimitMigration.class);

    private static final String TABLE = "users";

    private static final String COLUMN = "quota_limit";

    static final String ADD_COLUMN = "ALTER TABLE users ADD COLUMN quota_limit BIGINT NULL "
            + "COMMENT '该用户在单个平台模型上的 token 额度；NULL = 用全局默认"
            + "（app_settings.free-token-quota）'";

    private final JdbcTemplate jdbc;

    public UserQuotaLimitMigration(JdbcTemplate jdbc) {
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
        log.info("[user] users 表补上 quota_limit 列（NULL = 继续用全局默认额度）");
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
