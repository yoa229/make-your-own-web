package com.loom.site.controller;

import com.loom.common.api.ApiResponse;
import com.loom.common.api.PageQuery;
import com.loom.site.dto.SiteDtos;
import com.loom.site.service.SiteService;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Optional;

/**
 * 对外公开接口，不需要登录。
 *
 * <p>只有"已公开 + 已部署"的站点会出现在这里；私有、已下线、已删除的一律不出现。
 *
 * <h3>访问统计为什么在这里</h3>
 * {@code /s/} 下的静态站点由 Nginx 直接托管，请求根本到不了后端，所以"访问量"
 * 必须由 Nginx 主动告诉后端：Nginx 的 {@code mirror} 子请求把原始 URI 放在
 * {@value #VISIT_PATH_HEADER} 里 POST 到 {@code /api/public/visit}，这里只做计数。
 *
 * <p>这个接口的契约是<b>「永远 200、永远极快」</b>：
 * <ul>
 *   <li>免登录、免 CSRF（在 {@code /api/public/**} 白名单里）；</li>
 *   <li>只认站点首页（{@code /s/<slug>/} 与 {@code /s/<slug>/index.html}）——
 *       {@code .css} / {@code .js} / 图片都不计数，否则一次访问会被算成十几次；</li>
 *   <li>计数是一条 {@code UPDATE sites SET visits = visits + 1}，不查实体；</li>
 *   <li><b>站点主人自己刷新不算访问量</b>（见下面的 {@code visitorId}）；</li>
 *   <li>任何异常都只打 WARN 并返回 200 —— 统计挂掉绝不能拖慢或打断用户的访问。</li>
 * </ul>
 *
 * <h3>为什么 permitAll 的接口还能认出登录用户</h3>
 * {@code /api/public/**} 只是"不要求认证"，不等于"看不到会话"：
 * Spring Security 的 {@code SecurityContextHolderFilter} 对<b>每一条</b>请求都会用
 * {@code HttpSessionSecurityContextRepository} 从 session 里恢复 SecurityContext
 * （懒加载，真正读的那一刻才碰 session）。Nginx 的 mirror 子请求把浏览器的
 * {@code Cookie} 一起转发了过来，所以 {@code AuthService.current()} 在这里能拿到
 * 真实登录用户；没带 Cookie / 未登录时它是 {@code Optional.empty()}。
 * 证据：{@code VisitOwnerExclusionTest}（真实 Security 过滤器链 + 真实 session）与
 * 验收脚本里的 curl（登录态访问自己站点，{@code visits} 不动）。
 */
@RestController
public class PublicSiteController {

    private static final Logger log = LoggerFactory.getLogger(PublicSiteController.class);

    /** Nginx 传来的原始 URI；约定见 {@code deploy/nginx} 的 mirror 配置 */
    static final String VISIT_PATH_HEADER = "X-Visit-Path";

    /** 站点公开路径前缀 */
    private static final String SITE_PREFIX = "/s/";

    /** 目录访问的隐含入口文件 */
    private static final String INDEX_FILE = "index.html";

    private final SiteService sites;
    private final AuthService auth;

    public PublicSiteController(SiteService sites, AuthService auth) {
        this.sites = sites;
        this.auth = auth;
    }

    /**
     * 网站中心：一页公开站点 + 全站统计。
     *
     * <pre>
     * GET /api/public/center?page=0&amp;size=20&amp;category=数字艺术&amp;sort=visits
     * -&gt; { "items": [...], "total": 8, "page": 0, "size": 20, "pages": 1,
     *      "stats": { "publicSites": 8, "runsToday": 3 } }
     * </pre>
     *
     * <p>{@code page} 从 0 开始；{@code size} 默认 20、上限 100（越界自动夹紧）。
     * {@code page} 超出范围拿到空 {@code items}，不是错误。
     * {@code category} 精确匹配站点分类；{@code sort} 支持 {@code latest}（默认）与
     * {@code visits}（最多访问，别名 {@code hot}）。
     *
     * <p>免登录：这个页面就是落地页，未登录用户必须能看（{@code /api/public/**} 白名单）。
     */
    @GetMapping("/api/public/center")
    public ApiResponse<SiteDtos.CenterResponse> center(
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String sort
    ) {
        return ApiResponse.ok(sites.center(PageQuery.of(page, size), category, sort));
    }

