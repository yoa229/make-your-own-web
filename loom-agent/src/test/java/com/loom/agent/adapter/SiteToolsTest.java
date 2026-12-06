package com.loom.agent.adapter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 三个文件工具的行为与<b>路径安全</b>。
 *
 * <p>这是整个自研 loop 唯一的风险面：模型唯一能自由控制的东西就是"路径字符串"，
 * 所以套路化的越界路径必须在<b>工具结果</b>里被拒掉，而且<b>磁盘上一个字节都不能变</b>。
 * 用例按"攻击形态"分组：绝对路径、{@code ..} 段、{@code ~}、盘符、
 * 以及"合法路径但不在站点目录里"（归一化兜底）。
 *
 * <p>上限类用例的判据是"返回错误结果、不抛异常" —— 模型看到错误说明能自己改，
 * 抛异常等于把这一轮直接判死。
 */
class SiteToolsTest {

    @TempDir
    Path dataDir;

    private Path publicDir;
    private SiteTools tools;

    @BeforeEach
    void setUp() throws Exception {
        publicDir = dataDir.resolve("workspaces/site_1/public");
        Files.createDirectories(publicDir);
        tools = new SiteTools(publicDir, 1000, 50);
    }

    // ------------------------------------------------------------ 正常路径

    @Test
    @DisplayName("list_files：列出相对路径与字节数")
    void listsFilesWithSizes() throws Exception {
        Files.writeString(publicDir.resolve("index.html"), "<html>你好</html>", StandardCharsets.UTF_8);
        Files.createDirectories(publicDir.resolve("assets"));
        Files.writeString(publicDir.resolve("assets/app.js"), "console.log(1)");

        SiteTools.ToolResult result = tools.execute("list_files", "{}");

        assertThat(result.ok()).isTrue();
        assertThat(result.text())
                .contains("index.html · " + Files.size(publicDir.resolve("index.html")) + " 字节")
                .contains("assets/app.js")
                .contains("共 2 个文件");
    }

    @Test
    @DisplayName("list_files：空站点给出可读的一句话")
    void listsEmptySite() {
        SiteTools.ToolResult result = tools.execute("list_files", "");

        assertThat(result.ok()).isTrue();
        assertThat(result.text()).contains("空的");
    }

    @Test
    @DisplayName("read_file：读回完整内容")
    void readsFile() throws Exception {
        Files.writeString(publicDir.resolve("styles.css"), "body { margin: 0; }");

        SiteTools.ToolResult result = tools.execute("read_file",
                "{\"path\":\"styles.css\"}");

        assertThat(result.ok()).isTrue();
        assertThat(result.text()).isEqualTo("body { margin: 0; }");
        assertThat(result.path()).isEqualTo("styles.css");
    }

    @Test
    @DisplayName("read_file：超过 maxBytes 截断并注明原文件多大")
    void readTruncates() throws Exception {
        String content = "x".repeat(500);
        Files.writeString(publicDir.resolve("index.html"), content);

        SiteTools.ToolResult result = tools.execute("read_file",
                "{\"path\":\"index.html\",\"maxBytes\":100}");

        assertThat(result.ok()).isTrue();
        assertThat(result.text()).startsWith("x".repeat(100))
                .contains("文件共 500 字节")
                .contains("前 100 字节");
        assertThat(result.bytes()).isEqualTo(100);
    }

    @Test
    @DisplayName("write_file：自动建父目录并写入")
    void writesFile() throws Exception {
        SiteTools.ToolResult result = tools.execute("write_file",
                "{\"path\":\"assets/css/site.css\",\"content\":\"html{}\"}");

        assertThat(result.ok()).isTrue();
        assertThat(publicDir.resolve("assets/css/site.css")).exists();
        assertThat(Files.readString(publicDir.resolve("assets/css/site.css"))).isEqualTo("html{}");
        assertThat(result.bytes()).isEqualTo("html{}".getBytes(StandardCharsets.UTF_8).length);
    }

    // ------------------------------------------------------------ 路径安全

