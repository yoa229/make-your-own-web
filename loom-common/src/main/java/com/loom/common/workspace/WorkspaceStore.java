package com.loom.common.workspace;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.config.LoomProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Pattern;

/**
 * 数据目录的唯一入口 —— 所有模块都不允许自己拼路径。
 *
 * <p>持久化已经全部搬到 MySQL（实体 + MyBatis-Plus Mapper），所以这里只剩下
 * <b>确实是文件</b>的那部分：站点工作区、Git 仓库、发布产物、主密钥、单实例锁。
 *
 * <pre>
 * {dataRoot}/
 * ├── .lock                          单实例锁（StoreLock）
 * ├── .secret-key                    API Key 加密主密钥（未配置 LOOM_SECRET_KEY 时自动生成）
 * ├── workspaces/{siteId}/           站点源码 + .git    ← AI 唯一可写的目录是下面的 public/
 * │   └── public/
 * └── deploy/s/{slug}/               发布产物，Nginx 直接读
 * </pre>
 */
@Component
public class WorkspaceStore {

    private static final Pattern SEGMENT = Pattern.compile("[a-zA-Z0-9_-]{1,80}");

    private final Path dataRoot;

    public WorkspaceStore(LoomProperties properties) {
        this.dataRoot = Paths.get(properties.dataDir()).toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------ 根

    public Path dataRoot() {
        return dataRoot;
    }

    /** 目录段校验：用户提供的 id 拼进路径前必须过这一道，避免路径穿越 */
    private static void requireSegment(String value, String what) {
        if (value == null || !SEGMENT.matcher(value).matches()) {
            throw new BizException(ErrorCode.PATH_INVALID, "非法的" + what + ": " + value);
        }
    }

    // ------------------------------------------------------------ 站点工作区

    public Path workspacesRoot() {
        return ensureDirectory(dataRoot.resolve("workspaces"));
    }

    public Path siteRoot(String siteId) {
        requireSegment(siteId, "站点 ID");
        return inside(workspacesRoot().resolve(siteId));
    }

    /** 站点源码目录；也是 Agent 唯一被允许写入的地方 */
    public Path publicDir(String siteId) {
        return inside(siteRoot(siteId).resolve("public"));
    }

    // ------------------------------------------------------------ 发布产物

    /** Nginx 的 {@code location /s/} 映射到这一层 */
    public Path deployRoot() {
        return ensureDirectory(dataRoot.resolve("deploy").resolve("s"));
    }

    public Path deploySiteDir(String slug) {
        if (slug == null || !slug.matches("[a-z0-9][a-z0-9-]{0,62}")) {
            throw new BizException(ErrorCode.PATH_INVALID, "非法的站点标识: " + slug);
        }
        return inside(deployRoot().resolve(slug));
    }

    // ------------------------------------------------------------ 沙箱

    /**
     * 把外部传入的相对路径解析到 {@code base} 之下，并保证不越界。
     *
     * @throws BizException 路径非法或越界
     */
    public Path resolve(Path base, String relative) {
        if (relative == null || relative.isBlank()) {
            return base;
        }
        if (relative.indexOf('\0') >= 0) {
            throw new BizException(ErrorCode.PATH_INVALID, "路径包含非法字符");
        }
        String cleaned = relative.replace('\\', '/');
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.isBlank()) {
            return base;
        }
        Path resolved = base.resolve(cleaned).normalize();
        if (!resolved.startsWith(dataRoot)) {
            throw new BizException(ErrorCode.PATH_INVALID, "路径越界");
        }
        return resolved;
    }

    private Path inside(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(dataRoot)) {
            throw new BizException(ErrorCode.PATH_INVALID, "路径越界");
        }
        return normalized;
    }

    private static Path ensureDirectory(Path path) {
        try {
            Files.createDirectories(path);
            return path;
        } catch (IOException e) {
            throw new UncheckedIOException("无法创建目录: " + path, e);
        }
    }
}
