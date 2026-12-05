package com.loom.common.util;

import java.security.SecureRandom;

/**
 * 全局统一的 ID 生成：{@code 前缀_12位十六进制}。
 * <p>
 * 与数据库约定的前缀保持一致：
 * {@code u_} 用户、{@code site_} 站点、{@code ses_} 会话、{@code m_} 消息、
 * {@code e_} 工具事件、{@code dep_} 部署记录、{@code cat_} 分类、
 * {@code usage_} 用量账本、{@code a_} 审计记录。
 * <p>
 * 注意 API Key 不再有独立 id（原来的 {@code k_} 前缀随 {@code api_keys} 表一起删除了），
 * Key 现在是 {@code models} 表上的一列。
 */
public final class IdGen {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final int SUFFIX_LENGTH = 12;

    private IdGen() {
    }

    public static String of(String prefix) {
        return prefix + "_" + randomHex(SUFFIX_LENGTH);
    }

    public static String randomHex(int length) {
        char[] out = new char[length];
        for (int i = 0; i < length; i++) {
            out[i] = HEX[RANDOM.nextInt(HEX.length)];
        }
        return new String(out);
    }
}
