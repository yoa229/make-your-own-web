package com.loom.web;

import com.loom.common.api.ApiResponse;
import com.loom.site.service.CategoryService;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 静态元数据：协议 / 状态 / 分类。
 *
 * <p>只放<b>取值全集</b>，不放任何一条用户数据：
 * <ul>
 *   <li>引擎 → {@code GET /api/agents}；</li>
 *   <li>模型 → {@code GET /api/models}；</li>
 *   <li>站点位置与用量 → {@code /api/users/me/quota} · {@code /api/users/me/usage}。</li>
 * </ul>
 * 这样拆的理由是复用性：状态文案与分类提示几乎每个页面都要，而引擎 / 模型只有
 * 造站与铸造台要。混在一个接口里，只要一半数据的页面也得把另一半一起扛回来。
 *
 * <p><b>需要登录</b>：分类的口径是「公共分类 + 我自己的私有分类」，
 * 未登录的那份只有公共分类，走 {@code GET /api/public/meta}。
 */
@RestController
@RequestMapping("/api")
public class MetaController {

    private final AuthService authService;
    private final CategoryService categories;

    public MetaController(AuthService authService, CategoryService categories) {
        this.authService = authService;
        this.categories = categories;
    }

    @GetMapping("/meta")
    public ApiResponse<MetaDtos.MetaView> meta() {
        User user = authService.requireCurrent();
        return ApiResponse.ok(MetaDtos.MetaView.of(categories.labelsFor(user.getId())));
    }
}
