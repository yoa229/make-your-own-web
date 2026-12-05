package com.loom.site.service;

import com.loom.deploy.service.PublishExclusions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 「这个站点里到底有没有能发布的东西」—— 一个<b>纯函数</b>，不碰数据库、不碰 Spring。
 *
 * <h3>为什么需要它（线上事故）</h3>
 * 以前的判据是"这一轮有没有文件变化"：只要变了，{@code DRAFT → READY}。
 * 于是 harness 什么都没画、只写了一个 12 字节的 {@code public/.gitignore}，
 * 或者顺手跑 {@code npm install} 留下一堆 {@code .npm-cache/}，
 * 站点就被判成"做好了"：状态从 DRAFT 跳到 READY，界面里突然出现一个空白站点，
 * 用户还得自己去关掉自动发布。
 *
 * <p>判据必须看<b>内容本身</b>，而不是"文件动过没有"：
 * <ul>
 *   <li>{@code public/} 下至少要有一个 <b>非空的 {@code .html} 页面</b>
 *       （{@code index.html} 优先，但有任意 {@code *.html} 也算 —— 有的 harness 先写
 *       {@code about.html} 再改 {@code index.html}，那一轮不该被判成"什么都没有"）；</li>
 *   <li>0 字节的 {@code index.html} 不算：那是 harness 先 {@code touch} 出来的占位文件；</li>
 *   <li>只有 CSS / JS / 图片不算：能打开一个页面才叫"能发布"；</li>
 *   <li>只改了 {@code .gitignore} / {@code node_modules/} / {@code .npm-cache/}
 *       这些工程产物不算 —— 它们连"站点内容"都不是，判据与发布时的排除清单
 *       完全一致（{@link PublishExclusions}），不会出现"hook 说能做、发布说没内容"。</li>
 * </ul>
 *
 * <p>这条判据<b>只决定要不要推进状态</b>，不决定成功失败：一轮只改了样式、
 * 或者用户只是在对话里问了一句，都还是正常的运行结果。
 */
public final class SiteContent {

    private static final Logger log = LoggerFactory.getLogger(SiteContent.class);

    /** 只有这个后缀算"页面"（与 {@link com.loom.common.util.ContentTypes} 的白名单一致） */
    private static final String PAGE_SUFFIX = ".html";

    /** {@code inspect} 里最多列出多少个页面文件名（日志 / 提示用，不参与判定） */
    private static final int MAX_LISTED = 10;

    private SiteContent() {
    }

    /**
     * 有没有可发布的页面内容。
     *
     * @param publicDir 站点产物目录（{@code workspaces/{siteId}/public}）；不存在时返回 {@code false}
     */
    public static boolean publishable(Path publicDir) {
        return inspect(publicDir).publishable();
    }

    /**
     * 完整判定结果：结论 + 依据。
     *
     * @param publishable 有可发布页面内容时为 true
     * @param reason      结论的一句话说明（日志与错误提示用，永远不可能是 null）
     */
    public record Result(boolean publishable, String reason) {
    }

    /**
     * 判定并给出理由。
     *
     * <p>遍历 {@code publicDir} 时跳过 {@link PublishExclusions} 里的工程产物：
     * 一个躺在 {@code .cache/} 里的 {@code x.html} 不该让站点"看起来做好了"。
     */
    public static Result inspect(Path publicDir) {
        if (publicDir == null || !Files.isDirectory(publicDir)) {
            return new Result(false, "站点目录还不存在");
        }
        List<String> emptyPages = new ArrayList<>();
        boolean foundPage = false;
        try (Stream<Path> walk = Files.walk(publicDir)) {
            for (Path path : walk.toList()) {
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                Path relative = publicDir.relativize(path);
                if (PublishExclusions.excluded(relative)) {
                    continue;
                }
                String name = path.getFileName().toString();
                if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(PAGE_SUFFIX)) {
                    continue;
                }
                long size;
                try {
                    size = Files.size(path);
                } catch (IOException e) {
                    // 读不到大小：当作没有内容，别把一个打不开的文件当成"做好了"
                    log.debug("[site] 读取页面大小失败 {}: {}", relative, e.getMessage());
                    size = 0L;
                }
                if (size <= 0) {
                    if (emptyPages.size() < MAX_LISTED) {
                        emptyPages.add(display(relative));
                    }
                    continue;
                }
                foundPage = true;
                break;
            }
        } catch (IOException e) {
            return new Result(false, "读取站点目录失败：" + e.getMessage());
        }

        if (foundPage) {
            return new Result(true, "public/ 下已有可发布的页面内容");
        }
        if (!emptyPages.isEmpty()) {
            return new Result(false, "public/ 下的 html 页面都是空文件（" + String.join(", ", emptyPages) + "）");
        }
        return new Result(false, "public/ 下没有任何 .html 页面");
    }

    /** 相对路径统一用 /：日志在 Windows 上也读得懂 */
    private static String display(Path relative) {
        return relative.toString().replace('\\', '/');
    }
}
