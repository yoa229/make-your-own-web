package com.loom.agent.adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link HarnessEnvironment} 的测试：{@code DSH_HOME} 的注入规则。
 *
 * <p>判据全部落在<b>子进程环境表</b>（{@link ProcessBuilder#environment()}）上，不启动进程：
 * 这一轮的成败就取决于"进程起来之前那个变量到不到位"。
 *
 * <p>本机（Windows 开发机）实测的两种事故各有一条用例守着：
 * <ul>
 *   <li>{@code $HOME/.dsh} 不可写 → dsh 第一轮 {@code EPERM}；</li>
 *   <li>目录建不出来（例如数据目录只读）→ 不能因此让整轮失败。</li>
 * </ul>
 */
class HarnessEnvironmentTest {

    @TempDir
    Path tempDir;

    /** 一个不会被真正启动的 ProcessBuilder：只用它的环境表 */
    private static ProcessBuilder builder() {
        return new ProcessBuilder("dsh", "--version");
    }

    private String expectedDshHome() {
        return tempDir.toAbsolutePath().normalize().resolve(".dsh").toString();
    }

    @Test
    @DisplayName("★ 没设 DSH_HOME → 注入 {数据目录}/.dsh，并把目录建出来")
    void injectsDataDirectoryWhenUnset() {
        ProcessBuilder builder = builder();
        builder.environment().remove(HarnessEnvironment.DSH_HOME);

        String effective = HarnessEnvironment.apply(builder, tempDir);

        assertThat(builder.environment())
                .containsEntry(HarnessEnvironment.DSH_HOME, expectedDshHome());
        assertThat(effective).isEqualTo(expectedDshHome());
        // 目录真的建出来了（dsh 自己也会建，这里提前建好让权限问题第一轮就暴露）
        assertThat(tempDir.resolve(".dsh")).isDirectory();
    }

    @Test
    @DisplayName("★ 显式设了 DSH_HOME → 用显式值，平台不覆盖、也不去建默认目录")
    void keepsExplicitValue() {
        Path explicit = tempDir.resolve("custom-dsh-home");
        ProcessBuilder builder = builder();
        builder.environment().put(HarnessEnvironment.DSH_HOME, explicit.toString());

        String effective = HarnessEnvironment.apply(builder, tempDir.resolve("data"));

        assertThat(effective).isEqualTo(explicit.toString());
        assertThat(builder.environment())
                .containsEntry(HarnessEnvironment.DSH_HOME, explicit.toString());
        // 尊重显式值的意思也包括"不去碰别的地方"：默认位置一个字节都不该出现
        assertThat(tempDir.resolve("data").resolve(".dsh")).doesNotExist();
        assertThat(explicit).doesNotExist();
    }

    @Test
    @DisplayName("空串算「没设」（compose 里 ${DSH_HOME:-} 展开成空串）→ 仍然注入")
    void blankValueCountsAsUnset() {
        ProcessBuilder builder = builder();
        builder.environment().put(HarnessEnvironment.DSH_HOME, "");

        HarnessEnvironment.apply(builder, tempDir);

        assertThat(builder.environment())
                .containsEntry(HarnessEnvironment.DSH_HOME, expectedDshHome());
    }

    @Test
    @DisplayName("★ 目录建不出来只 WARN，不抛：环境变量照常注入，交给 harness 自己再试")
    void directoryCreationFailureOnlyWarns() throws IOException {
        // 在 {数据目录}/.dsh 的位置放一个<b>普通文件</b>，createDirectories 必然失败
        Files.writeString(tempDir.resolve(".dsh"), "not-a-directory", StandardCharsets.UTF_8);
        ProcessBuilder builder = builder();
        builder.environment().remove(HarnessEnvironment.DSH_HOME);

        assertThatCode(() -> HarnessEnvironment.apply(builder, tempDir))
                .as("建目录失败绝不能把整轮运行弄挂")
                .doesNotThrowAnyException();
        assertThat(builder.environment())
                .containsEntry(HarnessEnvironment.DSH_HOME, expectedDshHome());
        // 那个文件还在（没有被"修"成目录，也没有被删掉）
        assertThat(tempDir.resolve(".dsh")).isRegularFile();
    }

    @Test
    @DisplayName("没有数据目录 → 不注入、也不抛（提示里会留占位而不是猜路径）")
    void noDataDirectoryMeansNoInjection() {
        ProcessBuilder builder = builder();
        builder.environment().remove(HarnessEnvironment.DSH_HOME);

        String effective = HarnessEnvironment.apply(builder, null);

        assertThat(effective).isNull();
        assertThat(builder.environment()).doesNotContainKey(HarnessEnvironment.DSH_HOME);
    }

    @Test
    @DisplayName("dshHomeOverride：显式值 → 空；没设 → {数据目录}/.dsh")
    void overrideOnlyWhenUnset() {
        assertThat(HarnessEnvironment.dshHomeOverride(tempDir, Map.of("DSH_HOME", "/custom")))
                .isEmpty();
        assertThat(HarnessEnvironment.dshHomeOverride(tempDir, Map.of()))
                .contains(expectedDshHome());
        assertThat(HarnessEnvironment.dshHomeOverride(null, Map.of()))
                .isEmpty();
    }
}
