package com.loom.site.service;

import com.loom.common.api.PageQuery;
import com.loom.common.api.PageResult;
import com.loom.common.util.Timestamps;
import com.loom.site.SiteTestApplication;
import com.loom.site.dto.SiteDtos;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import com.loom.user.model.Role;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网站中心（{@code GET /api/public/center}）与分类清单（{@code GET /api/public/categories}）
 * 的真实库行为。
 *
 * <h3>钉住四件事</h3>
 * <ol>
 *   <li><b>分页落在数据库</b>：{@code total} 是过滤后的总数，{@code items} 只有一页；
 *       页码越界给空页、不报错；</li>
 *   <li><b>分类过滤</b>：只返回该分类的站点，{@code total} 跟着变；</li>
 *   <li><b>stats 是全站口径</b>：筛分类 / 翻页都不影响它；</li>
 *   <li><b>分类清单只含"确实有已公开站点"的分类</b>：草稿、已删除、空分类都不出现，
 *       而且与 {@code categories} 表（可选清单）无关。</li>
 * </ol>
 *
 * <p>站点直接由 {@link SiteMapper} 落库（不需要产物目录）：这里验证的是查询口径，
 * 不是发布流程。{@code @Transactional} 让用例结束自动回滚，{@code loom_test} 不留数据。
 */
@SpringBootTest(classes = SiteTestApplication.class)
@Transactional
class CenterPagingTest {

    @Autowired
    private SiteService sites;

    @Autowired
    private SiteMapper siteMapper;

    @Autowired
    private UserService userService;

    private User owner;

    @BeforeEach
    void setUp() {
        owner = userService.create("center@loom.local", "loom123456", "中心作者", Role.USER, 10);
    }

    @Test
    @DisplayName("★ 分页：一页 size 条、total 是过滤后总数、pages 跟着算")
    void centerIsPaged() {
        Site a = published("site_cp01", "最早", "cp-one", "数字艺术", 300);
        Site b = published("site_cp02", "中间", "cp-two", "咖啡与食物", 200);
        Site c = published("site_cp03", "最新", "cp-three", "数字艺术", 100);
        // 非公开站点永远进不了网站中心
        draft("site_cp04", "草稿", "cp-four", "音乐文化");

        PageResult<Site> firstPage = sites.findPublicSites(PageQuery.of(0, 2), null, null);
        assertThat(firstPage.total()).isEqualTo(3);
        assertThat(firstPage.pages()).isEqualTo(2);
        assertThat(firstPage.items()).extracting(Site::getId)
                .containsExactly(c.getId(), b.getId());

        PageResult<Site> secondPage = sites.findPublicSites(PageQuery.of(1, 2), null, null);
        assertThat(secondPage.total()).isEqualTo(3);
        assertThat(secondPage.items()).extracting(Site::getId)
                .containsExactly(a.getId());
    }

    @Test
    @DisplayName("★ 页码越界：空 items，total/pages 照常，不报错")
    void pageBeyondRangeIsEmpty() {
        published("site_pg01", "站点一", "pg-first", "数字艺术", 100);
        published("site_pg02", "站点二", "pg-second", "数字艺术", 50);

        PageResult<Site> beyond = sites.findPublicSites(PageQuery.of(99, 10), null, null);

        assertThat(beyond.items()).isEmpty();
        assertThat(beyond.total()).isEqualTo(2);
        assertThat(beyond.pages()).isEqualTo(1);
        assertThat(beyond.page()).isEqualTo(99);
    }

    @Test
    @DisplayName("★ 分类过滤：只返回该分类的站点；stats 仍是全站口径，一字不变")
    void categoryFilterDoesNotTouchStats() {
        published("site_cf01", "艺术一", "cf-art-1", "数字艺术", 300);
        published("site_cf02", "艺术二", "cf-art-2", "数字艺术", 200);
        published("site_cf03", "咖啡", "cf-food", "咖啡与食物", 100);

        SiteDtos.CenterResponse all = sites.center(PageQuery.of(0, 20), null, null);
        SiteDtos.CenterResponse filtered = sites.center(PageQuery.of(0, 20), "数字艺术", null);

        assertThat(all.total()).isEqualTo(3);
        assertThat(filtered.total()).isEqualTo(2);
        assertThat(filtered.items()).hasSize(2)
                .extracting(SiteDtos.PublicSiteView::category)
                .containsOnly("数字艺术");
        // 头部统计是页面级的"平台有多大"，不随筛选变化
        assertThat(filtered.stats()).isEqualTo(all.stats());
        assertThat(filtered.stats().publicSites()).isEqualTo(3);
        assertThat(all.stats().publicSites()).isEqualTo(sites.countPublic());
    }

