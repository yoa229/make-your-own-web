package com.loom.site.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.config.LoomProperties;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.site.dto.SiteDtos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 站点的版本检查点 —— 直接用 Git，不再自建版本表。
 *
 * <p>站点工作区本身就是仓库根，AI 对 {@code public/} 的写入天然被 {@code git add -A} 捕获。
 * 回滚用 {@code read-tree -u --reset} + 新提交，<b>不改写历史</b>，所以时间线永远可追溯。
 */
@Service
public class SiteVersionService {

    private static final Logger log = LoggerFactory.getLogger(SiteVersionService.class);

    /** 时间线最多返回多少条，避免大仓库把界面拖慢 */
    private static final int MAX_COMMITS = 30;

    private final WorkspaceStore workspace;
    private final String gitExe;

    public SiteVersionService(WorkspaceStore workspace, LoomProperties properties) {
        this.workspace = workspace;
        String configured = properties.gitExe();
        this.gitExe = configured != null && Files.isRegularFile(Path.of(configured)) ? configured : "git";
    }

    // ------------------------------------------------------------ 仓库

    public void ensureRepository(String siteId) {
        Path dir = workspace.siteRoot(siteId);
        try {
            Files.createDirectories(dir);
            if (Files.exists(dir.resolve(".git"))) {
                return;
            }
            run(dir, "init", "-b", "main");
            run(dir, "config", "user.name", "Loom");
            run(dir, "config", "user.email", "loom@local");
            run(dir, "config", "core.autocrlf", "false");
            Path ignore = dir.resolve(".gitignore");
            if (!Files.exists(ignore)) {
                Files.writeString(ignore, "node_modules/\n.DS_Store\n*.log\n", StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法初始化站点仓库: " + siteId, e);
        }
    }

    /**
     * 把工作区全部改动提交。
     *
     * @return 短 SHA；没有变化时返回 null
     */
    public String commitAll(String siteId, String message) {
        ensureRepository(siteId);
        Path dir = workspace.siteRoot(siteId);
        if (run(dir, "status", "--porcelain").isBlank()) {
            return null;
        }
        run(dir, "add", "-A");
        run(dir, "commit", "-m", message);
        return run(dir, "rev-parse", "--short", "HEAD").trim();
    }

    // ------------------------------------------------------------ 历史

    public List<SiteDtos.VersionView> log(String siteId) {
        Path dir = workspace.siteRoot(siteId);
        if (!Files.exists(dir.resolve(".git"))) {
            return List.of();
        }
        String raw;
        try {
            raw = run(dir, "log", "--pretty=format:%H%x1f%h%x1f%aI%x1f%s", "-n", String.valueOf(MAX_COMMITS));
        } catch (IllegalStateException e) {
            // 空仓库（还没有任何提交）
            return List.of();
        }
        if (raw.isBlank()) {
            return List.of();
        }
        List<SiteDtos.VersionView> versions = new ArrayList<>();
        for (String line : raw.split("\\R")) {
            String[] parts = line.split("\\u001f", 4);
            if (parts.length < 4) {
                continue;
            }
            int files = 0;
            int insertions = 0;
            int deletions = 0;
            try {
                String stat = run(dir, "show", "--numstat", "--format=", parts[0]);
                for (String row : stat.split("\\R")) {
                    String[] cols = row.split("\\t");
                    if (cols.length >= 3 && !"-".equals(cols[0])) {
                        files++;
                        insertions += Integer.parseInt(cols[0]);
                        deletions += Integer.parseInt(cols[1]);
                    }
                }
            } catch (Exception ignored) {
                // 统计失败不影响时间线本身
            }
            versions.add(new SiteDtos.VersionView(
                    parts[0], parts[1], parts[3], parts[2], files, insertions, deletions));
        }
        return versions;
    }

    // ------------------------------------------------------------ 回滚

    /**
     * 把工作区回退到某个提交的树，并生成一个<b>新的</b>提交记录这次回滚。
     *
     * @return 新的短 SHA；本来就没有差异时返回 null
     */
    public String rollback(String siteId, String sha) {
        if (sha == null || !sha.matches("[0-9a-f]{7,40}")) {
            throw new BizException(ErrorCode.PARAM_INVALID, "非法的提交标识");
        }
        ensureRepository(siteId);
        Path dir = workspace.siteRoot(siteId);

        run(dir, "clean", "-fd");
        run(dir, "read-tree", "-u", "--reset", sha);
        if (run(dir, "status", "--porcelain").isBlank()) {
            return null;
        }
        String shortSha = run(dir, "rev-parse", "--short", sha).trim();
        run(dir, "commit", "-m", "rollback to " + shortSha);
        String head = run(dir, "rev-parse", "--short", "HEAD").trim();
        log.info("[site] 站点 {} 已回滚到 {}（新提交 {}）", siteId, shortSha, head);
        return head;
    }

    public String head(String siteId) {
        Path dir = workspace.siteRoot(siteId);
        if (!Files.exists(dir.resolve(".git"))) {
            return null;
        }
        try {
            return run(dir, "rev-parse", "--short", "HEAD").trim();
        } catch (IllegalStateException e) {
            return null;
        }
    }

    // ------------------------------------------------------------ 子进程

    private String run(Path dir, String... args) {
        List<String> command = new ArrayList<>();
        command.add(gitExe);
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir.toFile());
        builder.redirectErrorStream(true);
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        try {
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("Git 操作超时");
            }
            if (process.exitValue() != 0) {
                throw new IllegalStateException("Git 操作失败: " + output.trim());
            }
            return output;
        } catch (IOException e) {
            throw new IllegalStateException(
                    "无法执行 Git，请确认已安装并配置 loom.git-exe", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Git 操作被中断", e);
        }
    }
}
