package com.loom.site.service;

import com.loom.common.port.SiteRunHook;
import com.loom.common.util.Timestamps;
import com.loom.site.model.Site;
import com.loom.site.model.SiteStatus;
import com.loom.site.repository.SiteMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 把 Agent 运行的结果回写到站点 —— 这是 {@code agent → site} 那条反向依赖的落点。
 *
 * <p>做三件事：
 * <ol>
 *   <li>{@code DRAFT → READY}：跑过一次就不再是"没准备好"，可以发布；</li>
 *   <li>刷新 {@code updatedAt}；</li>
 *   <li>如果创建时选了"直接公开"，这里自动发布一次。</li>
 * </ol>
 * 返回的站点视图会原样塞进 SSE 的 {@code done} 事件，前端直接覆盖本地状态即可。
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

    public SiteRunHookImpl(SiteMapper sites, SiteService siteService, SiteVersionService versions) {
        this.sites = sites;
        this.siteService = siteService;
        this.versions = versions;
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

        if (site.getStatus() == SiteStatus.DRAFT) {
            site.setStatus(SiteStatus.READY);
        }
        site.setUpdatedAt(Timestamps.now());
        sites.updateById(site);
        log.info("[site] 站点 {} 运行后状态={} 检查点={}", siteId, site.getStatus(), commit);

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
