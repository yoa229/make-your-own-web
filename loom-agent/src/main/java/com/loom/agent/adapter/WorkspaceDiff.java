package com.loom.agent.adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 判断"这一轮 harness 到底改了什么"。
 *
 * <h3>为什么不能只看 {@code git status}</h3>
 * 曾经的主路径是 {@code git status --porcelain -- public}，也就是假设"改动一定会留在工作区里"。
 * 这个假设对<b>受限</b> harness 成立，对<b>不受限</b>的 harness（{@code dsh}：有 Bash、有写权限）
 * 不成立 —— 它会自己 {@code git add} + {@code git commit}。提交之后工作区是干净的，
 * {@code git status} 返回<b>空</b>，于是整轮改动被判成"零改动"：用户跑完看到一长串工作总结，
 * 平台却说"没有改动任何文件"。<b>检测假设错了，不是 harness 的错。</b>
 *
 * <h3>现在：三条信息，三路并集</h3>
 * <ol>
 *   <li>{@code files}：{@code public/} 的文件系统快照（相对路径 → {@code 大小:mtime}），
 *       <b>永远都做</b>。它不依赖 git 的任何状态，harness 提交与否都看得见 —— 这是主力；</li>
 *   <li>{@code dirty}：{@code git status --porcelain} 里的脏文件（相对 publicDir → 状态码）。
 *       用来补"内容改了、但大小和 mtime 恰好都一样"的极端情况；有 git 才有，可为空；</li>
 *   <li>{@code head}：{@code git rev-parse HEAD}。after 与 before 不同 = <b>harness 自己提交了</b>，
 *       于是再跑一次 {@code git diff --name-only <before> <after> -- public}，
 *       把只存在于新提交里的文件也补进来；没 git / 拿不到时是 {@code null}。</li>
 * </ol>
 *
 * <h3>路径命名</h3>
 * 三路统一成<b>相对 publicDir</b>：git 给的是相对仓库根的路径（{@code public/index.html}），
 * 这里剥掉 {@code public/} 前缀，见 {@link #publicRelative(String)}。
 * 不统一的话适配器里 {@code publicDir.resolve(path)} 会解析成 {@code public/public/index.html}。
 */
final class WorkspaceDiff {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceDiff.class);

    /** git 输出里的产物目录前缀：站点工作区本身就是仓库根（见 {@code SiteVersionService}） */
    private static final String PUBLIC_PREFIX = "public/";

    /** git 子命令的超时（git 在坏仓库上也可能卡住，不能拖垮一次运行） */
    private static final long GIT_TIMEOUT_SECONDS = 20;

    /**
     * 一次快照。
     *
     * @param files public 下的相对路径 → {@code 大小:mtime}（文件系统快照，<b>永远都做</b>）
     * @param dirty git status 的脏文件（相对 publicDir）→ 状态码（有 git 才有，可为空）
     * @param head  git {@code rev-parse HEAD}（有 git 才有；拿不到就是 null）
     */
    record Snapshot(Map<String, String> files, Map<String, String> dirty, String head) {
        Snapshot {
            files = files == null ? Map.of() : files;
            dirty = dirty == null ? Map.of() : dirty;
        }
    }

    /**
     * 三路并集的结果。
     *
     * @param paths      这一轮变化的所有相对 publicDir 路径，字典序、去重
     * @param fromCommit 其中<b>由新提交带来的</b>那些（工作区 / 文件属性这一路看不出来或也看得出来的）
     */
    record Change(List<String> paths, List<String> fromCommit) {
        Change {
            paths = paths == null ? List.of() : paths;
            fromCommit = fromCommit == null ? List.of() : fromCommit;
        }

        boolean isEmpty() {
            return paths.isEmpty();
        }

        /**
         * 改动<b>只能</b>由新提交解释：并集里的路径全部来自新提交那一份清单。
         * （fromCommit 一定是 paths 的子集，所以数量相等即集合相等。）
         */
        boolean onlyFromCommit() {
            return !paths.isEmpty() && paths.size() == fromCommit.size();
        }
    }

    /**
     * 拍快照：文件系统这一路永远做，git 那两条只在有仓库时才问。
     *
     * @param siteRoot 站点工作区（仓库根）
     * @param publicDir 产物目录
     * @param gitExe  git 可执行文件；为空或没有 {@code .git} 时只用文件系统快照
     */
    static Snapshot capture(Path siteRoot, Path publicDir, String gitExe) {
        // ① 文件系统快照 —— 从来没有"兜底"这回事了，它就是主路径
        Map<String, String> files = fileSnapshot(publicDir);
        if (gitExe == null || gitExe.isBlank()
                || siteRoot == null || !Files.isDirectory(siteRoot.resolve(".git"))) {
            return new Snapshot(files, Map.of(), null);
        }
        // ②③ git 的两条信息：任何一条拿不到都只是缺一条，不影响这次判定
        Map<String, String> dirty = gitPorcelain(siteRoot, gitExe);
        return new Snapshot(files, dirty == null ? Map.of() : dirty, gitHead(siteRoot, gitExe));
    }

    /**
     * 只看快照本身的差集：{@code files} 与 {@code dirty} 两路取并集（不需要仓库，纯函数）。
     *
     * <p>需要"harness 自己提交了"那一路时用 {@link #detect}。
     */
    static List<String> changed(Snapshot before, Snapshot after) {
        Set<String> paths = new TreeSet<>();
        addChanges(paths, before.files(), after.files());
        addChanges(paths, before.dirty(), after.dirty());
        return List.copyOf(paths);
    }

    /**
     * 完整判定：三路并集。
     *
     * @param siteRoot 站点工作区（仓库根），用来跑新提交的 diff
     * @param gitExe  git 可执行文件；为空则跳过提交那一路
     */
    static Change detect(Snapshot before, Snapshot after, Path siteRoot, String gitExe) {
        Set<String> paths = new TreeSet<>(changed(before, after));
        List<String> fromCommit = committedPaths(siteRoot, gitExe,
                before == null ? null : before.head(),
                after == null ? null : after.head());
        paths.addAll(fromCommit);
        return new Change(List.copyOf(paths), fromCommit);
    }

    /** 某个路径在跑完之后还存在吗（删除的不能报成"写入"） */
    static boolean exists(Path publicDir, String relativePath) {
        return Files.exists(publicDir.resolve(relativePath), LinkOption.NOFOLLOW_LINKS);
    }

    // ------------------------------------------------------------ 差集

    /** 同一张表里的"新增 / 消失 / 标记不同"（files 与 dirty 共用一套规则） */
    private static void addChanges(Set<String> out, Map<String, String> before, Map<String, String> after) {
        for (Map.Entry<String, String> entry : after.entrySet()) {
            if (!entry.getValue().equals(before.get(entry.getKey()))) {
                out.add(entry.getKey());
            }
        }
        for (String path : before.keySet()) {
            if (!after.containsKey(path)) {
                out.add(path); // 被删掉了（或脏状态消失了，例如 harness 提交了），也算改动
            }
        }
    }

    // ------------------------------------------------------------ git

    private static Map<String, String> gitPorcelain(Path siteRoot, String gitExe) {
        String output = run(siteRoot, gitExe, "git status", false,
                "-c", "core.quotepath=false", "status", "--porcelain", "-uall", "--", "public");
        return output == null ? null : parsePorcelain(output);
    }

    /** {@code rev-parse HEAD} 失败（空仓库 / 没有 git）就是 null —— 这是常态，不是错误 */
    private static String gitHead(Path siteRoot, String gitExe) {
        String output = run(siteRoot, gitExe, "git rev-parse HEAD", true,
                "rev-parse", "--verify", "HEAD");
        if (output == null) {
            return null;
        }
        String sha = output.trim();
        return sha.isEmpty() ? null : sha;
    }

    /**
     * harness 自己提交带来的产物改动（相对 publicDir）。
     *
     * <p>没提交 / 没 git / 命令跑失败一律返回空列表：这只是三路里的一路，
     * <b>不能</b>因为它挂了就把整轮判定判失败（文件系统快照还在）。
     */
    static List<String> committedPaths(Path siteRoot, String gitExe, String before, String after) {
        if (siteRoot == null || gitExe == null || gitExe.isBlank()) {
            return List.of();
        }
        if (before == null || after == null || before.equals(after)) {
            return List.of(); // 没有新提交（空仓库第一次提交时 before 为 null，交给另外两路）
        }
        String output = run(siteRoot, gitExe, "git diff --name-only", false,
                "-c", "core.quotepath=false", "diff", "--name-only", before, after, "--", "public");
        if (output == null) {
            log.warn("[agent] 取不到 {}..{} 的提交差异，这一次只用文件系统 / git 状态两路判定",
                    shortSha(before), shortSha(after));
            return List.of();
        }
        return parseNameOnly(output);
    }

    /** 解析 {@code XY path}；重命名行形如 {@code R  old -> new} */
    static Map<String, String> parsePorcelain(String output) {
        Map<String, String> entries = new LinkedHashMap<>();
        if (output == null) {
            return entries;
        }
        for (String line : output.split("\\R")) {
            if (line.length() < 4) {
                continue;
            }
            String status = line.substring(0, 2);
            String path = line.substring(3).trim();
            int arrow = path.indexOf(" -> ");
            if (arrow >= 0) {
                path = path.substring(arrow + 4);
            }
            String relative = publicRelative(path);
            if (relative != null) {
                entries.put(relative, status);
            }
        }
        return entries;
    }

    /** 解析 {@code git diff --name-only} 的输出：每行一个相对<b>仓库根</b>的路径 */
    static List<String> parseNameOnly(String output) {
        Set<String> paths = new LinkedHashSet<>();
        if (output == null) {
            return List.of();
        }
        for (String line : output.split("\\R")) {
            String relative = publicRelative(line);
            if (relative != null) {
                paths.add(relative);
            }
        }
        List<String> sorted = new ArrayList<>(paths);
        sorted.sort(String::compareTo);
        return List.copyOf(sorted);
    }

    /**
     * <b>路径命名的唯一出入口</b>：git 给的是相对仓库根的路径（{@code public/index.html}），
     * 快照的 key 是相对 publicDir 的（{@code index.html}）。
     * 三路必须统一成后者，否则适配器里 {@code publicDir.resolve(path)} 会解析错。
     *
     * @return 相对 publicDir 的路径；不在产物目录下（或就是 {@code public/} 本身）时返回 null
     */
    static String publicRelative(String repoRelativePath) {
        if (repoRelativePath == null) {
            return null;
        }
        String path = unquote(repoRelativePath.trim()).replace('\\', '/');
        while (path.startsWith("./")) {
            path = path.substring(2);
        }
        if (!path.startsWith(PUBLIC_PREFIX)) {
            // 只关心产物目录；站点根下的其它脏文件（笔记、锁文件…）不算这次运行的结果
            return null;
        }
        String relative = path.substring(PUBLIC_PREFIX.length());
        return relative.isBlank() ? null : relative;
    }

    private static String unquote(String value) {
        if (value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
            String body = value.substring(1, value.length() - 1);
            return body.replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return value;
    }

    /**
     * 跑一条 git 命令。
     *
     * @param label 只用于日志，例如 {@code "git status"}
     * @param quiet true 时不打 WARN（例如"仓库还没有任何提交"是常态）
     * @return stdout（stderr 已合并）；失败 / 超时 / 跑不起来都返回 null
     */
    private static String run(Path siteRoot, String gitExe, String label, boolean quiet, String... args) {
        List<String> command = new ArrayList<>();
        command.add(gitExe);
        command.addAll(List.of(args));
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(siteRoot.toFile());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output;
            try (var in = process.getInputStream()) {
                output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.warn("[agent] {} 超时（{}s），忽略这一路", label, GIT_TIMEOUT_SECONDS);
                return null;
            }
            if (process.exitValue() != 0) {
                if (quiet) {
                    log.debug("[agent] {} 退出码 {}：{}", label, process.exitValue(), firstLine(output));
                } else {
                    log.warn("[agent] {} 退出码 {}，忽略这一路：{}",
                            label, process.exitValue(), firstLine(output));
                }
                return null;
            }
            return output;
        } catch (IOException e) {
            if (quiet) {
                log.debug("[agent] 跑不了 {}（{}）", label, e.getMessage());
            } else {
                log.warn("[agent] 跑不了 {}（{}），忽略这一路", label, e.getMessage());
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static String shortSha(String sha) {
        return sha != null && sha.length() > 8 ? sha.substring(0, 8) : sha;
    }

    // ------------------------------------------------------------ 文件系统

    private static Map<String, String> fileSnapshot(Path publicDir) {
        Map<String, String> entries = new LinkedHashMap<>();
        if (publicDir == null || !Files.isDirectory(publicDir)) {
            return entries;
        }
        try (Stream<Path> walk = Files.walk(publicDir)) {
            for (Path path : walk.filter(Files::isRegularFile).toList()) {
                try {
                    long size = Files.size(path);
                    long modified = Files.getLastModifiedTime(path).toMillis();
                    entries.put(publicDir.relativize(path).toString().replace('\\', '/'),
                            size + ":" + modified);
                } catch (IOException e) {
                    log.debug("[agent] 读取文件属性失败 {}: {}", path, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("[agent] 扫描 {} 失败: {}", publicDir, e.getMessage());
        }
        return entries;
    }

    private static String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String[] lines = text.split("\\R", 2);
        return lines[0];
    }

    private WorkspaceDiff() {
    }
}
