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
 * 历史上那几版：最初那版 {@code --permission-mode acceptEdits}（有模式，但<b>没有</b>
 * {@code --tools} 白名单、也没有 {@code {settings}}）、两版 {@code dontAsk}（写不出文件）、
 * 以及还没有 {@code --effort} 的收紧版；{@code dsh} 那一行则是少了 {@code {prompt}}
 * （任务没地方放）。升级目标统一是 {@link CatalogService#defaultEngines()}
 * 里那条完整的 {@code acceptEdits} 命令（{@code dsh} 则是带上 {@code {prompt}} 的那条）。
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
     *
     * <h3>为什么要把 {@code dontAsk} 的版本也列进来</h3>
     * 曾经有一版默认值用了 {@code --permission-mode dontAsk}，理由是"不弹窗即拒绝，更安全"。
     * 实测（claude-code 2.1.201）证明<b>那个理由不成立、而且后果是致命的</b>：
     * <pre>
     *   模式                           目录内写   目录外写
     *   dontAsk                         ❌ 拒绝    ❌ 拒绝   ← 连自己站点都写不了
     *   acceptEdits                     ✅         ❌ 拒绝   ← 要的就是这个
     *   dontAsk + --allowedTools        ✅        ⚠️ 也写了（隔离被拆开）
     * </pre>
     * {@code dontAsk} 会拒掉<b>所有</b>写操作，于是 harness 一个文件都写不出来，
     * 最后报"运行结束但没有改动任何文件"。真正拦住站外写入的是
     * <b>cwd 就是站点目录</b>这两件事的组合：{@code acceptEdits} + 站点目录做工作目录。
     * 所以历史上那两版 {@code dontAsk} 必须能被这条迁移识别并升上来，
     * 否则已经部署过的环境会一直卡在"写不出文件"。
     */
    private static final Map<String, List<String>> LEGACY_DEFAULTS = Map.of(
            "claude-code", List.of(
                    // v1：最初的版本，没有任何收紧参数
                    "claude -p --output-format stream-json --verbose --permission-mode acceptEdits",
                    // v2：收紧后、还没加 --effort 的那一版（dontAsk 写不出文件，见上面的说明）
                    "claude -p --output-format stream-json --verbose "
                            + "--tools \"Read,Write,Edit,Glob,Grep\" --permission-mode dontAsk "
                            + "--strict-mcp-config --settings {settings}",
                    // v3：dontAsk + --effort medium（本次修的就是它）
                    "claude -p --output-format stream-json --verbose --effort medium "
                            + "--tools \"Read,Write,Edit,Glob,Grep\" --permission-mode dontAsk "
                            + "--strict-mcp-config --settings {settings}",
                    // v4：acceptEdits 但还没加 --effort（上一版收紧值，保留以覆盖中间态环境）
                    "claude -p --output-format stream-json --verbose "
                            + "--tools \"Read,Write,Edit,Glob,Grep\" --permission-mode acceptEdits "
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
