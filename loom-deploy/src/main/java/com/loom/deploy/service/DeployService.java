package com.loom.deploy.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.api.PageQuery;
import com.loom.common.api.PageResult;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.FileOps;
import com.loom.common.util.IdGen;
import com.loom.common.util.Timestamps;
import com.loom.common.workspace.WorkspaceStore;
import com.loom.deploy.model.DeployStatus;
import com.loom.deploy.model.Deployment;
import com.loom.deploy.model.SiteDeploymentSummary;
import com.loom.deploy.repository.DeploymentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 部署：把站点产物目录变成 Nginx 可以直接下发的目录。
 *
 * <h3>为什么这个模块不依赖站点模块</h3>
 * 它只认三个入参：{@code siteId}、{@code slug}、源目录。站点状态怎么变由站点模块自己决定。
 * 这样依赖方向是单向的 {@code site → deploy}，不会成环。
 *
 * <h3>目录布局</h3>
 * <pre>
 * {data}/deploy/s/{slug}/         ← Nginx 的 location /s/ 映射到这里
 * {data}/deploy/.staging/         ← 复制中转，与目标同卷，保证 rename 是原子的
 * </pre>
 * 因为产物按 slug 平铺，新增/删除站点都不需要改 Nginx 配置、不需要 reload。
 *
 * <h3>持久层</h3>
 * 只有 {@link Deployment} 实体 + {@link DeploymentMapper} 空接口，
 * 迁移前的 {@code DeploymentRepository} 已经拆掉，查询都写在下面。
 */
@Service
public class DeployService {

    private static final Logger log = LoggerFactory.getLogger(DeployService.class);

    /**
     * "最近一次<b>真实</b>上线"的 SQL 表达式：{@code REMOVED} 只是撤除标记，不算一次上线。
     *
     * <p>用它排序而不是 {@code MAX(created_at)}：只剩撤除标记的站点算出来的值是
     * {@code NULL}（MySQL 里 {@code DESC} 排最后），与 {@link #summarize} 的
     * {@code nullsLast} 口径完全一致 —— 否则"撤下来的站"会凭最后一次撤除时间冲到第一行。
     */
    private static final String LAST_LIVE_DEPLOY_AT =
            "MAX(CASE WHEN status = 'REMOVED' THEN NULL ELSE created_at END)";

    private final WorkspaceStore workspace;
    private final DeploymentMapper deployments;
    private final ArtifactVerifier verifier;
    private final SettingsService settings;

    public DeployService(
            WorkspaceStore workspace, DeploymentMapper deployments,
            ArtifactVerifier verifier, SettingsService settings
    ) {
        this.workspace = workspace;
        this.deployments = deployments;
        this.verifier = verifier;
        this.settings = settings;
    }

    // ------------------------------------------------------------ 发布

