package com.loom.agent.adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * 起外部 harness 子进程时<b>平台自己补</b>的环境变量（目前只有 {@code DSH_HOME}）。
 *
 * <h3>和 {@link HarnessEnv} 的关系</h3>
 * {@code DSH_HOME} 在 harness 子进程的白名单里（{@link HarnessEnv#PLATFORM_KEYS}）。
 * 那个白名单会<b>先清空</b>继承来的环境，所以本类的两条判定必须仍然成立：
 * <ul>
 *   <li>管理员显式设了（非空白）→ 值从父环境透传下来，本类看到它就<b>不覆盖</b>；</li>
 *   <li>没设（或只有空串）→ 本类注入 {@code {数据目录}/.dsh}。</li>
 * </ul>
 * 换句话说：白名单不决定 {@code DSH_HOME} 是什么，只保证"这个键允许出现在子进程环境里"。
 *
 * <h3>为什么 DSH_HOME 要落到数据目录</h3>
 * dsh 按 {@code $DSH_HOME} → {@code ~/.dsh} 的顺序解析自己的家目录，在里面搭 profile
 * （{@code profiles/headless/{package.json,cordis.yml,cordis.patch.yml,pnpm-workspace.yaml}}）
 * 并给 {@code profiles/node_modules} 建软链。以前这个值是空的，于是它落到 {@code $HOME/.dsh}——
 * 本机实测（Windows + 沙箱）{@code $HOME} 不可写，dsh 第一轮就
 * {@code EPERM: operation not permitted, open '…\.dsh\profiles\headless\cordis.yml'} 退出，
 * 用户看到的是"harness 以退出码 1 结束，且没有改动任何文件"，完全看不出是权限问题。
 *
 * <p>注入 {@code {数据目录}/.dsh} 之后：
 * <ul>
 *   <li>只依赖数据目录可写 —— 那个目录本来就是平台自己的，启动时已经验过（{@code StoreLock}）；</li>
 *   <li>跟着数据卷走：容器重建、换机器之后 profile 还在，不用重新搭一遍；</li>
 *   <li>和 {@code .secret-key}、{@code workspaces/} 同处一个可备份的地方（备份脚本只要列一份）；
 *       在那之前它躺在 {@code ~/.dsh}，容器重建即丢、备份清单里也不会有人想起它。</li>
 * </ul>
 *
 * <h3>只在"没显式设置"时注入</h3>
 * 管理员在 {@code .env} / compose / systemd 里显式给了 {@code DSH_HOME}（非空白）就<b>原样尊重</b>，
 * 平台不覆盖 —— 那是部署决策（例如把 dsh 状态放到单独的大盘或 tmpfs 上）。
 * <b>空串算"没设"</b>：{@code docker-compose.yml} 里写的是 {@code DSH_HOME: ${DSH_HOME:-}}，
 * 没配置的变量会被展开成空串，而不是"变量不存在"。
 *
 * <h3>为什么建目录失败只 WARN</h3>
 * 建目录只是"提前把问题摆到台面上"（例如数据目录只读时第一轮就能看到 WARN），
 * 不是运行的前提：dsh 自己会 {@code mkdir}。绝不能因为一个目录让整轮运行失败。
 */
public final class HarnessEnvironment {

    private static final Logger log = LoggerFactory.getLogger(HarnessEnvironment.class);

    /** dsh 的主目录环境变量（它自己按 {@code $DSH_HOME} → {@code ~/.dsh} 解析） */
    public static final String DSH_HOME = "DSH_HOME";

    /** harness 主目录在数据目录下的名字：{@code {数据目录}/.dsh} */
    static final String DSH_DIR_NAME = ".dsh";

    private HarnessEnvironment() {
    }

    /** 平台默认给 dsh 用的主目录：{@code {数据目录}/.dsh}（绝对路径、已规范化） */
    public static Path defaultDshHome(Path dataDir) {
        return dataDir.toAbsolutePath().normalize().resolve(DSH_DIR_NAME);
    }

    /**
     * 这一轮该不该注入 {@code DSH_HOME}、注入什么值。
     *
     * @param dataDir 数据根目录（{@code loom.data-dir}）；null 表示没有可回落的位置
     * @param env     子进程环境（{@link ProcessBuilder#environment()}）
     * @return 要注入的值；管理员已经显式设置过、或者没有数据目录时返回空
     */
    public static Optional<String> dshHomeOverride(Path dataDir, Map<String, String> env) {
        String explicit = env == null ? null : env.get(DSH_HOME);
        if (explicit != null && !explicit.isBlank()) {
            return Optional.empty();
        }
        if (dataDir == null) {
            return Optional.empty();
        }
        return Optional.of(defaultDshHome(dataDir).toString());
    }

    /**
     * 把 {@code DSH_HOME} 写进子进程环境（只在没显式设置时），并顺手把目录建出来。
     *
     * <p>调用点在 {@link CliAgentAdapter} 里"命令 → {@link ProcessBuilder}"之后、
     * {@code start()} 之前：环境变量必须在进程起来之前就位。
     *
     * @return 这一轮 harness 实际会用的 {@code DSH_HOME}（显式值或注入值）；都拿不到时 null
     */
    public static String apply(ProcessBuilder builder, Path dataDir) {
        if (builder == null) {
            return null;
        }
        Map<String, String> env = builder.environment();
        Optional<String> injected = dshHomeOverride(dataDir, env);
        if (injected.isEmpty()) {
            String explicit = env.get(DSH_HOME);
            if (explicit != null && !explicit.isBlank()) {
                log.info("[agent] DSH_HOME 已被显式设置（{}），平台不覆盖", explicit);
            } else {
                log.warn("[agent] 没有数据目录（loom.data-dir 为空），无法给 harness 注入 DSH_HOME");
            }
            return explicit;
        }
        String value = injected.get();
        env.put(DSH_HOME, value);
        log.info("[agent] 未显式设置 DSH_HOME，注入 {}（在数据目录下，跟着数据卷走）", value);
        ensureDirectory(Path.of(value));
        return value;
    }

    /**
     * 预建 harness 主目录；失败只 WARN。
     *
     * <p>失败原因几乎总是权限（{@code EPERM} / {@code EACCES}）：这时 harness 自己会在同一个
     * 位置再失败一次，由 {@link HarnessHints} 把"怎么办"追加到错误消息里。
     *
     * @return 目录最终存在时为 true
     */
    static boolean ensureDirectory(Path dir) {
        try {
            Files.createDirectories(dir);
            return true;
        } catch (IOException | RuntimeException e) {
            log.warn("[agent] 建不出 harness 主目录 {}（{}）—— 交给 harness 自己再试，本轮不因此失败",
                    dir, e.getMessage());
            return false;
        }
    }
}
