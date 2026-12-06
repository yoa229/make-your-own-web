package com.loom.agent.adapter;

import com.loom.agent.service.RunRegistry;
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
 * <h3>★ 第二个盲区：别的站点（跨站点篡改）</h3>
 * 上面那套只盯<b>产品源码</b>。所有站点的工作区是同一个数据卷上的<b>兄弟目录</b>
 * （{@code {data-dir}/workspaces/{siteId}/public}），harness 以同一个 uid 跑，
 * {@code cwd} 只是"从哪儿开始"——<b>另一个站点根本不在上面那张扫描表的范围里</b>。
 * 于是 {@code dsh} 一条 {@code cat ../<另一个siteId>/public/index.html} 就跨了站，
 * 而且（在这次改动之前）连一条日志都不会留下。
 *
 * <p>现在加了第二路核查（{@link #otherSitesSnapshot} / {@link #otherSitesChanged}）：
 * 运行前后各给"<b>别的站点</b>"的工作区拍一次 {@code 大小+mtime}（不读内容），差集非空就
 * <b>记 ERROR + 推一条 failed 的 check 事件</b>。三条排除规则见 {@link #otherSitesSnapshot}。
 *
 * <p><b>它只报警，不让这次运行失败</b>，也不是设置项。理由：另一个站点的运行可能
 * 恰好在这期间结束或开始（站点锁只保证"同一站点不并发"，不保证"一次运行独占整个数据卷"），
 * 那种竞态无法与真实篡改区分。既然判据本身有噪声，就不该让它有"废掉一整轮成果"的权限 ——
 * 报警 + 人工核对是它该做的事。也刻意不做成开关：它不花用户的运行，关掉它只会让
 * "跨站点互相看不见"这个盲区重新变成没人知道的黑洞（产品源码那一路才需要开关，
 * 因为那一路会让运行失败）。
 *
 * <h3>可关闭（仅限产品源码那一路）</h3>
 * 设置项 {@code harness.outside-check}（默认 true）。开发时会同时改站点和后端源码，
 * 不关掉就会被自己绊到；关掉之后 {@link #snapshot()} 返回 null，<b>产品源码核查整条不做</b>。
 * 跨站点那一路<b>不受它控制</b>（见上：它不失败，没有关掉的理由）。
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

    /** 站点工作区在数据根下的目录名：{@code {data-dir}/workspaces/{siteId}/public} */
    static final String WORKSPACES_DIR = "workspaces";

    private final SettingsService settings;
    private final LoomProperties properties;

    /**
     * 站点级租约（{@link RunRegistry#runningSiteIds()}）：<b>正在运行的站点要从跨站点核查里排除</b>。
     *
     * <p>不排除会造成大量误报：本平台允许<b>不同站点</b>同时跑（站点锁只锁"同一个站点"），
     * 那些站点本来就在合法地写自己的 {@code public/}，落到这里就是"别的站点被动了"。
     * 为空（单元测试、或没接线）时只是不排除，其余行为不变。
     */
    private final RunRegistry runs;

    /** 被监视的项目根（Loom 自己的工作目录） */
    private final Path projectRoot;

    /**
     * Spring 用这个；被监视的根 = 后端进程的工作目录（Loom 自己的源码树）。
     *
     * <p>{@code @Autowired} 是必须的：本类还有别的（包内可见的）构造器给测试用，
     * 有多个构造器时 Spring 不会自己挑，只会去要一个无参构造器 —— 然后启动失败。
     */
    @Autowired
    public OutsideChangeGuard(SettingsService settings, LoomProperties properties, RunRegistry runs) {
        this(settings, properties, Path.of(System.getProperty("user.dir", ".")), runs);
    }

    /** 测试用：不接站点租约（跨站点核查照做，只是不排除正在运行的站点） */
    OutsideChangeGuard(SettingsService settings, LoomProperties properties, Path projectRoot) {
        this(settings, properties, projectRoot, null);
    }

    /** 测试用：把被监视的根换成临时目录、并把站点租约换成一个可控的实现 */
    OutsideChangeGuard(SettingsService settings, LoomProperties properties, Path projectRoot,
                       RunRegistry runs) {
        this.settings = settings;
        this.properties = properties;
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.runs = runs;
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

    // ------------------------------------------------------------ 跨站点（第二个盲区）

    /**
     * 给"<b>别的站点</b>"的工作区拍一份快照。
     *
     * <h3>扫什么</h3>
     * {@code {data-dir}/workspaces/*} 下<b>每一个站点目录</b>（含它自己的 {@code public/} 与
     * {@code .git}，相对该站点目录记路径），每个文件只取 {@code 大小+mtime} ——
     * <b>不读内容</b>。站点通常只有几十个文件，成本可以接受；总量到 {@value #MAX_FILES}
     * 条就停（超了记一条 WARN，宁可不完整也不要拖慢每一次运行）。
     *
     * <h3>三条排除（缺一条就会变成噪声机器）</h3>
     * <ol>
     *   <li><b>当前站点</b>：它就是这一轮的产物目录，动它是正常运行；</li>
     *   <li><b>正在运行的站点</b>（{@link RunRegistry#runningSiteIds()}）：站点锁只保证
     *       "同一个站点不并发"，不同站点<b>可以同时跑</b>，它们本来就在合法地写自己的目录；</li>
     *   <li><b>上一份快照里被排除过的站点</b>（{@code alreadyRunning}）：一个站点可能在这期间
     *       刚好开始 / 结束运行 —— 只要它在<b>任意一端</b>被排除，就整轮不算它，
     *       否则"开始跑"会表现为"文件凭空消失"、"跑完"会表现为"文件凭空出现"。</li>
     * </ol>
     *
     * @param dataDir       数据根目录（{@code loom.data-dir}）；null 或目录不存在时返回空快照
     * @param currentSiteId 当前站点 id（这一轮自己动的文件不算"别的站点"）
     * @param alreadyRunning 上一份快照排除过的站点（第一次传空集合）
     * @return 快照 + 这一轮被排除的站点集合（下次调用要把它传回来）
     */
    public OtherSites otherSitesSnapshot(Path dataDir, String currentSiteId, Set<String> alreadyRunning) {
        Set<String> excluded = new LinkedHashSet<>();
        if (currentSiteId != null && !currentSiteId.isBlank()) {
            excluded.add(currentSiteId);
        }
        if (alreadyRunning != null) {
            excluded.addAll(alreadyRunning);
        }
        if (runs != null) {
            excluded.addAll(runs.runningSiteIds());
        }
        if (dataDir == null) {
            // 没配数据目录 = 没有站点工作区可看。不是错误，只是这一路核查没东西可查
            return new OtherSites(Map.of(), excluded);
        }
        Path workspaces = dataDir.resolve(WORKSPACES_DIR);
        if (!Files.isDirectory(workspaces)) {
            // 数据目录还没建出 workspaces/（新装、或测试用的临时目录）：同样不是错误
            log.debug("[guard] 没有站点工作区目录 {}，本轮跳过跨站点核查", workspaces);
            return new OtherSites(Map.of(), excluded);
        }
        Map<String, String> entries = new LinkedHashMap<>();
        try (Stream<Path> children = Files.list(workspaces)) {
            List<Path> sites = children.filter(Files::isDirectory).sorted().toList();
            for (Path siteDir : sites) {
                String siteId = siteDir.getFileName().toString();
                if (excluded.contains(siteId)) {
                    continue;
                }
                collectSite(siteDir, siteId, entries);
            }
        } catch (IOException e) {
            log.warn("[guard] 列站点工作区失败 {}: {}", workspaces, e.getMessage());
        }
        return new OtherSites(entries, excluded);
    }

    /**
     * 两次跨站点快照的差集，按<b>站点</b>分组。
     *
     * <p>{@code after} 里被排除的站点整轮不算（见 {@link #otherSitesSnapshot} 的第 3 条）：
     * 一个站点在这期间开始运行，它的文件会从 {@code after} 里消失，那不是"篡改"。
     *
     * @return 站点 id → 该站点内被改动的文件（相对该站点目录，新增 / 修改 / 删除都算）；
     *         没有任何改动时返回空表
     */
    public Map<String, List<String>> otherSitesChanged(OtherSites before, OtherSites after) {
        if (before == null || after == null) {
            return Map.of();
        }
        Set<String> dropped = after.excludedSiteIds();
        List<String> changed = changed(new Snapshot(before.entries()), new Snapshot(after.entries()));
        Map<String, List<String>> bySite = new LinkedHashMap<>();
        for (String key : changed) {
            int slash = key.indexOf('/');
            String siteId = slash <= 0 ? key : key.substring(0, slash);
            if (dropped.contains(siteId)) {
                continue;
            }
            String path = slash <= 0 ? "" : key.substring(slash + 1);
            bySite.computeIfAbsent(siteId, id -> new ArrayList<>()).add(path);
        }
        return bySite;
    }

    /** 给日志 / 事件文案用的一句话：{@code site_a（index.html、styles.css）；site_b（…）} */
    public static String describeSites(Map<String, List<String>> bySite) {
        if (bySite == null || bySite.isEmpty()) {
            return "（无）";
        }
        List<String> parts = new ArrayList<>(bySite.size());
        for (Map.Entry<String, List<String>> entry : bySite.entrySet()) {
            parts.add(entry.getKey() + "（" + describe(entry.getValue()) + "）");
        }
        return String.join("；", parts);
    }

    /** 一个站点目录下每个文件的大小 + mtime（key = {@code siteId/相对路径}） */
    private void collectSite(Path siteDir, String siteId, Map<String, String> entries) {
        int room = MAX_FILES - entries.size();
        if (room <= 0) {
            log.warn("[guard] 跨站点快照已达 {} 个文件上限，剩下的站点没有纳入本轮核查", MAX_FILES);
            return;
        }
        try (Stream<Path> walk = Files.walk(siteDir)) {
            List<Path> files = walk.filter(Files::isRegularFile).limit(room).toList();
            for (Path file : files) {
                try {
                    long size = Files.size(file);
                    long modified = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis();
                    entries.put(siteId + "/" + siteDir.relativize(file).toString().replace('\\', '/'),
                            size + ":" + modified);
                } catch (IOException e) {
                    log.debug("[guard] 读取文件属性失败 {}: {}", file, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("[guard] 扫描站点工作区 {} 失败: {}", siteDir, e.getMessage());
        }
    }

    /**
     * 一份"别的站点"的快照。
     *
     * @param entries            {@code siteId/相对路径} → {@code 大小:mtime}
     * @param excludedSiteIds    拍这份快照时被排除的站点（当前站点 + 正在运行的站点 + 之前排除过的）
     */
    public record OtherSites(Map<String, String> entries, Set<String> excludedSiteIds) {

        public OtherSites {
            entries = entries == null ? Map.of() : Map.copyOf(entries);
            excludedSiteIds = excludedSiteIds == null ? Set.of() : Set.copyOf(excludedSiteIds);
        }

        /** 这一轮一个"别的站点"都没有 */
        public boolean isEmpty() {
            return entries.isEmpty();
        }
    }
}
