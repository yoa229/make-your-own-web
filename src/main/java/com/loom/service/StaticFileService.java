package com.loom.service;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@Service
public class StaticFileService {
    private final WorkspaceService workspace;

    public StaticFileService(WorkspaceService workspace) {
        this.workspace = workspace;
    }

    public void servePublic(String siteId, String path, HttpServletResponse response) throws IOException {
        serve(workspace.publicDir(siteId), path, response, false);
    }

    public void servePreview(String siteId, String path, HttpServletResponse response) throws IOException {
        serve(workspace.previewDir(siteId), path, response, true);
    }

    private void serve(Path base, String path, HttpServletResponse response, boolean preview) throws IOException {
        String relative = path == null ? "" : path;
        if (relative.isBlank() || relative.endsWith("/")) {
            relative = relative + "index.html";
        }
        Path target;
        try {
            target = workspace.safeResolve(base, relative);
        } catch (IllegalArgumentException e) {
            response.sendError(HttpStatus.BAD_REQUEST.value());
            return;
        }
        if (Files.isDirectory(target)) {
            target = workspace.safeResolve(target, "index.html");
        }
        if (!Files.isRegularFile(target) || Files.isSymbolicLink(target)) {
            response.sendError(HttpStatus.NOT_FOUND.value());
            return;
        }
        String name = target.getFileName().toString().toLowerCase();
        response.setContentType(contentType(name));
        response.setCharacterEncoding("UTF-8");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
        response.setHeader("X-Frame-Options", preview ? "SAMEORIGIN" : "SAMEORIGIN");
        response.setHeader("Content-Security-Policy", preview
                ? "default-src 'self' data:; style-src 'self' 'unsafe-inline'; img-src 'self' data:; script-src 'self' 'unsafe-inline'; frame-ancestors 'self'"
                : "default-src 'self' data:; style-src 'self' 'unsafe-inline'; img-src 'self' data:; script-src 'self' 'unsafe-inline'; frame-ancestors 'self'");
        if (preview) {
            response.setHeader("X-Robots-Tag", "noindex, nofollow");
        }
        response.setHeader("Cache-Control", "no-cache, max-age=0");
        response.setContentLengthLong(Files.size(target));
        Files.copy(target, response.getOutputStream());
        response.flushBuffer();
    }

    private String contentType(String name) {
        if (name.endsWith(".html") || name.endsWith(".htm")) return "text/html; charset=UTF-8";
        if (name.endsWith(".css")) return "text/css; charset=UTF-8";
        if (name.endsWith(".js") || name.endsWith(".mjs")) return "application/javascript; charset=UTF-8";
        if (name.endsWith(".json")) return "application/json; charset=UTF-8";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".webp")) return "image/webp";
        if (name.endsWith(".woff2")) return "font/woff2";
        if (name.endsWith(".woff")) return "font/woff";
        if (name.endsWith(".txt") || name.endsWith(".md")) return "text/plain; charset=UTF-8";
        return "application/octet-stream";
    }
}
