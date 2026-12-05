package com.loom.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.ModelDef;
import com.loom.agent.model.ModelUsage;
import com.loom.agent.repository.ModelUsageMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.IdGen;
import com.loom.common.util.Timestamps;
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
 *   <li>额度值来自数据库设置项 {@code free-token-quota}（{@code app_settings} 表，默认 50 万），
 *       管理员在后台改完立刻生效。</li>
 * </ol>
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

    private final ModelUsageMapper usages;
    private final SettingsService settings;

    public ModelUsageService(ModelUsageMapper usages, SettingsService settings) {
        this.usages = usages;
        this.settings = settings;
    }

    // ------------------------------------------------------------ 额度

    /** 一个用户在某个模型上能用的免费 token 总额度 */
    public long quotaTokens() {
        return settings.longValue(AppSetting.FREE_TOKEN_QUOTA);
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
     * 平台模型对<b>其他</b>用户仍然照常计 50 万额度（他们用的是平台的 Key）。
     * 额度配成 0 表示"平台一个免费 token 都不给"。
     *
     * @param estimatedTokens 本次运行的预计用量；传 0 表示只判断"是否已经用完"
     * @throws BizException {@link ErrorCode#FREE_QUOTA_EXHAUSTED}
     */
    public void ensureQuota(String userId, ModelDef model, long estimatedTokens) {
        if (model == null || !model.isPlatform()) {
            return;
        }
        long quota = quotaTokens();
        if (quota < 0) {
            return;
        }
        if (ownsModel(userId, model)) {
            // 自己的模型（含自己出 Key 的平台模型）：花自己的钱，不拦
            return;
        }
        long used = tokensUsed(userId, model.getId());
        long estimated = Math.max(0, estimatedTokens);
        if (used + estimated > quota) {
            log.warn("[agent] 用户 {} 在平台模型 {} 上的免费额度已用尽（已用 {} / 额度 {}，本次预计 {}）",
                    userId, model.getId(), used, quota, estimated);
            throw new BizException(ErrorCode.FREE_QUOTA_EXHAUSTED,
                    "平台免费额度已用完（" + quota + " tokens），可以在设置页添加自己的模型");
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
     * @param models 该用户可见的模型（平台 + 自己的），由 {@code CatalogService} 给出
     */
    public List<AgentDtos.UsageView> viewsFor(String userId, List<ModelDef> models) {
        if (models == null || models.isEmpty()) {
            return List.of();
        }
        Map<String, Long> used = tokensUsedByModel(userId);
        long quota = quotaTokens();
        return models.stream()
                .map(model -> view(userId, model, used.getOrDefault(model.getId(), 0L), quota))
                .toList();
    }

    /**
     * 一个模型的用量视图。
     *
     * <p>{@code unlimited=true} 的三种情况与 {@link #ensureQuota} 保持一致：
     * 用户自建模型、模型归调用者本人（自己出 Key）、额度配成负数。
     */
    private AgentDtos.UsageView view(String userId, ModelDef model, long used, long quota) {
        if (!model.isPlatform() || quota < 0 || ownsModel(userId, model)) {
            // 自己出 Key、自己付费（或运维把额度配成负数 = 不限）：平台不设限
            return new AgentDtos.UsageView(model.getId(), model.getName(), used, null, null, true);
        }
        return new AgentDtos.UsageView(model.getId(), model.getName(), used,
                quota, Math.max(0L, quota - used), false);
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
