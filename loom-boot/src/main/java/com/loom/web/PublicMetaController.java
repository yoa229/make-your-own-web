package com.loom.web;

import com.loom.common.api.ApiResponse;
import com.loom.config.DemoAccountProperties;
import com.loom.site.service.CategoryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 未登录也能拿到的元数据。
 *
 * <p>登录页、落地页需要的东西只有三样，各走各的接口：
 * <ul>
 *   <li>静态元数据 → {@code GET /api/public/meta}（本类）；</li>
 *   <li>演示账号 → {@code GET /api/public/demo}（本类）；</li>
 *   <li>公开站点 → {@code GET /api/public/center}（{@code PublicSiteController}）。</li>
 * </ul>
 * 它们分属三种数据性质：常量、配置、内容。以前捆在一个 {@code /api/public/catalog} 里，
 * 于是「只想显示演示账号」的登录页也要把引擎、模型、分类全套拉一遍。
 *
 * <p>这里<b>只放公开信息</b>：分类只含公共分类（{@code owner_id IS NULL}），
 * 不含任何用户数据、不含 Key 状态、也不含引擎与模型
 * —— 那两个是登录后的目录，走 {@code /api/agents} 与 {@code /api/models}。
 */
@RestController
@RequestMapping("/api/public")
public class PublicMetaController {

    private final CategoryService categories;
    private final DemoAccountProperties demoAccount;

    public PublicMetaController(CategoryService categories, DemoAccountProperties demoAccount) {
        this.categories = categories;
        this.demoAccount = demoAccount;
    }

    /** 静态元数据（公共分类口径），与登录版 {@code GET /api/meta} 同形 */
    @GetMapping("/meta")
    public ApiResponse<MetaDtos.MetaView> meta() {
        return ApiResponse.ok(MetaDtos.MetaView.of(categories.publicLabels()));
    }

    /**
     * 演示账号。
     *
     * <p>没开 {@code loom.demo-seed} 时 {@code data} 是 {@code null}：
     * 登录页据此隐藏入口，而不是编一份凭据出来。
     */
    @GetMapping("/demo")
    public ApiResponse<MetaDtos.DemoAccountView> demo() {
        return ApiResponse.ok(demoAccount.demoSeed()
                ? MetaDtos.DemoAccountView.of(demoAccount)
                : null);
    }
}
