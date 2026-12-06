package com.loom.admin.service;

import com.loom.admin.dto.AdminDtos;
import com.loom.admin.dto.CatalogAdminDtos;
import com.loom.admin.model.AdminAuditLog;
import com.loom.admin.repository.AuditLogMapper;
import com.loom.agent.dto.AgentDtos;
import com.loom.agent.adapter.HarnessCommand;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ModelDef;
import com.loom.agent.service.CatalogService;
import com.loom.agent.service.Protocols;
import com.loom.agent.service.SessionService;
import com.loom.agent.service.UpstreamModels;
import com.loom.agent.repository.EngineMapper;
import com.loom.agent.repository.ModelMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.util.IdGen;
import com.loom.common.util.SlugUtil;
import com.loom.user.crypto.KeyCipher;
import com.loom.user.model.Provider;
import com.loom.user.model.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * 引擎 / 模型目录的管理动作。
 *
 * <p>目录（{@code engines}、{@code models} 两张表）是<b>管理员可编辑的数据</b>：
 * 代码里的种子只在读取时补缺（{@code CatalogService.seedMissing}），不会覆盖这里改出来的结果。
 *
 * <h3>变更后果由谁收拾</h3>
 * 改协议 / 改供应商可能让"原本兼容的组合"变得不兼容。这种情况<b>允许保存</b> ——
 * 拦下来只会让管理员没法修数据。这里只统计受影响的会话数并打 WARN，
 * 真正的会话改派交给下一次启动的 {@code SessionCatalogMigration} 自愈。
 *
 * <p>与 {@link AdminService} 一样，每个写操作都会落一条审计记录（{@link AuditLogMapper}）。
 */
@Service
public class AdminCatalogService {

    private static final Logger log = LoggerFactory.getLogger(AdminCatalogService.class);

    /** 目录标识：小写字母或数字开头，其后可含 {@code . _ -}，最长 64 字符 */
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");

    private static final String TARGET_ENGINE = "ENGINE";
    private static final String TARGET_MODEL = "MODEL";

    /** 中文名没有 ASCII 字符时 SlugUtil 会兜底成 "site"，拿它当引擎标识不合适 */
    private static final String ENGINE_FALLBACK_ID = "engine";

    private final EngineMapper engines;
    private final ModelMapper models;
    private final SessionService sessions;
    private final CatalogService catalog;
    private final AuditLogMapper audit;
    private final KeyCipher cipher;

    public AdminCatalogService(
            EngineMapper engines,
            ModelMapper models,
            SessionService sessions,
            CatalogService catalog,
            AuditLogMapper audit,
            KeyCipher cipher
    ) {
        this.engines = engines;
        this.models = models;
        this.sessions = sessions;
        this.catalog = catalog;
        this.audit = audit;
        this.cipher = cipher;
    }

    // ------------------------------------------------------------ 查询

    /**
     * 整份目录，<b>含停用项</b> —— 管理端要能看见并改回来。
     *
     * <p>引擎的 {@code models} 是按协议推导出来的兼容模型 id（这里连停用的模型一起算，
     * 管理员才知道"协议改回去还能用哪些"）。
     */
    public CatalogAdminDtos.CatalogView overview() {
        List<ModelDef> allModels = catalog.allModels();
        List<CatalogAdminDtos.AdminEngineView> engineViews = catalog.allAgents().stream()
                .map(engine -> CatalogAdminDtos.AdminEngineView.of(engine, compatibleModelIds(engine, allModels)))
                .toList();
        List<AgentDtos.ModelView> modelViews = allModels.stream()
                .map(AgentDtos.ModelView::of)
                .toList();
        return new CatalogAdminDtos.CatalogView(engineViews, modelViews, CatalogService.PROTOCOLS);
    }

    // ------------------------------------------------------------ 引擎

