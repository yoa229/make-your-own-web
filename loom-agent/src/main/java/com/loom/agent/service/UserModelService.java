package com.loom.agent.service;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.dto.UserModelDtos;
import com.loom.agent.model.ModelDef;
import com.loom.agent.repository.ModelMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.util.SlugUtil;
import com.loom.common.util.Timestamps;
import com.loom.user.crypto.KeyCipher;
import com.loom.user.model.Provider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 「我的模型」：用户自建模型的增删改查。
 *
 * <p>用户模型与平台模型是<b>同一种东西</b>，落在同一张 {@code models} 表，
 * 区别是 {@code category='user'} 且 {@code owner_id = 当前用户}
 * （平台模型是 {@code category='system'}，{@code owner_id} 记管理员）。
 * 所以这里的每个方法都先把 owner 写死，不存在"改到别人模型"的入口，
 * 也不会摸到平台模型。
 *
 * <h3>Key 的铁律</h3>
 * 明文只在 {@link #create} / {@link #update} 的入参里出现，落库前立刻用
 * {@link KeyCipher} 加密；对外只返回 {@link AgentDtos.ModelView}，
 * 里面只有一个 {@code hasApiKey} 布尔值。<b>明文与密文都不回显、不进日志。</b>
 */
@Service
public class UserModelService {

    private static final Logger log = LoggerFactory.getLogger(UserModelService.class);

    /** 模型标识：小写字母或数字开头，其后可含 {@code . _ -}，最长 64 字符 */
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");

    /** 中文名生成不了 slug 时的兜底标识 */
    private static final String ID_FALLBACK = "model";

    private final ModelMapper models;
    private final CatalogService catalog;
    private final SessionService sessions;
    private final KeyCipher cipher;

    public UserModelService(
            ModelMapper models, CatalogService catalog, SessionService sessions, KeyCipher cipher
    ) {
        this.models = models;
        this.catalog = catalog;
        this.sessions = sessions;
        this.cipher = cipher;
    }

    // ------------------------------------------------------------ 读

    /** 当前用户自建的模型（含停用的，他自己要能改回来） */
    public List<AgentDtos.ModelView> list(String userId) {
        return catalog.ownModels(userId).stream().map(AgentDtos.ModelView::of).toList();
    }

    // ------------------------------------------------------------ 写

    public AgentDtos.ModelView create(String userId, UserModelDtos.CreateModelRequest body) {
        String id = isBlank(body.id())
                ? allocateId(body.name())
                : requireAvailableId(body.id());

        ModelDef model = new ModelDef();
        model.setId(id);
        model.setOwnerId(userId);
        // 用户自建模型：category='user'，只有主人可见，不受平台免费额度限制
        model.setCategory(ModelDef.CATEGORY_USER);
        model.setName(requireText(body.name(), "名称"));
        // 站内标识与"发给厂商的 model 参数"是两件事：留空则回退到 id
        model.setUpstreamModel(UpstreamModels.normalize(body.upstreamModel(), "模型"));
        model.setProvider(normalizeProvider(body.provider()));
        model.setProtocols(Protocols.normalizeAll(body.protocols(), "模型"));
        model.setBaseUrl(requireBaseUrl(body.baseUrl()));
        model.setApiKeyCipher(cipher.encrypt(requireText(body.apiKey(), "API Key")));
        model.setContextWindow(normalizeTokens(body.contextWindow(), "上下文窗口"));
        model.setMaxOutputTokens(normalizeTokens(body.maxOutputTokens(), "最大输出 token 数"));
        model.setSupportsVision(Boolean.TRUE.equals(body.supportsVision()));
        model.setNote(blankToNull(body.note()));
        model.setEnabled(true);
        model.setSortOrder(catalog.nextModelSortOrder());

        models.insert(model);

        // 只记录元信息，绝不记录 Key。
        // 显示名与上游模型名一起打：排错时一眼能看出"发给厂商的到底是哪个 model"
        log.info("[agent] 用户 {} 新建模型 {}（名称={}，上游模型名={}，协议={}，base_url={}）",
                userId, model.getId(), model.getName(), model.effectiveUpstreamModel(),
                label(model.getProtocols()), model.getBaseUrl());
        return AgentDtos.ModelView.of(model);
    }

    public AgentDtos.ModelView update(String userId, String modelId, UserModelDtos.UpdateModelRequest body) {
        ModelDef model = requireOwned(userId, modelId);

        if (body.name() != null) {
            model.setName(requireText(body.name(), "名称"));
        }
        // null = 不改；空串 = 清空（回到"用 id"）。与 apiKey 的"空串=不改"刻意不同
        if (body.upstreamModel() != null) {
            model.setUpstreamModel(UpstreamModels.normalize(body.upstreamModel(), "模型"));
        }
        if (body.protocols() != null) {
            model.setProtocols(Protocols.normalizeAll(body.protocols(), "模型"));
        }
        if (body.baseUrl() != null) {
            model.setBaseUrl(requireBaseUrl(body.baseUrl()));
        }
        // 空串 = 不改，避免"没带 Key 的局部更新"把已存的 Key 清掉
        if (body.apiKey() != null && !body.apiKey().isBlank()) {
            model.setApiKeyCipher(cipher.encrypt(body.apiKey().trim()));
        }
        if (body.provider() != null) {
            model.setProvider(normalizeProvider(body.provider()));
        }
        if (body.contextWindow() != null) {
            model.setContextWindow(normalizeTokens(body.contextWindow(), "上下文窗口"));
        }
        if (body.maxOutputTokens() != null) {
            model.setMaxOutputTokens(normalizeTokens(body.maxOutputTokens(), "最大输出 token 数"));
        }
        if (body.supportsVision() != null) {
            model.setSupportsVision(body.supportsVision());
        }
        if (body.note() != null) {
            model.setNote(blankToNull(body.note()));
        }
        if (body.enabled() != null) {
            model.setEnabled(body.enabled());
        }
        model.setUpdatedAt(Timestamps.now());

        models.updateById(model);
        log.info("[agent] 用户 {} 修改模型 {}", userId, model.getId());
        return AgentDtos.ModelView.of(model);
    }

    /**
     * 删除用户模型。被会话引用时默认拒绝（409），{@code force=true} 强制删除 ——
     * 留下的悬空引用由下次启动的 {@code SessionCatalogMigration} 改派。
     */
    public void delete(String userId, String modelId, boolean force) {
        ModelDef model = requireOwned(userId, modelId);
        long used = sessions.countByModel(model.getId());
        if (used > 0 && !force) {
            throw new BizException(ErrorCode.CATALOG_IN_USE,
                    "模型「" + model.getName() + "」还被 " + used + " 个会话引用，删除后这些会话将失效；"
                            + "确认要删请带上 force=true");
        }
        models.deleteById(model.getId());
        log.info("[agent] 用户 {} 删除模型 {}{}", userId, model.getId(),
                used > 0 ? "（被 " + used + " 个会话引用，已强制删除）" : "");
    }

    // ------------------------------------------------------------ 校验

    /**
     * 只能改 / 删<b>自己建的</b>模型。
     * <p>平台模型的 {@code owner_id} 是管理员，所以必须同时校验 {@code category='user'}：
     * 只看 {@code owner_id} 的话，管理员会在"我的模型"里看到并删掉平台模型。
     */
    private ModelDef requireOwned(String userId, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            throw new BizException(ErrorCode.MODEL_UNKNOWN, "这个模型不存在");
        }
        catalog.seedMissing();
        ModelDef model = models.selectById(modelId);
        if (model == null || model.isPlatform() || !Objects.equals(model.getOwnerId(), userId)) {
            // 别人的模型与不存在的模型给同一个错误，不暴露存在性
            throw new BizException(ErrorCode.MODEL_UNKNOWN, "这个模型不存在");
        }
        return model;
    }

    /** 标识全局唯一：{@code models.id} 是全表主键 */
    private String requireAvailableId(String rawId) {
        String id = rawId == null ? null : rawId.trim();
        if (id == null || !ID_PATTERN.matcher(id).matches()) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "模型标识只能用小写字母、数字和 . _ -，以字母或数字开头，最长 64 字符，"
                            + "收到的是「" + (rawId == null ? "" : rawId) + "」");
        }
        if (modelExists(id)) {
            throw new BizException(ErrorCode.CATALOG_ID_TAKEN,
                    "模型标识「" + id + "」已被占用（模型标识是全局唯一的），请换一个");
        }
        return id;
    }

    /** 不传 id 时按名称生成：slug 化 + 冲突追加序号 */
    private String allocateId(String name) {
        String base = SlugUtil.base(name);
        if (SlugUtil.FALLBACK.equals(base)) {
            base = ID_FALLBACK;
        }
        String candidate = base;
        int suffix = 2;
        while (modelExists(candidate)) {
            candidate = base + "-" + suffix;
            suffix++;
        }
        return candidate;
    }

    private boolean modelExists(String id) {
        catalog.seedMissing();
        return models.selectById(id) != null;
    }

    /** 供应商：可不填；填了必须是 Provider 枚举名，统一存大写 */
    static String normalizeProvider(String raw) {
        String provider = raw == null ? null : raw.trim().toUpperCase(Locale.ROOT);
        if (provider == null || provider.isEmpty()) {
            return null;
        }
        for (Provider candidate : Provider.values()) {
            if (candidate.name().equals(provider)) {
                return provider;
            }
        }
        throw new BizException(ErrorCode.PARAM_INVALID,
                "供应商只能是 " + providerNames() + "，收到的是「" + raw + "」");
    }

    private static String providerNames() {
        List<String> names = new ArrayList<>();
        for (Provider provider : Provider.values()) {
            names.add(provider.name());
        }
        return String.join(" / ", names);
    }

    /** Base URL 必须是 http(s) 绝对地址；末尾斜杠去掉，拼接时不会出现双斜杠 */
    private static String requireBaseUrl(String raw) {
        String url = requireText(raw, "Base URL");
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "Base URL 必须以 http:// 或 https:// 开头，收到的是「" + url + "」");
        }
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    /** token 数：null 表示未填写，0 表示清空，负数直接拒绝 */
    private static Integer normalizeTokens(Integer value, String what) {
        if (value == null) {
            return null;
        }
        if (value < 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, what + "必须是正整数，0 表示清空");
        }
        return value == 0 ? null : value;
    }

    private static String requireText(String raw, String what) {
        String text = raw == null ? null : raw.trim();
        if (text == null || text.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, what + "不能为空");
        }
        return text;
    }

    private static String blankToNull(String value) {
        return isBlank(value) ? null : value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String label(List<String> protocols) {
        return protocols == null || protocols.isEmpty() ? "—" : String.join("/", protocols);
    }
}
