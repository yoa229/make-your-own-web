package com.loom.admin.controller;

import com.loom.admin.dto.AdminDtos;
import com.loom.admin.service.AdminSettingsService;
import com.loom.common.api.ApiResponse;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 可调业务参数（{@code app_settings}）的管理后台接口。整组路径在安全装配里要求
 * {@code ROLE_ADMIN}。
 *
 * <p>这些值是<b>全平台生效</b>的：免费额度、运行超时、站点文件数/体积上限、
 * 新用户站点上限、模型请求超时与输出上限。原来的家是 {@code application.yml}，
 * 改一次要改文件 + 重启；现在改完<b>下一个请求就生效</b>（写操作会让设置缓存失效）。
 *
 * <p>两个接口：
 * <ul>
 *   <li>{@code GET /api/admin/settings} —— 全部设置项（含说明与默认值）；</li>
 *   <li>{@code PATCH /api/admin/settings/{key}} —— 改一项，body {@code {"value":"..."}}。</li>
 * </ul>
 * 密钥（{@code loom.secret-key}）与机器位置（{@code data-dir} / {@code git-exe}）
 * <b>不在这里</b>，它们继续留在 yml。
 */
@RestController
@RequestMapping("/api/admin/settings")
public class AdminSettingsController {

    private final AuthService authService;
    private final AdminSettingsService settings;

    public AdminSettingsController(AuthService authService, AdminSettingsService settings) {
        this.authService = authService;
        this.settings = settings;
    }

    @GetMapping
    public ApiResponse<List<AdminDtos.SettingView>> list() {
        requireAdmin();
        return ApiResponse.ok(settings.list());
    }

    /**
     * 改一项设置。
     *
     * @param key  键名，例如 {@code model.max-output-tokens}；未登记的键返回 404
     * @param body {@code {"value":"65536"}}；值按该项的类型校验，不合法返回 400
     */
    @PatchMapping("/{key}")
    public ApiResponse<AdminDtos.SettingView> update(
            @PathVariable String key,
            @Valid @RequestBody AdminDtos.SettingUpdateRequest body
    ) {
        return ApiResponse.ok(settings.update(requireAdmin(), key, body.value()));
    }

    /** 取当前管理员；非管理员由安全装配先拦一次，这里是第二道保险 */
    private User requireAdmin() {
        User user = authService.requireCurrent();
        if (!user.isAdmin()) {
            throw new BizException(ErrorCode.FORBIDDEN, "需要管理员权限");
        }
        return user;
    }
}
