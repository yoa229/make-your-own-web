package com.loom.common.util;

import java.util.Locale;
import java.util.function.Predicate;

/**
 * 站点 URL 标识（slug）生成。
 * <p>
 * 规则：小写 → 非字母数字转 {@code -} → 去首尾 {@code -} → 不足 3 字符用兜底值
 * → 截断到 24 字符 → 冲突时追加序号。
 */
public final class SlugUtil {

    public static final String FALLBACK = "site";
    private static final int MAX_LENGTH = 24;
    private static final int MIN_LENGTH = 3;

    private SlugUtil() {
    }

    /** 清洗成合法 slug 基名（不含冲突处理） */
    public static String base(String name) {
        if (name == null || name.isBlank()) {
            return FALLBACK;
        }
        String cleaned = name.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^[-]+|[-]+$", "");
        if (cleaned.length() < MIN_LENGTH) {
            return FALLBACK;
        }
        return cleaned.substring(0, Math.min(MAX_LENGTH, cleaned.length()));
    }

    /**
     * 分配一个未被占用的 slug。
     *
     * @param name     站点名
     * @param occupied slug 是否已被占用
     */
    public static String allocate(String name, Predicate<String> occupied) {
        String base = base(name);
        if (!occupied.test(base)) {
            return base;
        }
        int suffix = 2;
        while (true) {
            String candidate = base + "-" + suffix;
            if (!occupied.test(candidate)) {
                return candidate;
            }
            suffix++;
        }
    }

    /** 是否是合法的 slug 形态（用于校验外部传入值） */
    public static boolean isValid(String slug) {
        return slug != null && slug.matches("[a-z0-9][a-z0-9-]{0,62}");
    }
}
