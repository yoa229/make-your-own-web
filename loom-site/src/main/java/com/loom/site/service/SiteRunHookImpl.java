package com.loom.site.service;

import com.loom.common.port.SiteRunHook;
import com.loom.common.util.Timestamps;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Path;

/**
 * 把 Agent 运行的结果回写到站点 —— 这是 {@code agent → site} 那条反向依赖的落点。
 *
 * <p>做三件事：
 * <ol>
 *   <li>{@code DRAFT → READY}：<b>真的产出了可发布的页面</b>才算"能发布"（见下）；</li>
 *   <li>刷新 {@code updatedAt}；</li>
 *   <li>如果创建时选了"直接公开"，这里自动发布一次。</li>
 * </ol>
 * 返回的站点视图会原样塞进 SSE 的 {@code done} 事件，前端直接覆盖本地状态即可。
 *
 * <h3>★ 推进状态的判据是"内容"，不是"文件动过"</h3>
 * 曾经这里是"每次运行成功就 {@code DRAFT → READY}"。线上真实事故：harness 只写了一个
 * 12 字节的 {@code public/.gitignore}（另外顺手 {@code npm install} 留下
 * {@code .npm-cache/}），站点就被判成"做好了"，状态从 DRAFT 跳到 READY、
 * 界面里突然冒出一个空白站点。所以判据改成 {@link SiteContent#publishable}
 * —— {@code public/} 下有没有非空的 {@code .html} 页面。
 *
 * <p>三条行为约定：
 * <ul>
 *   <li>有可发布内容且当前是 {@code DRAFT} → 推到 {@code READY}（原有行为）；</li>
 *   <li>没有 → <b>不动状态、也不报失败</b>（这一轮可能只是对话、或只改了样式），
 *       只记一条 INFO 说明原因；</li>
 *   <li>已经是 {@code READY / PUBLISHED} 的站点，这一轮哪怕只动了 {@code .gitignore}
 *       也<b>不会</b>被改回去 —— 状态只升不降，降级只有"删除 / 管理员下线"两条路。</li>
 * </ul>
 *
 * <p>持久层不再是 {@code SiteRepository}：读走 {@link SiteService}（它已经过滤软删除），
 * 写这一次状态回写直接用 {@link SiteMapper}。
 */
@Service
public class SiteRunHookImpl implements SiteRunHook {

    private static final Logger log = LoggerFactory.getLogger(SiteRunHookImpl.class);

    private final SiteMapper sites;
    private final SiteService siteService;
    private final SiteVersionService versions;
    private final WorkspaceStore workspace;

    public SiteRunHookImpl(
            SiteMapper sites, SiteService siteService, SiteVersionService versions,
            WorkspaceStore workspace
    ) {
        this.sites = sites;
        this.siteService = siteService;
        this.versions = versions;
        this.workspace = workspace;
    }

    @Override
    public Object onRunSucceeded(String siteId, String sessionId, int tokenDelta) {
        Site site = siteService.findById(siteId).orElse(null);
        if (site == null) {
            log.warn("[site] 运行结束但站点不存在: {}", siteId);
            return null;
        }

        // 每次运行结束打一个版本检查点 —— 这样"回滚"才有东西可回
        String commit = null;
        try {
            commit = versions.commitAll(siteId, "Agent run · " + shortId(sessionId));
        } catch (Exception e) {
            log.warn("[site] 站点 {} 生成版本检查点失败: {}", siteId, e.getMessage());
        }

        // ★ "能不能发布"看的是 public/ 里有没有真东西，而不是"这一轮有没有文件变化"
        SiteContent.Result content = SiteContent.inspect(contentDir(siteId));
        if (site.getStatus() == SiteStatus.DRAFT) {
            if (content.publishable()) {
                site.setStatus(SiteStatus.READY);
            } else {
                // 不推进、也不失败：一轮对话 / 一次只改样式的收尾都长这样
                log.info("[site] 站点 {} 这一轮没有产出可发布的页面内容（{}），状态保持 {}；"
                                + "检查点={}", siteId, content.reason(), site.getStatus(), commit);
            }
        }
        site.setUpdatedAt(Timestamps.now());
        sites.updateById(site);
        log.info("[site] 站点 {} 运行后状态={} 内容={} 检查点={}",
                siteId, site.getStatus(), content.publishable() ? "有页面" : content.reason(), commit);

        if (site.isAutoPublish() && site.getStatus() == SiteStatus.READY) {
            try {
                site = siteService.doPublish(site);
            } catch (Exception e) {
                // 自动发布失败不应该让这次运行看起来失败
                log.warn("[site] 站点 {} 自动发布失败: {}", siteId, e.getMessage());
            }
        }
        return siteService.view(site);
    }

    /**
     * 站点产物目录；取不到（siteId 非法 / 数据目录异常）时返回 {@code null}。
     *
     * <p>判据是"有没有内容"，读不到目录就是"没有内容"—— 不该为了让一次运行收尾而抛异常。
     */
    private Path contentDir(String siteId) {
        try {
            return workspace.publicDir(siteId);
        } catch (RuntimeException e) {
            log.warn("[site] 定位站点 {} 的产物目录失败: {}", siteId, e.getMessage());
            return null;
        }
    }

    private static String shortId(String id) {
        if (id == null) {
            return "unknown";
        }
        return id.length() > 8 ? id.substring(id.length() - 8) : id;
    }

    @Override
    public void onRunFailed(String siteId, String reason) {
        log.warn("[site] 站点 {} 的 Agent 运行失败: {}", siteId, reason);
    }

    /**
     * 站名 + 分类 —— {@code cli} 引擎拼提示词用。
     *
     * <p>只读、失败即 null：拿不到站点信息不该让一次运行跑不起来。
     */
    @Override
    public SiteRunHook.SiteBrief siteBrief(String siteId) {
        return siteService.findById(siteId)
                .map(site -> new SiteRunHook.SiteBrief(site.getName(), site.getCategory()))
                .orElse(null);
    }
}
