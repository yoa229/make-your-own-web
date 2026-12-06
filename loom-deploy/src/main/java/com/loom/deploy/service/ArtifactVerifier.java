package com.loom.deploy.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.util.ContentTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 发布前的产物校验。
 *
 * <p>这里坚持 <b>fail closed</b>：任何一项不通过就拒绝发布，绝不"先发上去再说"。
 * 校验的是"这个目录能不能被当成一个安全的静态站点对外提供"。
 *
 * <p>文件数 / 体积上限<b>由调用方传进来</b>（{@code DeployService} 每次发布时从
 * {@code app_settings} 读 {@code max-site-files} / {@code max-site-size-mb}）：
 * 这两个是可调业务参数，改完立刻生效，不需要重启；本类保持无状态、无配置，
 * 校验规则可以脱离 Spring 单独测。
 */
@Component
public class ArtifactVerifier {

    private static final Logger log = LoggerFactory.getLogger(ArtifactVerifier.class);

    /** 单次报错最多列出多少个问题文件，避免刷屏 */
    private static final int MAX_REPORTED = 5;

    /**
     * @param publicDir  站点产物目录（{@code workspaces/{siteId}/public}）
     * @param maxSiteFiles   文件数上限（来自设置项 {@code max-site-files}）
     * @param maxSiteSizeMb  体积上限，MB（来自设置项 {@code max-site-size-mb}）
     * @return 产物摘要（文件数、字节数）
     * @throws BizException 校验不通过
     */
    public Summary verify(Path publicDir, int maxSiteFiles, int maxSiteSizeMb) {
        // 下限兜底：设置项被改成 0/负数时按 1 处理，而不是"一个文件都不许发"
        int maxFiles = Math.max(1, maxSiteFiles);
        int maxSizeMb = Math.max(1, maxSiteSizeMb);

        if (!Files.isDirectory(publicDir)) {
            throw invalid("站点还没有任何产物，先和 Agent 对话生成一版");
        }
        // ★ 入口必须在<b>根目录</b>：nginx 的 location /s/ 只认 /s/<slug>/index.html，
        //   一个躺在 pages/index.html 里的漂亮首页照样让 /s/<slug>/ 403（线上就是这样）。
        //   文案要指路，不能只说"缺少 index.html" —— 用户不知道是哪个 index.html、该改哪。
        if (!Files.isRegularFile(publicDir.resolve("index.html"))) {
            throw invalid("站点根目录缺少 index.html，发布已取消。"
                    + "AI 可能把页面写成了别的文件名（如 home.html），或者放进了子目录。"
                    + "请让 AI 把首页写成 public/index.html。");
        }

        List<String> problems = new ArrayList<>();
        long[] totals = {0L, 0L}; // files, bytes

        try (Stream<Path> walk = Files.walk(publicDir)) {
            for (Path path : walk.toList()) {
                if (Files.isSymbolicLink(path)) {
                    problems.add("符号链接不被允许: " + relative(publicDir, path));
                    continue;
                }
                if (Files.isDirectory(path)) {
                    continue;
                }
                if (!Files.isRegularFile(path)) {
                    problems.add("非法文件类型: " + relative(publicDir, path));
                    continue;
                }
                String name = path.getFileName().toString();
                // 先判隐藏文件：`.env` 这类既不是合法后缀、又更容易被误当成"后缀问题"
                if (name.startsWith(".")) {
                    problems.add("隐藏文件不允许发布: " + relative(publicDir, path));
                    continue;
                }
                if (!ContentTypes.isAllowed(name)) {
                    problems.add("不允许的文件后缀: " + relative(publicDir, path));
                    continue;
                }
                totals[0]++;
                totals[1] += Files.size(path);
            }
        } catch (IOException e) {
            throw invalid("读取站点产物失败: " + e.getMessage());
        }

        if (totals[0] > maxFiles) {
            problems.add("文件数 " + totals[0] + " 超过上限 " + maxFiles);
        }
        if (totals[1] > (long) maxSizeMb * 1024 * 1024) {
            problems.add("体积 " + (totals[1] / 1024) + " KB 超过上限 " + maxSizeMb + " MB");
        }

        if (!problems.isEmpty()) {
            String detail = String.join("；", problems.subList(0, Math.min(MAX_REPORTED, problems.size())));
            log.warn("[deploy] 产物校验不通过: {}", detail);
            throw invalid(detail);
        }
        return new Summary((int) totals[0], totals[1]);
    }

    private static String relative(Path base, Path path) {
        return base.relativize(path).toString().replace('\\', '/');
    }

    private static BizException invalid(String message) {
        return new BizException(ErrorCode.ARTIFACT_INVALID, message);
    }

    /** 产物摘要 */
    public record Summary(int files, long bytes) {
    }
}