    public CatalogAdminDtos.AdminEngineView createEngine(User actor, CatalogAdminDtos.EngineCreateRequest body) {
        String id = isBlank(body.id())
                ? allocateEngineId(body.name())
                : requireAvailableId(body.id(), "引擎", this::engineExists);

        AgentDef engine = new AgentDef();
        engine.setId(id);
        engine.setName(requireText(body.name(), "名称"));
        engine.setVendor(blankToNull(body.vendor()));
        engine.setVersion(blankToNull(body.version()));
        engine.setDescription(blankToNull(body.description()));
        engine.setAccent(isBlank(body.accent()) ? engine.getAccent() : body.accent().trim());
        engine.setProtocols(normalizeProtocols(body.protocols()));
        engine.setCapabilities(normalizeTags(body.capabilities()));
        String kind = normalizeKind(body.kind());
        String command = normalizeCommand(kind, body.command());
        engine.setKind(kind);
        engine.setCommand(command);
        engine.setEnabled(body.enabled() == null || body.enabled());
        engine.setSortOrder(catalog.nextEngineSortOrder());

        engines.insert(engine);

        String reason = "新建引擎：类型=" + kind
                + (command == null ? "" : "（命令=" + command + "）")
                + "；提供方=" + label(engine.getVendor())
                + "；协议=" + label(engine.getProtocols())
                + "；能力=" + label(engine.getCapabilities())
                + "；启用=" + label(engine.isEnabled());
        record(actor, AdminAuditLog.ACTION_CREATE_ENGINE, TARGET_ENGINE, engine.getId(), engine.getName(), reason);
        log.info("[admin] {} 新建引擎 {}（{}）", actor.getNickname(), engine.getId(), reason);

        return CatalogAdminDtos.AdminEngineView.of(engine, compatibleModelIds(engine));
    }

    public CatalogAdminDtos.AdminEngineView updateEngine(
            User actor, String id, CatalogAdminDtos.EngineUpdateRequest body
    ) {
        AgentDef engine = requireEngine(id);
        List<String> changes = new ArrayList<>();
        boolean wasEnabled = engine.isEnabled();
        List<String> oldProtocols = engine.getProtocols() == null
                ? List.of() : List.copyOf(engine.getProtocols());

        if (body.name() != null) {
            String name = requireText(body.name(), "名称");
            note(changes, "name", engine.getName(), name);
            engine.setName(name);
        }
        if (body.vendor() != null) {
            String vendor = blankToNull(body.vendor());
            note(changes, "vendor", engine.getVendor(), vendor);
            engine.setVendor(vendor);
        }
        if (body.version() != null) {
            String version = blankToNull(body.version());
            note(changes, "version", engine.getVersion(), version);
            engine.setVersion(version);
        }
        if (body.description() != null) {
            String description = blankToNull(body.description());
            note(changes, "description", engine.getDescription(), description);
            engine.setDescription(description);
        }
        if (body.accent() != null) {
            String accent = isBlank(body.accent()) ? engine.getAccent() : body.accent().trim();
            note(changes, "accent", engine.getAccent(), accent);
            engine.setAccent(accent);
        }
        if (body.protocols() != null) {
            List<String> protocols = normalizeProtocols(body.protocols(), "引擎");
            note(changes, "protocols", oldProtocols, protocols);
            engine.setProtocols(protocols);
        }
        if (body.capabilities() != null) {
            List<String> capabilities = normalizeTags(body.capabilities());
            note(changes, "capabilities", engine.getCapabilities(), capabilities);
            engine.setCapabilities(capabilities);
        }
        if (body.enabled() != null) {
            note(changes, "enabled", engine.isEnabled(), body.enabled());
            engine.setEnabled(body.enabled());
        }
        // kind / command 要一起算：只改 kind 不传 command，也可能变成不合法（cli 必须有命令）
        String nextKind = body.kind() == null ? normalizeKind(engine.getKind()) : normalizeKind(body.kind());
        String nextCommand = body.command() == null
                ? engine.getCommand()
                : normalizeCommand(nextKind, body.command());
        nextCommand = normalizeCommand(nextKind, nextCommand);
        if (!Objects.equals(engine.getKind(), nextKind)) {
            note(changes, "kind", engine.getKind(), nextKind);
            engine.setKind(nextKind);
        }
        if (!Objects.equals(engine.getCommand(), nextCommand)) {
            note(changes, "command", engine.getCommand(), nextCommand);
            engine.setCommand(nextCommand);
        }

        engines.updateById(engine);

        if (!Objects.equals(oldProtocols, engine.getProtocols())) {
            warnBrokenSessions(engine);
        }
        if (wasEnabled && !engine.isEnabled()) {
            long used = sessionsUsingEngine(engine.getId());
            if (used > 0) {
                log.warn("[admin] 引擎 {} 已停用，仍有 {} 个会话引用它；会话不会被删除，"
                        + "下次启动由 SessionCatalogMigration 切到可用引擎", engine.getId(), used);
            }
        }

        String reason = changes.isEmpty() ? "修改引擎：无字段变更" : String.join("；", changes);
        record(actor, AdminAuditLog.ACTION_UPDATE_ENGINE, TARGET_ENGINE, engine.getId(), engine.getName(), reason);
        log.info("[admin] {} 修改引擎 {}：{}", actor.getNickname(), engine.getId(), reason);

        return CatalogAdminDtos.AdminEngineView.of(engine, compatibleModelIds(engine));
    }

