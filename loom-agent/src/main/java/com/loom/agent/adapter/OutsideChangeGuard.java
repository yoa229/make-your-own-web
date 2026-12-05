package com.loom.agent.adapter;

import com.loom.common.config.LoomProperties;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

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
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 最后一道防线：<b>运行前后各拍一次"站点目录之外"的快照，不一致就报警并让这次运行失败</b>。
 *
 * <h3>为什么需要它</h3>
 * 外部 harness 是以<b>服务器当前登录用户</b>的身份跑的（{@code ProcessBuilder.directory()}
 * 只是"从哪个目录开始"，不是沙箱）。工具白名单和权限模式（见 {@link HarnessSandbox}）
 * 是第一道防线，但它们是<b>harness 自己</b>在遵守规则 —— 版本升级、配置漂移、
 * 用户级 {@code hooks}、MCP 服务器，任何一种都可能把口子重新打开。
 * 平台不能只信外部进程的自觉，所以自己数一遍：<b>这次运行期间，Loom 自己的源码树有没有被动过</b>。
 *
 * <h3>看什么</h3>
 * <ul>
 *   <li>主路径：项目根上有 {@code .git} 时，跑 {@code git status --porcelain -uall}，
 *       前后两次输出做差集 —— 一个文件的改动、新增、删除都逃不掉，而且不需要读文件内容；</li>
 *   <li>兜底：没有 git 时，对 {@code loom-*&#47;src}、{@code frontend/src}、{@code docs}、
 *       {@code deploy}、{@code scripts} 取 {@code 大小+mtime}（只 stat，不读内容）。
 *       <b>不扫 .git 目录</b>：{@code git status} 自己会刷新 {@code .git/index} 的 mtime，
 *       把它算进来就会自己吓自己；有 git 时主路径本来就已经覆盖了 .git 里记录的一切。</li>
 * </ul>
 *
 * <p>站点自己的产物目录<b>不算</b>"站外"：它在 {@code {data-dir}/workspaces/…} 里，
 * 而 {@code loom-data/} 是 {@code .gitignore} 里的忽略项，git 视角下天然不在差集里。
 *
 * <h3>可关闭</h3>
 * 设置项 {@code harness.outside-check}（默认 true）。开发时会同时改站点和后端源码，
 * 不关掉就会被自己绊到；关掉之后本类什么也不做（{@link #snapshot()} 返回 null）。
 */
@Component
public class OutsideChangeGuard {

    private static final Logger log = LoggerFactory.getLogger(OutsideChangeGuard.class);

    /** 兜底快照要扫的目录（相对项目根）；{@code loom-*} 按前缀匹配 */
    private static final List<String> FALLBACK_SCOPES = List.of(
            "frontend/src", "docs", "deploy", "scripts");

    /** 兜底快照最多扫这么多文件（防止把整个源码树 stat 到天荒地老） */
    private static final int MAX_FILES = 20000;

    /** 报错消息里最多列这么多路径 */
    private static final int MAX_REPORTED = 10;

    private final SettingsService settings;
    private final LoomProperties properties;

    /** 被监视的项目根（Loom 自己的工作目录） */
    private final Path projectRoot;

    /**
     * Spring 用这个；被监视的根 = 后端进程的工作目录（Loom 自己的源码树）。
     *
     * <p>{@code @Autowired} 是必须的：本类还有第二个（包内可见的）构造器给测试用，
     * 有多个构造器时 Spring 不会自己挑，只会去要一个无参构造器 —— 然后启动失败。
     */
    @Autowired
    public OutsideChangeGuard(SettingsService settings, LoomProperties properties) {
        this(settings, properties, Path.of(System.getProperty("user.dir", ".")));
    }

    /** 测试用：把被监视的根换成临时目录 */
    OutsideChangeGuard(SettingsService settings, LoomProperties properties, Path projectRoot) {
        this.settings = settings;
        this.properties = properties;
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
    }

    /** 这次运行要不要查（设置项 harness.outside-check） */
    public boolean enabled() {
        return settings.booleanValue(AppSetting.HARNESS_OUTSIDE_CHECK);
    }

    public Path projectRoot() {
        return projectRoot;
    }

    /**
     * 拍一次快照。
     *
     * @return 快照；关掉了、或者这个根根本没法观察时返回 {@code null}
     */
    public Snapshot snapshot() {
        if (!enabled()) {
            return null;
        }
        if (!Files.isDirectory(projectRoot)) {
            return null;
        }
        String gitExe = properties.gitExe();
        if (Files.isDirectory(projectRoot.resolve(".git")) && gitExe != null && !gitExe.isBlank()) {
            Map<String, String> porcelain = gitPorcelain(gitExe);
            if (porcelain != null) {
                return new Snapshot(porcelain);
            }
        }
        return new Snapshot(fileSnapshot());
    }

    /**
     * 两次快照的差集（新增 / 修改 / 删除），按字典序。
     *
     * <p>任意一边为 {@code null}（没拍成 / 功能关掉了）时返回空表 —— 不查就是没发现。
     */
    public List<String> changed(Snapshot before, Snapshot after) {
        if (before == null || after == null) {
            return List.of();
        }
        Set<String> paths = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : after.entries().entrySet()) {
            if (!entry.getValue().equals(before.entries().get(entry.getKey()))) {
                paths.add(entry.getKey());
            }
        }
        for (String path : before.entries().keySet()) {
            if (!after.entries().containsKey(path)) {
                paths.add(path);
            }
        }
        return paths.stream().sorted().toList();
    }

    /** 给日志和报错消息用的路径清单：最多 {@value #MAX_REPORTED} 条，多的折算成"等 N 个" */
    public static String describe(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return "（无）";
        }
        List<String> shown = paths.size() <= MAX_REPORTED ? paths : paths.subList(0, MAX_REPORTED);
        String text = String.join("、", shown);
        return paths.size() <= MAX_REPORTED
                ? text : text + " 等 " + paths.size() + " 个文件";
    }

    // ------------------------------------------------------------ git

    private Map<String, String> gitPorcelain(String gitExe) {
        try {
            ProcessBuilder builder = new ProcessBuilder(
                    gitExe, "-c", "core.quotepath=false", "status", "--porcelain", "-uall");
            builder.directory(projectRoot.toFile());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output;
            try (var in = process.getInputStream()) {
                output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.warn("[guard] git status 超时，退回目录快照");
                return null;
            }
            if (process.exitValue() != 0) {
                log.warn("[guard] git status 退出码 {}，退回目录快照: {}", process.exitValue(), firstLine(output));
                return null;
            }
            return parsePorcelain(output);
        } catch (IOException e) {
            log.warn("[guard] 跑不了 git status（{}），退回目录快照", e.getMessage());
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

    private static String firstLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        return text.split("\\R", 2)[0];
    }

    // ------------------------------------------------------------ 兜底：文件系统

    private Map<String, String> fileSnapshot() {
        Map<String, String> entries = new LinkedHashMap<>();
        for (Path dir : scopes()) {
            try (Stream<Path> walk = Files.walk(dir)) {
                List<Path> files = walk.filter(Files::isRegularFile).limit(MAX_FILES).toList();
                for (Path file : files) {
                    try {
                        long size = Files.size(file);
                        long modified = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis();
                        entries.put(projectRoot.relativize(file).toString().replace('\\', '/'),
                                size + ":" + modified);
                    } catch (IOException e) {
                        log.debug("[guard] 读取文件属性失败 {}: {}", file, e.getMessage());
                    }
                }
            } catch (IOException e) {
                log.warn("[guard] 扫描 {} 失败: {}", dir, e.getMessage());
            }
        }
        return entries;
    }

    /** 兜底快照的扫描范围：固定几项 + 项目根下的 {@code loom-*&#47;src} */
    private List<Path> scopes() {
        List<Path> dirs = new ArrayList<>();
        for (String scope : FALLBACK_SCOPES) {
            Path dir = projectRoot.resolve(scope);
            if (Files.isDirectory(dir)) {
                dirs.add(dir);
            }
        }
        try (Stream<Path> children = Files.list(projectRoot)) {
            children.filter(Files::isDirectory)
                    .filter(path -> path.getFileName().toString().startsWith("loom-"))
                    .map(path -> path.resolve("src"))
                    .filter(Files::isDirectory)
                    .sorted()
                    .forEach(dirs::add);
        } catch (IOException e) {
            log.warn("[guard] 列项目根失败: {}", e.getMessage());
        }
        return dirs;
    }

    /** 一次快照：相对路径 → 变化标记（git 状态码 / 大小+mtime） */
    public record Snapshot(Map<String, String> entries) {
    }
}
