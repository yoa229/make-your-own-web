package com.loom.web;

import com.loom.agent.service.SessionService;
import com.loom.common.api.ApiResponse;
import com.loom.site.service.SiteService;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 当前用户的配额：只回答「用了多少、还剩多少」。
 *
 * <p>配额是一个<b>独立概念</b>，既不塞进用户对象（{@code /api/auth/me} 是身份不是账本），
 * 也不塞进站点列表（列表是内容，不该兼职计量）。前端要位置数字就问这一个接口。
 *
 * <p>放在启动模块而不是 {@code loom-user} 或 {@code loom-site}：
 * 「已用位置」要查 site 模块的 {@link SiteService#countByOwner}，
 * 「会话数」要查 agent 模块的 {@link SessionService#countByOwner}，
 * 只有 loom-boot 同时依赖两边。
 *
 * <p><b>已用数量永远以后端计数为准</b>：前端不再拿 {@code sites.length} 当"已用"。
 * 列表里可能还有状态不一致的历史数据，只有 {@code countByOwner}
 * （{@code deleted_at IS NULL}）才是配额的真实口径 —— 软删除的站点立刻释放位置。
 */
@RestController
@RequestMapping("/api/users/me")
public class QuotaController {

    private final AuthService authService;
    private final SiteService sites;
    private final SessionService sessions;

    public QuotaController(AuthService authService, SiteService sites, SessionService sessions) {
        this.authService = authService;
        this.sites = sites;
        this.sessions = sessions;
    }

    @GetMapping("/quota")
    public ApiResponse<QuotaView> quota() {
        User user = authService.requireCurrent();
        return ApiResponse.ok(QuotaView.of(
                user.getSiteLimit(),
                sites.countByOwner(user.getId()),
                sessions.countByOwner(user.getId())));
    }

    /**
     * @param sitesUsed     已用位置，来自 {@link SiteService#countByOwner}（软删除的不计）
     * @param siteLimit     账号上限（{@code users.site_limit}）
     * @param sessions      会话数，来自 {@link SessionService#countByOwner}
     * @param siteSlotsLeft 剩余位置 = {@code max(0, siteLimit - sitesUsed)}。
     *                      上限被管理员调小后会小于 0，这里夹到 0 —— 前端拿到负数没法用
     */
    public record QuotaView(long sitesUsed, int siteLimit, long sessions, long siteSlotsLeft) {

        public static QuotaView of(int siteLimit, long sitesUsed, long sessions) {
            return new QuotaView(
                    sitesUsed, siteLimit, sessions, Math.max(0L, (long) siteLimit - sitesUsed));
        }
    }
}
