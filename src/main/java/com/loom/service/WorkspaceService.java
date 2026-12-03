package com.loom.service;

import com.loom.config.LoomProperties;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.Comparator;

@Service
public class WorkspaceService {
    private final Path root;

    public WorkspaceService(LoomProperties properties) {
        this.root = Paths.get(properties.dataDir()).toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    public Path siteDir(String siteId) {
        return ensureInside(root.resolve("workspaces").resolve(safeId(siteId)));
    }

    public Path publicDir(String siteId) {
        return ensureInside(siteDir(siteId).resolve("public"));
    }

    public Path previewDir(String siteId) {
        return ensureInside(root.resolve("previews").resolve(safeId(siteId)));
    }

    public Path artifactDir(String siteId) {
        return ensureInside(root.resolve("artifacts").resolve(safeId(siteId)));
    }

    public void prepareSite(String siteId) {
        try {
            Files.createDirectories(publicDir(siteId));
            Files.createDirectories(previewDir(siteId));
            Files.createDirectories(artifactDir(siteId));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void write(String siteId, String relative, String content) {
        Path target = safeResolve(publicDir(siteId), relative);
        try {
            Files.createDirectories(target.getParent());
            Files.writeString(target, content, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void copyPublicToPreview(String siteId) {
        Path source = publicDir(siteId);
        Path target = previewDir(siteId);
        try {
            Files.createDirectories(source);
            if (Files.exists(target)) {
                try (var walk = Files.walk(target)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                        try { Files.deleteIfExists(path); } catch (IOException ignored) {}
                    });
                }
            }
            Files.createDirectories(target);
            try (var walk = Files.walk(source)) {
                walk.forEach(path -> {
                    try {
                        Path dest = target.resolve(source.relativize(path).toString());
                        if (Files.isDirectory(path)) {
                            Files.createDirectories(dest);
                        } else if (Files.isRegularFile(path) && !Files.isSymbolicLink(path)) {
                            Files.createDirectories(dest.getParent());
                            Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING);
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Path safeResolve(Path base, String relative) {
        if (relative == null || relative.isBlank()) {
            return base;
        }
        if (relative.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("非法路径");
        }
        String cleaned = relative.replace('\\', '/');
        while (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        Path resolved = base.resolve(cleaned).normalize();
        return ensureInside(resolved);
    }

    private Path ensureInside(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) {
            throw new IllegalArgumentException("路径越界");
        }
        return normalized;
    }

    private String safeId(String id) {
        if (id == null || !id.matches("[a-zA-Z0-9_-]{1,80}")) {
            throw new IllegalArgumentException("非法站点标识");
        }
        return id;
    }
}
