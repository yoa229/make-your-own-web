package com.loom.agent.adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 外部 harness 的"沙箱配置"：平台每轮生成的那份 settings JSON。
 *
 * <h3>为什么要有这个东西</h3>
 * 光靠命令行参数不够 —— {@code --tools} 管的是<b>内置工具</b>白名单，
 * {@code --permission-mode acceptEdits} 决定"不问人、直接改"，而"站外写入被拒"靠的是 cwd 就是站点目录这一个事实。
 * 真正把"能干什么"钉死的是一份可被审计的配置：所以平台自己生成 settings，
 * 把工具禁用清单写进去，再把<b>文件路径</b>通过 {@code {settings}} 占位符交给 harness。
 *
 * <h3>为什么是文件而不是命令行里的 JSON</h3>
 * 实测：{@code claude --settings '{"permissions":{...}}'} 这种写法只要经过一手 shell
 * （PowerShell / cmd.exe 都会重排引号）就变成
 * {@code Error: Invalid JSON provided to --settings}。改成写文件、命令行只传路径，
 * 就与引号、空格、%变量% 全部无关。
 *
 * <h3>这份 JSON 里有什么（都实测过）</h3>
 * <ul>
 *   <li>{@code permissions.deny} 写<b>工具名</b>：实测把 {@code Write} 写进 deny 之后，
 *       进程内部的工具清单里就真的没有 Write 了（模型自己说"没有 Write 工具"）。
 *       这是 {@code --tools} 之外的第二把锁，防的是有人只改了命令没改白名单。</li>
 *   <li>{@code defaultMode: acceptEdits}：与命令行一致地"不问人、直接改" —— 就算命令里漏了
 *       {@code --permission-mode acceptEdits}，也不会退化成"停下来等人点允许"（那会挂住无头进程）。</li>
 *   <li><b>不写</b>路径规则：{@code Write(//C:/…)}, {@code Write(**)}, {@code Write(**\/*.txt)}
 *       这些写法逐个试过，<b>一条都没生效</b>（工作目录里该写的照样写成，站外该拒的照样拒
 *       —— 那是 {@code acceptEdits} 的"工作目录即边界"在工作，不是规则在工作）。所以这里不放
 *       路径规则，免得"看起来有防护、其实没有"。站外写入真正靠的是
 *       {@code acceptEdits} 的"目录内放行、目录外拒绝" + {@link OutsideChangeGuard} 的事后核查。</li>
 * </ul>
 *
 * <p><b>为什么必须是 {@code acceptEdits}，不能是 {@code dontAsk}</b>：实测（claude-code 2.1.201）
 * {@code dontAsk} 会拒掉<b>所有</b>写操作 —— 连站点目录里都写不进去，一轮下来必然
 * "没有改动任何文件"；而 {@code dontAsk} + {@code --allowedTools} 又会把站外写入一起放行。
 * 只有 {@code acceptEdits} 是"站点目录内放行、目录外拒绝"。历史值见
 * {@link com.loom.agent.service.HarnessSandboxCommandMigration}。
 *
 * <p><b>残余风险</b>：用户级 {@code ~/.claude/settings.json} 里的 {@code hooks} 仍然会被加载，
 * 而 hook 是外部命令 —— 那是管理员自己机器上的配置，平台无法在不破坏登录凭据的前提下屏蔽
 * （凭据就写在同一份用户设置里）。这一点写进报告，由管理员决定要不要清掉 hook。
 */
public final class HarnessSandbox {

    private static final Logger log = LoggerFactory.getLogger(HarnessSandbox.class);

    /**
     * 每轮下发的 permissions JSON。
     *
     * <p>只列<b>确定存在</b>的工具名：写错一个名字会让整份 settings 校验失败
     * （而失败是静默的 —— 那就等于没有沙箱）。
     */
    static final String SETTINGS_JSON = """
            {
              "permissions": {
                "defaultMode": "acceptEdits",
                "deny": [
                  "Bash",
                  "BashOutput",
                  "KillShell",
                  "WebFetch",
                  "WebSearch",
                  "Task",
                  "NotebookEdit"
                ]
              }
            }
            """;

    private HarnessSandbox() {
    }

    /** 平台这一轮要交给 harness 的 settings 内容（供测试断言） */
    public static String settingsJson() {
        return SETTINGS_JSON;
    }

    /**
     * 把 settings 写成临时文件。
     *
     * <p>放在系统临时目录而不是站点目录：这份文件是<b>平台的</b>配置，
     * 不属于站点产物，不能出现在 {@code public/} 里（否则会被发布出去）。
     * 调用方负责用 {@link #delete(Path)} 收尾。
     */
    public static Path writeSettings() throws IOException {
        Path file = Files.createTempFile("loom-harness-settings-", ".json");
        Files.writeString(file, SETTINGS_JSON, StandardCharsets.UTF_8);
        return file;
    }

    /** 删掉临时 settings（失败只记 DEBUG：临时目录里的残留不影响判定） */
    public static void delete(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("[agent] 删除临时 settings 失败 {}: {}", file, e.getMessage());
        }
    }

    /**
     * 这个路径能不能安全地放进命令行。
     *
     * <p>不经过 shell 的时候其实什么字符都行，但命令可能是 {@code .cmd} 外壳
     * （{@code claude.cmd} 就是），那时路径会进 {@code cmd.exe}。
     * 与其猜，不如直接拦住会让 cmd 重排的参数（{@code & | < > ^ " %}），
     * 并把临时文件换到别的地方 —— 报错内容要能让管理员看懂。
     */
    static boolean commandLineSafe(String value) {
        if (value == null || value.isBlank()) {
            return true;
        }
        for (char ch : value.toCharArray()) {
            if (ch == '&' || ch == '|' || ch == '<' || ch == '>' || ch == '^'
                    || ch == '"' || ch == '%' || ch == '!') {
                return false;
            }
        }
        return true;
    }
}
