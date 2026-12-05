package com.loom.site.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.util.ContentTypes;
import com.loom.common.workspace.WorkspaceStore;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 私有预览的文件下发。
 *
 * <p>公开站点走 Nginx（直接读 {@code data/deploy/s/{slug}/}），<b>不经过这里</b>；
 * 私有预览必须带鉴权，所以只能由后端从 {@code workspaces/{id}/public} 读出来发。
 */
@Service
public class SitePreviewService {

    private final WorkspaceStore workspace;

    public SitePreviewService(WorkspaceStore workspace) {
        this.workspace = workspace;
    }

    public void serve(String siteId, String relativePath, HttpServletResponse response) throws IOException {
        Path base = workspace.publicDir(siteId);
        String path = relativePath == null ? "" : relativePath;
        if (path.isBlank() || path.endsWith("/")) {
            path = path + "index.html";
        }

        Path target;
        try {
            target = workspace.resolve(base, path);
        } catch (BizException e) {
            response.sendError(HttpStatus.BAD_REQUEST.value());
            return;
        }
        if (Files.isDirectory(target)) {
            target = workspace.resolve(target, "index.html");
        }
        // 符号链接一律不认
        if (!Files.isRegularFile(target) || Files.isSymbolicLink(target)) {
            response.sendError(HttpStatus.NOT_FOUND.value());
            return;
        }

        response.setContentType(ContentTypes.of(target.getFileName().toString()));
        response.setCharacterEncoding("UTF-8");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
        response.setHeader("X-Frame-Options", "SAMEORIGIN");
        response.setHeader("Content-Security-Policy",
                "default-src 'self' data:; style-src 'self' 'unsafe-inline'; "
                        + "img-src 'self' data:; script-src 'self' 'unsafe-inline'; "
                        + "frame-ancestors 'self'");
        // 预览是半成品，明确禁止收录
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
        response.setHeader("Cache-Control", "no-cache, max-age=0");
        response.setContentLengthLong(Files.size(target));
        Files.copy(target, response.getOutputStream());
        response.flushBuffer();
    }
}
