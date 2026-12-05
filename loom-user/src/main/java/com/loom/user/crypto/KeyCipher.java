package com.loom.user.crypto;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.config.LoomProperties;
import com.loom.common.workspace.WorkspaceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 用户 API Key 的对称加密（AES-256-GCM）。
 *
 * <h3>主密钥来源（按优先级）</h3>
 * <ol>
 *   <li>配置项 {@code loom.secret-key}（环境变量 {@code LOOM_SECRET_KEY}），Base64 的 32 字节；</li>
 *   <li>否则读取 {@code {dataRoot}/.secret-key}；</li>
 *   <li>都不存在时<b>自动生成一次</b>并写入该文件，同时打 WARN 提醒。</li>
 * </ol>
 *
 * <p>之所以第 3 步不直接拒绝启动：这个文件只保护"用户自己的 Key"，
 * 单机自用场景下让它开箱即用比让服务起不来更合适。生产部署请显式设置
 * {@code LOOM_SECRET_KEY}，否则换机器/换数据目录会导致旧密文解不开。
 *
 * <p>密文格式固定为 {@code base64(iv) + "." + base64(密文+tag)}，每次加密使用随机 IV，
 * 所以同一个明文两次加密结果不同。
 */
@Component
public class KeyCipher {

    private static final Logger log = LoggerFactory.getLogger(KeyCipher.class);

    private static final String ALGORITHM = "AES";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_BYTES = 32;
    private static final String SECRET_FILE_NAME = ".secret-key";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey key;

    public KeyCipher(LoomProperties properties, WorkspaceStore store) {
        this.key = loadKey(properties, store);
    }

    // ------------------------------------------------------------ 对外

    /** 加密明文 Key，返回可落盘的密文串 */
    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            throw new IllegalArgumentException("API Key 不能为空");
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return b64(iv) + "." + b64(encrypted);
        } catch (Exception e) {
            throw new BizException(ErrorCode.KEY_ENCRYPT_UNAVAILABLE, "加密 API Key 失败", e);
        }
    }

    /** 解出明文；仅允许在真正发起模型调用前调用 */
    public String decrypt(String cipherText) {
        if (cipherText == null || cipherText.isBlank()) {
            throw new BizException(ErrorCode.KEY_DECRYPT_FAILED);
        }
        int dot = cipherText.indexOf('.');
        if (dot <= 0 || dot == cipherText.length() - 1) {
            throw new BizException(ErrorCode.KEY_DECRYPT_FAILED, "密文格式不正确");
        }
        try {
            byte[] iv = Base64.getDecoder().decode(cipherText.substring(0, dot));
            byte[] encrypted = Base64.getDecoder().decode(cipherText.substring(dot + 1));
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 不把密文写进日志
            throw new BizException(ErrorCode.KEY_DECRYPT_FAILED, "API Key 解密失败，请重新添加", e);
        }
    }

    /** 取明文末四位用于界面展示；过短的 Key 直接整体掩码 */
    public static String last4(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return "";
        }
        String trimmed = plaintext.trim();
        return trimmed.length() <= 4 ? "****" : trimmed.substring(trimmed.length() - 4);
    }

    /** 生成一个新的主密钥（Base64），方便用户配置 LOOM_SECRET_KEY */
    public static String generateSecretBase64() {
        byte[] raw = new byte[KEY_BYTES];
        RANDOM.nextBytes(raw);
        return Base64.getEncoder().encodeToString(raw);
    }

    // ------------------------------------------------------------ 主密钥

    private static SecretKey loadKey(LoomProperties properties, WorkspaceStore store) {
        if (properties.hasSecretKey()) {
            byte[] raw = decodeSecret(properties.secretKey(), "loom.secret-key / LOOM_SECRET_KEY");
            log.info("[user] 使用 LOOM_SECRET_KEY 作为 API Key 加密主密钥");
            return new SecretKeySpec(raw, ALGORITHM);
        }

        Path secretFile = store.dataRoot().resolve(SECRET_FILE_NAME);
        if (Files.isRegularFile(secretFile)) {
            try {
                String content = Files.readString(secretFile, StandardCharsets.UTF_8).trim();
                byte[] raw = decodeSecret(content, secretFile.toString());
                log.info("[user] 使用 {} 作为 API Key 加密主密钥", secretFile);
                return new SecretKeySpec(raw, ALGORITHM);
            } catch (IOException e) {
                throw new UncheckedIOException("读取主密钥文件失败: " + secretFile, e);
            }
        }

        String generated = generateSecretBase64();
        try {
            Files.createDirectories(secretFile.getParent());
            Files.writeString(secretFile, generated, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("写入主密钥文件失败: " + secretFile, e);
        }
        log.warn("""
                [user] 未配置 LOOM_SECRET_KEY，已自动生成主密钥并保存到 {}
                        生产环境请改用环境变量，否则换数据目录后旧密文将无法解密。
                        当前可用值（可复制到环境变量）：{}""", secretFile, generated);
        return new SecretKeySpec(Base64.getDecoder().decode(generated), ALGORITHM);
    }

    private static byte[] decodeSecret(String value, String source) {
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(value.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(source + " 不是合法的 Base64 字符串", e);
        }
        if (raw.length != KEY_BYTES) {
            throw new IllegalStateException(source + " 必须是 " + KEY_BYTES
                    + " 字节（Base64 后 44 字符），当前为 " + raw.length + " 字节");
        }
        return raw;
    }

    private static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }
}
