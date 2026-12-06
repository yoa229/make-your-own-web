package com.loom.web;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.ModelDef;
import com.loom.agent.service.CatalogService;
import com.loom.agent.service.ModelUsageService;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/users/me/usage} 的契约测试（纯 MockMvc，不起 Spring 上下文、不连库）。
 *
 * <p>这个接口本身没有业务逻辑，价值全在<b>字段名与空值口径</b>上：设置页按
 * {@code category} 分块、按 {@code quotaSource} 标「专属额度」、按 {@code unlimited}
 * 决定画不画进度条。名字错一个，界面就会把"平台默认额度"说成"给你的专属额度"。
 *
 * <h3>钉住的三件事</h3>
 * <ol>
 *   <li>{@code quotaSource} 必须出现（{@code user} / {@code global}）；</li>
 *   <li>自建模型没有额度数字，{@code quotaSource} 同样是 {@code null}；</li>
 *   <li>{@code quotaTokens}/{@code remainingTokens} 为 {@code null} 时字段<b>照样在</b>
 *       （{@code @JsonInclude(ALWAYS)}）—— 前端判的是"这个值是不是 null"，
 *       而不是"这个键在不在"，少一个键会让两种语义混成一种。</li>
 * </ol>
 *
 * <p>真实库上的额度取值链（专属覆盖全局、已用/剩余的计算）在
 * {@code ModelUsageServiceTest}；这里只验 HTTP 出口。
 */
class UsageControllerTest {

    private static final String MODEL = "deepseek-flash";

    private MockMvc mvc(List<AgentDtos.UsageView> views) {
        User user = new User();
        user.setId("u_1");
        user.setEmail("lin@loom.local");
        user.setNickname("林知夏");
        return MockMvcBuilders.standaloneSetup(new UsageController(
                new FakeAuth(user), new FakeCatalog(), new FakeUsage(views))).build();
    }

    @Test
    @DisplayName("★ 平台模型：额度 + 剩余 + quotaSource=user（专属额度）")
    void userQuotaSource() throws Exception {
        mvc(List.of(new AgentDtos.UsageView(MODEL, "DeepSeek Flash",
                ModelDef.CATEGORY_SYSTEM, true, 120_000L, 2_000_000L, 1_880_000L,
                false, null, AgentDtos.UsageView.QUOTA_SOURCE_USER)))
                .perform(get("/api/users/me/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].modelId").value(MODEL))
                .andExpect(jsonPath("$.data[0].category").value("system"))
                .andExpect(jsonPath("$.data[0].tokensUsed").value(120_000))
                .andExpect(jsonPath("$.data[0].quotaTokens").value(2_000_000))
                .andExpect(jsonPath("$.data[0].remainingTokens").value(1_880_000))
                .andExpect(jsonPath("$.data[0].unlimited").value(false))
                .andExpect(jsonPath("$.data[0].quotaSource").value("user"));
    }

    @Test
    @DisplayName("★ 跟着全局默认：quotaSource=global（前端不该把它标成专属）")
    void globalQuotaSource() throws Exception {
        mvc(List.of(new AgentDtos.UsageView(MODEL, "DeepSeek Flash",
                ModelDef.CATEGORY_SYSTEM, true, 0L, 500_000L, 500_000L,
                false, null, AgentDtos.UsageView.QUOTA_SOURCE_GLOBAL)))
                .perform(get("/api/users/me/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].quotaSource").value("global"))
                .andExpect(jsonPath("$.data[0].quotaTokens").value(500_000));
    }

    @Test
    @DisplayName("★ 自建模型：额度与 quotaSource 都是 null，但键照样在")
    void userModelHasNoQuota() throws Exception {
        mvc(List.of(new AgentDtos.UsageView("my-model", "我的模型",
                ModelDef.CATEGORY_USER, true, 42L, null, null,
                true, AgentDtos.UsageView.REASON_USER_MODEL, null)))
                .perform(get("/api/users/me/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].category").value("user"))
                .andExpect(jsonPath("$.data[0].unlimited").value(true))
                .andExpect(jsonPath("$.data[0].unlimitedReason").value("user_model"))
                .andExpect(jsonPath("$.data[0].quotaTokens").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data[0].remainingTokens").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data[0].quotaSource").value(org.hamcrest.Matchers.nullValue()));
    }

    // ------------------------------------------------------------ 假实现

    /** 只回答"当前用户是谁" */
    private static final class FakeAuth extends AuthService {
        private final User user;

        FakeAuth(User user) {
            super(null, null, null, null);
            this.user = user;
        }

        @Override
        public User requireCurrent() {
            return user;
        }
    }

    /** 可见模型列表由用例直接给（真实实现要读目录） */
    private static final class FakeCatalog extends CatalogService {
        FakeCatalog() {
            super(null, null, null);
        }

        @Override
        public List<ModelDef> visibleModels(String userId) {
            return List.of();
        }
    }

    /** 直接返回构造好的视图：这个接口只做转发，不该在这里重复额度规则 */
    private static final class FakeUsage extends ModelUsageService {
        private final List<AgentDtos.UsageView> views;

        FakeUsage(List<AgentDtos.UsageView> views) {
            super(null, null, null, null);
            this.views = views;
        }

        @Override
        public List<AgentDtos.UsageView> viewsFor(String userId, List<ModelDef> models) {
            return views;
        }
    }
}
