package com.loom.deploy.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 发布排除清单的纯函数测试。
 *
 * <p>两条红线：
 * <ol>
 *   <li><b>按路径段匹配</b>，不是只匹配根目录：{@code img/node_modules/x.js} 也要排除；</li>
 *   <li><b>不误伤正常资源</b>：{@code img/} {@code fonts/} {@code css/} {@code js/}
 *       下的文件一个都不能被排掉 —— 多排一个，用户看到的就是坏图片 / 丢样式。
 * </ol>
 */
class PublishExclusionsTest {

    @Test
    @DisplayName("★ 工程垃圾：任意层级都排除（不是只匹配根目录）")
    void junkIsExcludedAtAnyDepth() {
        assertThat(PublishExclusions.excluded(Path.of(".gitignore"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("package.json"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("package-lock.json"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("pnpm-lock.yaml"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("yarn.lock"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of(".DS_Store"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("Thumbs.db"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("run.log"))).isTrue();

        // 深层：目录段出现在任意位置都要排除
        assertThat(PublishExclusions.excluded(Path.of("node_modules", "react", "index.js"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of(".npm-cache", "_cacache", "content-v2"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of(".git", "objects", "ab", "cdef"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("img", ".cache", "thumb.png"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("assets", "node_modules", "a.css"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("cache", "npm", ".npm-cache"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("sub", "node_modules"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("pages", ".gitignore"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("logs", "build.log"))).isTrue();
    }

    @Test
    @DisplayName("★ _ref/ 里的图片照样发布：用户就是要拿它当背景图")
    void refDirImagesArePublishable() {
        // _ref/ 是 CliAgentAdapter 放"用户随消息附上的图片"的地方（harness 只能读工作目录，
        // 所以平台先把图复制进站点）。它**不是**工程产物：排除掉的话，用户把图设成背景，
        // 发布出去的页面就是一个 404 的图片链接。
        assertThat(PublishExclusions.excluded(Path.of("_ref"))).isFalse();
        assertThat(PublishExclusions.isContent(Path.of("_ref", "att_abc123.png"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("_ref", "att_abc123.webp"))).isTrue();
    }

    @Test
    @DisplayName("★ 正常资源一律保留：图片 / 字体 / css / js / 子页面")
    void realAssetsAreKept() {
        assertThat(PublishExclusions.isContent(Path.of("index.html"))).isTrue();
        // 入口文件绝不能被排除：发布前后的校验都以"根目录有 index.html"为硬条件
        // （见 ArtifactVerifier），排除掉它就等于所有站点都发布不了
        assertThat(PublishExclusions.excluded(Path.of("index.html"))).isFalse();
        assertThat(PublishExclusions.isContent(Path.of("styles.css"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("app.js"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("img", "logo.png"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("img", "photo-1.jpeg"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("fonts", "zh.woff2"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("css", "layout.css"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("js", "main.js"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("about", "index.html"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("data", "site.json"))).isTrue();
        // 名字里带 log 但不是日志后缀的，也不排除
        assertThat(PublishExclusions.isContent(Path.of("img", "login.png"))).isTrue();
        assertThat(PublishExclusions.isContent(Path.of("catalog.html"))).isTrue();
        // 根目录本身永远不排除
        assertThat(PublishExclusions.isContent(Path.of(""))).isTrue();
    }

    @Test
    @DisplayName("大小写不敏感：.DS_Store / THUMBS.DB / LOG 后缀")
    void matchingIsCaseInsensitive() {
        assertThat(PublishExclusions.excluded(Path.of(".ds_store"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("Thumbs.DB"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("Build.LOG"))).isTrue();
        assertThat(PublishExclusions.excluded(Path.of("NODE_MODULES", "x.js"))).isTrue();
    }

    @Test
    @DisplayName("清单本身有说明：报错里能解释清楚排掉了什么")
    void describeListsTheRules() {
        String described = PublishExclusions.describe();
        assertThat(described).contains("node_modules/");
        assertThat(described).contains(".npm-cache/");
        assertThat(described).contains(".gitignore");
        assertThat(described).contains(".log");
    }
}
