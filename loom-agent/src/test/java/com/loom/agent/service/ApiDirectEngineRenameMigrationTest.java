package com.loom.agent.service;

import com.loom.agent.model.AgentDef;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 老库升级：{@code api-direct} 的显示名从「API 直连」改成「自研 Loop」。
 *
 * <h3>为什么这条迁移必须存在</h3>
 * 目录的种子语义是"只补缺、不覆盖"：库里已经有 {@code api-direct} 这一行，
 * 重启也不会换名字。不写迁移，已经部署过的环境会一直显示旧名字 ——
 * 而那个名字现在已经不准确了（它不是"一次性把提示词发过去"，
 * 而是平台自己的工具循环）。
 *
 * <h3>为什么用 mock 而不是真库</h3>
 * 判据是"行还在不在、名字是不是当年那个字面量"，用 mock 可以直接验证
 * <b>SQL 的 WHERE 到底写了什么</b> —— 这正是"条件极窄"这件事本身。
 * 真库里制造"名字逐字等于旧默认值"这一前提反而要靠手写 UPDATE，验证力更弱。
 */
class ApiDirectEngineRenameMigrationTest {

    private static JdbcTemplate jdbc(int affected) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(any(String.class), any(), any(), any())).thenReturn(affected);
        return jdbc;
    }

    @Test
    @DisplayName("★ 名字仍是旧的「API 直连」→ 升级成「自研 Loop」")
    void renamesLegacyRow() {
        JdbcTemplate jdbc = jdbc(1);

        new ApiDirectEngineRenameMigration(jdbc).run(new DefaultApplicationArguments());

        verify(jdbc).update(contains("UPDATE engines SET name = ?"), eq("自研 Loop"),
                eq("api-direct"), eq("API 直连"));
    }

    @Test
    @DisplayName("★ 条件极窄：WHERE 同时锁死 id 与逐字的旧名字（管理员改过名字就一个字节都不碰）")
    void updateIsNarrow() {
        assertThat(ApiDirectEngineRenameMigration.UPDATE_SQL)
                .contains("WHERE id = ? AND name = ?");
        assertThat(ApiDirectEngineRenameMigration.ENGINE_ID).isEqualTo("api-direct");
        assertThat(ApiDirectEngineRenameMigration.LEGACY_NAME).isEqualTo("API 直连");
    }

    @Test
    @DisplayName("新库 / 已经升级过（影响 0 行）→ 不报错，什么都不改")
    void noOpWhenRowAlreadyRenamed() {
        JdbcTemplate jdbc = jdbc(0);

        new ApiDirectEngineRenameMigration(jdbc).run(new DefaultApplicationArguments());

        // 只发这一条 UPDATE，且没有第二句 SQL（迁移必须是幂等的）
        verify(jdbc).update(any(String.class), any(), any(), any());
        verify(jdbc, never()).execute(any(String.class));
    }

    @Test
    @DisplayName("目标名字直接来自种子：默认值只有一个出处")
    void targetNameComesFromSeed() {
        AgentDef seed = CatalogService.defaultEngines().stream()
                .filter(def -> ApiDirectEngineRenameMigration.ENGINE_ID.equals(def.getId()))
                .findFirst()
                .orElseThrow();

        assertThat(seed.getName()).isEqualTo("自研 Loop");
        assertThat(seed.getDescription())
                .as("描述也要跟着说实话：它是工具循环，且只有文件工具")
                .contains("工具循环")
                .contains("list_files")
                .contains("没有命令执行");
        assertThat(seed.getCapabilities()).contains("tools");
    }
}
