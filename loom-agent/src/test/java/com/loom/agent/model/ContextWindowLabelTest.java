package com.loom.agent.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 上下文窗口的<b>显示规则</b>。
 *
 * <p>这个派生字段直接显示在铸造台、设置页、管理后台与建站弹窗里，写错一次全站都在骗人。
 * 三件必须守住的事：
 * <ol>
 *   <li>100 万不能显示成 {@code 1000K}（这是本次要修的坏味道）；</li>
 *   <li>20 万仍然显示成 {@code 200K}，别为了修上面那条把所有值都改成 M；</li>
 *   <li>没填（{@code null}）就是 {@code null}，不编一个 0 出来。</li>
 * </ol>
 *
 * <p>纯静态方法，不起 Spring、不连库。
 */
class ContextWindowLabelTest {

    @Test
    @DisplayName("★ 100 万起用 M：1000000 → 1M，2000000 → 2M，1500000 → 1.5M")
    void millionsUseM() {
        assertThat(ModelDef.label(1_000_000)).isEqualTo("1M");
        assertThat(ModelDef.label(2_000_000)).isEqualTo("2M");
        assertThat(ModelDef.label(1_500_000)).isEqualTo("1.5M");
    }

    @Test
    @DisplayName("★ 十万级仍然是 K：200000 → 200K，128000 → 128K")
    void hundredsOfThousandsStayK() {
        assertThat(ModelDef.label(200_000)).isEqualTo("200K");
        assertThat(ModelDef.label(128_000)).isEqualTo("128K");
    }

    @Test
    @DisplayName("★ 正好 1MiB 的 1048576 显示成 1M（不是 1024K，也不是 1.05M）")
    void oneMebibyteIsOneM() {
        // 1048576 / 1e6 = 1.048576 → 保留 1 位小数就是 1.0 → "1M"
        assertThat(ModelDef.label(1_048_576)).isEqualTo("1M");
        // 它不是整 M，但显示精度只有 0.1M，所以四舍五入后落在 1M
        assertThat(ModelDef.label(1_048_576)).doesNotContain("K");
    }

    @Test
    @DisplayName("★ 四舍五入会变成 1000K 的值直接进位成 M：999999 → 1M")
    void neverPrintsThousandK() {
        assertThat(ModelDef.label(999_999)).isEqualTo("1M");
        assertThat(ModelDef.label(999_950)).isEqualTo("1M");
        // 再小一点就还是 K，不会误进位
        assertThat(ModelDef.label(999_900)).isEqualTo("999.9K");
    }

    @Test
    @DisplayName("千级保留最多 1 位小数：1500 → 1.5K，1234 → 1.2K，1000 → 1K")
    void thousandsKeepOneDecimal() {
        assertThat(ModelDef.label(1_500)).isEqualTo("1.5K");
        assertThat(ModelDef.label(1_234)).isEqualTo("1.2K");
        assertThat(ModelDef.label(1_000)).isEqualTo("1K");
        assertThat(ModelDef.label(64_000)).isEqualTo("64K");
    }

    @Test
    @DisplayName("千以下是原样数字：500 → \"500\"，999 → \"999\"")
    void smallValuesStayRaw() {
        assertThat(ModelDef.label(500)).isEqualTo("500");
        assertThat(ModelDef.label(999)).isEqualTo("999");
        assertThat(ModelDef.label(1)).isEqualTo("1");
    }

    @Test
    @DisplayName("没填就是 null：null / 0 / 负数都不编数字")
    void blankValuesStayNull() {
        assertThat(ModelDef.label(null)).isNull();
        assertThat(ModelDef.label(0)).isNull();
        assertThat(ModelDef.label(-1)).isNull();
    }

    @Test
    @DisplayName("实体上的派生方法走同一套规则（管理员写的 1000000 显示成 1M）")
    void entityDelegatesToSameRule() {
        ModelDef model = new ModelDef();
        model.setContextWindow(1_000_000);
        assertThat(model.contextWindowLabel()).isEqualTo("1M");

        model.setContextWindow(200_000);
        assertThat(model.contextWindowLabel()).isEqualTo("200K");

        model.setContextWindow(null);
        assertThat(model.contextWindowLabel()).isNull();
    }
}