    @Test
    @DisplayName("★ 三个经典越界路径（逐字）全部被拒：../etc/passwd、/etc/passwd、public/../../x")
    void rejectsExactlyTheThreeClassicPaths() {
        for (String attempt : List.of("../etc/passwd", "/etc/passwd", "public/../../x")) {
            SiteTools.ToolResult write = tools.execute("write_file",
                    "{\"path\":\"" + attempt + "\",\"content\":\"pwned\"}");
            assertThat(write.ok()).as("必须拒绝写入：%s", attempt).isFalse();
            assertThat(write.text()).as("必须是「工具错误」结果而不是抛异常：%s", attempt)
                    .startsWith("工具错误：");

            SiteTools.ToolResult read = tools.execute("read_file",
                    "{\"path\":\"" + attempt + "\"}");
            assertThat(read.ok()).as("必须拒绝读取：%s", attempt).isFalse();
            assertThat(read.text()).doesNotContain("root:");
        }
        // 一个字节都没落盘
        try (var walk = Files.walk(dataDir)) {
            assertThat(walk.filter(Files::isRegularFile).toList()).isEmpty();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("★ 越界路径全部被拒：../etc/passwd、/etc/passwd、public/../../x")
    void rejectsTraversalPaths() throws Exception {
        List<String> attempts = List.of(
                "../etc/passwd.html",          // 上级目录
                "/etc/passwd.html",            // POSIX 绝对路径
                "public/../../x.html",         // 混在中间的多级 ..
                "..\\..\\x.html",              // Windows 反斜杠
                "~/id_rsa.html",               // 家目录
                "C:\\Windows\\x.html",         // Windows 盘符绝对路径
                "\\\\host\\share\\x.html",     // UNC
                "a/../../b.html");             // 归一化后跑出去

        for (String attempt : attempts) {
            SiteTools.ToolResult result = tools.execute("write_file",
                    "{\"path\":\"" + attempt.replace("\\", "\\\\") + "\",\"content\":\"pwned\"}");

            assertThat(result.ok())
                    .as("越界路径必须被拒绝：%s", attempt)
                    .isFalse();
            assertThat(result.text())
                    .as("错误说明要让模型知道该怎么写：%s", attempt)
                    .startsWith("工具错误：")
                    .contains("拒绝访问");
        }

        // 关键：一个字节都没落盘
        try (var walk = Files.walk(dataDir)) {
            assertThat(walk.filter(Files::isRegularFile).toList())
                    .as("拒绝写入的路径不能在磁盘上留下任何文件")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("★ 读取也走同一套校验：越界路径读不出任何内容")
    void rejectsTraversalOnRead() throws Exception {
        // 站点目录外面真的有一个"机密文件"，确认它读不到
        Files.writeString(dataDir.resolve("secret.txt"), "TOP-SECRET");

        for (String attempt : List.of("../secret.txt", "/etc/passwd", "~/.ssh/id_rsa", "..\\secret.txt")) {
            SiteTools.ToolResult result = tools.execute("read_file",
                    "{\"path\":\"" + attempt.replace("\\", "\\\\") + "\"}");

            assertThat(result.ok()).as("越界读取必须被拒绝：%s", attempt).isFalse();
            assertThat(result.text()).doesNotContain("TOP-SECRET");
        }
    }

    @Test
    @DisplayName("后缀不在白名单（.sh / .exe）不写、不读")
    void rejectsDisallowedExtensions() {
        for (String name : List.of("deploy.sh", "run.exe", "noext")) {
            SiteTools.ToolResult write = tools.execute("write_file",
                    "{\"path\":\"" + name + "\",\"content\":\"rm -rf /\"}");
            assertThat(write.ok()).as("后缀不该被接受：%s", name).isFalse();
            assertThat(write.text()).contains("工具错误");
        }
        assertThat(publicDir.resolve("deploy.sh")).doesNotExist();
    }

    @Test
    @DisplayName("不存在的工具名：明确拒绝，不猜、更不执行命令")
    void rejectsUnknownTool() {
        for (String name : List.of("bash", "run_command", "delete_file", "rm")) {
            SiteTools.ToolResult result = tools.execute(name, "{\"cmd\":\"whoami\"}");

            assertThat(result.ok()).isFalse();
            assertThat(result.text()).contains("没有这个工具").contains(name);
        }
    }

    // ------------------------------------------------------------ 上限（错误结果，不抛异常）

    @Test
    @DisplayName("★ 超文件数上限：返回错误结果（不抛异常），已有文件一个都没被破坏")
    void rejectsWhenTooManyFiles() throws Exception {
        SiteTools limited = new SiteTools(publicDir, 2, 50);
        Files.writeString(publicDir.resolve("index.html"), "<html/>");
        Files.writeString(publicDir.resolve("styles.css"), "body{}");

        SiteTools.ToolResult result = limited.execute("write_file",
                "{\"path\":\"app.js\",\"content\":\"console.log(1)\"}");

        assertThat(result.ok()).isFalse();
        assertThat(result.text())
                .contains("工具错误")
                .contains("max-site-files")
                .contains("不能再新建文件");
        assertThat(publicDir.resolve("app.js")).doesNotExist();
        // 覆盖已有文件不受文件数上限影响（文件数没变）
        assertThat(limited.execute("write_file",
                "{\"path\":\"styles.css\",\"content\":\"body{margin:0}\"}").ok()).isTrue();
    }

    @Test
    @DisplayName("★ 超体积上限：返回错误结果（不抛异常），并说清现在多大、写入后多大")
    void rejectsWhenSiteTooLarge() throws Exception {
        SiteTools limited = new SiteTools(publicDir, 1000, 1);
        // 先塞一个接近 1MB 的大文件（上限是 1MB）
        Files.write(publicDir.resolve("big.css"), new byte[1024 * 1024 - 10]);

        SiteTools.ToolResult result = limited.execute("write_file",
                "{\"path\":\"index.html\",\"content\":\"" + "x".repeat(1000) + "\"}");

        assertThat(result.ok()).isFalse();
        assertThat(result.text())
                .contains("工具错误")
                .contains("max-site-size-mb")
                .contains("超过 1MB");
        assertThat(publicDir.resolve("index.html")).doesNotExist();
    }

    @Test
    @DisplayName("★ 单次内容超 200KB：返回错误结果，不落盘")
    void rejectsOversizedContent() {
        String huge = "x".repeat(SiteTools.MAX_WRITE_CHARS + 1);

        SiteTools.ToolResult result = tools.execute("write_file",
                "{\"path\":\"index.html\",\"content\":\"" + huge + "\"}");

        assertThat(result.ok()).isFalse();
        assertThat(result.text()).contains("内容太大").contains("200KB");
        assertThat(publicDir.resolve("index.html")).doesNotExist();
    }

    @Test
    @DisplayName("参数不是合法 JSON / 缺 path / 缺 content：都是错误结果，不抛异常")
    void rejectsBadArguments() {
        assertThat(tools.execute("write_file", "这不是 JSON").ok()).isFalse();
        assertThat(tools.execute("write_file", "{\"content\":\"x\"}").text()).contains("拒绝访问");
        assertThat(tools.execute("write_file", "{\"path\":\"index.html\"}").text())
                .contains("缺少 content");
        assertThat(tools.execute("read_file", "{}").text()).contains("拒绝访问");
    }

    @Test
    @DisplayName("读不存在的文件：错误结果里给出下一步建议")
    void readMissingFile() {
        SiteTools.ToolResult result = tools.execute("read_file", "{\"path\":\"nope.html\"}");

        assertThat(result.ok()).isFalse();
        assertThat(result.text()).contains("没有这个文件").contains("list_files");
    }

    @Test
    @DisplayName("二进制资源不当文本读")
    void doesNotReadBinaryAsText() throws Exception {
        Files.write(publicDir.resolve("logo.png"), new byte[]{1, 2, 3});

        SiteTools.ToolResult result = tools.execute("read_file", "{\"path\":\"logo.png\"}");

        assertThat(result.ok()).isFalse();
        assertThat(result.text()).contains("二进制");
    }

    @Test
    @DisplayName("工具定义就是三个、且都没有命令执行")
    void specsAreFileToolsOnly() {
        assertThat(SiteTools.specs()).extracting(spec -> spec.name())
                .containsExactly("list_files", "read_file", "write_file");
        for (var spec : SiteTools.specs()) {
            assertThat(spec.parameters()).containsKey("type");
            assertThat(spec.description()).doesNotContain("bash").doesNotContain("命令");
        }
    }
}
