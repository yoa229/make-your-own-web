package com.loom.site.service;

import com.loom.site.model.SiteCategory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分类可见性口径。
 *
 * <p>元数据接口（{@code /api/meta} 与 {@code /api/public/meta}）共用同一个 DTO 形状，
 * 唯一的差别就是这份分类清单：登录版是「公共 + 我的」，未登录版只有公共。
 * 这层过滤写错的表现很隐蔽 —— 别人的私有分类会悄悄出现在我的造站弹窗里，
 * 所以这里把口径固定成一条可读的规则。
 */
class CategoryServiceTest {

    @Test
    @DisplayName("★ 未登录：只给公共分类，任何人的私有分类都不出现")
    void publicLabelsHideEveryPrivateCategory() {
        List<SiteCategory> all = List.of(
                category("生活方式", null),
                category("我的花园", "u_1"),
                category("别人的工作室", "u_2"));

        assertThat(CategoryService.visibleTo(all, null))
                .extracting(SiteCategory::getLabel)
                .containsExactly("生活方式");
        assertThat(CategoryService.visibleTo(all, "  "))
                .extracting(SiteCategory::getLabel)
                .containsExactly("生活方式");
    }

    @Test
    @DisplayName("★ 登录：公共分类 + 我自己的私有分类，别人的仍然不给")
    void labelsForOwnerAddsOwnPrivateCategories() {
        List<SiteCategory> all = List.of(
                category("生活方式", null),
                category("我的花园", "u_1"),
                category("别人的工作室", "u_2"));

        assertThat(CategoryService.visibleTo(all, "u_1"))
                .extracting(SiteCategory::getLabel)
                .containsExactly("生活方式", "我的花园");
    }

    @Test
    @DisplayName("顺序保持库里给的顺序（sort_order 由查询负责）")
    void keepsIncomingOrder() {
        List<SiteCategory> all = List.of(
                category("生活方式", null),
                category("咖啡与食物", null),
                category("我的花园", "u_1"));

        assertThat(CategoryService.visibleTo(all, "u_1"))
                .extracting(SiteCategory::getLabel)
                .containsExactly("生活方式", "咖啡与食物", "我的花园");
    }

    @Test
    @DisplayName("库里没有分类时给空数组，不给 null（前端直接遍历）")
    void emptyStaysEmpty() {
        assertThat(CategoryService.visibleTo(List.of(), "u_1")).isEmpty();
        assertThat(CategoryService.visibleTo(null, "u_1")).isEmpty();
    }

    private static SiteCategory category(String label, String ownerId) {
        SiteCategory category = new SiteCategory();
        category.setLabel(label);
        category.setOwnerId(ownerId);
        return category;
    }
}