    @Test
    @DisplayName("★ 分页也不影响 stats：翻到第 2 页，头部数字和统计仍是全站")
    void pagingDoesNotTouchStats() {
        published("site_sp01", "站点一", "sp-one", "数字艺术", 300);
        published("site_sp02", "站点二", "sp-two", "数字艺术", 200);

        SiteDtos.CenterResponse secondPage = sites.center(PageQuery.of(1, 1), null, null);

        assertThat(secondPage.items()).hasSize(1);
        assertThat(secondPage.total()).isEqualTo(2);
        assertThat(secondPage.stats().publicSites()).isEqualTo(2);
    }

    @Test
    @DisplayName("★ 排序：默认最新公开在前；sort=visits 按访问量倒序")
    void sortOptions() {
        // hot 公开得早但访问量大，cold 公开得晚但访问量小 —— 两种排序的结果必须不同
        Site hot = published("site_so01", "热门", "so-hot", "数字艺术", 300);
        Site cold = published("site_so02", "冷门", "so-cold", "数字艺术", 100);
        visits(hot, 99);
        visits(cold, 1);

        // 默认（latest）：按公开时间倒序，最新的在前
        assertThat(sites.findPublicSites(PageQuery.of(0, 20), null, null).items())
                .extracting(Site::getId).containsExactly(cold.getId(), hot.getId());
        // 未知 sort 值回落到默认，不报错
        assertThat(sites.findPublicSites(PageQuery.of(0, 20), null, "whatever").items())
                .extracting(Site::getId).containsExactly(cold.getId(), hot.getId());

        // 最热：按访问量倒序
        assertThat(sites.findPublicSites(PageQuery.of(0, 20), null, "visits").items())
                .extracting(Site::getId).containsExactly(hot.getId(), cold.getId());
        // hot 是 visits 的别名（前端按钮文案可能是"最热"）
        assertThat(sites.findPublicSites(PageQuery.of(0, 20), null, "hot").items())
                .extracting(Site::getId).containsExactly(hot.getId(), cold.getId());
    }

    @Test
    @DisplayName("★ 分类清单：只含已公开站点的分类，去重、不含空分类，草稿/已删除的分类不出现")
    void publicCategoriesOnlyListsUsedOnes() {
        published("site_ic01", "艺术一", "ic-art-1", "数字艺术", 300);
        published("site_ic02", "艺术二", "ic-art-2", "数字艺术", 200);
        published("site_ic03", "咖啡", "ic-food", "咖啡与食物", 100);
        // 下面这些分类不该出现在清单里
        draft("site_ic04", "草稿", "ic-draft", "音乐文化");
        deleted("site_ic05", "删掉的", "ic-deleted", "阅读出版");
        published("site_ic06", "没分类", "ic-null", null, 50);
        published("site_ic07", "空分类", "ic-empty", "", 40);

        assertThat(sites.publicCategories())
                .containsExactlyInAnyOrder("数字艺术", "咖啡与食物")
                .doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("★ 一个已公开站点都没有：分类清单是空数组（不是 null），center 的 total=0、pages=0")
    void noPublishedSites() {
        draft("site_ep01", "只有草稿", "ep-draft", "数字艺术");

        assertThat(sites.publicCategories()).isEmpty();

        SiteDtos.CenterResponse center = sites.center(PageQuery.of(0, 20), null, null);
        assertThat(center.items()).isEmpty();
        assertThat(center.total()).isZero();
        assertThat(center.pages()).isZero();
        assertThat(center.stats().publicSites()).isZero();
    }

    // ------------------------------------------------------------ 造数据

    private Site published(
            String id, String name, String slug, String category, int secondsBeforeNow
    ) {
        Site site = site(id, name, slug, category, SiteStatus.PUBLISHED);
        site.setPublishedAt(Timestamps.now().minusSeconds(secondsBeforeNow));
        site.setDeployVersion(1);
        siteMapper.updateById(site);
        return site;
    }

    private Site draft(String id, String name, String slug, String category) {
        return site(id, name, slug, category, SiteStatus.DRAFT);
    }

    private Site deleted(String id, String name, String slug, String category) {
        Site site = site(id, name, slug, category, SiteStatus.PUBLISHED);
        site.setPublishedAt(Timestamps.now());
        site.setStatus(SiteStatus.DELETED);
        site.setDeletedAt(Timestamps.now());
        siteMapper.updateById(site);
        return site;
    }

    private Site site(String id, String name, String slug, String category, SiteStatus status) {
        Site site = new Site();
        site.setId(id);
        site.setOwnerId(owner.getId());
        site.setName(name);
        site.setSlug(slug);
        site.setCategory(category);
        site.setStatus(status);
        site.setCreatedAt(Timestamps.now());
        site.setUpdatedAt(Timestamps.now());
        siteMapper.insert(site);
        return site;
    }

    private void visits(Site site, long visits) {
        site.setVisits(visits);
        siteMapper.updateById(site);
    }
}
