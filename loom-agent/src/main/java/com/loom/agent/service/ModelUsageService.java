package com.loom.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.ModelUsage;
import com.loom.agent.repository.ModelMapper;
import com.loom.agent.repository.ModelUsageMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.IdGen;
import com.loom.common.util.Timestamps;
import com.loom.user.model.User;
import com.loom.user.repository.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 平台免费 token 额度：记账、校验、查询。
 *
 * <h3>额度规则（就四条）</h3>
 * <ol>
 *   <li>额度与「用户 + 模型」绑定：账本的一行就是 {@code (user_id, model_id)}；</li>
 *   <li><b>校验</b>只针对 {@code category='system'} 的模型。用户自建模型自己出 Key、
 *       自己付费，平台不设限（用量照记，只是不拦）；</li>
 *   <li>平台模型的 {@code owner_id} 是<b>创建它/出这把 Key 的管理员</b>。他自己调用这个模型时
 *       等于"花自己的钱"，平台同样不拦 —— 否则管理员会被自己付过费的那把 Key 挡在门外；</li>
 *   <li>额度值优先取 {@code users.quota_limit}（管理员给这个用户设的专属额度，
 *       见 {@link #quotaOf}）；为 {@code NULL} 时回落到数据库设置项
 *       {@code free-token-quota}（{@code app_settings} 表，默认 50 万）。管理员改完立刻生效。</li>
 * </ol>
 *
 * <h3>★ 额度改的是「来源」，不是「口径」</h3>
 * 账本 {@code model_usage.tokens_used} 永远只存<b>累计已用</b>：
 * 它是只追加的事实记录，{@code 剩余 = 额度 - 已用} 随时推得出来，
 * 而且并发扣减就是一条 {@code UPDATE ... SET tokens_used = tokens_used + ?}。
 * 想"给某个用户加额度"就改 {@code users.quota_limit}（上限变高，剩余自然变多），
 * <b>不要</b>去改账本里的数字：那会同时丢掉消耗历史与原子性。
 *
 * <h3>执行前校验 / 执行后记账</h3>
 * {@link #ensureQuota} 在<b>调用模型之前</b>跑：已用 + 本次预计超过额度就直接抛
 * {@link ErrorCode#FREE_QUOTA_EXHAUSTED}，一个文件都不会写。
 * 真正的用量在模型返回后用 {@link #addTokens} 原子累加 —— 上游的 usage 才是真的，
 * 预估只用于"够不够跑这一次"的判断。
 */
@Service
public class ModelUsageService {

    private static final Logger log = LoggerFactory.getLogger(ModelUsageService.class);

    /**
     * 一个用户此刻的<b>有效额度</b>。
     *
     * @param limit  额度值（token 数）；负数 = 不限（只有全局默认可能是负数，见 {@link #quotaOf}）
     * @param source {@link AgentDtos.UsageView#QUOTA_SOURCE_USER} /
     *               {@link AgentDtos.UsageView#QUOTA_SOURCE_GLOBAL}
     */
    public record Quota(long limit, String source) {
    }

    private final ModelUsageMapper usages;
    private final SettingsService settings;
    /** 只读 {@code users.quota_limit}：额度来源优先看它，没有才回落到全局默认 */
    private final UserMapper users;
    /** 「这个用户已经用掉多少」的下限校验要知道哪些模型算平台模型 */
    private final ModelMapper models;

    public ModelUsageService(
            ModelUsageMapper usages, SettingsService settings, UserMapper users, ModelMapper models
    ) {
        this.usages = usages;
        this.settings = settings;
        this.users = users;
        this.models = models;
    }

    // ------------------------------------------------------------ 额度

    /**
     * 全平台默认额度（{@code app_settings.free-token-quota}）。
     *
     * <p>它只是<b>兜底</b>：某个用户在 {@code users.quota_limit} 上没值时才用它。
     * 配成负数表示"全平台不限"（运维开关），{@link #ensureQuota} 与视图都照此处理。
     */
    public long quotaTokens() {
        return settings.longValue(AppSetting.FREE_TOKEN_QUOTA);
    }

    /**
     * 这个用户此刻的<b>有效额度</b>与它的来源。
     *
     * <h3>取值链（就两级，没有第三级）</h3>
     * <pre>
     *   users.quota_limit != NULL  →  用它                      （source = user）
     *   否则                        →  app_settings.free-token-quota（source = global）
     * </pre>
     * 这就是"管理员能给单个用户加额度"的全部实现：**额度是每个用户可覆盖的一个数**，
     * 而不是又一套扣减账本。
     *
     * <p>只有全局默认可能是负数（运维把额度关掉）；{@code users.quota_limit} 由管理端
     * 校验在 {@code 0..100_000_000}，写不进负数 —— 所以"负数 = 不限"只对全局成立。
     *
     * <p>用户不存在（例如测试里的假 id、或刚被删掉的账号）时按全局默认处理：
     * 额度校验不该因为一次 {@code selectById} 落空就把人拦住。
     */
    public Quota quotaOf(String userId) {
        if (isBlank(userId)) {
            return quotaOfNullRow();
        }
        return quotaOf(users.selectById(userId));
    }

    /**
     * 同上，但调用方<b>手里已经有用户行</b>（管理端分页列表就是这种情况）。
     *
     * <p>为什么要有这个重载：{@link #quotaOf(String)} 每调一次就是一条
     * {@code SELECT ... FROM users WHERE id = ?}，在"一页 100 个用户"的列表里
     * 逐行调用就是 100 次多余的查询 —— 而那些行本来就摆在内存里。
     * 取值链仍然只有<b>一份</b>实现（就在下面几行），不会被复制成两套口径。
     */
    public Quota quotaOf(User user) {
        if (user != null && user.getQuotaLimit() != null) {
            return new Quota(user.getQuotaLimit(), AgentDtos.UsageView.QUOTA_SOURCE_USER);
        }
        return quotaOfNullRow();
    }

    /** 没有专属额度可读时的那一级：全局默认 */
    private Quota quotaOfNullRow() {
        return new Quota(quotaTokens(), AgentDtos.UsageView.QUOTA_SOURCE_GLOBAL);
    }

    /**
     * 该用户在<b>平台模型</b>上的最大已用量（token）。
     *
     * <h3>管理员设额度时的下限</h3>
     * 额度是"每个平台模型一份"，所以判据是<b>单个模型的最大值</b>而不是总和：
     * 只要有一个模型已经用超了，把额度设到那个数以下就等于"一保存就超限"，
     * 界面上会立刻出现「已用 800,000 / 额度 500,000」这种自相矛盾的状态。
     * 与其造出来，不如当场拒绝并把真实数字告诉管理员。
     *
     * <p>只算 {@code category='system'} 的模型：用户自建模型的用量不受平台额度约束，
     * 把它算进来会让"这个用户的额度不能低于 N" 里的 N 变成一个跟他无关的数。
     */
    public long maxPlatformTokensUsed(String userId) {
        if (isBlank(userId)) {
            return 0L;
        }
        List<String> platformIds = models.selectList(new LambdaQueryWrapper<ModelDef>()
                        .select(ModelDef::getId)
                        .eq(ModelDef::getCategory, ModelDef.CATEGORY_SYSTEM))
                .stream()
                .map(ModelDef::getId)
                .filter(id -> !isBlank(id))
                .toList();
        if (platformIds.isEmpty()) {
            return 0L;
        }
        long max = 0L;
        for (ModelUsage row : usages.selectList(new LambdaQueryWrapper<ModelUsage>()
                .eq(ModelUsage::getUserId, userId)
                .in(ModelUsage::getModelId, platformIds))) {
            max = Math.max(max, orZero(row.getTokensUsed()));
        }
        return max;
    }

    /**
     * 执行前检查：{@code 已用 + 预计} 超过额度就拒绝。
     *
     * <p>三种情况不设限（{@code unlimited}）：
     * <ul>
     *   <li>用户自建模型 —— 他自己出 Key、自己付费；</li>
     *   <li>模型归调用者本人所有 —— 平台模型的 {@code owner_id} 就是出这把 Key 的管理员，
     *       他的用量是他自己付的钱，平台不该拦；</li>
     *   <li>额度配成负数 —— 运维开关，等于"全平台不限"。</li>
     * </ul>
     * 额度本身取 {@link #quotaOf}（专属额度优先，否则全局默认）。负数只可能来自全局默认：
     * 管理员写不进"某个用户额度为负"，所以 {@code users.quota_limit} 一旦有值，
     * 这个用户就不受运维开关保护 —— 他拿到的是一个具体的数字。
     * 额度配成 0 表示"这个用户一个免费 token 都不给"。
     *
     * @param estimatedTokens 本次运行的预计用量；传 0 表示只判断"是否已经用完"
     * @throws BizException {@link ErrorCode#FREE_QUOTA_EXHAUSTED}
     */
    public void ensureQuota(String userId, ModelDef model, long estimatedTokens) {
        if (model == null || !model.isPlatform()) {
            return;
        }
        Quota quota = quotaOf(userId);
        if (quota.limit() < 0) {
            return;
        }
        if (ownsModel(userId, model)) {
            // 自己的模型（含自己出 Key 的平台模型）：花自己的钱，不拦
            return;
        }
        long used = tokensUsed(userId, model.getId());
        long estimated = Math.max(0, estimatedTokens);
        if (used + estimated > quota.limit()) {
            log.warn("[agent] 用户 {} 在平台模型 {} 上的免费额度已用尽"
                            + "（已用 {} / 额度 {}（{}），本次预计 {}）",
                    userId, model.getId(), used, quota.limit(), quota.source(), estimated);
            throw new BizException(ErrorCode.FREE_QUOTA_EXHAUSTED,
                    "平台免费额度已用完（" + quota.limit() + " tokens），可以在设置页添加自己的模型");
        }
    }

    /**
     * 这个模型是不是调用者自己的（{@code models.owner_id == userId}）。
     *
     * <p>平台模型的 owner 就是创建它的管理员 —— 也就是说这把 Key 是他自己的，
     * 他用自己的 Key 不该被平台额度拦住。其他用户仍按平台额度计。
     */
    static boolean ownsModel(String userId, ModelDef model) {
        return model != null
                && !isBlank(userId)
                && userId.equals(model.getOwnerId());
    }

    /** 已用 token；没有账本行 = 0 */
    public long tokensUsed(String userId, String modelId) {
        if (isBlank(userId) || isBlank(modelId)) {
            return 0L;
        }
        ModelUsage row = usages.selectOne(new LambdaQueryWrapper<ModelUsage>()
                .eq(ModelUsage::getUserId, userId)
                .eq(ModelUsage::getModelId, modelId)
                .last("LIMIT 1"));
        return row == null ? 0L : orZero(row.getTokensUsed());
    }

    // ------------------------------------------------------------ 记账

    /**
     * 累加真实用量。
     *
     * <p>只有一条 {@code UPDATE ... SET tokens_used = tokens_used + ?}：并发下不会丢计数。
     * 账本行不存在时插入一行；并发插入撞唯一键 {@code uk_model_usage_user_model}
     * 时退回再更新一次（这一行已经被别人建好了）。
     *
     * @param tokens 本次消耗的 token（上游 usage）；{@code <= 0} 直接忽略
     */
    public void addTokens(String userId, String modelId, long tokens) {
        if (isBlank(userId) || isBlank(modelId) || tokens <= 0) {
            return;
        }
        if (increment(userId, modelId, tokens) > 0) {
            return;
        }
        ModelUsage row = new ModelUsage();
        row.setId(IdGen.of("usage"));
        row.setUserId(userId);
        row.setModelId(modelId);
        row.setTokensUsed(tokens);
        row.setLastUsedAt(Timestamps.now());
        row.setCreatedAt(Timestamps.now());
        row.setUpdatedAt(Timestamps.now());
        try {
            usages.insert(row);
        } catch (DuplicateKeyException e) {
            // 并发下另一个线程刚建好这一行：回到原子自增，不要覆盖别人的计数
            increment(userId, modelId, tokens);
        }
        log.info("[agent] 模型用量 +{}（user={}, model={}）", tokens, userId, modelId);
    }

    /**
     * 原子自增。{@code tokens} 是 {@code long}，拼进 SQL 不引入注入面；
     * 时间戳走实体补丁，交给 {@code InstantTypeHandler} 落库。
     *
     * @return 受影响行数（0 表示账本行还不存在）
     */
    private int increment(String userId, String modelId, long tokens) {
        Instant now = Timestamps.now();
        // 补丁只填两个时间列：ModelUsage 没有字段默认值，不会误改 created_at
        ModelUsage patch = new ModelUsage();
        patch.setLastUsedAt(now);
        patch.setUpdatedAt(now);
        return usages.update(patch, new LambdaUpdateWrapper<ModelUsage>()
                .eq(ModelUsage::getUserId, userId)
                .eq(ModelUsage::getModelId, modelId)
                .setSql("tokens_used = tokens_used + " + tokens));
    }

    // ------------------------------------------------------------ 查询

    /**
     * 当前用户在所有可见模型上的用量视图。
     *
     * <p>入参是<b>该用户可见的全部模型</b>（平台 + 自己的），所以平台模型
     * <b>即使一次都没跑过也会有一行</b>（{@code tokensUsed=0}）——
     * 否则"平台还有 50 万免费额度"这件事在界面上永远看不见。
     *
     * <p>额度只查一次（{@link #quotaOf}）：同一个用户的所有平台模型共用同一份有效额度，
     * 逐行去查 {@code users} 只是把同一条记录读 N 遍。
     *
     * @param models 该用户可见的模型（平台 + 自己的），由 {@code CatalogService} 给出
     */
    public List<AgentDtos.UsageView> viewsFor(String userId, List<ModelDef> models) {
        if (models == null || models.isEmpty()) {
            return List.of();
        }
        Map<String, Long> used = tokensUsedByModel(userId);
        Quota quota = quotaOf(userId);
        return models.stream()
                .map(model -> view(userId, model, used.getOrDefault(model.getId(), 0L), quota))
                .toList();
    }

    /**
     * 一个模型的用量视图。
     *
     * <h3>★ 归属看 {@code category}，不看 {@code unlimited}</h3>
     * {@code unlimited=true} 有四种来源，{@code unlimitedReason} 说明了是哪一种 ——
     * 它<b>不等于</b>"这是我的模型"：
     * <table border="1">
     *   <caption>四种组合</caption>
     *   <tr><th>category</th><th>owner</th><th>unlimited</th><th>reason</th><th>额度</th></tr>
     *   <tr><td>user</td><td>我</td><td>true</td><td>user_model</td><td>null</td></tr>
     *   <tr><td>system</td><td>我</td><td>true</td><td>model_owner</td><td><b>照常回填</b></td></tr>
     *   <tr><td>system</td><td>别人</td><td>false</td><td>null</td><td>照常回填</td></tr>
     *   <tr><td>system</td><td>别人，但额度配成负数</td><td>true</td><td>byok</td><td>null</td></tr>
     * </table>
     *
     * <p>第二行是缺陷 2 的修复点：平台模型的所有者是管理员时，
     * 以前返回 {@code quotaTokens=null}，前端只能按"不限额度"把它标成"我的"，
     * 于是平台那 50 万免费额度在界面上完全消失。现在额度<b>照常回填</b>，
     * 界面按 {@code category} 把它放进「平台模型」区，再按 {@code unlimited}
     * 只把进度条藏起来。
     *
     * <p>{@code hasApiKey} 原样带出来：平台模型没配 Key 时它只能用来看，
     * 一跑就报 {@code 60001}，设置页要能提前说清楚。
     *
     * <p>{@code quotaSource} 跟着额度数字一起出去：{@code user} = 这个数是管理员
     * 单独给<b>他</b>设的（{@code users.quota_limit}），{@code global} = 全平台默认值。
     * 没有数字可显示的那几行（自建模型 / 运维关掉额度）为 {@code null}。
     */
    private AgentDtos.UsageView view(
            String userId, ModelDef model, long used, Quota quota
    ) {
        String category = model.isPlatform()
                ? ModelDef.CATEGORY_SYSTEM : ModelDef.CATEGORY_USER;
        boolean hasApiKey = model.hasApiKey();
        long remaining = Math.max(0L, quota.limit() - used);

        if (!model.isPlatform()) {
            // 自建模型：自己出 Key、自己付费，平台没有"额度"这回事
            return new AgentDtos.UsageView(model.getId(), model.getName(), category,
                    hasApiKey, used, null, null, true, AgentDtos.UsageView.REASON_USER_MODEL, null);
        }
        if (quota.limit() < 0) {
            // 运维把额度关掉了（负数 = 全平台不限），平台模型上也没有具体数字可显示
            return new AgentDtos.UsageView(model.getId(), model.getName(), category,
                    hasApiKey, used, null, null, true, AgentDtos.UsageView.REASON_BYOK, null);
        }
        if (ownsModel(userId, model)) {
            // 平台模型的 Key 是调用者自己出的：不限额，但额度仍要显示出来
            // （"系统模型 · 你是所有者，不限额" —— 而不是把它标成"我的模型"）
            return new AgentDtos.UsageView(model.getId(), model.getName(), category,
                    hasApiKey, used, quota.limit(), remaining, true,
                    AgentDtos.UsageView.REASON_MODEL_OWNER, quota.source());
        }
        return new AgentDtos.UsageView(model.getId(), model.getName(), category,
                hasApiKey, used, quota.limit(), remaining, false, null, quota.source());
    }

    /** 一次把该用户的全部账本读出来，避免按模型 N 次查询 */
    private Map<String, Long> tokensUsedByModel(String userId) {
        Map<String, Long> result = new HashMap<>();
        if (isBlank(userId)) {
            return result;
        }
        for (ModelUsage row : usages.selectList(
                new LambdaQueryWrapper<ModelUsage>().eq(ModelUsage::getUserId, userId))) {
            result.merge(row.getModelId(), orZero(row.getTokensUsed()), Long::sum);
        }
        return result;
    }

    private static long orZero(Long value) {
        return value == null ? 0L : value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
