package com.loom.deploy.service;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 发布时要跳过的文件 / 目录 —— <b>排除清单只在这里出现一次</b>。
 *
 * <h3>为什么会有这张清单</h3>
 * 站点目录 {@code public/} 是外部 harness（{@code dsh} / {@code claude-code} …）的工作目录。
 * 一旦它把这里当成一个"项目"，就会顺手留下<b>一团跟站点内容毫无关系的东西</b>：
 * <pre>
 *   .gitignore                     AI 给不存在的仓库写的忽略规则
 *   package.json / *-lock.yaml      它以为这里有构建步骤，还写了一份依赖清单
 *   node_modules/  .npm-cache/      它真的跑了 npm install（2 核服务器上极慢，几万个文件）
 *   .git/                            它自己 git init 出来的仓库（版本控制由平台负责）
 *   __pycache__ / .cache / .next / dist   各类工具链的缓存与产物
 *   *.log  .DS_Store  Thumbs.db     运行日志与操作系统垃圾
 * </pre>
 * 这些文件<b>不是站点内容</b>：发布出去既污染产物，又会让
 * {@link ArtifactVerifier} 先撞上 {@code max-site-files} 上限
 * （{@code .npm-cache} 一个目录就能有几万个文件），用户看到的是莫名其妙的
 * 「文件数超限」，而真正的原因是他改的那一行文案早就写好了。
 *
 * <h3>匹配规则</h3>
 * <ul>
 *   <li><b>按路径段匹配，不是只匹配根目录</b>：{@code img/node_modules/a.js} 同样被跳过；</li>
 *   <li>目录名出现在<b>任意层级</b> → 整棵子树被剪掉（见 {@code FileOps#copyTree} 的过滤复制）；</li>
 *   <li>比较时统一转小写：{@code .DS_Store} / {@code THUMBS.DB} 一视同仁；</li>
 *   <li><b>只排除上面这些工程产物</b>。用户的正常资源目录（{@code img/} {@code fonts/}
 *       {@code css/} {@code js/} …）一律保留 —— 排除清单宁短勿长，
 *       多排掉一个真实资源，用户看到的就是一张坏掉的页面。</li>
 * </ul>
 *
 * <p>最后一条是本类的红线：<b>这里不是"站长可能不需要的东西"过滤器</b>，
 * 而是"AI 装包 / 写配置留下的垃圾"过滤器。
 */
public final class PublishExclusions {

    /**
     * 目录名：任意层级出现即整棵子树跳过。
     *
     * <p>{@code dist} 也在里面：它是<b>构建产物</b>目录，而平台上的站点没有构建步骤
     * （提示词里明确禁止安装依赖与跑构建），真出现说明 harness 又在自作主张。
     */
    private static final Set<String> DIRECTORY_SEGMENTS = lowercase(
            ".git", "node_modules", ".npm-cache", ".cache", ".next", "dist", "__pycache__");

    /**
     * 文件名：任意层级出现即跳过。
     *
     * <p>{@code .gitignore} 也属于这一类：多深的目录里出现它，都不是站点内容。
     */
    private static final Set<String> FILE_NAMES = lowercase(
            ".gitignore", "package.json", "package-lock.json", "pnpm-lock.yaml", "yarn.lock",
            ".ds_store", "thumbs.db");

    /** 后缀名（含点、小写）：任意层级出现即跳过 */
    private static final Set<String> FILE_SUFFIXES = Set.of(".log");

    private PublishExclusions() {
    }

    /**
     * 这个相对路径要不要排除。
     *
     * @param relative 相对站点目录 {@code public/} 的路径；根目录本身（空路径）永远不排除
     */
    public static boolean excluded(Path relative) {
        if (relative == null) {
            return false;
        }
        int segments = relative.getNameCount();
        for (int i = 0; i < segments; i++) {
            String segment = relative.getName(i).toString().toLowerCase(Locale.ROOT);
            if (segment.isEmpty()) {
                continue;
            }
            // 非最后一段一定是目录：只按目录清单判
            if (i < segments - 1) {
                if (DIRECTORY_SEGMENTS.contains(segment)) {
                    return true;
                }
                continue;
            }
            // 最后一段：可能是文件，也可能是"被剪掉的那棵子树的根目录"
            if (DIRECTORY_SEGMENTS.contains(segment) || FILE_NAMES.contains(segment)) {
                return true;
            }
            for (String suffix : FILE_SUFFIXES) {
                if (segment.endsWith(suffix)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 过滤谓词：{@code FileOps#copyTree(source, target, PublishExclusions::isContent)} */
    public static boolean isContent(Path relative) {
        return !excluded(relative);
    }

    /** 给用户看的排除清单（报错 / 日志里解释"为什么一个文件都没剩下"） */
    public static String describe() {
        return String.join(", ", DIRECTORY_SEGMENTS.stream().sorted().map(name -> name + "/").toList())
                + ", " + String.join(", ", FILE_NAMES.stream().sorted().toList())
                + ", *" + String.join(", *", FILE_SUFFIXES.stream().sorted().toList());
    }

    /** 常量按小写存：{@code .DS_Store} 这种大小写混排的名字在 Windows / macOS 上都要能命中 */
    private static Set<String> lowercase(String... names) {
        return Arrays.stream(names)
                .map(name -> name.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }
}
