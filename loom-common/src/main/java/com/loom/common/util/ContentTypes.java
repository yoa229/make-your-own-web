package com.loom.common.util;

import java.util.Locale;
import java.util.Set;

/**
 * 站点产物的扩展名白名单与 MIME 映射。
 * <p>
 * 白名单的语义是"允许出现在产物里的文件类型"，不是"允许下发的类型"。
 * 未知扩展名一律拒绝进入产物目录（发布时校验），下发时回落为 octet-stream。
 */
public final class ContentTypes {

    /** 允许的静态资源后缀（小写、带点） */
    public static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            ".html", ".htm", ".css", ".js", ".mjs", ".json",
            ".svg", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico",
            ".woff", ".woff2", ".ttf", ".otf",
            ".txt", ".md", ".xml", ".map"
    );

    private ContentTypes() {
    }

    public static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot).toLowerCase(Locale.ROOT);
    }

    public static boolean isAllowed(String fileName) {
        return ALLOWED_EXTENSIONS.contains(extensionOf(fileName));
    }

    public static String of(String fileName) {
        return switch (extensionOf(fileName)) {
            case ".html", ".htm" -> "text/html; charset=UTF-8";
            case ".css" -> "text/css; charset=UTF-8";
            case ".js", ".mjs" -> "application/javascript; charset=UTF-8";
            case ".json", ".map" -> "application/json; charset=UTF-8";
            case ".svg" -> "image/svg+xml";
            case ".png" -> "image/png";
            case ".jpg", ".jpeg" -> "image/jpeg";
            case ".webp" -> "image/webp";
            case ".gif" -> "image/gif";
            case ".ico" -> "image/x-icon";
            case ".woff" -> "font/woff";
            case ".woff2" -> "font/woff2";
            case ".ttf" -> "font/ttf";
            case ".otf" -> "font/otf";
            case ".txt", ".md" -> "text/plain; charset=UTF-8";
            case ".xml" -> "application/xml; charset=UTF-8";
            default -> "application/octet-stream";
        };
    }
}