    /**
     * 把 {@code workspaces/{siteId}/public} 部署到 {@code deploy/s/{slug}}。
     *
     * <p>幂等：可以重复调用，结果是"目标目录等于最新源目录"，不会产生重复产物。
     *
     * <h3>三步：过滤复制 → 校验 staging → 原子置换</h3>
     * <ol>
     *   <li><b>过滤复制</b>：{@code public/} 里属于"AI 装包 / 写配置留下的垃圾"的东西
     *       （{@code .git/} {@code .npm-cache/} {@code node_modules/} {@code package.json} …）
     *       不进 staging，清单见 {@link PublishExclusions}；</li>
     *   <li><b>校验 staging</b>（{@link ArtifactVerifier}）：校验的是"真正要发出去的那份"，
     *       所以排除必须发生在这里<b>之前</b> —— 否则几万个缓存文件会把发布拦在
     *       {@code max-site-files} 上；</li>
     *   <li><b>原子置换</b>：staging 与目标同卷，{@code rename} 是原子的，
     *       外部读者只会看到完整的旧版本或完整的新版本。</li>
     * </ol>
     */
    public Deployment deploy(String siteId, String slug, int version) {
        Path source = workspace.publicDir(siteId);
        Path target = workspace.deploySiteDir(slug);

        // 先落一条 DEPLOYING 记录：无论成功失败，"发起过一次发布"都要留痕
        Deployment record = new Deployment();
        record.setId(IdGen.of("dep"));
        record.setSiteId(siteId);
        record.setSlug(slug);
        record.setVersion(version);
        record.setEntryPath("s/" + slug + "/index.html");
        record.setUrl("/s/" + slug + "/");
        record.setStatus(DeployStatus.DEPLOYING);
        deployments.insert(record);

        Path staging = stagingDir(slug);
        try {
            // ★ 顺序要紧：先<b>带过滤地复制</b>到 staging，再校验 staging。
            //
            // 以前是"先校验源目录、再整目录复制"，于是 harness 在 public/ 里跑过一次
            // npm install 之后（.npm-cache 几万个文件），校验会先撞上 max-site-files 报
            // 「文件数超限」，而用户改的那行文案其实早就写好了。排除清单见 PublishExclusions。
            if (!Files.isDirectory(source)) {
                throw new BizException(ErrorCode.ARTIFACT_INVALID,
                        "站点还没有任何产物，先和 Agent 对话生成一版");
            }
            FileOps.deleteTree(staging);
            int copied = FileOps.copyTree(source, staging, PublishExclusions::isContent);
            if (copied == 0) {
                // 全是工程垃圾（.gitignore / node_modules / .npm-cache …）：这不是"发布失败在别处"，
                // 就是"一个能发布的文件都没有"，得说清楚，否则用户只会觉得平台坏了
                throw new BizException(ErrorCode.ARTIFACT_INVALID,
                        "没有可发布的页面内容：public/ 里只有工程文件（" + PublishExclusions.describe()
                                + " 这类），先和 Agent 对话让它把页面写出来");
            }

            // 上限是可调业务参数（app_settings），每次发布读一次；改完下一发布就生效
            ArtifactVerifier.Summary summary = verifier.verify(staging,
                    settings.intValue(AppSetting.MAX_SITE_FILES),
                    settings.intValue(AppSetting.MAX_SITE_SIZE_MB));

            // target 的父目录就是 deployRoot()，WorkspaceStore 已经保证它存在
            FileOps.swapDirectory(staging, target);

            record.setStatus(DeployStatus.LIVE);
            record.setFiles(summary.files());
            record.setBytes(summary.bytes());
            record.setFinishedAt(Timestamps.now());
            deployments.updateById(record);
            log.info("[deploy] 站点 {} 已发布到 {}（{} 个文件，{} KB）",
                    siteId, record.getUrl(), summary.files(), summary.bytes() / 1024);
            return record;

        } catch (BizException e) {
            // 产物校验失败：保留 ARTIFACT_INVALID 这个更精确的错误码
            FileOps.deleteTree(staging);
            markFailed(record, e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            FileOps.deleteTree(staging);
            markFailed(record, e.getMessage());
            log.error("[deploy] 站点 {} 发布失败", siteId, e);
            throw new BizException(ErrorCode.DEPLOY_FAILED,
                    "发布失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage()));
        }
    }

    private void markFailed(Deployment record, String message) {
        record.setStatus(DeployStatus.FAILED);
        record.setMessage(message);
        record.setFinishedAt(Timestamps.now());
        deployments.updateById(record);
    }

    // ------------------------------------------------------------ 撤除

    /**
     * 移除公开产物。删除后 {@code /s/{slug}/} 立刻 404。
     * 目录本来就不存在时也视为成功（幂等）。
     */
    public void undeploy(String siteId, String slug) {
        Path target = workspace.deploySiteDir(slug);
        FileOps.deleteTree(target);

        Deployment record = new Deployment();
        record.setId(IdGen.of("dep"));
        record.setSiteId(siteId);
        record.setSlug(slug);
        record.setUrl("/s/" + slug + "/");
        record.setStatus(DeployStatus.REMOVED);
        record.setFinishedAt(Timestamps.now());
        deployments.insert(record);

        log.info("[deploy] 站点 {} 的公开产物已撤除", siteId);
    }

    // ------------------------------------------------------------ 查询

    /** 是否已经有一个在线产物 */
    public boolean isLive(String slug) {
        return Files.isDirectory(workspace.deploySiteDir(slug))
                && Files.isRegularFile(workspace.deploySiteDir(slug).resolve("index.html"));
    }

    /**
     * 发布漂移：数据库说这个站点已公开，磁盘上却拿不到能访问的首页。
     *
     * <h3>什么情况会漂</h3>
     * <ul>
     *   <li>手工清过 {@code deploy/s/}（排查时删产物目录是常见动作）；</li>
     *   <li>换机器 / 恢复数据库但没恢复产物目录（产物不进 MySQL）；</li>
     *   <li>卷挂载掉了，或者挂错了一层 —— 目录在、文件不在。</li>
     * </ul>
     * 此时 {@code sites.status} 仍是 {@code PUBLISHED}：站点中心里它挂着"已公开"，
     * 用户点进去却是 404/403，管理端也看不出来。
     *
     * <p><b>只对 {@code PUBLISHED} 有意义</b>，但本方法不判状态 —— 状态归站点模块，
     * 这里只回答"磁盘上有没有东西"（依赖方向见类注释：deploy 不认识 site）。
     *
     * <p><b>只报告，不修复</b>：自动重新发布要再读一遍站点工作区，可能把用户没准备好的
     * 内容推上线；发现漂移之后要不要重发，是人的决定。
     *
     * @param slug 站点标识
     * @return 不一致的原因（直接给人看）；一致时返回 {@code null}
     */
    public String missingArtifactReason(String slug) {
        Path dir = workspace.deploySiteDir(slug);
        if (!Files.isDirectory(dir)) {
            return "磁盘上没有发布产物目录：deploy/s/" + slug + "/";
        }
        if (!Files.isRegularFile(dir.resolve("index.html"))) {
            return "发布产物目录里没有 index.html：deploy/s/" + slug + "/index.html";
        }
        return null;
    }

    public String urlOf(String slug) {
        return "/s/" + slug + "/";
    }

    /** 某站点的部署历史，最新的在前 */
    public List<Deployment> history(String siteId) {
        if (siteId == null || siteId.isBlank()) {
            return List.of();
        }
        return deployments.selectList(new LambdaQueryWrapper<Deployment>()
                .eq(Deployment::getSiteId, siteId)
                .orderByDesc(Deployment::getCreatedAt)
                .orderByDesc(Deployment::getId));
    }

    /** 最近一条 LIVE 记录 */
    public Deployment findLatestLive(String siteId) {
        if (siteId == null || siteId.isBlank()) {
            return null;
        }
        return deployments.selectOne(new LambdaQueryWrapper<Deployment>()
                .eq(Deployment::getSiteId, siteId)
                .eq(Deployment::getStatus, DeployStatus.LIVE)
                .orderByDesc(Deployment::getCreatedAt)
                .orderByDesc(Deployment::getId)
                .last("LIMIT 1"));
    }

    /**
     * 按站点聚合部署记录：<b>一个站点一条</b>，最近上线的在前。
     *
     * <p>聚合规则（逐条见 {@link SiteDeploymentSummary}）：
     * <ul>
     *   <li>{@code latestVersion / latestStatus / files / bytes / lastDeployedAt}
     *       取该站点最新一条<b>非 REMOVED</b> 记录（"最近一次上线成没成"）；</li>
     *   <li>{@code deployCount} = 非 REMOVED 记录数（"一共上线过几次"）；</li>
     *   <li>REMOVED 不参与上面任何一项，但"只剩 REMOVED 行"的站点仍返回一条概况
     *       （最新字段全 {@code null}）—— 否则"发布过又取消公开"的站点会在列表里凭空消失。</li>
     * </ul>
     *
     * <p>排序也在这里做完（{@code lastDeployedAt} 倒序、没有的排最后、再按 siteId 兜底）：
     * 调用方拿到的顺序可以直接展示，不必再关心 {@code Instant} 与 ISO 字符串的比较差异。
     *
     * @param siteIds 只看这些站点的记录；空集合返回空列表
     */
    public List<SiteDeploymentSummary> summarize(Collection<String> siteIds) {
        if (siteIds == null || siteIds.isEmpty()) {
            return List.of();
        }
        List<Deployment> rows = deployments.selectList(new LambdaQueryWrapper<Deployment>()
                .in(Deployment::getSiteId, siteIds)
                .orderByDesc(Deployment::getCreatedAt)
                .orderByDesc(Deployment::getId));

        Map<String, List<Deployment>> bySite = new LinkedHashMap<>();
        for (Deployment row : rows) {
            bySite.computeIfAbsent(row.getSiteId(), key -> new ArrayList<>()).add(row);
        }

        List<SiteDeploymentSummary> summaries = new ArrayList<>(bySite.size());
        for (Map.Entry<String, List<Deployment>> entry : bySite.entrySet()) {
            Deployment latest = null;
            long deployCount = 0;
            // 已按时间倒序：第一条非 REMOVED 就是"最近一次上线"
            for (Deployment row : entry.getValue()) {
                if (row.getStatus() == DeployStatus.REMOVED) {
                    continue;
                }
                deployCount++;
                if (latest == null) {
                    latest = row;
                }
            }
            summaries.add(new SiteDeploymentSummary(
                    entry.getKey(),
                    latest == null ? null : latest.getVersion(),
                    latest == null ? null : latest.getStatus(),
                    latest == null ? 0 : latest.getFiles(),
                    latest == null ? 0L : latest.getBytes(),
                    deployCount,
                    latest == null ? null : latest.getCreatedAt()));
        }
        summaries.sort(Comparator
                .comparing(SiteDeploymentSummary::lastDeployedAt,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(SiteDeploymentSummary::siteId));
        return summaries;
    }

    /**
     * 有部署记录的站点数（按 {@code site_id} 去重，<b>不是</b>记录数）。
     *
     * <p>管理端概览的「部署站点」用它，口径与按站点聚合的列表完全一致：
     * 列表几行，这个数字就是几。
     *
     * @param siteIds 只看这些站点；空集合返回 0
     */
    public long countSites(Collection<String> siteIds) {
        if (siteIds == null || siteIds.isEmpty()) {
            return 0L;
        }
        return deployments.selectList(new LambdaQueryWrapper<Deployment>()
                .select(Deployment::getSiteId)
                .in(Deployment::getSiteId, siteIds)
                .groupBy(Deployment::getSiteId)).size();
    }

    /**
     * 按<b>站点</b>分页：一个站点一行，按最近一次真实上线时间倒序。
     *
     * <h3>为什么必须"先分页查站点，再取聚合"</h3>
     * 管理端的部署列表是<b>一个站点一行</b>（聚合规则见 {@link #summarize}），
     * 而记录表里一个站点有多行。若直接对 {@code deployments} 做行级分页，
     * {@code LIMIT 20} 拿到的可能是"同一个站点的 20 次上线"，
     * 一页只显示 1~2 个站点、翻页还会重复出现同一个站点。
     *
     * <p>所以分页的 SQL 自带 {@code GROUP BY site_id}：
     * <ul>
     *   <li>一页 {@code size} 行 = 一页 {@code size} 个站点；</li>
     *   <li>分页插件的 count 语句会把整条分组查询包成子查询
     *       （{@code SELECT COUNT(*) FROM (...GROUP BY site_id...) TOTAL}），
     *       所以 {@code total} 天然是<b>站点数</b>，不是记录数；</li>
     *   <li>本方法只吐<b>站点 id</b>（顺序已经是"最近上线在前"），
     *       调用方再对<b>这一页的 id</b> 调 {@link #summarize} 取版本/状态/次数 ——
     *       {@code IN} 里最多 {@code size} 个 id，聚合成本与页大小同阶，不随总站点数增长。</li>
     * </ul>
     *
     * @param siteIds 候选站点（调用方负责过滤掉已删除的站点）；空集合返回空页
     * @param query   页码 / 页大小（已归一化）
     */
    public PageResult<String> pageSiteIdsByLastDeploy(Collection<String> siteIds, PageQuery query) {
        if (siteIds == null || siteIds.isEmpty()) {
            return PageResult.empty(query);
        }
        Page<Deployment> page = deployments.selectPage(query.mybatisPage(),
                new QueryWrapper<Deployment>()
                        // 只取站点 id + 排序用的聚合列：这一页不需要记录明细
                        .select("site_id", LAST_LIVE_DEPLOY_AT + " AS last_deploy_at")
                        .in("site_id", siteIds)
                        .groupBy("site_id")
                        .orderByDesc("last_deploy_at")
                        .orderByAsc("site_id"));
        return query.result(page.getRecords().stream().map(Deployment::getSiteId).toList(),
                page.getTotal());
    }

    private Path stagingDir(String slug) {
        // 与目标同卷，rename 才是原子操作
        Path stagingRoot = workspace.deployRoot().getParent().resolve(".staging");
        return stagingRoot.resolve(slug + "-" + System.nanoTime());
    }
}
