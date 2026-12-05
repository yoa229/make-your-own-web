package com.loom.common.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分页参数的夹紧规则与分页结果的形状。
 *
 * <p>这些数字是前端分页条唯一的依据：{@code pages} 算错一格，前端就会多出/少掉一页；
 * {@code size} 不夹紧，一个 {@code ?size=999999} 就能把整张表拉进内存。
 * 纯函数测试，不连库。
 */
class PageQueryTest {

    @Test
    @DisplayName("★ 不传参数：page=0、size=20（page 从 0 开始）")
    void defaults() {
        PageQuery query = PageQuery.of(null, null);

        assertThat(query.page()).isZero();
        assertThat(query.size()).isEqualTo(PageQuery.DEFAULT_SIZE);
    }

    @Test
    @DisplayName("★ page 为负当 0（不是报错，也不会算出负偏移量）")
    void negativePageBecomesZero() {
        assertThat(PageQuery.of(-1, 20).page()).isZero();
        assertThat(PageQuery.of(-999, 20).page()).isZero();
    }

    @Test
    @DisplayName("★ size 小于 1 夹到 1")
    void sizeBelowOneIsClamped() {
        assertThat(PageQuery.of(0, 0).size()).isEqualTo(1);
        assertThat(PageQuery.of(0, -5).size()).isEqualTo(1);
    }

    @Test
    @DisplayName("★ size 超过上限夹到 100（防止一次拉爆内存）")
    void sizeIsCappedAtHundred() {
        assertThat(PageQuery.of(0, 101).size()).isEqualTo(PageQuery.MAX_SIZE);
        assertThat(PageQuery.of(0, 999).size()).isEqualTo(PageQuery.MAX_SIZE);
    }

    @Test
    @DisplayName("MyBatis-Plus 的页码是 1 基：对外 page=0 → 插件 current=1")
    void mybatisPageIsOneBased() {
        assertThat(PageQuery.of(0, 20).mybatisPage().getCurrent()).isEqualTo(1);
        assertThat(PageQuery.of(2, 5).mybatisPage().getCurrent()).isEqualTo(3);
        assertThat(PageQuery.of(2, 5).mybatisPage().getSize()).isEqualTo(5);
    }

    @Test
    @DisplayName("★ pages = ceil(total/size)；total=0 时是 0 页（不是 1 页）")
    void pagesFollowsTotal() {
        assertThat(PageResult.pagesOf(0, 20)).isZero();
        assertThat(PageResult.pagesOf(-1, 20)).isZero();
        assertThat(PageResult.pagesOf(1, 20)).isEqualTo(1);
        assertThat(PageResult.pagesOf(20, 20)).isEqualTo(1);
        assertThat(PageResult.pagesOf(21, 20)).isEqualTo(2);
        assertThat(PageResult.pagesOf(100, 3)).isEqualTo(34);
    }

    @Test
    @DisplayName("★ 空结果：items 是空数组（不是 null）、total/pages 都是 0，页码页大小照传")
    void emptyResultIsStillShaped() {
        PageResult<String> empty = PageResult.empty(PageQuery.of(3, 10));

        assertThat(empty.items()).isEmpty();
        assertThat(empty.total()).isZero();
        assertThat(empty.pages()).isZero();
        assertThat(empty.page()).isEqualTo(3);
        assertThat(empty.size()).isEqualTo(10);
    }

    @Test
    @DisplayName("map：换行类型时分页元信息原样保留（total 不能被 items.size() 覆盖）")
    void mapKeepsPagingMetadata() {
        PageResult<Integer> page = PageResult.of(List.of(1, 2, 3), 42L, 1, 3);

        PageResult<String> mapped = page.map(String::valueOf);

        assertThat(mapped.items()).containsExactly("1", "2", "3");
        assertThat(mapped.total()).isEqualTo(42L);
        assertThat(mapped.page()).isEqualTo(1);
        assertThat(mapped.size()).isEqualTo(3);
        assertThat(mapped.pages()).isEqualTo(14);
    }
}
