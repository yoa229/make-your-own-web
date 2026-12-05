package com.loom.web;

import com.loom.common.api.ApiResponse;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 免登录可读的<b>平台开关</b>（目前只有「自助注册」一项）。
 *
 * <h3>为什么需要它</h3>
 * 「自助注册」是管理员在后台可改的设置项（{@code app_settings.registration.enabled}，
 * 默认关闭）。登录页要据此决定「显示注册入口」还是「显示一行'请联系管理员'」——
 * 不知道开关状态的话，前端只能写死一句提示：管理员打开开关后，注册入口仍然不会回来，
 * 那就谈不上"一键打开"。
 *
 * <h3>为什么不塞进 {@code /api/public/meta}</h3>
 * 那个接口是<b>静态元数据</b>（协议 / 状态 / 分类这类取值全集，一个会话内不会变），
 * 而这里是<b>可变的运行时开关</b>：管理员一改就该变、登录页每次进来重新读。
 * 两者的缓存口径不同，混在一起会让"元数据可以一直缓存"这个前提失效。
 *
 * <p>公开接口，只暴露"开没开"，不暴露任何账号、Key 或环境信息。
 */
@RestController
@RequestMapping("/api/public")
public class PublicConfigController {

    private final SettingsService settings;

    public PublicConfigController(SettingsService settings) {
        this.settings = settings;
    }

    /**
     * 平台开关的公开快照。
     *
     * <p>值直接来自 {@link SettingsService#booleanValue}：管理员改完下一个请求就生效，
     * 进程内缓存由 {@code SettingsService.update} 主动失效。
     */
    @GetMapping("/config")
    public ApiResponse<ConfigView> config() {
        return ApiResponse.ok(new ConfigView(
                settings.booleanValue(AppSetting.REGISTRATION_ENABLED)));
    }

    /**
     * @param registrationEnabled 自助注册是否开放（{@code registration.enabled}，默认 {@code false}）。
     *                            前端拿不到这个接口时按 {@code false} 处理 ——
     *                            "关着"是安全的一侧，绝不能因为请求失败就把注册入口放出来。
     */
    public record ConfigView(boolean registrationEnabled) {
    }
}
