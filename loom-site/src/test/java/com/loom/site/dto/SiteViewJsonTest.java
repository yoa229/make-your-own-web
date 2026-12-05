package com.loom.site.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 站点视图的契约：<b>作者看得到下线原因，路人看不到</b>。
 *
 * <p>{@link SiteDtos.SiteView}（登录后的自有站点）多出四个字段：
 * {@code offlineReason} / {@code offlineAt} / {@code republishRequestedAt} / {@code republishNote}。
 * 它们是"我的站点发生了什么"的一部分 —— 没有它们，作者只会看到自己"不能发布"，
 * 却不知道原因，正是这次要修的那个问题。
 *
 * <p>{@link SiteDtos.PublicSiteView}（网站中心卡片，任何人可见）<b>不能</b>带这些字段：
 * 公开页面没有理由展示别人站点的违规记录，更不该泄漏"这个站点曾经被下线"。
 */
class SiteViewJsonTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private static Site blockedSite() {
        Site site = new Site();
        site.setId("site_1");
        site.setOwnerId("u_1");
        site.setName("夜航星座馆");
        site.setSlug("night-sky");
        site.setStatus(SiteStatus.BLOCKED);
        site.setOfflineReason("含违规内容");
        site.setOfflineAt(Instant.parse("2026-12-05T04:00:00Z"));
        site.setRepublishRequestedAt(Instant.parse("2026-12-05T05:00:00Z"));
        site.setRepublishNote("已经整改");
        return site;
    }

    @Test
    @DisplayName("★ SiteView 带下线原因与申请状态（作者能看到为什么被下线）")
    void siteViewCarriesOfflineFields() throws Exception {
        String json = mapper.writeValueAsString(SiteDtos.SiteView.of(blockedSite()));

        assertThat(json)
                .contains("\"offlineReason\":\"含违规内容\"")
                .contains("\"offlineAt\":\"2026-12-05T04:00:00Z\"")
                .contains("\"republishRequestedAt\":\"2026-12-05T05:00:00Z\"")
                .contains("\"republishNote\":\"已经整改\"");
    }

    @Test
    @DisplayName("对应的四个字段在 SiteView 里是 null 时序列化成 null（不崩、不省略字段名）")
    void siteViewKeepsTheFieldsWhenEmpty() throws Exception {
        Site site = blockedSite();
        site.setOfflineReason(null);
        site.setOfflineAt(null);
        site.setRepublishRequestedAt(null);
        site.setRepublishNote(null);

        String json = mapper.writeValueAsString(SiteDtos.SiteView.of(site));

        assertThat(json)
                .contains("\"offlineReason\":null")
                .contains("\"offlineAt\":null")
                .contains("\"republishRequestedAt\":null")
                .contains("\"republishNote\":null");
    }

    @Test
    @DisplayName("★ PublicSiteView 不带下线 / 申请字段（公开卡片不泄漏违规记录）")
    void publicSiteViewHidesOfflineFields() throws Exception {
        String json = mapper.writeValueAsString(
                SiteDtos.PublicSiteView.of(blockedSite(), "林知夏"));

        assertThat(json)
                .doesNotContain("offlineReason")
                .doesNotContain("offlineAt")
                .doesNotContain("republishRequestedAt")
                .doesNotContain("republishNote");
    }
}
