package com.loom.web;

import com.loom.common.api.ApiResponse;
import com.loom.site.service.CategoryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 未登录也能拿到的元数据。
 *
 * <p>登录页、落地页需要的东西只有两样，各走各的接口：
 * <ul>
 *   <li>静态元数据 → {@code GET /api/public/meta}（本类）；</li>
 *   <li>公开站点 → {@code GET /api/public/center}（{@code PublicSiteController}）。</li>
 * </ul>
 * 它们分属两种数据性质：常量、内容。以前捆在一个 {@code /api/public/catalog} 里，
 * 于是「只想显示分类」的登录页也要把引擎、模型、演示账号全套拉一遍。
 *
 * <p>这里<b>只放公开信息</b>：分类只含公共分类（{@code owner_id IS NULL}），
 * 不含任何用户数据、不含 Key 状态、也不含引擎与模型
 * —— 那两个是登录后的目录，走 {@code /api/agents} 与 {@code /api/models}。
 *
 * <h3>为什么没有 {@code GET /api/public/demo} 了</h3>
 * 那个接口曾经返回 {@code { email, password, displayName }}，密码是<b>明文</b>，
 * 而种子账号就是真管理员 —— 等于把管理员凭据发给任何一个 {@code curl} 的人。
 * 登录页上那段「演示账号：邮箱 / 密码」的 UI 删掉之后，这个接口已经没有消费者，
 * 于是整个删除：<b>凭据不该出现在任何未登录可访问的响应里</b>。
 *
 * <p>首启管理员改由 {@code LOOM_DEMO_EMAIL} / {@code LOOM_DEMO_PASSWORD} 环境变量指定
 * （见 {@code DemoAccountProperties}），登录后立刻在设置页改密码。
 */
@RestController
@RequestMapping("/api/public")
public class PublicMetaController {

    private final CategoryService categories;

    public PublicMetaController(CategoryService categories) {
        this.categories = categories;
    }

    /** 静态元数据（公共分类口径），与登录版 {@code GET /api/meta} 同形 */
    @GetMapping("/meta")
    public ApiResponse<MetaDtos.MetaView> meta() {
        return ApiResponse.ok(MetaDtos.MetaView.of(categories.publicLabels()));
    }
}
