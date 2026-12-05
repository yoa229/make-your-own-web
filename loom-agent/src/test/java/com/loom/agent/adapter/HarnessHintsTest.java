package com.loom.agent.adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link HarnessHints} 的测试：<b>什么时候该给"怎么办"、什么时候一个字都不该多嘴</b>。
 *
 * <p>用例里的报错文本尽量照抄本机实测的原文（含 Windows 路径与回溯行），
 * 这样"匹配规则改坏了"能被真实形状的字符串抓到，而不是被一两条造出来的短句糊弄过去。
 */
class HarnessHintsTest {

    /** 本机实测第 1 层：{@code $HOME/.dsh} 不可写，dsh 死在建 profile 上 */
    private static final String HOME_NOT_WRITABLE = """
            harness 以退出码 1 结束，且没有改动任何文件
            Error: EPERM: operation not permitted, open 'C:\\Users\\21918\\.dsh\\profiles\\headless\\cordis.yml'
                at prepareProfile (.../dsh/lib/profile-boot-BTzzdrGY.js:163:2)
            """;

    /** 本机实测第 2 层：配置文件建出来了，但建软链被拒（Windows 没开开发者模式） */
    private static final String SYMLINK_DENIED = """
            Error: EPERM: operation not permitted, symlink
              'D:\\develop\\agent\\make-your-own-web\\node_modules\\@deepseek-ai\\dsh'
              -> 'D:\\develop\\agent\\make-your-own-web\\.dsh-probe\\profiles\\node_modules\\@deepseek-ai\\dsh'
            """;

    /** 普通模型/鉴权报错：和运行环境无关，不能套那段提示 */
    private static final String MODEL_AUTH_ERROR = """
            Error: HTTP 401 Unauthorized: {"error":{"message":"Authentication Fails, Your api key is invalid"}}
            """;

    @Test
    @DisplayName("★ EPERM + .dsh 路径 → 命中，并且带上真实的数据目录 / DSH_HOME")
    void epermOnDshHomeHits() {
        String hint = HarnessHints
                .explain(1, HOME_NOT_WRITABLE, "/data", "/data/.dsh")
                .orElseThrow();

        assertThat(hint)
                .contains("这看起来是运行环境问题，不是模型的问题")
                // 四条可执行建议一条都不能少
                .contains("确认数据目录可写：/data")
                .contains("确认 harness 的主目录可写：/data/.dsh")
                .contains("开发者模式")
                .contains("Linux 容器里通常没这个问题")
                .contains("api-direct");
    }

    @Test
    @DisplayName("★ 建软链被拒的原文也命中（第 2 层事故）")
    void symlinkDeniedHits() {
        assertThat(HarnessHints.explain(1, SYMLINK_DENIED, "D:/work/loom-data", "D:/work/loom-data/.dsh"))
                .isPresent();
    }

    @Test
    @DisplayName("EACCES + .claude 路径 → 命中（claude 的家目录同样可能不可写）")
    void eaccesOnClaudeHomeHits() {
        String tail = "Error: EACCES: permission denied, open '/home/loom/.claude.json'";
        assertThat(HarnessHints.explain(1, tail, "/data", "/data/.dsh")).isPresent();
    }

    @Test
    @DisplayName("★ 普通模型报错（HTTP 401）→ 不命中、返回空")
    void plainModelErrorDoesNotHit() {
        assertThat(HarnessHints.explain(1, MODEL_AUTH_ERROR, "/data", "/data/.dsh")).isEmpty();
        // 换个形状的模型报错也一样：这条既不是权限词，也没有 harness 家目录
        assertThat(HarnessHints.explain(1, "model deepseek-v4-pro is not available", "/data", null))
                .isEmpty();
    }

    @Test
    @DisplayName("退出码 0 → 一律不提示（哪怕尾部长得像权限错误）")
    void zeroExitNeverHints() {
        assertThat(HarnessHints.explain(0, HOME_NOT_WRITABLE, "/data", "/data/.dsh")).isEmpty();
    }

    @Test
    @DisplayName("权限错误即使不在 .dsh 路径上也算环境问题（提示第 1 条正好对症）")
    void permissionErrorAnywhereHits() {
        String tail = "Error: EACCES: permission denied, open '/data/workspaces/site_1/public/index.html'";
        assertThat(HarnessHints.explain(1, tail, "/data", "/data/.dsh"))
                .hasValueSatisfying(hint -> assertThat(hint).contains("确认数据目录可写：/data"));
    }

    @Test
    @DisplayName("只有 .dsh / .claude 路径、没有权限词 → 也提示（家目录问题同样是环境问题）")
    void harnessHomeMentionAloneHits() {
        String tail = "dsh: failed to load profile from C:\\Users\\21918\\.dsh\\profiles\\headless";
        assertThat(HarnessHints.explain(1, tail, "D:/data", null)).isPresent();
    }

    @Test
    @DisplayName("大小写不敏感：eperm / EPERM / Operation Not Permitted 都算")
    void markersAreCaseInsensitive() {
        assertThat(HarnessHints.explain(3, "error: eperm, unlink '/x/y'", "/data", null))
                .hasValueSatisfying(hint -> assertThat(hint).contains("运行环境问题"));
        assertThat(HarnessHints.explain(3, "Error: Operation Not Permitted: '/x/y'", "/data", null))
                .isPresent();
        assertThat(HarnessHints.explain(3, "ERROR: Permission Denied", "/data", null)).isPresent();
    }

    @Test
    @DisplayName("空输出 / null → 不提示（没证据就别猜）")
    void blankTailNeverHints() {
        assertThat(HarnessHints.explain(1, null, "/data", null)).isEmpty();
        assertThat(HarnessHints.explain(1, "   \n\t ", "/data", null)).isEmpty();
    }

    @Test
    @DisplayName("不知道路径时留占位，不编一个假路径出来")
    void unknownPathsBecomePlaceholders() {
        String hint = HarnessHints.explain(1, HOME_NOT_WRITABLE).orElseThrow();
        assertThat(hint)
                .contains("{LOOM_DATA_DIR}")
                .contains("~/.dsh");
    }
}
