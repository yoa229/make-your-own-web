package com.loom.agent.service;

import com.loom.agent.model.AgentDef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 把<b>旧种子</b>里的 harness 命令升级成收紧后的默认值。
 *
 * <h3>为什么不能只改 {@code CatalogService.defaultEngines()}</h3>
 * 目录的种子语义是"只补缺、不覆盖"：库里已经有 {@code claude-code} 这一行，
 * 重启也不会把 {@code command} 换成新默认值。于是<b>已经部署过的环境</b>会一直留着
 * {@code --permission-mode acceptEdits}（不弹窗、直接改文件）和 {@code dsh …}（提示词没地方放），
 * 而这正是本次要修的东西。
 *
 * <h3>为什么敢改库里的值</h3>
 * 判定条件写得极窄：<b>当前的 command 逐字等于当年的旧默认值</b>才升级。
 * 管理员只要动过一个字符（换了路径、加了参数），就不再符合条件 —— 一个字节都不碰。
 * 这与 {@code EnginesKindCommandMigration} 的"只动从来没被配置过的行"是同一种谨慎。
 */
@Component
@DependsOnDatabaseInitialization
public class HarnessSandboxCommandMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(HarnessSandboxCommandMigration.class);

    /**
     * 引擎 id → 历史上发布过的默认命令（出现过的都列上）。
     *
     * <p>升级目标统一来自 {@link CatalogService#defaultEngines()}，
     * 这样"默认值"只有一个出处，不会两处各写一份然后慢慢跑偏。
     */
    private static final Map<String, List<String>> LEGACY_DEFAULTS = Map.of(
            "claude-code", List.of(
                    "claude -p --output-format stream-json --verbose --permission-mode acceptEdits",
                    // 收紧后、还没加 --effort 的那一版：默认 effort 会让一次运行跑到 5 分钟
                    // （实测 302 秒、思考 23 万字）。加上 --effort medium 后明显变快。
                    "claude -p --output-format stream-json --verbose "
                            + "--tools \"Read,Write,Edit,Glob,Grep\" --permission-mode dontAsk "
                            + "--strict-mcp-config --settings {settings}"),
            "dsh", List.of(
                    "dsh --profile headless"));

    private final JdbcTemplate jdbc;

    public HarnessSandboxCommandMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        Map<String, AgentDef> seeds = new HashMap<>();
        for (AgentDef seed : CatalogService.defaultEngines()) {
            seeds.put(seed.getId(), seed);
        }
        for (Map.Entry<String, List<String>> entry : LEGACY_DEFAULTS.entrySet()) {
            AgentDef seed = seeds.get(entry.getKey());
            if (seed == null || seed.getCommand() == null || seed.getCommand().isBlank()) {
                continue;
            }
            for (String legacy : entry.getValue()) {
                if (normalize(legacy).equals(normalize(seed.getCommand()))) {
                    continue; // 旧默认值和新默认值一样，没什么可升的
                }
                upgrade(entry.getKey(), legacy, seed.getCommand());
            }
        }
    }

    private void upgrade(String engineId, String legacy, String tightened) {
        int updated = jdbc.update(
                "UPDATE engines SET command = ?, updated_at = CURRENT_TIMESTAMP(3) "
                        + "WHERE id = ? AND command = ?",
                tightened, engineId, legacy);
        if (updated > 0) {
            log.warn("[agent] 内置引擎 {} 的启动命令仍是旧默认值，已收紧为：{}", engineId, tightened);
        }
    }

    /** 空白归一后再比：管理员手抄时多一个空格不算"改过" */
    private static String normalize(String command) {
        return command == null ? "" : command.trim().replaceAll("\\s+", " ");
    }
}
