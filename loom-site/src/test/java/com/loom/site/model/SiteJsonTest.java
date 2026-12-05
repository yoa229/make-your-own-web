package com.loom.site.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 站点落盘的 JSON 卫生。
 *
 * <p>模型上的 {@code isXxx()} 派生方法很容易被 Jackson 当成属性写进文件
 * （{@code "deleted"} / {@code "live"} 这种），既是冗余数据，又会让
 * 严格反序列化配置在读取时直接失败。{@code User.isAdmin()} 已经踩过一次，
 * 这里用测试把这个约束焊住。
 */
class SiteJsonTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    @DisplayName("序列化结果不包含派生字段 deleted / live")
    void serializationExcludesDerivedFields() throws Exception {
        Site site = new Site();
        site.setId("site_1");
        site.setOwnerId("u_1");
        site.setName("测试");
        site.setSlug("test");
        site.setStatus(SiteStatus.PUBLISHED);
        site.setDeletedAt(null);

        String json = mapper.writeValueAsString(site);

        assertThat(json).doesNotContain("\"deleted\"");
        assertThat(json).doesNotContain("\"live\"");
        assertThat(json).contains("\"deletedAt\":null");
        assertThat(json).contains("\"status\":\"PUBLISHED\"");
    }

    @Test
    @DisplayName("软删除状态只靠 deletedAt 表达，反序列化后派生方法依然正确")
    void derivesAfterDeserialization() throws Exception {
        Site site = new Site();
        site.setId("site_1");
        site.setStatus(SiteStatus.DELETED);
        site.setDeletedAt(java.time.Instant.now());

        Site reloaded = mapper.readValue(mapper.writeValueAsString(site), Site.class);

        assertThat(reloaded.isDeleted()).isTrue();
        assertThat(reloaded.isLive()).isFalse();
    }

    @Test
    @DisplayName("★ 下线 / 申请字段能往返，派生字段 republishPending 不落进 JSON")
    void offlineAndRepublishFieldsRoundTrip() throws Exception {
        Site site = new Site();
        site.setId("site_1");
        site.setStatus(SiteStatus.BLOCKED);
        site.setOfflineReason("违规内容");
        site.setOfflineAt(java.time.Instant.parse("2026-12-05T04:00:00Z"));
        site.setRepublishRequestedAt(java.time.Instant.parse("2026-12-05T05:00:00Z"));
        site.setRepublishNote("已经整改");

        String json = mapper.writeValueAsString(site);
        Site reloaded = mapper.readValue(json, Site.class);

        assertThat(json).doesNotContain("\"republishPending\"");
        assertThat(reloaded.getOfflineReason()).isEqualTo("违规内容");
        assertThat(reloaded.getOfflineAt()).isEqualTo(java.time.Instant.parse("2026-12-05T04:00:00Z"));
        assertThat(reloaded.getRepublishRequestedAt())
                .isEqualTo(java.time.Instant.parse("2026-12-05T05:00:00Z"));
        assertThat(reloaded.getRepublishNote()).isEqualTo("已经整改");
        assertThat(reloaded.isRepublishPending()).isTrue();
    }
}
