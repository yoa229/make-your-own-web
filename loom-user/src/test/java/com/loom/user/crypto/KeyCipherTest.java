package com.loom.user.crypto;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.config.LoomProperties;
import com.loom.common.workspace.WorkspaceStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyCipherTest {

    @TempDir
    Path dataDir;

    private WorkspaceStore store;

    @BeforeEach
    void setUp() {
        store = new WorkspaceStore(props(null));
    }

    private LoomProperties props(String secretKey) {
        return new LoomProperties(dataDir.toString(), secretKey, "git");
    }

    @Test
    @DisplayName("加密后能解回原文")
    void roundTrip() {
        KeyCipher cipher = new KeyCipher(props(KeyCipher.generateSecretBase64()), store);
        String plaintext = "sk-abcdefghijklmnopqrstuvwxyz123456";

        String encrypted = cipher.encrypt(plaintext);

        assertThat(encrypted).doesNotContain(plaintext);
        assertThat(cipher.decrypt(encrypted)).isEqualTo(plaintext);
    }

    @Test
    @DisplayName("同一明文两次加密结果不同（随机 IV）")
    void ivIsRandom() {
        KeyCipher cipher = new KeyCipher(props(KeyCipher.generateSecretBase64()), store);
        String plaintext = "sk-same-key";

        String first = cipher.encrypt(plaintext);
        String second = cipher.encrypt(plaintext);

        assertThat(first).isNotEqualTo(second);
        assertThat(cipher.decrypt(first)).isEqualTo(plaintext);
        assertThat(cipher.decrypt(second)).isEqualTo(plaintext);
    }

    @Test
    @DisplayName("密文被篡改时解密失败，而不是返回错误明文")
    void tamperedCipherFails() {
        KeyCipher cipher = new KeyCipher(props(KeyCipher.generateSecretBase64()), store);
        String encrypted = cipher.encrypt("sk-original");
        String tampered = encrypted.substring(0, encrypted.length() - 4) + "AAAA";

        assertThatThrownBy(() -> cipher.decrypt(tampered))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.KEY_DECRYPT_FAILED);
    }

    @Test
    @DisplayName("换主密钥后旧密文解不开")
    void differentKeyCannotDecrypt() {
        KeyCipher first = new KeyCipher(props(KeyCipher.generateSecretBase64()), store);
        String encrypted = first.encrypt("sk-original");

        KeyCipher second = new KeyCipher(props(KeyCipher.generateSecretBase64()), store);

        assertThatThrownBy(() -> second.decrypt(encrypted)).isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("未配置 LOOM_SECRET_KEY 时自动生成并持久化，重建后仍能解密")
    void autoGeneratesAndPersistsSecret() throws Exception {
        KeyCipher first = new KeyCipher(props(null), store);
        String encrypted = first.encrypt("sk-persisted");

        Path secretFile = dataDir.resolve(".secret-key");
        assertThat(secretFile).exists();
        assertThat(Files.readString(secretFile)).isNotBlank();

        // 模拟重启：新实例读同一个文件
        KeyCipher second = new KeyCipher(props(null), store);
        assertThat(second.decrypt(encrypted)).isEqualTo("sk-persisted");
    }

    @Test
    @DisplayName("主密钥长度不合法时拒绝启动")
    void rejectsWrongKeyLength() {
        String tooShort = java.util.Base64.getEncoder().encodeToString(new byte[16]);

        assertThatThrownBy(() -> new KeyCipher(props(tooShort), store))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("必须是 32 字节");
    }

    @Test
    @DisplayName("last4 只取末四位，短 Key 整体掩码")
    void last4() {
        assertThat(KeyCipher.last4("sk-1234567890abcd")).isEqualTo("abcd");
        assertThat(KeyCipher.last4("abc")).isEqualTo("****");
        assertThat(KeyCipher.last4("")).isEmpty();
        assertThat(KeyCipher.last4(null)).isEmpty();
    }
}
