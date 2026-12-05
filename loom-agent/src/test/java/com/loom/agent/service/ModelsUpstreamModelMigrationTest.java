package com.loom.agent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 老库升级的单元测试：{@code models.upstream_model} 的补列与回填。
 *
 * <h3>为什么用 mock 而不是真库</h3>
 * 这条逻辑只在"列还不存在"时才有意义，而一个跑在真库上的集成测试<b>没法</b>
 * 反复制造那个前提（MySQL 的 DDL 是隐式提交，{@code @Transactional} 回滚不掉；
 * 而把列删掉又会让同一次构建里其它用例的 SELECT 直接炸）。
 * 所以这里把 {@link JdbcTemplate} 换成 mock，只验证<b>决策</b>：
 * 什么时候 ALTER、什么时候回填、什么时候什么都不做。
 *
 * <p>集成侧的有效性由"第一次构建时真实 ALTER 了 loom_test / loom"这件事本身证明。
 */
class ModelsUpstreamModelMigrationTest {

    /** 造一个"models 表存在、列清单是 columns"的 JdbcTemplate */
    private static JdbcTemplate jdbcWithColumns(List<String> columns) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("models"))).thenReturn(1);
        when(jdbc.queryForList(anyString(), eq(String.class), eq("models"))).thenReturn(columns);
        when(jdbc.update(anyString())).thenReturn(2);
        return jdbc;
    }

    @Test
    @DisplayName("★ 老库：没有 upstream_model 列 → 先 ALTER 补列，再把已有行回填成 id")
    void addsColumnAndBackfillsOnOldDatabase() {
        JdbcTemplate jdbc = jdbcWithColumns(List.of("id", "owner_id", "category", "name"));

        new ModelsUpstreamModelMigration(jdbc).run(new DefaultApplicationArguments());

        verify(jdbc).execute(contains("ADD COLUMN upstream_model"));
        // 回填条件必须只动 NULL：已经有值的行一个字节都不能碰
        verify(jdbc).update(contains("SET upstream_model = id"));
        verify(jdbc).update(contains("WHERE upstream_model IS NULL"));
    }

    @Test
    @DisplayName("★ 新库 / 已升级过：列已存在 → 既不 ALTER 也不回填（幂等，重启不会覆盖用户填的值）")
    void doesNothingWhenColumnAlreadyExists() {
        JdbcTemplate jdbc = jdbcWithColumns(
                List.of("id", "upstream_model", "owner_id", "category", "name"));

        new ModelsUpstreamModelMigration(jdbc).run(new DefaultApplicationArguments());

        verify(jdbc, never()).execute(anyString());
        verify(jdbc, never()).update(anyString());
    }

    @Test
    @DisplayName("表还不存在（全新库，schema.sql 还没建表）→ 什么都不做")
    void doesNothingWhenTableMissing() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("models"))).thenReturn(0);

        new ModelsUpstreamModelMigration(jdbc).run(new DefaultApplicationArguments());

        verify(jdbc, never()).execute(anyString());
        verify(jdbc, never()).update(anyString());
    }

    @Test
    @DisplayName("补列与回填的 SQL 就是部署文档里写的那两条")
    void sqlMatchesDocumentedMigration() {
        // schema.sql 的增量变更段落里抄的就是这两条；改一处就必须改另一处
        assertContains(ModelsUpstreamModelMigration.ADD_COLUMN, "upstream_model VARCHAR(120)");
        assertContains(ModelsUpstreamModelMigration.BACKFILL, "upstream_model = id");
    }

    private static void assertContains(String text, String fragment) {
        if (!text.contains(fragment)) {
            throw new AssertionError("期望包含「" + fragment + "」，实际是：" + text);
        }
    }
}