    /**
     * 删除引擎。被会话引用时默认拒绝（409），{@code force=true} 强制删除 ——
     * 留下的悬空引用由下次启动的 {@code SessionCatalogMigration} 改派。
     */
    public AdminDtos.ActionResultView deleteEngine(User actor, String id, boolean force) {
        AgentDef engine = requireEngine(id);
        long used = sessionsUsingEngine(engine.getId());
        guardInUse(used, force, "引擎", engine.getName());

        engines.deleteById(engine.getId());

        String reason = "删除引擎：" + (used > 0
                ? "被 " + used + " 个会话引用，已强制删除，下次启动自动改派" : "无会话引用");
        record(actor, AdminAuditLog.ACTION_DELETE_ENGINE, TARGET_ENGINE, engine.getId(), engine.getName(), reason);
        log.info("[admin] {} 删除引擎 {}：{}", actor.getNickname(), engine.getId(), reason);
        if (used > 0) {
            log.warn("[admin] 引擎 {} 被强制删除，{} 个会话将在下次启动被改派到其他引擎",
                    engine.getId(), used);
        }
        return new AdminDtos.ActionResultView(true, "已删除引擎「" + engine.getName() + "」");
    }

    // ------------------------------------------------------------ 模型

    public AgentDtos.ModelView createModel(User actor, CatalogAdminDtos.ModelCreateRequest body) {
        String id = requireAvailableId(body.id(), "模型", this::modelExists);

        // 归属由"有没有指定用户"推导：
        //   不给 ownerId  → 平台模型（category='system'），owner 记创建它的管理员
        //   给了 ownerId  → 该用户的私有模型（category='user'）
        String ownerId = blankToNull(body.ownerId());

        ModelDef model = new ModelDef();
        model.setId(id);
        if (ownerId == null) {
            model.setCategory(ModelDef.CATEGORY_SYSTEM);
            model.setOwnerId(actor.getId());
        } else {
            model.setCategory(ModelDef.CATEGORY_USER);
            model.setOwnerId(ownerId);
        }
        model.setName(requireText(body.name(), "名称"));
        // 站内标识（id）与"发给厂商的 model 参数"分开：留空则回退到 id
        model.setUpstreamModel(UpstreamModels.normalize(body.upstreamModel(), "模型"));
        model.setProvider(normalizeProvider(body.provider()));
        model.setProtocols(normalizeProtocols(body.protocols(), "模型"));
        model.setBaseUrl(normalizeBaseUrl(body.baseUrl()));
        model.setApiKeyCipher(encryptKey(body.apiKey()));
        model.setContextWindow(normalizeTokens(body.contextWindow(), "上下文窗口"));
        model.setMaxOutputTokens(normalizeTokens(body.maxOutputTokens(), "最大输出 token 数"));
        model.setSupportsVision(Boolean.TRUE.equals(body.supportsVision()));
        model.setNote(blankToNull(body.note()));
        model.setEnabled(body.enabled() == null || body.enabled());
        model.setSortOrder(catalog.nextModelSortOrder());

        models.insert(model);

        // 审计里写"是否配了 Key"，绝不写 Key 本身
        String reason = "新建模型：类别=" + model.getCategory()
                + "；归属=" + (model.isPlatform() ? "平台（管理员 " + model.getOwnerId() + "）" : model.getOwnerId())
                + "；上游模型名=" + label(model.getUpstreamModel())
                + "；供应商=" + label(model.getProvider())
                + "；协议=" + label(model.getProtocols())
                + "；base_url=" + label(model.getBaseUrl())
                + "；Key=" + (model.hasApiKey() ? "已配置" : "未配置")
                + "；上下文窗口=" + label(model.contextWindowLabel())
                + "；最大输出=" + label(model.getMaxOutputTokens())
                + "；识图=" + label(model.isSupportsVision())
                + "；启用=" + label(model.isEnabled());
        record(actor, AdminAuditLog.ACTION_CREATE_MODEL, TARGET_MODEL, model.getId(), model.getName(), reason);
        log.info("[admin] {} 新建模型 {}（{}）", actor.getNickname(), model.getId(), reason);

        return AgentDtos.ModelView.of(model);
    }

