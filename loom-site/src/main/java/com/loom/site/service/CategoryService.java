package com.loom.site.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.loom.site.model.SiteCategory;
import com.loom.site.repository.SiteCategoryMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 站点气质分类。
 *
 * <p>分类的<b>唯一来源在后端、且是数据而不是代码</b>：前端不再维护一份写死的分类数组，
 * 建站弹窗、筛选条、统计都从这里取，加一个分类只需要往 {@code categories} 表插一行。
 * 迁移前它是一个 Java 枚举（{@code SiteCategory} 曾是 enum），现在枚举变成了实体。
 *
 * <h3>内置分类的种子</h3>
 * 平台内置的分类由代码提供种子、库里是权威数据源，读取时<b>只补缺、不覆盖</b>：
 * 管理员（或将来的用户）改过的分类不会被重启冲掉。
 *
 * <p>本轮只做<b>映射与读取</b>；分类的增删改下一轮再做。
 */
@Service
public class CategoryService {

    private static final Logger log = LoggerFactory.getLogger(CategoryService.class);

    /** 未知分类的兜底：与内置分类「个人作品」一致 */
    public static final String FALLBACK_LABEL = "个人作品";

    private final SiteCategoryMapper categories;

    public CategoryService(SiteCategoryMapper categories) {
        this.categories = categories;
    }

    // ------------------------------------------------------------ 读取

    /** 全部分类，按 {@code sort_order} 升序 */
    public List<SiteCategory> all() {
        seedMissing();
        return categories.selectList(new LambdaQueryWrapper<SiteCategory>()
                .orderByAsc(SiteCategory::getSortOrder)
                .orderByAsc(SiteCategory::getId));
    }

    /**
     * 某个用户能用的分类展示名：<b>公共分类 + 他自己建的</b>，顺序与 {@link #all()} 一致。
     *
     * <p>别人的私有分类不会出现在这里 —— 元数据接口是给"这个用户"用的，
     * 不是给"所有人"用的。
     */
    public List<String> labelsFor(String ownerId) {
        return labels(visibleTo(all(), ownerId));
    }

    /** 只有公共分类（{@code owner_id IS NULL}）—— 未登录的公开元数据用 */
    public List<String> publicLabels() {
        return labels(visibleTo(all(), null));
    }

    /**
     * 可见分类：{@code owner_id IS NULL} 的公共分类，加上 {@code ownerId} 自己的私有分类。
     *
     * <p>纯函数（不碰库）：口径就是这两条，测试可以直接喂一组分类进来验证，
     * 不需要连数据库。
     *
     * @param ownerId 为 {@code null} / 空白时只剩公共分类
     */
    static List<SiteCategory> visibleTo(List<SiteCategory> all, String ownerId) {
        if (all == null || all.isEmpty()) {
            return List.of();
        }
        boolean anonymous = ownerId == null || ownerId.isBlank();
        return all.stream()
                .filter(category -> category.getOwnerId() == null
                        || (!anonymous && ownerId.equals(category.getOwnerId())))
                .toList();
    }

    private static List<String> labels(List<SiteCategory> categories) {
        return categories.stream().map(SiteCategory::getLabel).toList();
    }

    /** 是否是一个已知分类；未知分类按「个人作品」处理 */
    public boolean isKnown(String label) {
        if (label == null || label.isBlank()) {
            return false;
        }
        String trimmed = label.trim();
        return all().stream().anyMatch(category -> trimmed.equals(category.getLabel()));
    }

    /** 归一化：未知分类回落到「个人作品」，避免前端传脏值 */
    public String normalize(String label) {
        return isKnown(label) ? label.trim() : FALLBACK_LABEL;
    }

    // ------------------------------------------------------------ 种子

    /**
     * 只补库里不存在的内置分类。
     *
     * <p>不能按 id 之外的唯一键去重：{@code uk_categories_owner_label} 里
     * {@code owner_id} 为 {@code NULL} 时 MySQL 认为彼此不相等，同名校验交给这里。
     */
    private void seedMissing() {
        List<SiteCategory> seed = defaults();
        Set<String> existing = categories.selectList(new LambdaQueryWrapper<SiteCategory>()
                        .isNull(SiteCategory::getOwnerId))
                .stream()
                .map(SiteCategory::getLabel)
                .collect(Collectors.toSet());
        for (SiteCategory category : seed) {
            if (!existing.contains(category.getLabel())) {
                categories.insert(category);
                log.info("[site] 补入内置分类 {}", category.getLabel());
            }
        }
    }

    /** 内置分类：与迁移前的枚举声明顺序一一对应 */
    static List<SiteCategory> defaults() {
        List<SiteCategory> seed = new ArrayList<>();
        seed.add(category(0, "cat_lifestyle", "生活方式"));
        seed.add(category(1, "cat_food", "咖啡与食物"));
        seed.add(category(2, "cat_music", "音乐文化"));
        seed.add(category(3, "cat_space", "建筑空间"));
        seed.add(category(4, "cat_art", "数字艺术"));
        seed.add(category(5, "cat_reading", "阅读出版"));
        seed.add(category(6, "cat_personal", FALLBACK_LABEL));
        return List.copyOf(seed);
    }

    private static SiteCategory category(int sortOrder, String id, String label) {
        SiteCategory category = new SiteCategory();
        category.setId(id);
        category.setLabel(label);
        category.setSortOrder(sortOrder);
        category.setBuiltin(true);
        category.setOwnerId(null);
        return category;
    }
}
