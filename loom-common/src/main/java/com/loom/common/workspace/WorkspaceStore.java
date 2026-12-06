package com.loom.common.workspace;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.config.LoomProperties;
import com.loom.common.util.FileOps;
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
 * ├── uploads/{sessionId}/           用户上传的图片（会话附件）
 * └── deploy/s/{slug}/               发布产物，Nginx 直接读
 * </pre>
 *
 * <h3>uploads 为什么不在 workspaces 里、更不在 public 里</h3>
 * {@code workspaces/{siteId}/public/} 是<b>站点内容</b>：它会被发布、被 Nginx 直接对外提供，
 * 而且 AI 可以随便改写里面的一切。用户上传的原始图片是<b>会话的输入素材</b>：
 * <ul>
 *   <li>它不是站点产物 —— 放进 {@code public/} 就等于"用户传一张图，站点里凭空多一个文件"，
 *       连发布产物里都会带上它；</li>
 *   <li>它必须<b>只对会话所有者可见</b>。发布出去的东西没有权限概念；这里的读路径是
 *       {@code GET /api/attachments/{id}}，每次都要过归属校验（见
 *       {@code AttachmentController}）。所以 uploads 目录<b>不能</b>被映射成静态资源目录。</li>
 * </ul>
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

    /**
     * Nginx 的 {@code location /s/} 映射到这一层。
     *
     * <p>两层目录都用 {@link FileOps#ensureReadableDirectory} 建：它们没有被
     * {@code FileOps.copyTree} 覆盖（那是产物<b>内部</b>的权限），只能在这里归一化成
     * 0755。否则 umask 是 {@code 077} 的进程会把它们建成 {@code 0700}，
     * nginx 以另一个 uid 运行时连目录都进不去，整片站点一起 403（见线上事故）。
     */
    public Path deployRoot() {
        Path deploy = FileOps.ensureReadableDirectory(dataRoot.resolve("deploy"));
        return FileOps.ensureReadableDirectory(deploy.resolve("s"));
    }

    public Path deploySiteDir(String slug) {
        if (slug == null || !slug.matches("[a-z0-9][a-z0-9-]{0,62}")) {
            throw new BizException(ErrorCode.PATH_INVALID, "非法的站点标识: " + slug);
        }
        return inside(deployRoot().resolve(slug));
    }

    // ------------------------------------------------------------ 会话附件（图片）

    /**
     * 上传根目录 {@code {dataRoot}/uploads}。
     *
     * <p><b>它不是一个静态资源目录</b>：没有 Controller 之外的东西能读到它。
     * 图片一律走 {@code GET /api/attachments/{id}}，那里每次都校验"这张图属于你的会话"。
     */
    public Path uploadsRoot() {
        return ensureDirectory(dataRoot.resolve("uploads"));
    }

    /** 一个会话的上传目录 {@code uploads/{sessionId}/}（不存在就建） */
    public Path uploadSessionDir(String sessionId) {
        requireSegment(sessionId, "会话 ID");
        return inside(ensureDirectory(uploadsRoot().resolve(sessionId)));
    }

    /**
     * 把库里存的<b>相对路径</b>解析成真实路径，并保证它落在 uploads 根目录之内。
     *
     * <p>库里只存相对路径（{@code uploads/{sessionId}/{uuid}.png}），不存绝对路径：
     * 换机器、改 {@code data-dir}、把数据目录挪个地方之后，老记录仍然指得对。
     *
     * <p>这一段与 {@link #resolve(Path, String)} 的区别是有意的：
     * 那个只要不越出 {@code dataRoot} 就放行（站点里的相对路径要用它），
     * 这个<b>必须</b>锁死在 uploads 里 —— 附件路径来自数据库，而数据库里的值
     * 不该有能力把人带到 {@code deploy/} 或 {@code .secret-key} 上去。
     *
     * @throws BizException 路径越界（{@link ErrorCode#PATH_INVALID}）
     */
    public Path uploadFile(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new BizException(ErrorCode.PATH_INVALID, "附件路径为空");
        }
        Path root = uploadsRoot().toAbsolutePath().normalize();
        Path resolved = resolve(dataRoot, relativePath);
        if (!resolved.startsWith(root)) {
            throw new BizException(ErrorCode.PATH_INVALID, "附件路径越界");
        }
        return resolved;
    }

    /** 某个文件相对 {@code dataRoot} 的写法（入库用这种形式，见 {@link #uploadFile}） */
    public String relativeToDataRoot(Path path) {
        return dataRoot.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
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