    public AgentDtos.ModelView updateModel(
            User actor, String id, CatalogAdminDtos.ModelUpdateRequest body
    ) {
        ModelDef model = requireModel(id);
        List<String> changes = new ArrayList<>();
        boolean wasEnabled = model.isEnabled();
        String oldProvider = model.getProvider();
        List<String> oldProtocols = model.getProtocols() == null
                ? List.of() : List.copyOf(model.getProtocols());

        if (body.name() != null) {
            String name = requireText(body.name(), "名称");
            note(changes, "name", model.getName(), name);
            model.setName(name);
        }
        // null = 不改；空串 = 清空（回到"用 id"）
        if (body.upstreamModel() != null) {
            String upstreamModel = UpstreamModels.normalize(body.upstreamModel(), "模型");
            note(changes, "upstreamModel", model.getUpstreamModel(), upstreamModel);
            model.setUpstreamModel(upstreamModel);
        }
        if (body.provider() != null) {
            String provider = normalizeProvider(body.provider());
            note(changes, "provider", model.getProvider(), provider);
            model.setProvider(provider);
        }
        if (body.protocols() != null) {
            List<String> protocols = normalizeProtocols(body.protocols(), "模型");
            note(changes, "protocols", oldProtocols, protocols);
            model.setProtocols(protocols);
        }
        if (body.baseUrl() != null) {
            String baseUrl = normalizeBaseUrl(body.baseUrl());
            note(changes, "baseUrl", model.getBaseUrl(), baseUrl);
            model.setBaseUrl(baseUrl);
        }
        // 只写不读：空串 = 不改
        if (body.apiKey() != null && !body.apiKey().isBlank()) {
            model.setApiKeyCipher(encryptKey(body.apiKey()));
            changes.add("apiKey: 已更新");
        }
        if (body.contextWindow() != null) {
            Integer contextWindow = normalizeTokens(body.contextWindow(), "上下文窗口");
            note(changes, "contextWindow", model.getContextWindow(), contextWindow);
            model.setContextWindow(contextWindow);
        }
        if (body.maxOutputTokens() != null) {
            Integer maxOutputTokens = normalizeTokens(body.maxOutputTokens(), "最大输出 token 数");
            note(changes, "maxOutputTokens", model.getMaxOutputTokens(), maxOutputTokens);
            model.setMaxOutputTokens(maxOutputTokens);
        }
        if (body.supportsVision() != null) {
            note(changes, "supportsVision", model.isSupportsVision(), body.supportsVision());
            model.setSupportsVision(body.supportsVision());
        }
        if (body.note() != null) {
            String noteText = blankToNull(body.note());
            note(changes, "note", model.getNote(), noteText);
            model.setNote(noteText);
        }
        if (body.enabled() != null) {
            note(changes, "enabled", model.isEnabled(), body.enabled());
            model.setEnabled(body.enabled());
        }

        models.updateById(model);

        warnModelRouting(model, oldProvider, oldProtocols);
        if (wasEnabled && !model.isEnabled()) {
            long used = sessionsUsingModel(model.getId());
            if (used > 0) {
                log.warn("[admin] 模型 {} 已停用，仍有 {} 个会话引用它；会话不会被删除，"
                        + "下次启动由 SessionCatalogMigration 切到可用模型", model.getId(), used);
            }
        }

        String reason = changes.isEmpty() ? "修改模型：无字段变更" : String.join("；", changes);
        record(actor, AdminAuditLog.ACTION_UPDATE_MODEL, TARGET_MODEL, model.getId(), model.getName(), reason);
        log.info("[admin] {} 修改模型 {}：{}", actor.getNickname(), model.getId(), reason);

        return AgentDtos.ModelView.of(model);
    }

