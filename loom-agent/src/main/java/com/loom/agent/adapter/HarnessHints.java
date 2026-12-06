package com.loom.agent.adapter;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 运行环境类失败的"怎么办"：把上游 stderr 里那些<b>用户看不懂</b>的字眼翻译成可执行的步骤。
 *
 * <h3>为什么需要它</h3>
 * {@code dsh} / {@code claude} 在权限不足时只吐原生的 Node 报错，例如本机实测：
 * <pre>
 * Error: EPERM: operation not permitted, open 'C:\Users\21918\.dsh\profiles\headless\cordis.yml'
 * Error: EPERM: operation not permitted, symlink '…\node_modules\@deepseek-ai\dsh'
 *         -> '…\.dsh\profiles\node_modules\@deepseek-ai\dsh'
 * </pre>
 * 平台原来只是把这段原文回贴给用户，于是"打不开文件"被误当成"模型坏了" ——
 * 而真正的原因是数据目录 / harness 主目录不可写，或者 Windows 上没开开发者模式。
 *
 * <h3>匹配规则（{@link #explain(int, String, String, String)}）</h3>
 * 三条同时成立才给提示：
 * <ol>
 *   <li><b>退出码非零</b> —— 成功的一轮不该被塞一段"怎么修环境"；</li>
 *   <li>输出里出现<b>权限类特征</b>（{@value #PERMISSION_MARKERS_TEXT}，忽略大小写）；
 *       <b>或者</b>出现<b>harness 主目录特征</b>（路径里有 {@code .dsh} / {@code .claude} ——
 *       那说明问题就出在 {@code ~/.dsh}、{@code ~/.claude} 这类家目录上）；</li>
 *   <li>退一步的对照：{@code HTTP 401}、{@code invalid api key} 这类<b>模型/鉴权</b>错误
 *       一个特征都不沾，所以什么也不追加 —— 否则"换 api-direct 引擎"这种建议会把用户带偏。</li>
 * </ol>
 *
 * <p>为什么权限特征是"任意位置的权限错误都算"（不要求路径里有 {@code .dsh}）：
 * 写站点目录时 {@code EACCES} 一样是环境问题，提示里的第 1 条（数据目录可写）正好对症；
 * 而在权限错误之外单看 {@code .dsh} 路径，也仍然是"harness 的家目录有问题"这一个结论。
 *
 * <p>本类是<b>纯函数</b>（不碰文件系统、不读配置），所有输入都在参数里，便于单测；
 * 适配器只负责把返回的文本拼在错误消息<b>末尾</b>，不替换上游原文。
 */
public final class HarnessHints {

    /** 权限类特征，小写比较（上游有的写 {@code EPERM}、有的写 {@code Permission denied}） */
    private static final List<String> PERMISSION_MARKERS = List.of(
            "eperm", "eacces", "permission denied", "operation not permitted");

    /** 给 Javadoc 用的同一份清单（避免文档和代码各写一遍） */
    private static final String PERMISSION_MARKERS_TEXT =
            "EPERM / EACCES / Permission denied / operation not permitted";

    /** harness 主目录特征：出现在路径里就说明问题在这类家目录上 */
    private static final List<String> HOME_MARKERS = List.of(".dsh", ".claude");

    private HarnessHints() {
    }

    /**
     * 不带路径的版本：提示里的路径留成占位说明。
     *
     * @return 命中时是整段提示（不含前导换行）；不命中返回空
     */
    public static Optional<String> explain(int exitCode, String tail) {
        return explain(exitCode, tail, null, null);
    }

    /**
     * 判断这次失败要不要追加"运行环境"提示。
     *
     * @param exitCode harness 的退出码（0 一律不提示）
     * @param tail     harness 输出尾部（{@link CliAgentAdapter} 让它和回贴给用户的是同一段）
     * @param dataDir  数据根目录（{@code loom.data-dir}），可空；空则提示里留占位
     * @param dshHome  这一轮 harness 实际用的 {@code DSH_HOME}（显式值或平台注入值），可空；
     *                 空则提示里回落到 {@code ~/.dsh}
     * @return 命中时是整段提示（不含前导换行）；不命中返回空
     */
    public static Optional<String> explain(int exitCode, String tail, String dataDir, String dshHome) {
        if (exitCode == 0 || tail == null || tail.isBlank()) {
            return Optional.empty();
        }
        String lower = tail.toLowerCase(Locale.ROOT);
        boolean permission = containsAny(lower, PERMISSION_MARKERS);
        boolean harnessHome = containsAny(lower, HOME_MARKERS);
        if (!permission && !harnessHome) {
            return Optional.empty();
        }
        return Optional.of(render(dataDir, dshHome));
    }

    /**
     * 拼提示正文。
     *
     * <p>{@code dataDir} / {@code dshHome} 为空时留成占位（不给假路径）：
     * 位置信息只在知道的时候才写出来，否则用户会照着一条不存在的路径去查。
     */
    static String render(String dataDir, String dshHome) {
        String data = blankTo(dataDir, "{LOOM_DATA_DIR}");
        String home = blankTo(dshHome, "~/.dsh");
        return "（这看起来是运行环境问题，不是模型的问题：\n"
                + "  1. 确认数据目录可写：" + data + "\n"
                + "  2. 确认 harness 的主目录可写：" + home + "\n"
                + "  3. Windows 上创建符号链接需要「开发者模式」或管理员权限；Linux 容器里通常没这个问题\n"
                + "  4. 也可以换「自研 Loop」引擎（api-direct），它不需要安装任何东西）";
    }

    private static boolean containsAny(String lower, List<String> markers) {
        for (String marker : markers) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
