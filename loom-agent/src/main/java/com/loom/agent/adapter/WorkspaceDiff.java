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
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 判断"这一轮 harness 到底改了什么"。
 *
 * <h3>主路径：{@code git status --porcelain}</h3>
 * 站点工作区本身就是仓库根（见 {@code SiteVersionService}），{@code public/} 在里面，
 * 所以 {@code git status --porcelain -- public} 就是"这一轮之后 public/ 的脏文件清单"。
 * 光看 after 还不够 —— 之前几轮可能已经留下未提交的改动；
 * 于是<b>启动前后各拍一次快照，差集才是本轮写的文件</b>。
 *
 * <h3>兜底：目录快照</h3>
 * 站点还没有 {@code .git}（或机器上没有 git）时退回文件系统快照：
 * 相对路径 → {@code 大小:mtime}。这同样能回答"这一轮动了哪些文件"，
 * 只是分不清"改了内容"和"只 touch 了一下"。零改动判定不受影响。
 */
final class WorkspaceDiff {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceDiff.class);

    /** 一次快照：public 下的相对路径 → 变化标记（git 状态码 / 大小+mtime） */
    record Snapshot(Map<String, String> entries) {
        boolean isEmpty() {
            return entries.isEmpty();
        }
    }

    /**
     * 拍快照。
     *
     * @param siteRoot 站点工作区（仓库根）
     * @param publicDir 产物目录
     * @param gitExe  git 可执行文件；为空时只用文件系统快照
     */
    static Snapshot capture(Path siteRoot, Path publicDir, String gitExe) {
        if (gitExe != null && !gitExe.isBlank() && Files.isDirectory(siteRoot.resolve(".git"))) {
            Map<String, String> porcelain = gitPorcelain(siteRoot, gitExe);
            if (porcelain != null) {
                return new Snapshot(porcelain);
            }
        }
        return new Snapshot(fileSnapshot(publicDir));
    }

    /** 本轮真正变化（新增 / 修改 / 删除）的相对路径，按字典序 */
    static List<String> changed(Snapshot before, Snapshot after) {
        List<String> paths = new ArrayList<>();
        for (Map.Entry<String, String> entry : after.entries().entrySet()) {
            String previous = before.entries().get(entry.getKey());
            if (!entry.getValue().equals(previous)) {
                paths.add(entry.getKey());
            }
        }
        for (String path : before.entries().keySet()) {
            if (!after.entries().containsKey(path)) {
                paths.add(path); // 被删掉了，也算改动
            }
        }
        paths.sort(String::compareTo);
        return paths;
    }

    /** 某个路径在跑完之后还存在吗（删除的不能报成"写入"） */
    static boolean exists(Path publicDir, String relativePath) {
        return Files.exists(publicDir.resolve(relativePath), LinkOption.NOFOLLOW_LINKS);
    }

    // ------------------------------------------------------------ git

    private static Map<String, String> gitPorcelain(Path siteRoot, String gitExe) {
        try {
            ProcessBuilder builder = new ProcessBuilder(
                    gitExe, "-c", "core.quotepath=false", "status", "--porcelain", "-uall", "--", "public");
            builder.directory(siteRoot.toFile());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output;
            try (var in = process.getInputStream()) {
                output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.warn("[agent] git status 超时，退回目录快照");
                return null;
            }
            if (process.exitValue() != 0) {
                log.warn("[agent] git status 退出码 {}，退回目录快照: {}",
                        process.exitValue(), firstLine(output));
                return null;
            }
            return parsePorcelain(output);
        } catch (IOException e) {
            log.warn("[agent] 跑不了 git status（{}），退回目录快照", e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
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
            path = unquote(path);
            if (!path.startsWith("public/")) {
                // 只关心产物目录；站点根下的其它脏文件（笔记、锁文件…）不算这次运行的结果
                continue;
            }
            path = path.substring("public/".length());
            if (!path.isBlank()) {
                entries.put(path.replace('\\', '/'), status);
            }
        }
        return entries;
    }

    private static String unquote(String value) {
        if (value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
            String body = value.substring(1, value.length() - 1);
            return body.replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return value;
    }

    // ------------------------------------------------------------ 文件系统

    private static Map<String, String> fileSnapshot(Path publicDir) {
        Map<String, String> entries = new LinkedHashMap<>();
        if (!Files.isDirectory(publicDir)) {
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
