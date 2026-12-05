package com.loom.web;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.service.CatalogService;
import com.loom.agent.service.ModelUsageService;
import com.loom.common.api.ApiResponse;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 当前用户的 token 额度用量。
 *
 * <p>放在启动模块而不是 {@code loom-user} 或 {@code loom-agent}：额度要同时知道
 * "用户是谁"（user 模块）和"他有哪些模型、各用了多少"（agent 模块），
 * 只有 loom-boot 同时依赖两边。站点配额是另一个独立概念，走 {@link QuotaController}。
 *
 * <p>返回的是<b>这个用户能看到的每一个模型</b>：
 * <ul>
 *   <li>平台模型：{@code quotaTokens} = 平台免费额度（设置项 {@code free-token-quota}，
 *       {@code app_settings} 表，默认 50 万），
 *       {@code remainingTokens} = 剩余，{@code unlimited=false}；</li>
 *   <li>自建模型：{@code unlimited=true}，{@code quotaTokens}/{@code remainingTokens} 为 null
 *       —— 用自己的 Key、自己付费，平台不设限。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/users/me")
public class UsageController {

    private final AuthService authService;
    private final CatalogService catalog;
    private final ModelUsageService usage;

    public UsageController(
            AuthService authService, CatalogService catalog, ModelUsageService usage
    ) {
        this.authService = authService;
        this.catalog = catalog;
        this.usage = usage;
    }

    @GetMapping("/usage")
    public ApiResponse<List<AgentDtos.UsageView>> usage() {
        User user = authService.requireCurrent();
        return ApiResponse.ok(usage.viewsFor(user.getId(), catalog.visibleModels(user.getId())));
    }
}