    /**
     * 删除模型。被会话引用时默认拒绝（409），{@code force=true} 强制删除。
     */
    public AdminDtos.ActionResultView deleteModel(User actor, String id, boolean force) {
        ModelDef model = requireModel(id);
        long used = sessionsUsingModel(model.getId());
        guardInUse(used, force, "模型", model.getName());

        models.deleteById(model.getId());

        String reason = "删除模型：" + (used > 0
                ? "被 " + used + " 个会话引用，已强制删除，下次启动自动改派" : "无会话引用");
        record(actor, AdminAuditLog.ACTION_DELETE_MODEL, TARGET_MODEL, model.getId(), model.getName(), reason);
        log.info("[admin] {} 删除模型 {}：{}", actor.getNickname(), model.getId(), reason);
        if (used > 0) {
            log.warn("[admin] 模型 {} 被强制删除，{} 个会话将在下次启动被改派到其他模型",
                    model.getId(), used);
        }
        return new AdminDtos.ActionResultView(true, "已删除模型「" + model.getName() + "」");
    }

    // ------------------------------------------------------------ 校验

    private AgentDef requireEngine(String id) {
        catalog.seedMissing();
        AgentDef engine = id == null ? null : engines.selectById(id);
        if (engine == null) {
            throw new BizException(ErrorCode.AGENT_UNKNOWN, "未知的引擎: " + id);
        }
        return engine;
    }

    private ModelDef requireModel(String id) {
        catalog.seedMissing();
        ModelDef model = id == null ? null : models.selectById(id);
        if (model == null) {
            throw new BizException(ErrorCode.MODEL_UNKNOWN, "未知的模型: " + id);
        }
        return model;
    }

    /** 标识是否已被占用（引擎 / 模型的新建校验用） */
    private boolean engineExists(String id) {
        if (id == null) {
            return false;
        }
        catalog.seedMissing();
        return engines.selectById(id) != null;
    }

    private boolean modelExists(String id) {
        if (id == null) {
            return false;
        }
        catalog.seedMissing();
        return models.selectById(id) != null;
    }

    /** id 合法性 + 唯一性；两者都要给出能直接照着改的中文提示 */
    private static String requireAvailableId(String rawId, String what, Predicate<String> taken) {
        String id = requireValidId(rawId, what);
        if (taken.test(id)) {
            throw new BizException(ErrorCode.CATALOG_ID_TAKEN,
                    what + "标识「" + id + "」已被占用，请换一个");
        }
        return id;
    }

