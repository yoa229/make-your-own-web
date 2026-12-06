package com.loom.deploy.service;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArtifactVerifierTest {

    @TempDir
    Path workspace;

    private Path publicDir;

    @BeforeEach
    void setUp() throws IOException {
        publicDir = workspace.resolve("public");
        Files.createDirectories(publicDir);
    }

    private ArtifactVerifier verifier() {
        return new ArtifactVerifier();
    }

    private void write(String name, String content) throws IOException {
        Path file = publicDir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    @Test
    @DisplayName("正常站点通过校验并回报文件数与体积")
    void acceptsValidSite() throws IOException {
        write("index.html", "<html></html>");
        write("styles.css", "body{}");
        write("assets/app.js", "console.log(1)");

        // 上限由调用方传进来（生产是 app_settings 里的 max-site-files / max-site-size-mb）
        ArtifactVerifier.Summary summary = verifier().verify(publicDir, 100, 10);

        assertThat(summary.files()).isEqualTo(3);
        assertThat(summary.bytes()).isGreaterThan(0);
    }

    @Test
    @DisplayName("★ 缺少 index.html 被拒绝：文案要说清可能原因（别的文件名 / 子目录）并指路")
    void rejectsWithoutIndex() throws IOException {
        write("about.html", "<html></html>");

        assertThatThrownBy(() -> verifier().verify(publicDir, 100, 10))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("站点根目录缺少 index.html，发布已取消")
                .hasMessageContaining("home.html")
                .hasMessageContaining("public/index.html")
                .extracting(e -> ((BizException) e).errorCode())
                .isEqualTo(ErrorCode.ARTIFACT_INVALID);
    }

    @Test
    @DisplayName("★ index.html 只在子目录里也不算：入口必须是根目录那一份")
    void rejectsIndexOnlyInSubdirectory() throws IOException {
        write("pages/index.html", "<html></html>");

        assertThatThrownBy(() -> verifier().verify(publicDir, 100, 10))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("站点根目录缺少 index.html");
    }

    @Test
    @DisplayName("不允许的文件后缀被拒绝（例如 .sh / .php）")
    void rejectsDisallowedExtensions() throws IOException {
        write("index.html", "<html></html>");
        write("deploy.sh", "rm -rf /");

        assertThatThrownBy(() -> verifier().verify(publicDir, 100, 10))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不允许的文件后缀")
                .hasMessageContaining("deploy.sh");
    }

    @Test
    @DisplayName("隐藏文件被拒绝")
    void rejectsHiddenFiles() throws IOException {
        write("index.html", "<html></html>");
        write(".env", "SECRET=1");

        assertThatThrownBy(() -> verifier().verify(publicDir, 100, 10))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("隐藏文件");
    }

    @Test
    @DisplayName("符号链接被拒绝")
    void rejectsSymlinks() throws IOException {
        write("index.html", "<html></html>");
        Path outside = workspace.resolve("secret.txt");
        Files.writeString(outside, "sensitive");
        try {
            Files.createSymbolicLink(publicDir.resolve("link.txt"), outside);
        } catch (IOException | UnsupportedOperationException e) {
            // Windows 默认不给普通用户创建符号链接的权限
            Assumptions.abort("当前系统不允许创建符号链接，跳过: " + e.getMessage());
        }

        assertThatThrownBy(() -> verifier().verify(publicDir, 100, 10))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("符号链接");
    }

    @Test
    @DisplayName("文件数超过上限被拒绝")
    void rejectsTooManyFiles() throws IOException {
        write("index.html", "x");
        for (int i = 0; i < 5; i++) {
            write("a" + i + ".css", "x");
        }

        assertThatThrownBy(() -> verifier().verify(publicDir, 3, 10))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("超过上限");
    }

    @Test
    @DisplayName("目录不存在时给出可读提示")
    void rejectsMissingDirectory() {
        assertThatThrownBy(() -> verifier().verify(publicDir.resolve("nope"), 100, 10))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("还没有任何产物");
    }
}
