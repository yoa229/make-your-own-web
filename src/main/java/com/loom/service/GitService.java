package com.loom.service;

import com.loom.config.LoomProperties;
import com.loom.dto.Dtos;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class GitService {
    private final WorkspaceService workspace;
    private final String gitExe;

    public GitService(WorkspaceService workspace, LoomProperties properties) {
        this.workspace = workspace;
        String configured = properties.gitExe();
        this.gitExe = configured != null && Files.isRegularFile(Path.of(configured)) ? configured : "git";
    }

    public void ensureRepository(String siteId) {
        Path dir = workspace.siteDir(siteId);
        try {
            Files.createDirectories(dir);
            if (!Files.exists(dir.resolve(".git"))) {
                run(dir, "init", "-b", "main");
                run(dir, "config", "user.name", "Loom");
                run(dir, "config", "user.email", "loom@local");
                run(dir, "config", "core.autocrlf", "false");
                Path ignore = dir.resolve(".gitignore");
                if (!Files.exists(ignore)) {
                    Files.writeString(ignore, "node_modules/\n.DS_Store\n*.log\n", StandardCharsets.UTF_8);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法初始化 Git 仓库", e);
        }
    }

    public String commitAll(String siteId, String message) {
        ensureRepository(siteId);
        Path dir = workspace.siteDir(siteId);
        String status = run(dir, "status", "--porcelain");
        if (status.isBlank()) {
            return null;
        }
        run(dir, "add", "-A");
        run(dir, "commit", "-m", message);
        return run(dir, "rev-parse", "--short", "HEAD").trim();
    }

    public List<Dtos.GitCommitView> log(String siteId) {
        Path dir = workspace.siteDir(siteId);
        if (!Files.exists(dir.resolve(".git"))) {
            return List.of();
        }
        String raw = run(dir, "log", "--pretty=format:%H%x1f%h%x1f%aI%x1f%s", "-n", "30");
        if (raw.isBlank()) {
            return List.of();
        }
        List<Dtos.GitCommitView> result = new ArrayList<>();
        for (String line : raw.split("\\R")) {
            String[] parts = line.split("\\u001f", 4);
            if (parts.length < 4) continue;
            int files = 0, insertions = 0, deletions = 0;
            try {
                String stat = run(dir, "show", "--numstat", "--format=", parts[0]);
                for (String s : stat.split("\\R")) {
                    String[] cols = s.split("\\t");
                    if (cols.length >= 3 && !cols[0].equals("-")) {
                        files++;
                        insertions += Integer.parseInt(cols[0]);
                        deletions += Integer.parseInt(cols[1]);
                    }
                }
            } catch (Exception ignored) {}
            result.add(new Dtos.GitCommitView(parts[0], parts[1], parts[3], parts[2],
                    files, insertions, deletions));
        }
        return result;
    }

    public String rollback(String siteId, String sha) {
        Path dir = workspace.siteDir(siteId);
        ensureRepository(siteId);
        if (!sha.matches("[0-9a-f]{7,40}")) {
            throw new IllegalArgumentException("非法提交标识");
        }
        run(dir, "clean", "-fd");
        run(dir, "read-tree", "-u", "--reset", sha);
        String status = run(dir, "status", "--porcelain");
        if (status.isBlank()) {
            return null;
        }
        String shortSha = run(dir, "rev-parse", "--short", sha).trim();
        run(dir, "commit", "-m", "rollback to " + shortSha);
        return run(dir, "rev-parse", "--short", "HEAD").trim();
    }

    public String head(String siteId) {
        Path dir = workspace.siteDir(siteId);
        if (!Files.exists(dir.resolve(".git"))) return null;
        try {
            return run(dir, "rev-parse", "--short", "HEAD").trim();
        } catch (Exception e) {
            return null;
        }
    }

    private String run(Path dir, String... args) {
        List<String> command = new ArrayList<>();
        command.add(gitExe);
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        try {
            Process process = pb.start();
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
            throw new IllegalStateException("无法执行 Git。请确认已安装 Git，或设置 LOOM_GIT_EXE。", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Git 操作被中断", e);
        }
    }
}