    /** 只接受小写形态：{@code ^[a-z0-9][a-z0-9._-]{0,63}$} */
    private static String requireValidId(String rawId, String what) {
        String id = rawId == null ? null : rawId.trim();
        if (id == null || !ID_PATTERN.matcher(id).matches()) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    what + "标识只能用小写字母、数字和 . _ -，以字母或数字开头，最长 64 字符，"
                            + "收到的是「" + display(rawId) + "」");
        }
        return id;
    }

    /** 引擎 id 由名称推导：SlugUtil 负责清洗与去冲突，这里只处理兜底值 */
    private String allocateEngineId(String name) {
        String base = SlugUtil.base(name);
        if (SlugUtil.FALLBACK.equals(base)) {
            base = ENGINE_FALLBACK_ID;
        }
        return SlugUtil.allocate(base, this::engineExists);
    }

    /** 引擎 / 模型至少要有一个合法协议；协议是"求交集"的依据，空集合等于谁都搭不上 */
    private static List<String> normalizeProtocols(List<String> raw) {
        return normalizeProtocols(raw, "引擎");
    }

    private static List<String> normalizeProtocols(List<String> raw, String what) {
        return Protocols.normalizeAll(raw, what);
    }

    /** API Key 只写不读：空串 = 不改；非空立刻加密，明文不落库不进日志 */
    private String encryptKey(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return null;
        }
        return cipher.encrypt(plaintext.trim());
    }

    /** 供应商：可不填；填了必须是 Provider 枚举名，不区分大小写，统一存大写 */
    private static String normalizeProvider(String raw) {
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
                "供应商只能是 " + providerNames() + "，收到的是「" + display(raw) + "」");
    }

    private static String providerNames() {
        List<String> names = new ArrayList<>();
        for (Provider provider : Provider.values()) {
            names.add(provider.name());
        }
        return String.join(" / ", names);
    }

    /** Base URL 可为空（空则按供应商兜底）；非空时必须是 http(s) 绝对地址 */
    private static String normalizeBaseUrl(String raw) {
        String url = blankToNull(raw);
        if (url == null) {
            return null;
        }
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

    /** 能力标签：去空白、去重；允许为空（引擎可以没有任何能力标签） */
    private static List<String> normalizeTags(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        for (String item : raw) {
            if (!isBlank(item)) {
                tags.add(item.trim());
            }
        }
        return List.copyOf(tags);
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

    /**
     * 引擎类型：只认 {@code llm} / {@code cli}，不传按 {@code llm}。
     *
     * <p>大小写与空白都容忍（管理员手填），但<b>不许</b>出现第三种值 ——
     * 否则注册表按 kind 派发时会静默落到"自研 loop"，一个 Harness 引擎就变成了
     * "悄悄花掉 Key 的钱"的路径。
     */
    private static String normalizeKind(String raw) {
        if (isBlank(raw)) {
            return AgentDef.KIND_LLM;
        }
        String kind = raw.trim().toLowerCase(Locale.ROOT);
        if (!AgentDef.KIND_LLM.equals(kind) && !AgentDef.KIND_CLI.equals(kind)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "引擎类型只能是 " + AgentDef.KIND_LLM + "（直接调模型 API）或 "
                            + AgentDef.KIND_CLI + "（启动外部 harness 进程），收到的是「" + raw.trim() + "」");
        }
        return kind;
    }

    /**
     * 校验并规整启动命令。
     *
     * <ul>
     *   <li>{@code kind='llm'}：命令没有意义，一律落成 null（避免留下一条"改了类型但命令还在"的脏数据）；</li>
     *   <li>{@code kind='cli'}：<b>必填</b>，而且不能带 shell 元字符 ——
     *       命令是直接交给 ProcessBuilder 的，写 {@code ;} / {@code |} 只会得到一句
     *       "找不到可执行文件"，不如在保存时就拒绝。</li>
     * </ul>
     */
    private static String normalizeCommand(String kind, String raw) {
        if (!AgentDef.KIND_CLI.equals(kind)) {
            return null;
        }
        if (isBlank(raw)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "引擎类型是「Harness」（kind=cli）时必须填写启动命令，例如 "
                            + "「dsh --profile headless {prompt}」或 "
                            + "「claude -p --output-format stream-json --verbose --effort medium "
                            + "--tools \"Read,Write,Edit,Glob,Grep\" --permission-mode acceptEdits "
                            + "--settings {settings}」——注意 {prompt} 不能放在 cmd / powershell / sh 后面");
        }
        String command = raw.trim();
        HarnessCommand.validate(command).ifPresent(error -> {
            throw new BizException(ErrorCode.PARAM_INVALID, error);
        });
        return command;
    }

    private static String requireText(String raw, String what) {
        String text = raw == null ? null : raw.trim();
        if (text == null || text.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, what + "不能为空");
        }
        return text;
    }

    // ------------------------------------------------------------ 会话影响

    /** 删除前的引用检查：有会话在用就先谈条件 */
    private static void guardInUse(long used, boolean force, String what, String name) {
        if (used > 0 && !force) {
            throw new BizException(ErrorCode.CATALOG_IN_USE,
                    what + "「" + name + "」还被 " + used + " 个会话引用，删除后这些会话将失效；"
                            + "确认要删请带上 force=true");
        }
    }

    private long sessionsUsingEngine(String engineId) {
        return sessions.countByAgent(engineId);
    }

    private long sessionsUsingModel(String modelId) {
        return sessions.countByModel(modelId);
    }

    /**
     * 引擎协议变了之后，原本能搭的模型可能就不兼容了。
     * 只统计 + WARN，不改数据（{@code SessionCatalogMigration} 会在下次启动兜底）。
     */
    private void warnBrokenSessions(AgentDef engine) {
        List<ChatSession> affected = sessions.findByAgent(engine.getId());
        if (affected.isEmpty()) {
            return;
        }
        long broken = affected.stream()
                .filter(session -> {
                    ModelDef model = models.selectById(session.getModelId());
                    return model != null && !catalog.compatible(engine, model);
                })
                .count();
        if (broken > 0) {
            log.warn("[admin] 引擎 {} 的协议改为 {}，有 {} 个会话当前的模型不再兼容；"
                            + "改动已保存，下次启动由 SessionCatalogMigration 自愈",
                    engine.getId(), label(engine.getProtocols()), broken);
        }
    }

    /**
     * 模型改了供应商 / 协议 / base_url 的影响：协议决定能被哪些引擎驱动。
     *
     * <p>供应商现在只是标签，不再是"去哪查 Key"，所以这里不再提示 Key 会换供应商。
     */
    private void warnModelRouting(ModelDef model, String oldProvider, List<String> oldProtocols) {
        List<String> newProtocols = model.getProtocols() == null ? List.of() : model.getProtocols();
        boolean providerChanged = !Objects.equals(oldProvider, model.getProvider());
        boolean protocolChanged = !Objects.equals(oldProtocols, newProtocols);
        if (!providerChanged && !protocolChanged) {
            return;
        }
        List<ChatSession> affected = sessions.findByModel(model.getId());
        if (affected.isEmpty()) {
            return;
        }
        if (providerChanged) {
            log.info("[admin] 模型 {} 的供应商标签由 {} 改为 {}（只影响展示，Key 跟着模型走）",
                    model.getId(), oldProvider, model.getProvider());
        }
        if (protocolChanged) {
            long broken = affected.stream()
                    .filter(session -> {
                        AgentDef engine = engines.selectById(session.getAgentId());
                        return engine != null && !catalog.compatible(engine, model);
                    })
                    .count();
            if (broken > 0) {
                log.warn("[admin] 模型 {} 的协议改为 {}，有 {} 个会话的引擎不再兼容；"
                                + "改动已保存，下次启动由 SessionCatalogMigration 自愈",
                        model.getId(), label(model.getProtocols()), broken);
            }
        }
    }

    // ------------------------------------------------------------ 审计

    private void record(
            User actor, String action, String targetType, String targetId,
            String targetLabel, String reason
    ) {
        AdminAuditLog entry = new AdminAuditLog();
        entry.setId(IdGen.of("audit"));
        entry.setActorId(actor.getId());
        entry.setActorName(actor.getNickname());
        entry.setAction(action);
        entry.setTargetType(targetType);
        entry.setTargetId(targetId);
        entry.setTargetLabel(targetLabel);
        entry.setReason(reason);
        audit.insert(entry);
    }

    // ------------------------------------------------------------ 辅助

    private List<String> compatibleModelIds(AgentDef engine) {
        return compatibleModelIds(engine, catalog.allModels());
    }

    private List<String> compatibleModelIds(AgentDef engine, List<ModelDef> candidates) {
        return candidates.stream()
                .filter(model -> catalog.compatible(engine, model))
                .map(ModelDef::getId)
                .toList();
    }

    /** 变更描述里用的可读写法：空值写成破折号，列表用 / 连接 */
    private static String label(Object value) {
        if (value == null) {
            return "—";
        }
        if (value instanceof Boolean flag) {
            return flag ? "开启" : "关闭";
        }
        if (value instanceof List<?> list) {
            if (list.isEmpty()) {
                return "—";
            }
            return String.join("/", list.stream().map(String::valueOf).toList());
        }
        String text = String.valueOf(value);
        return text.isBlank() ? "—" : text;
    }

    private static String display(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static void note(List<String> changes, String field, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            changes.add(field + ": " + label(before) + " → " + label(after));
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String blankToNull(String value) {
        return isBlank(value) ? null : value.trim();
    }
}
