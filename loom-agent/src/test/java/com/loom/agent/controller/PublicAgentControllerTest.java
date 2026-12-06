package com.loom.agent.controller;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.loom.agent.AgentTestApplication;
import com.loom.agent.model.AgentDef;
import com.loom.agent.repository.EngineMapper;
import com.loom.agent.service.CatalogService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/public/agents} 的契约测试。
 *
 * <p>真实 Spring 上下文 + 真 MySQL（{@code loom_test}）+ 真实 {@link CatalogService}，
 * 但 HTTP 层用 standalone MockMvc：这个接口的价值全在<b>数据边界</b>上，
 * 而边界要靠真库里的真引擎来验证 —— 尤其是"停用的引擎不出现"，
 * 它是 SQL 层（{@code WHERE enabled = 1}）的保证，假实现验证不了。
 *
 * <p>为什么不用整条安全过滤器链：{@code /api/public/**} 的 {@code permitAll} 与
 * CSRF 豁免由 {@code loom-boot} 的 {@code SecurityConfig} 负责，单模块测试上下文里没有它；
 * 这里要盯的是"匿名能拿到什么"，不是"Spring Security 有没有放行"。
 *
 * <p>{@code @Transactional}：用例结束时回滚，{@code loom_test} 里不留数据。
 */
@SpringBootTest(classes = AgentTestApplication.class)
@Transactional
class PublicAgentControllerTest {

    @Autowired
    private CatalogService catalog;

    @Autowired
    private EngineMapper engineMapper;

    private MockMvc mvc() {
        return MockMvcBuilders
                .standaloneSetup(new PublicAgentController(catalog))
                .build();
    }

    @Test
    @DisplayName("★ 公开目录只含展示字段：没有 models / enabled / Key 状态")
    void publicAgentsCarryDisplayFieldsOnly() throws Exception {
        String body = mvc().perform(get("/api/public/agents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                // 按 sort_order：dsh(0) → claude-code(1) → api-direct(2)
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].id").value("dsh"))
                .andExpect(jsonPath("$.data[0].name").value("DSH"))
                .andExpect(jsonPath("$.data[0].vendor").value("DeepSeek Harness"))
                .andExpect(jsonPath("$.data[0].version").value("1.0"))
                .andExpect(jsonPath("$.data[0].accent").value("#C9F06B"))
                .andExpect(jsonPath("$.data[0].protocols[0]").value("OPENAI"))
                .andExpect(jsonPath("$.data[0].capabilities.length()").value(3))
                // 公开接口要能区分"Harness"（kind=cli）和"自研 Loop"（kind=llm），但绝不下发启动命令
                .andExpect(jsonPath("$.data[0].kind").value("cli"))
                .andExpect(jsonPath("$.data[1].id").value("claude-code"))
                .andExpect(jsonPath("$.data[1].kind").value("cli"))
                .andExpect(jsonPath("$.data[2].id").value("api-direct"))
                .andExpect(jsonPath("$.data[2].kind").value("llm"))
                // 公开接口不该出现的字段（模型清单 / 启停状态 / Key 状态 / 服务器命令）
                .andExpect(jsonPath("$.data[0].models").doesNotExist())
                .andExpect(jsonPath("$.data[0].enabled").doesNotExist())
                .andExpect(jsonPath("$.data[0].hasApiKey").doesNotExist())
                .andExpect(jsonPath("$.data[0].command").doesNotExist())
                .andExpect(jsonPath("$.data[1].models").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        // 整个响应体里搜不到任何模型 id / Key 状态 / 启动命令 —— 这才是"没暴露"的证据
        assertThat(body)
                .doesNotContain("deepseek-flash")
                .doesNotContain("deepseek-v4-pro")
                .doesNotContain("apiKey")
                .doesNotContain("api_key_cipher")
                .doesNotContain("hasApiKey")
                .doesNotContain("command")
                .doesNotContain("--profile headless")
                .doesNotContain("models");
    }

    @Test
    @DisplayName("★ 停用的引擎不出现（过滤在 SQL 层：enabled = 1）")
    void disabledEngineIsHidden() throws Exception {
        // 先把种子落进这一条事务里，否则下面那条 UPDATE 无行可改（种子是"读目录时才补"的）
        assertThat(catalog.agents()).extracting(AgentDef::getId)
                .containsExactly("dsh", "claude-code", "api-direct");

        engineMapper.update(null, new LambdaUpdateWrapper<AgentDef>()
                .eq(AgentDef::getId, "claude-code")
                .set(AgentDef::isEnabled, false));

        // 服务层先钉一次口径（过滤发生在 catalog.agents()，不是控制器里再筛一遍）
        assertThat(catalog.agents()).extracting(AgentDef::getId)
                .containsExactly("dsh", "api-direct");

        mvc().perform(get("/api/public/agents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value("dsh"));
    }

    @Test
    @DisplayName("空目录给空数组，不给 null —— 落地页直接遍历")
    void emptyCatalogStaysAnArray() throws Exception {
        catalog.seedMissing();

        engineMapper.update(null, new LambdaUpdateWrapper<AgentDef>()
                .set(AgentDef::isEnabled, false));

        mvc().perform(get("/api/public/agents"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(0));
    }
}
