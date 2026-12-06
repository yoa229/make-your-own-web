package com.loom.agent.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.agent.client.ModelClient;
import com.loom.common.util.ContentTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 「自研 Loop」能用的<b>全部</b>工具 —— 只有三个，全是文件相关。
 *
 * <h3>为什么只有文件工具</h3>
 * 这个引擎跑在平台自己的 JVM 里，一旦给它 {@code bash} 之类的东西，
 * "平台能保证它写不出站点目录"这句话立刻就不成立了：命令能做任何事。
 * 而建站真正需要的只有"看看现在有什么、读一个文件、写一个文件"这三件事。
 * 所以这里<b>刻意不提供</b>删除、重命名、移动、执行命令、网络访问 —— 一个都不给。
 *
 * <h3>唯一的风险面与它的边界</h3>
 * 模型给的是<b>字符串路径</b>，而字符串路径是模型唯一能自由控制的东西，所以这里是整个
 * 引擎安全性的落点。每条防线都单独成立，任何一条命中就拒绝（{@link #resolve}）：
 * <ol>
 *   <li><b>拒绝绝对路径</b>：{@code /etc/passwd}、{@code C:\Windows}、{@code \\host\share}
 *       —— 这类路径一旦被 {@code resolve} 就完全跑出站点目录；</li>
 *   <li><b>拒绝任何一段是 {@code ..}</b>：{@code ../../etc/passwd}、{@code public/../../x}
 *       —— 注意这里判断的是<b>段</b>，不是"字符串里有没有两个点"：
 *       {@code a..b.css} 是合法文件名，{@code ..} 才是目录穿越；</li>
 *   <li><b>拒绝 {@code ~}</b>：模型很容易写 {@code ~/.ssh/id_rsa}；不展开、直接拒绝；
 *       带 {@code :} 的段也拒绝（Windows 盘符与文件流语法）；</li>
 *   <li><b>归一化后必须仍在站点目录里</b>：{@code target.startsWith(publicDir)}
 *       —— 前三条是"看得见的坏路径"，这一条是兜底：即使前面漏了什么，
 *       只要归一化之后跑出去了就写不进去；</li>
 *   <li><b>符号链接</b>：站点目录里如果有一个指向外面的软链，光看路径是合法的。
 *       所以写入拒绝软链本身，读取时用 {@code toRealPath()} 再比一次。</li>
 * </ol>
 *
 * <h3>上限为什么返回"错误结果"而不是抛异常</h3>
 * 超文件数 / 超体积 / 内容太大，都是模型<b>自己能调整</b>的情况（少写几个文件、别把整站塞进一个文件）。
 * 抛异常等于把这一轮直接判死，用户只看到一句"运行失败"；作为工具结果回灌，
 * 模型下一轮就能自己改 —— 这也是工具循环比一次性生成强的地方。
 */
public final class SiteTools {

    private static final Logger log = LoggerFactory.getLogger(SiteTools.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String LIST_FILES = "list_files";
    public static final String READ_FILE = "read_file";
    public static final String WRITE_FILE = "write_file";

    /** 单次读取的默认上限：12KB，足够看清一个页面的结构 */
    public static final int DEFAULT_READ_BYTES = 12_000;

    /** {@code read_file} 允许调用方要求的最大读取量（防止它一口气要 50MB） */
    private static final int MAX_READ_BYTES = 200_000;

    /** 单次写入的内容上限：200KB（一个静态页面远到不了这个量级） */
    public static final int MAX_WRITE_CHARS = 200 * 1024;

    /** 清单最多回给模型多少行 / 多少字符，避免一次刷爆上下文 */
    private static final int MAX_LIST_LINES = 200;
    private static final int MAX_LIST_CHARS = 12_000;

    /** 可以作为文本读出来的后缀；其余（png/jpg/woff…）是二进制，不该当文本读 */
    private static final List<String> TEXT_EXTENSIONS = List.of(
            ".html", ".htm", ".css", ".js", ".mjs", ".json", ".svg",
            ".txt", ".md", ".xml", ".map");

    private final Path publicDir;
    private final int maxFiles;
    private final int maxSizeMb;

    /**
     * @param publicDir 唯一允许读写的目录（站点产物目录）
     * @param maxFiles  文件数上限，来自设置项 {@code max-site-files}
     * @param maxSizeMb 体积上限（MB），来自设置项 {@code max-site-size-mb}
     */
    public SiteTools(Path publicDir, int maxFiles, int maxSizeMb) {
        this.publicDir = publicDir.normalize();
        this.maxFiles = maxFiles > 0 ? maxFiles : 1000;
        this.maxSizeMb = maxSizeMb > 0 ? maxSizeMb : 50;
    }

    // ------------------------------------------------------------ 工具定义

    /** 三个工具的定义。固定不变，可以安全地复用同一份对象 */
    private static final List<ModelClient.ToolSpec> SPECS = List.of(
            new ModelClient.ToolSpec(LIST_FILES,
                    "列出站点目录 public/ 下的所有文件（相对路径 + 字节数）。"
                            + "改动之前先看一眼有哪些文件。",
                    Map.of("type", "object", "properties", Map.of())),
            new ModelClient.ToolSpec(READ_FILE,
                    "读取站点目录里的一个文本文件（HTML / CSS / JS / JSON / SVG 等）。"
                            + "改一个已有文件之前必须先读它 —— 不要凭印象重写整个文件。",
                    Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string",
                                            "description", "相对 public/ 的路径，例如 index.html"),
                                    "maxBytes", Map.of("type", "integer",
                                            "description", "最多读回多少字节，默认 12000")),
                            "required", List.of("path"))),
            new ModelClient.ToolSpec(WRITE_FILE,
                    "把完整内容写入站点目录里的一个文件（自动创建父目录，已有文件会被覆盖）。"
                            + "要输出完整文件内容，不是 diff 片段。只能写静态资源后缀。",
                    Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string",
                                            "description", "相对 public/ 的路径，例如 styles.css"),
                                    "content", Map.of("type", "string",
                                            "description", "文件的完整内容（不是 diff）")),
                            "required", List.of("path", "content")))
    );

    /** 给模型看的工具定义（顺序固定：先看、再读、最后写） */
    public static List<ModelClient.ToolSpec> specs() {
        return SPECS;
    }

    // ------------------------------------------------------------ 执行

    /**
     * 执行一次工具调用。
     *
     * @param name          工具名（不是这三个之一时返回错误结果，不抛异常）
     * @param argumentsJson 参数 JSON 文本（模型给的原始字符串）
     */
    public ToolResult execute(String name, String argumentsJson) {
        JsonNode arguments;
        try {
            arguments = argumentsJson == null || argumentsJson.isBlank()
                    ? JSON.createObjectNode() : JSON.readTree(argumentsJson);
        } catch (Exception e) {
            return ToolResult.error(null, "工具参数不是合法的 JSON：" + argumentsJson
                    + "。需要的是 {\"path\":\"index.html\"} 这种形状。");
        }
        if (arguments == null || !arguments.isObject()) {
            return ToolResult.error(null, "工具参数必须是一个 JSON 对象，收到的是：" + argumentsJson);
        }
        String tool = normalizeToolName(name);
        return switch (tool) {
            case LIST_FILES -> list();
            case READ_FILE -> read(arguments);
            case WRITE_FILE -> write(arguments);
            // 不存在的工具一律明确拒绝：绝不"猜一个相近的名字"，更不会落到任何 shell
            default -> ToolResult.error(null,
                    "没有这个工具：" + (name == null ? "" : name.trim()) + "。可用的只有 "
                            + LIST_FILES + " / " + READ_FILE + " / " + WRITE_FILE
                            + "；不能执行命令、不能删除或重命名文件。");
        };
    }

    /** {@code list_files}：列出 public/ 下所有文件 */
    private ToolResult list() {
        if (!Files.isDirectory(publicDir)) {
            return new ToolResult(true, "（站点目录还是空的，还没有任何文件）", "public/", 0);
        }
        List<String> lines = new ArrayList<>();
        long total = 0;
        int all = 0;
        try (Stream<Path> walk = Files.walk(publicDir)) {
            for (Path path : walk.filter(Files::isRegularFile).toList()) {
                if (Files.isSymbolicLink(path)) {
                    // 软链可能指向站点目录之外：不列出来，免得把模型引到那里去
                    continue;
                }
                all++;
                long size = Files.size(path);
                total += size;
                if (lines.size() < MAX_LIST_LINES) {
                    lines.add(relativeName(path) + " · " + size + " 字节");
                }
            }
        } catch (IOException e) {
            return ToolResult.error("public/", "读取站点目录失败：" + e.getMessage());
        }
        if (all == 0) {
            return new ToolResult(true, "（站点目录还是空的，还没有任何文件）", "public/", 0);
        }
        StringBuilder out = new StringBuilder();
        out.append("public/ 下共 ").append(all).append(" 个文件，合计 ").append(total)
                .append(" 字节：\n");
        for (String line : lines) {
            out.append(line).append('\n');
        }
        if (all > lines.size()) {
            out.append("（只列出前 ").append(lines.size()).append(" 个；其余 ")
                    .append(all - lines.size()).append(" 个没显示）\n");
        }
        return new ToolResult(true, clip(out.toString(), MAX_LIST_CHARS), "public/", (int) Math.min(total, Integer.MAX_VALUE));
    }

    /** {@code read_file}：读一个文本文件，超出上限截断并注明 */
    private ToolResult read(JsonNode arguments) {
        String rawPath = arguments.path("path").asText("");
        Path target = resolve(rawPath);
        if (target == null) {
            return ToolResult.error(normalizePath(rawPath), unsafePathMessage(rawPath));
        }
        if (!Files.isRegularFile(target)) {
            return ToolResult.error(normalizePath(rawPath),
                    "没有这个文件：" + normalizePath(rawPath) + "。可以先调用 " + LIST_FILES
                            + " 看看站点里现在有哪些文件。");
        }
        if (!isTextFile(target)) {
            return ToolResult.error(normalizePath(rawPath),
                    normalizePath(rawPath) + " 是二进制资源，read_file 只能读文本文件"
                            + "（HTML / CSS / JS / JSON / SVG / 文本）。");
        }
        // 软链校验：路径合法不代表真的在站点目录里
        String escaped = escapesPublicDir(target);
        if (escaped != null) {
            return ToolResult.error(normalizePath(rawPath), escaped);
        }
        int limit = clampReadBytes(arguments.path("maxBytes").asInt(DEFAULT_READ_BYTES));
        try {
            long size = Files.size(target);
            byte[] bytes;
            try (InputStream in = Files.newInputStream(target)) {
                bytes = in.readNBytes(limit);
            }
            String content = new String(bytes, StandardCharsets.UTF_8);
            if (size > bytes.length) {
                content += "\n…（文件共 " + size + " 字节，这里只回了前 " + bytes.length
                        + " 字节；需要更多可以用 maxBytes 再要一次）";
            }
            return new ToolResult(true, content, relativeName(target), bytes.length);
        } catch (IOException e) {
            return ToolResult.error(normalizePath(rawPath), "读取失败：" + e.getMessage());
        }
    }

    /** {@code write_file}：写一个文件（自动建父目录），写入前先校验上限 */
    private ToolResult write(JsonNode arguments) {
        String rawPath = arguments.path("path").asText("");
        if (!arguments.hasNonNull("content")) {
            return ToolResult.error(normalizePath(rawPath),
                    "工具参数错误：缺少 content 字段（要写的是文件的完整内容）。");
        }
        String content = arguments.path("content").asText("");
        Path target = resolve(rawPath);
        if (target == null) {
            return ToolResult.error(normalizePath(rawPath), unsafePathMessage(rawPath));
        }
        if (content.length() > MAX_WRITE_CHARS) {
            return ToolResult.error(normalizePath(rawPath),
                    "内容太大：" + content.length() + " 字符，单次写入上限是 "
                            + MAX_WRITE_CHARS + " 字符（200KB）。请拆成几个文件，"
                            + "或者把大段内容交给 CSS / JS 文件。");
        }
        String escaped = escapesPublicDir(target);
        if (escaped != null) {
            return ToolResult.error(normalizePath(rawPath), escaped);
        }

        SiteStats stats;
        try {
            stats = stats();
        } catch (IOException e) {
            return ToolResult.error(normalizePath(rawPath), "统计站点目录失败：" + e.getMessage());
        }
        boolean exists = Files.isRegularFile(target);
        if (!exists && stats.files() >= maxFiles) {
            return ToolResult.error(normalizePath(rawPath),
                    "这个站点已经有 " + stats.files() + " 个文件，达到上限 " + maxFiles
                            + "（设置项 max-site-files）。不能再新建文件了 —— "
                            + "请改写已有文件，或者把内容合并进现有页面。");
        }
        long currentBytes = exists ? sizeOf(target) : 0;
        long nextBytes = stats.bytes() - currentBytes + content.getBytes(StandardCharsets.UTF_8).length;
        if (nextBytes > (long) maxSizeMb * 1024 * 1024) {
            return ToolResult.error(normalizePath(rawPath),
                    "站点总体积会超过 " + maxSizeMb + "MB（设置项 max-site-size-mb）："
                            + "现在 " + stats.bytes() + " 字节，写入后 " + nextBytes + " 字节。"
                            + "请精简内容或复用已有文件。");
        }

        String relative = relativeName(target);
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            int bytes = content.getBytes(StandardCharsets.UTF_8).length;
            Files.writeString(target, content, StandardCharsets.UTF_8);
            log.info("[agent] 自研 loop 写入 {}（{} 字节）", relative, bytes);
            return new ToolResult(true, "已写入 " + relative + "（" + bytes + " 字节）。",
                    relative, bytes);
        } catch (IOException e) {
            return ToolResult.error(relative, "写入 " + relative + " 失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------ 路径安全

    /**
     * 把模型给的字符串路径解析成站点目录里的绝对路径。
     *
     * @return {@code null} 表示<b>拒绝</b>（绝对路径 / {@code ..} 段 / {@code ~} /
     *         带盘符冒号 / 后缀不在白名单 / 归一化后跑出站点目录）
     */
    static Path resolve(Path publicDir, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String raw = rawPath.trim();
        // 1. 家目录：不展开、直接拒绝（模型很容易写 ~/.ssh/…）
        if (raw.contains("~")) {
            return null;
        }
        String cleaned = raw.replace('\\', '/');
        // 2. 绝对路径：POSIX 的 /… 与 Windows 的 C:… 都不行
        if (cleaned.startsWith("/")) {
            return null;
        }
        if (cleaned.length() >= 2 && Character.isLetter(cleaned.charAt(0)) && cleaned.charAt(1) == ':') {
            return null;
        }
        if (cleaned.startsWith("//")) {
            return null;
        }
        // 3. 逐段检查：.. 与带冒号的段（盘符 / NTFS 文件流）一律拒绝
        List<String> segments = new ArrayList<>();
        for (String segment : cleaned.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment) || segment.contains(":")) {
                return null;
            }
            segments.add(segment);
        }
        if (segments.isEmpty()) {
            return null;
        }
        String name = String.join("/", segments);
        // 4. 后缀白名单：站点产物只能有这些类型（.sh / .exe 之类一律进不来）
        if (!ContentTypes.isAllowed(name)) {
            return null;
        }
        // 5. 归一化之后必须仍在站点目录里 —— 前几条是"看得见的坏路径"，这条是兜底
        Path base = publicDir.normalize().toAbsolutePath();
        Path target = base.resolve(name).normalize();
        if (!target.startsWith(base) || target.equals(base)) {
            return null;
        }
        // 6. 软链：目标本身是软链就拒绝（读的时候还要再用 toRealPath 比一次）
        if (Files.isSymbolicLink(target)) {
            return null;
        }
        return target;
    }

    private Path resolve(String rawPath) {
        return resolve(publicDir, rawPath);
    }

    /**
     * 目标文件是不是通过软链跑出了站点目录。
     *
     * @return {@code null} 表示没问题；非 null 是给模型看的拒绝原因
     */
    private String escapesPublicDir(Path target) {
        if (!Files.exists(target)) {
            return null;
        }
        try {
            Path base = publicDir.toAbsolutePath().normalize();
            if (!target.toRealPath().startsWith(base.toRealPath())) {
                return "拒绝访问 " + relativeName(target)
                        + "：它在站点目录之外（软链指向了 public/ 外面）。";
            }
        } catch (IOException e) {
            return "拒绝访问 " + relativeName(target) + "：解析真实路径失败（" + e.getMessage() + "）。";
        }
        return null;
    }

    private static String unsafePathMessage(String rawPath) {
        return "拒绝访问「" + (rawPath == null ? "" : rawPath.trim()) + "」："
                + "只接受 public/ 里的相对路径（例如 index.html），且后缀必须是静态资源类型"
                + "（.html/.css/.js/.json/.svg/.txt 等）。"
                + "绝对路径、含 .. 或 ~ 的路径、以及站点目录之外的路径都不允许；"
                + "也不支持删除、重命名、移动。";
    }

    // ------------------------------------------------------------ 辅助

    private SiteStats stats() throws IOException {
        if (!Files.isDirectory(publicDir)) {
            return new SiteStats(0, 0);
        }
        int files = 0;
        long bytes = 0;
        try (Stream<Path> walk = Files.walk(publicDir)) {
            for (Path path : walk.filter(Files::isRegularFile).toList()) {
                if (Files.isSymbolicLink(path)) {
                    continue;
                }
                files++;
                bytes += Files.size(path);
            }
        }
        return new SiteStats(files, bytes);
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0;
        }
    }

    private String relativeName(Path path) {
        return publicDir.toAbsolutePath().normalize()
                .relativize(path.toAbsolutePath().normalize())
                .toString().replace('\\', '/');
    }

    /** 给错误信息用的路径归一（不参与安全判断，只用于把模型给的原样回显） */
    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "（空路径）";
        }
        String cleaned = rawPath.trim().replace('\\', '/');
        while (cleaned.startsWith("./")) {
            cleaned = cleaned.substring(2);
        }
        return cleaned;
    }

    private static boolean isTextFile(Path path) {
        return isTextExtension(path.getFileName().toString());
    }

    /**
     * 这个文件名是不是"能当文本读"的类型。
     *
     * <p>图片 / 字体只能按二进制处理：把它们按 UTF-8 读成字符串只会得到乱码，
     * 无论是塞进提示词还是回给模型都是纯浪费。
     */
    public static boolean isTextExtension(String fileName) {
        return TEXT_EXTENSIONS.contains(ContentTypes.extensionOf(fileName));
    }

    private static int clampReadBytes(int requested) {
        if (requested <= 0) {
            return DEFAULT_READ_BYTES;
        }
        return Math.min(requested, MAX_READ_BYTES);
    }

    private static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "\n…（清单已截断）";
    }

    /** 一次工具调用的结果 */
    public record ToolResult(boolean ok, String text, String path, int bytes) {

        static ToolResult error(String path, String message) {
            // 前缀统一：模型看到"工具错误"就知道这是自己该纠正的东西，而不是站点内容
            return new ToolResult(false, "工具错误：" + message, path == null ? "" : path, 0);
        }
    }

    /** 站点目录的规模：文件数与总体积 */
    private record SiteStats(int files, long bytes) {
    }

    /** 小写化的工具名（模型偶尔会写 List_Files；名字比较不区分大小写） */
    static String normalizeToolName(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }
}
