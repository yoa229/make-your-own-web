package com.loom.agent.adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link HarnessEnv} 的测试：harness 子进程到底拿得到什么环境。
 *
 * <p>判据落在<b>真的起了一个进程</b>上，不是只读代码：
 * 假 harness（Windows 上是 {@code .cmd}，走的是真的 {@code cmd.exe}）把自己的环境打到
 * stdout，这里再逐项核对 —— 有 PATH / HOME / DSH_HOME / 模型 Key / CI，
 * 没有数据库密码、加密主密钥、平台 Key、管理员密码。
 *
 * <p>为什么父环境要"模拟"：JVM 改不了自己的 {@link System#getenv()}，
 * 而"父环境里有数据库密码"是<b>部署形态</b>（docker-compose 注入）才成立的事。
 * 所以测试用一份"像生产那样"的环境表驱动<b>同一条</b>代码路径
 * （{@code HarnessEnv.apply(env, parent)}），再把进程真的起起来看结果。
 * 另外还有一条不模拟的用例：直接用真实父环境跑 {@code HarnessCommand.processBuilder}，
 * 盯住本机确实存在的 {@code JAVA_HOME} / {@code MAVEN_HOME} 有没有被丢掉。
 */
class HarnessEnvTest {

    /**
     * 生产 {@code docker-compose.yml} 里真的存在、但<b>绝不该</b>传给 harness 的那批变量。
     *
     * <p>值全部是假的（{@code fake-…}）：它们的唯一用途是"如果泄漏了，一眼能看出来"。
     * {@code LOOM_DB_PASSWORD} 用真实验收时那个值，方便和运行日志对照。
     */
    private static final Map<String, String> PRODUCTION_SECRETS = Map.ofEntries(
            Map.entry("SPRING_DATASOURCE_URL", "jdbc:mysql://mysql:3306/loom"),
            Map.entry("LOOM_DB_USER", "root"),
            Map.entry("LOOM_DB_PASSWORD", "fake-secret-should-not-leak"),
            Map.entry("LOOM_SECRET_KEY", "ZmFrZS1tYXN0ZXIta2V5LTMyLWJ5dGVzISEhISE="),
            Map.entry("LOOM_PLATFORM_API_KEY", "sk-platform-should-not-leak"),
            Map.entry("LOOM_DEMO_PASSWORD", "loom1234"),
            Map.entry("MYSQL_ROOT_PASSWORD", "fake-mysql-root-should-not-leak"),
            Map.entry("JAVA_HOME", "C:\\fake\\jdk21"),
            Map.entry("JAVA_TOOL_OPTIONS", "-javaagent:C:\\fake\\evil.jar"),
            Map.entry("MAVEN_HOME", "C:\\fake\\maven"));

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------ 真进程

    @Test
    @DisplayName("★ 真进程：假 harness 的环境里有 PATH/HOME/DSH_HOME/模型 Key，没有数据库密码与主密钥")
    void realProcessSeesOnlyWhitelistedEnv() throws Exception {
        Path script = envDumper();

        // ① 拼一份"像生产那样"的父环境：真实系统变量 + compose 里那批敏感变量
        Map<String, String> parent = new LinkedHashMap<>(System.getenv());
        parent.putAll(PRODUCTION_SECRETS);
        // 空串 = "没设"（compose 里是 ${DSH_HOME:-}），这样能顺带验证平台注入真的到了子进程
        parent.put(HarnessEnvironment.DSH_HOME, "");
        // Windows 上默认没有 HOME；给一个确定值，好断言"父环境的值原样传下去了"
        parent.put("HOME", tempDir.toString());
        parent.put("ANTHROPIC_BASE_URL", "https://api.deepseek.com/anthropic");
        parent.put("ANTHROPIC_AUTH_TOKEN", "sk-ant-test-token");
        parent.put("ANTHROPIC_MODEL", "deepseek-v4-flash");
        parent.put("DEEPSEEK_API_KEY", "sk-ds-test-key");

        // ② 组装方式与生产完全一致：processBuilder → 白名单 → DSH_HOME 注入 → start()
        ProcessBuilder builder = HarnessCommand.processBuilder(
                "\"" + script + "\"", "把环境打出来", null, tempDir);
        // processBuilder 已经用**真实**父环境做过一次白名单；这里用"生产父环境"重放一遍，
        // 让只有部署时才会存在的那些敏感变量也参与验证
        HarnessEnv.apply(builder.environment(), parent);
        String dshHome = HarnessEnvironment.apply(builder, tempDir);

        Map<String, String> child = runDump(builder);

        // ③ 必须在的：少一项就说明白名单配漏了（功能会被弄坏）
        assertThat(get(child, "PATH"))
                .as("PATH：harness 自己与它拉起的子进程（node / rg / git）都靠它找程序")
                .isEqualTo(get(parent, "PATH"))
                .isNotBlank();
        assertThat(get(child, "HOME")).isEqualTo(tempDir.toString());
        assertThat(get(child, "DSH_HOME"))
                .as("DSH_HOME 由 HarnessEnvironment 注入，必须真的进到子进程")
                .isEqualTo(dshHome)
                .isEqualTo(HarnessEnvironment.defaultDshHome(tempDir).toString());
        assertThat(get(child, "ANTHROPIC_BASE_URL")).isEqualTo("https://api.deepseek.com/anthropic");
        assertThat(get(child, "ANTHROPIC_AUTH_TOKEN")).isEqualTo("sk-ant-test-token");
        assertThat(get(child, "ANTHROPIC_MODEL")).isEqualTo("deepseek-v4-flash");
        assertThat(get(child, "DEEPSEEK_API_KEY")).isEqualTo("sk-ds-test-key");
        assertThat(get(child, "CI")).isEqualTo("1");
        assertThat(get(child, "NO_COLOR")).isEqualTo("1");
        assertThat(get(child, "TERM")).isEqualTo("dumb");

        // ④ 绝对不能在的 —— 这就是这次修的漏洞本身
        assertThat(get(child, "LOOM_DB_PASSWORD")).isNull();
        assertThat(get(child, "LOOM_DB_USER")).isNull();
        assertThat(get(child, "LOOM_SECRET_KEY")).isNull();
        assertThat(get(child, "LOOM_PLATFORM_API_KEY")).isNull();
        assertThat(get(child, "LOOM_DEMO_PASSWORD")).isNull();
        assertThat(get(child, "SPRING_DATASOURCE_URL")).isNull();
        assertThat(get(child, "MYSQL_ROOT_PASSWORD")).isNull();
        assertThat(get(child, "JAVA_HOME")).isNull();
        assertThat(get(child, "JAVA_TOOL_OPTIONS")).isNull();
        assertThat(get(child, "MAVEN_HOME")).isNull();

        // ⑤ 更强的一条：子进程环境里**每一个**键都在白名单上。
        //    黑名单会漏项，这条不会 —— 以后后端多一个环境变量，只要不在名单里就进不来。
        assertThat(child.keySet()).allSatisfy(key ->
                assertThat(HarnessEnv.allowed(key) || cmdSynthesized(key))
                        .as("环境变量 %s 不在白名单里，不该传给 harness", key).isTrue());
    }

    @Test
    @DisplayName("★ 真进程（不模拟父环境）：processBuilder 直接起进程，本机的 JAVA_HOME / MAVEN_HOME 都没跟过去")
    void realParentSecretsAreDropped() throws Exception {
        Path script = envDumper();
        ProcessBuilder builder = HarnessCommand.processBuilder(
                "\"" + script + "\"", "把环境打出来", null, tempDir);
        HarnessEnvironment.apply(builder, tempDir);

        Map<String, String> child = runDump(builder);
        Map<String, String> real = System.getenv();

        // 本机的构建环境里确实带着这些（循环里有东西可查）；断言本身不依赖它们存在 ——
        // 存在就必须被丢掉，不存在也不该凭空出现
        List<String> sensitive = real.keySet().stream()
                .filter(HarnessEnv::forbidden)
                .filter(name -> !real.get(name).isEmpty())
                .sorted()
                .toList();
        for (String name : sensitive) {
            assertThat(get(child, name))
                    .as("父环境里的敏感变量 %s 不该传给 harness", name)
                    .isNull();
        }
        assertThat(child.keySet()).allSatisfy(key ->
                assertThat(HarnessEnv.allowed(key) || cmdSynthesized(key))
                        .as("环境变量 %s 不在白名单里", key).isTrue());
        assertThat(get(child, "PATH")).isEqualTo(real.get("PATH"));
    }

    // ------------------------------------------------------------ 纯环境表

    @Test
    @DisplayName("★ apply 先清空再放回：目标表里原来继承来的东西（含敏感项）一个都不留")
    void applyClearsThenRepopulates() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "inherited-whatever");
        env.put("LOOM_DB_PASSWORD", "inherited-must-be-cleared");
        env.put("SOME_RANDOM_VAR", "also-gone");

        Map<String, String> parent = new LinkedHashMap<>();
        parent.put("PATH", "/usr/local/bin:/usr/bin");
        parent.put("HOME", "/root");
        parent.put("ANTHROPIC_AUTH_TOKEN", "sk-ant");
        parent.put("DEEPSEEK_API_KEY", "sk-ds");
        parent.put(HarnessEnvironment.DSH_HOME, "/data/.dsh");
        parent.put("TERM", "xterm-256color");       // 父环境的值 ≠ 平台要求的值
        parent.putAll(PRODUCTION_SECRETS);

        HarnessEnv.apply(env, parent);

        assertThat(env)
                .containsEntry("PATH", "/usr/local/bin:/usr/bin")
                .containsEntry("HOME", "/root")
                .containsEntry("ANTHROPIC_AUTH_TOKEN", "sk-ant")
                .containsEntry("DEEPSEEK_API_KEY", "sk-ds")
                .containsEntry(HarnessEnvironment.DSH_HOME, "/data/.dsh")
                .containsEntry("CI", "1")
                .containsEntry("NO_COLOR", "1")
                .containsEntry("TERM", "dumb")          // 平台开关覆盖父环境同名值
                .doesNotContainKeys("LOOM_DB_PASSWORD", "LOOM_DB_USER", "LOOM_SECRET_KEY",
                        "LOOM_PLATFORM_API_KEY", "LOOM_DEMO_PASSWORD", "SPRING_DATASOURCE_URL",
                        "MYSQL_ROOT_PASSWORD", "JAVA_HOME", "JAVA_TOOL_OPTIONS", "MAVEN_HOME",
                        "SOME_RANDOM_VAR");
        assertThat(env).allSatisfy((key, value) ->
                assertThat(HarnessEnv.allowed(key)).as("环境变量 %s 不在白名单里", key).isTrue());
    }

    @Test
    @DisplayName("空值不传：compose 里 ${X:-} 展开成的空串不会被当成「设了」")
    void blankValuesAreDropped() {
        Map<String, String> env = new LinkedHashMap<>();
        Map<String, String> parent = new LinkedHashMap<>();
        parent.put("ANTHROPIC_AUTH_TOKEN", "");
        parent.put("PATH", "/bin");

        HarnessEnv.apply(env, parent);

        assertThat(env).doesNotContainKey("ANTHROPIC_AUTH_TOKEN").containsEntry("PATH", "/bin");
    }

    @Test
    @DisplayName("白名单与敏感名单不重叠；Windows 上跑 .cmd/node 的三件套必须在名单里")
    void allowListNeverContainsSecrets() {
        assertThat(HarnessEnv.ALLOWED_KEYS)
                .contains("PATH", "HOME", "USER", "LOGNAME", "SHELL", "LANG", "LC_ALL", "TZ",
                        "TMPDIR", "TEMP", "TMP",
                        // Windows：少了这三样，npm 装的 claude / dsh（.cmd 外壳）直接起不来
                        "SystemRoot", "SYSTEMROOT", "COMSPEC", "PATHEXT", "WINDIR",
                        // 平台注入 / 模型凭据 / 行为开关
                        "DSH_HOME", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL", "ANTHROPIC_API_KEY",
                        "ANTHROPIC_MODEL", "DEEPSEEK_API_KEY", "DEEPSEEK_BASE_URL",
                        "CI", "NO_COLOR", "TERM")
                .doesNotContain("LOOM_DB_PASSWORD", "LOOM_SECRET_KEY", "LOOM_PLATFORM_API_KEY",
                        "SPRING_DATASOURCE_URL", "LOOM_DEMO_PASSWORD", "MYSQL_ROOT_PASSWORD",
                        "JAVA_HOME", "JAVA_TOOL_OPTIONS", "MAVEN_HOME");

        // 兜底名单：以后有人往白名单里加错一项，这条会失败
        assertThat(HarnessEnv.ALLOWED_KEYS).allSatisfy(key ->
                assertThat(HarnessEnv.forbidden(key))
                        .as("%s 在白名单里，但它命中敏感名单（%s）", key, HarnessEnv.FORBIDDEN_PREFIXES)
                        .isFalse());

        assertThat(HarnessEnv.forbidden("SPRING_DATASOURCE_PASSWORD")).isTrue();
        assertThat(HarnessEnv.forbidden("LOOM_DATA_DIR")).isTrue();
        assertThat(HarnessEnv.forbidden("MYSQL_ROOT_PASSWORD")).isTrue();
        assertThat(HarnessEnv.forbidden("JAVA_TOOL_OPTIONS")).isTrue();
        assertThat(HarnessEnv.forbidden("MAVEN_OPTS")).isTrue();
        assertThat(HarnessEnv.forbidden("DSH_HOME")).isFalse();
        assertThat(HarnessEnv.forbidden("ANTHROPIC_AUTH_TOKEN")).isFalse();
        assertThat(HarnessEnv.forbidden(null)).isFalse();
    }

    @Test
    @DisplayName("Windows：系统给的是 Path / ComSpec / windir 这种大小写，白名单照样认（键名统一成规范写法）")
    void windowsNamesAreCaseInsensitive() {
        assumeTrue(isWindows(), "只有 Windows 的环境变量名不区分大小写");

        Map<String, String> env = new LinkedHashMap<>();
        Map<String, String> parent = new LinkedHashMap<>();
        parent.put("Path", "C:\\Windows\\system32");
        parent.put("ComSpec", "C:\\Windows\\system32\\cmd.exe");
        parent.put("windir", "C:\\Windows");
        parent.put("PATHEXT", ".COM;.EXE;.BAT;.CMD");

        HarnessEnv.apply(env, parent);

        assertThat(env)
                .containsEntry("PATH", "C:\\Windows\\system32")
                .containsEntry("COMSPEC", "C:\\Windows\\system32\\cmd.exe")
                .containsEntry("WINDIR", "C:\\Windows")
                .containsEntry("PATHEXT", ".COM;.EXE;.BAT;.CMD");
    }

    // ------------------------------------------------------------ 辅助

    /** 一个"把自己的环境打到 stdout 就退出"的假 harness（Windows 上是 .cmd，走真的 cmd.exe） */
    private Path envDumper() throws IOException {
        boolean windows = isWindows();
        Path script = tempDir.resolve("env-dumper" + (windows ? ".cmd" : ".sh"));
        Files.writeString(script, windows ? "@echo off\r\nset\r\n" : "#!/bin/sh\nenv\n",
                StandardCharsets.UTF_8);
        if (!windows) {
            assertThat(script.toFile().setExecutable(true)).isTrue();
        }
        return script;
    }

    /** 真的把假 harness 跑起来，把它 stdout 上的 {@code NAME=value} 解析成环境表 */
    private static Map<String, String> runDump(ProcessBuilder builder) throws Exception {
        builder.redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS))
                .as("假 harness 没在 60 秒内退出，输出：%s", output)
                .isTrue();

        Map<String, String> env = new LinkedHashMap<>();
        for (String line : output.split("\\R")) {
            int eq = line.indexOf('=');
            // 键为空的是 cmd.exe 的动态变量（=C:=C:\…），不参与断言
            if (eq <= 0) {
                continue;
            }
            env.put(line.substring(0, eq), line.substring(eq + 1));
        }
        assertThat(env).as("假 harness 一个环境变量都没输出，脚本本身没跑起来？输出：%s", output)
                .isNotEmpty();
        return env;
    }

    /**
     * 大小写不敏感地取值。
     *
     * <p>子进程环境表是从 {@code set} 的原文解析出来的（Windows 上键名大小写保持系统给的样子），
     * 而 Windows 的环境变量名本来就不区分大小写 —— 用精确匹配会得到假阴性。
     */
    private static String get(Map<String, String> env, String name) {
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /**
     * Windows 上 {@code cmd.exe} <b>自己</b>加进子进程环境的键（不是平台传的）。
     *
     * <p>实测：环境里没有 {@code PROMPT} 时，cmd.exe 会补一个 {@code PROMPT=$P$G}
     * —— 命令提示符的格式串，纯显示用，不含任何信息。它由 shell 合成、不受白名单控制，
     * 所以上面的"每个键都必须在白名单里"把它单列出来；除此之外的键仍然必须来自白名单。
     */
    private static boolean cmdSynthesized(String key) {
        return isWindows() && "PROMPT".equalsIgnoreCase(key);
    }
}
