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
 * <p>返回的是<b>这个用户能看到的每一个模型</b>（{@code CatalogService.visibleModels}）：
 * <ul>
 *   <li>平台模型（{@code category='system'}）：<b>一次都没跑过也会有一行</b>
 *       （{@code tokensUsed=0}），{@code quotaTokens} = 这个用户的有效额度
 *       （{@code users.quota_limit}；为空时用设置项 {@code free-token-quota}，
 *       在 {@code app_settings} 表，默认 50 万），
 *       {@code remainingTokens} = 剩余，{@code unlimited=false}；
 *       平台模型的 {@code owner_id} 恰好是调用者本人时 {@code unlimited=true} +
 *       {@code unlimitedReason="model_owner"}，但<b>额度照常回填</b>；</li>
 *   <li>自建模型（{@code category='user'}）：{@code unlimited=true} +
 *       {@code unlimitedReason="user_model"}，{@code quotaTokens}/{@code remainingTokens}
 *       为 null —— 用自己的 Key、自己付费，平台不设限。</li>
 * </ul>
 *
 * <p>★ 每项都带 {@code category}：<b>判断"是不是我的模型"只看它，不要看 {@code unlimited}</b>
 * —— 平台模型归管理员所有时同样是 {@code unlimited=true}，那是"不限额"，不是"这是你的"。
 * <p>★ 每项还带 {@code quotaSource}（{@code user} / {@code global}）：它说明那个额度数字
 * <b>从哪来</b> —— {@code user} = 管理员给这个人单独设的专属额度，
 * {@code global} = 全平台默认值。设置页据此在额度旁标一句「专属额度」；
 * 没有额度数字可显示的行（自建模型 / 运维关掉额度）为 {@code null}。
 * <p>每项还带 {@code hasApiKey}（布尔值，不泄密）：{@code false} 表示这个模型**现在跑不了**
 * —— 平台模型没配 Key 时用户改不了，设置页据此显示「未配置 Key · 请联系管理员」，
 * 而不是让他选完、说完一句话才收到 {@code 60001}。
 * <p>形状细节见 {@link AgentDtos.UsageView}。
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
