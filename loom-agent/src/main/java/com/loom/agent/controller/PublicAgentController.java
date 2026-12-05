package com.loom.agent.controller;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.service.CatalogService;
import com.loom.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 引擎的公开目录 —— 未登录也能拿（落地页 / 登录页的"我们支持哪些引擎"）。
 *
 * <p>路径在 {@code /api/public/**} 白名单里，所以既 {@code permitAll} 又免 CSRF
 * （见 {@code com.loom.config.SecurityConfig}）。这里<b>不</b>读当前用户，
 * 也不碰任何会话 —— 匿名与登录用户看到的内容完全一样。
 *
 * <h3>数据边界（这个接口的全部价值就在这里）</h3>
 * 只回<b>启用的引擎</b>的展示字段：id / name / vendor / version / description /
 * accent / protocols / capabilities，按 {@code sort_order} 排序。刻意<b>不</b>回：
 * <ul>
 *   <li>模型清单 —— 公开页不需要它，而它是平台模型与用户私有模型的 id；
 *       登录后的目录走 {@code GET /api/agents}；</li>
 *   <li>Key 状态（{@code hasApiKey} 之类）—— 那是"某个人有没有配 Key"，属于用户数据；</li>
 *   <li>{@code enabled} —— 这个接口只列启用的引擎，字段恒为 {@code true}。</li>
 * </ul>
 * 形状由 {@link AgentDtos.PublicAgentView} 固定下来：不是"裁剪过的 AgentView"，
 * 而是一个只有公开字段的类型（理由见该 record 的注释）。
 *
 * <p>停用的引擎由 {@link CatalogService#agents()} 在 SQL 层过滤掉
 * （{@code WHERE enabled = 1}），控制器不要再自己筛一遍。
 */
@RestController
@RequestMapping("/api/public")
public class PublicAgentController {

    private final CatalogService catalog;

    public PublicAgentController(CatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/agents")
    public ApiResponse<List<AgentDtos.PublicAgentView>> agents() {
        return ApiResponse.ok(catalog.agents().stream()
                .map(AgentDtos.PublicAgentView::of)
                .toList());
    }
}
