package com.loom.agent.adapter;

import com.loom.agent.model.AgentDef;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 「这个引擎受限到什么程度」—— 给界面用的三态结论。
 *
 * <h3>为什么不能只有一个 boolean（线上误报）</h3>
 * 曾经这里只有 {@code sandboxed = 命令里有没有工具白名单 / 权限模式 / {settings}}
 * （{@link HarnessCommand#restricted}），于是 {@code dsh} 被判成
 * {@code sandboxed=false}，界面照着它的命令配置显示：
 * <blockquote>不受沙箱限制，运行时可访问整台机器的文件。仅建议在容器内使用。</blockquote>
 * 而 {@code dsh} 自己在服务器上说的是另一回事：
 * <pre>
 *   fatal: Unable to create '.git/index.lock': Permission denied
 *   [sandbox: file access denied under workspace-write mode]
 * </pre>
 * 即：<b>它确实有文件写入沙箱，边界就是站点目录</b>，只是没有
 * {@code --tools} 那种"工具白名单"。用户被一句不准的警告吓到，反过来不敢用能用的引擎。
 *
 * <h3>三态（{@code sandboxed} + {@code sandboxNote} 两个字段表达）</h3>
 * <table border="1">
 *   <caption>引擎与它的限制</caption>
 *   <tr><th>引擎</th><th>sandboxed</th><th>sandboxNote</th></tr>
 *   <tr><td>{@code claude-code}</td><td>true</td>
 *       <td>受限 · 只给文件工具、不能执行命令</td></tr>
 *   <tr><td>{@code dsh}</td><td>true</td>
 *       <td>受限 · 只能改站点目录，但可以执行命令</td></tr>
 *   <tr><td>{@code api-direct}（{@code kind='llm'}）</td><td>false</td>
 *       <td>{@code null} —— 不涉及：平台自己发 HTTP 请求，没有子进程，界面不显示</td></tr>
 *   <tr><td>其它 {@code cli}（管理员自己加的，平台不认识）</td><td>false</td>
 *       <td>未限制 · 平台没有下发限制参数：能执行任意命令，文件写入范围由引擎自己决定</td></tr>
 * </table>
 *
 * <p>{@code sandboxed=true} 的含义因此收敛成一句可验证的话：<b>平台能保证它写不出站点目录</b>。
 * （{@code claude-code} 靠工具白名单 + {@code acceptEdits} 的"站外直接拒绝"，
 * {@code dsh} 靠它自己的 {@code workspace-write} 文件沙箱。）
 *
 * <h3>"已知受限"的清单怎么来的</h3>
 * 引擎表里没有"沙箱级别"这一列（也不该为了一句提示语去改 schema），所以这里用
 * <b>可执行文件名 / 内置引擎 id</b> 认领：内置引擎的 id（{@code dsh} / {@code claude-code}）
 * 是稳定的，管理员能改的是名字、描述、命令这些展示与启动参数，改不了 id。
 * 认不出来的一律按"未限制"处理 —— <b>宁可说"平台没限制它"，也不要假称已经关住笼子了</b>。
 */
public final class EngineSandbox {

    /** 受限之一：工具白名单 + 站外写入直接拒绝，连命令都执行不了 */
    public static final String NOTE_TOOLS_ONLY = "受限 · 只给文件工具、不能执行命令";

    /** 受限之二：能执行命令，但文件写入被沙箱限制在站点目录内 */
    public static final String NOTE_WORKSPACE_WRITE = "受限 · 只能改站点目录，但可以执行命令";

    /** 未受限：平台没有下发任何限制参数 */
    public static final String NOTE_UNRESTRICTED =
            "未限制 · 平台没有下发限制参数：能执行任意命令，文件写入范围由引擎自己决定";

    /**
     * 自带"文件写入沙箱"、边界就是工作目录的 harness（按可执行文件名认）。
     *
     * <p>{@code dsh} 的 headless profile 跑在 {@code workspace-write} 模式下：写站点目录
     * 之外的地方会得到 {@code [sandbox: file access denied under workspace-write mode]}，
     * 但它<b>照样能执行命令</b>（这与 {@code claude-code} 的"没有 Bash"是两回事）。
     */
    private static final Set<String> WORKSPACE_WRITE_HARNESSES = Set.of("dsh");

    private EngineSandbox() {
    }

    /**
     * 结论。
     *
     * @param sandboxed 平台能不能保证"它写不出站点目录"
     * @param note      给用户看的一句话；{@code null} 表示"不涉及"（界面整块不显示）
     */
    public record Info(boolean sandboxed, String note) {

        /** 不涉及（{@code kind='llm'}：没有子进程，谈不上沙箱） */
        public static Info notApplicable() {
            return new Info(false, null);
        }
    }

    /** 这个引擎的受限程度；{@code def == null} 时按"不涉及"处理 */
    public static Info of(AgentDef def) {
        if (def == null || !AgentDef.KIND_CLI.equals(def.getKind())) {
            return Info.notApplicable();
        }
        if (HarnessCommand.restricted(def.getCommand())) {
            return new Info(true, NOTE_TOOLS_ONLY);
        }
        if (workspaceWriteSandboxed(def)) {
            return new Info(true, NOTE_WORKSPACE_WRITE);
        }
        return new Info(false, NOTE_UNRESTRICTED);
    }

    /**
     * 这条 cli 命令跑的是不是一个"自带文件写入沙箱"的 harness。
     *
     * <p>两个判据任一命中即可：<b>命令里的可执行文件名</b>（{@code dsh} / {@code dsh.cmd}
     * / {@code C:\tools\dsh\dsh.cmd}）或<b>内置引擎 id</b>（管理员把命令换成了别的入口也认得出来）。
     *
     * <p>刻意<b>不</b>用 {@link HarnessCommand#executableToken}：那个方法要求文件真的存在
     * （"装了没有"是 {@code available} 的事）。沙箱级别描述的是引擎<b>本身</b>的性质，
     * 机器上暂时没装也不该把提示语变成"未限制"。
     */
    private static boolean workspaceWriteSandboxed(AgentDef def) {
        String id = def.getId() == null ? "" : def.getId().toLowerCase(Locale.ROOT);
        if (WORKSPACE_WRITE_HARNESSES.contains(id)) {
            return true;
        }
        List<String> tokens = HarnessCommand.tokenize(def.getCommand());
        return !tokens.isEmpty() && WORKSPACE_WRITE_HARNESSES.contains(baseName(tokens.get(0)));
    }

    /** {@code "C:\tools\dsh\dsh.cmd"} → {@code dsh}（去掉引号、目录、扩展名，转小写） */
    private static String baseName(String token) {
        int separator = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        String name = separator >= 0 ? token.substring(separator + 1) : token;
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return name.toLowerCase(Locale.ROOT);
    }
}
