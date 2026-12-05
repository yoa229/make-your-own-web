package com.loom.site.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「这个站点有没有可发布的页面内容」的纯函数测试。
 *
 * <p>不启 Spring、不连数据库：判据本身只读文件系统，这是它能被单独钉住的原因。
 * 每一条用例都对应一次线上误判（见 {@link SiteContent} 的类注释）。
 */
class SiteContentTest {

    @TempDir
    Path tempDir;

    private Path publicDir;

    @BeforeEach
    void setUp() throws IOException {
        publicDir = tempDir.resolve("public");
        Files.createDirectories(publicDir);
    }

    @Test
    @DisplayName("★ 只写了一个 .gitignore → 不能发布（线上事故：12 字节的 .gitignore 让站点变 READY）")
    void gitignoreAloneIsNotPublishable() throws IOException {
        Files.writeString(publicDir.resolve(".gitignore"), "node_modules/\n*.log\n");

        assertThat(SiteContent.publishable(publicDir)).isFalse();
        assertThat(SiteContent.inspect(publicDir).reason()).contains("没有任何 .html");
    }

    @Test
    @DisplayName("★ 有 index.html 但是 0 字节 → 不能发布")
    void emptyIndexHtmlIsNotPublishable() throws IOException {
        Files.write(publicDir.resolve("index.html"), new byte[0]);

        assertThat(SiteContent.publishable(publicDir)).isFalse();
        assertThat(SiteContent.inspect(publicDir).reason()).contains("空文件");
    }

    @Test
    @DisplayName("★ 有 index.html 且有内容 → 能发布")
    void indexHtmlWithContentIsPublishable() throws IOException {
        Files.writeString(publicDir.resolve("index.html"),
                "<!doctype html><html><body>年年有鱼</body></html>", StandardCharsets.UTF_8);

        assertThat(SiteContent.publishable(publicDir)).isTrue();
        assertThat(SiteContent.inspect(publicDir).reason()).isNotBlank();
    }

    @Test
    @DisplayName("★ 只有 css / js / 图片、没有 html → 不能发布")
    void stylesWithoutPagesIsNotPublishable() throws IOException {
        Files.writeString(publicDir.resolve("styles.css"), "body{margin:0}");
        Files.writeString(publicDir.resolve("app.js"), "console.log(1)");
        Files.createDirectories(publicDir.resolve("img"));
        Files.write(publicDir.resolve("img").resolve("logo.png"), new byte[]{1, 2, 3});

        assertThat(SiteContent.publishable(publicDir)).isFalse();
    }

    @Test
    @DisplayName("没有 index.html、但有别的非空 html → 也算能发布（先写子页面再回来改首页是常态）")
    void anyHtmlPageCounts() throws IOException {
        Files.createDirectories(publicDir.resolve("about"));
        Files.writeString(publicDir.resolve("about").resolve("index.html"), "<h1>关于</h1>");

        assertThat(SiteContent.publishable(publicDir)).isTrue();
    }

    @Test
    @DisplayName("★ 藏在 .npm-cache / node_modules 里的 html 不算站点内容（与发布排除清单一致）")
    void htmlInsideJunkDirectoriesDoesNotCount() throws IOException {
        Files.createDirectories(publicDir.resolve(".npm-cache"));
        Files.writeString(publicDir.resolve(".npm-cache").resolve("cached.html"), "<html>cache</html>");
        Files.createDirectories(publicDir.resolve("node_modules").resolve("pkg"));
        Files.writeString(publicDir.resolve("node_modules").resolve("pkg").resolve("index.html"),
                "<html>dep</html>");

        assertThat(SiteContent.publishable(publicDir)).isFalse();
    }

    @Test
    @DisplayName("目录不存在 → 不能发布（不抛异常）")
    void missingDirectoryIsNotPublishable() {
        assertThat(SiteContent.publishable(tempDir.resolve("never-created"))).isFalse();
        assertThat(SiteContent.publishable(null)).isFalse();
    }

    @Test
    @DisplayName("空目录 → 不能发布")
    void emptyDirectoryIsNotPublishable() {
        assertThat(SiteContent.publishable(publicDir)).isFalse();
    }
}