    /**
     * 网站中心的分类筛选条：<b>确实有已公开站点的分类</b>，按字典序，{@code string[]}。
     *
     * <p>免登录；空数组也是数组（前端直接 {@code map}/{@code forEach}，不给 null）。
     * 数据来自 {@code SELECT DISTINCT category FROM sites WHERE status='PUBLISHED' ...}
     * —— 不是 {@code categories} 表（那张表是"可选清单"，点进去可能一个站点都没有）。
     */
    @GetMapping("/api/public/categories")
    public ApiResponse<List<String>> categories() {
        return ApiResponse.ok(sites.publicCategories());
    }

    /**
     * 访问计数（供 Nginx {@code mirror} 子请求调用，免登录）。
     *
     * <p>响应内容 mirror 不关心，但必须是 200：非 2xx 会在 Nginx 的错误日志里刷噪声。
     * 所以这里<b>不</b>对"路径不合法"报错 —— 忽略就是正确行为。
     */
    @PostMapping("/api/public/visit")
    public ApiResponse<Void> visit(
            @RequestHeader(value = VISIT_PATH_HEADER, required = false) String path
    ) {
        try {
            Optional<String> slug = slugsFromVisitPath(path);
            if (slug.isPresent()) {
                sites.registerVisitBySlug(slug.get(), currentUserId());
            }
        } catch (Exception e) {
            // 计数的任何问题都不该让用户的访问变慢或失败
            log.warn("[site] 访问计数失败（path={}）：{}", path, e.getMessage());
        }
        return ApiResponse.ok();
    }

    /**
     * 当前访客的 id；未登录返回 {@code null}。
     *
     * <p>只读 session 里的 SecurityContext，不额外查库以外的任何东西
     * （{@code AuthService.current()} 内部按邮箱取一次用户，未登录时直接返回 empty）。
     */
    private String currentUserId() {
        return auth.current().map(User::getId).orElse(null);
    }

    /**
     * 从 {@code X-Visit-Path} 里解析出站点 slug。
     *
     * <p>只接受两种形态，其余一律忽略（返回 empty）：
     * <ul>
     *   <li>{@code /s/<slug>/}</li>
     *   <li>{@code /s/<slug>/index.html}</li>
     * </ul>
     * 也就是说 {@code /s/<slug>/styles.css}、{@code /s/<slug>/a/b.png}、
     * {@code /s/<slug>}（没有结尾斜杠）都不计数。
     *
     * <p>包级可见是为了让单测直接打这张"过滤规则表"，不必真的发 HTTP。
     */
    static Optional<String> slugsFromVisitPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return Optional.empty();
        }
        String path = stripQueryAndFragment(rawPath.trim());
        if (!path.startsWith(SITE_PREFIX)) {
            return Optional.empty();
        }
        // 保留空的尾段：/s/x/ → ["x", ""]
        String[] segments = path.substring(SITE_PREFIX.length()).split("/", -1);
        if (segments.length != 2) {
            return Optional.empty();
        }
        String slug = segments[0];
        String rest = segments[1];
        if (!isSafeSlug(slug)) {
            return Optional.empty();
        }
        if (!rest.isEmpty() && !INDEX_FILE.equals(rest)) {
            return Optional.empty();
        }
        return Optional.of(slug);
    }

    /** 去掉查询串与锚点：{@code /s/x/?from=wx} 仍然是首页访问 */
    private static String stripQueryAndFragment(String path) {
        int cut = path.length();
        int query = path.indexOf('?');
        if (query >= 0) {
            cut = query;
        }
        int fragment = path.indexOf('#');
        if (fragment >= 0 && fragment < cut) {
            cut = fragment;
        }
        return path.substring(0, cut);
    }

    /** slug 只允许小写字母、数字与 {@code . _ -}；{@code ..} 之类的一律不认 */
    private static boolean isSafeSlug(String slug) {
        if (slug.isEmpty() || slug.length() > 80 || slug.contains("..")) {
            return false;
        }
        for (int i = 0; i < slug.length(); i++) {
            char c = slug.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            if (!allowed) {
                return false;
            }
        }
        return true;
    }
}
