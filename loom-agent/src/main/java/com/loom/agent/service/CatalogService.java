package com.loom.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ModelDef;
import com.loom.agent.repository.EngineMapper;
import com.loom.agent.repository.ModelMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.util.Timestamps;
import com.loom.user.model.User;
import com.loom.user.service.UserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 引擎与模型目录。
 *
 * <h3>核心规则只有一条：兼容性由协议推导，不由配置枚举</h3>
 * 引擎声明 {@code protocols}，模型也声明 {@code protocols}，两边<b>有交集</b>就能搭配。
 * 于是新增一个 OpenAI 协议的模型，所有支持 OpenAI 协议的引擎自动可用，不需要改任何白名单。
 *
 * <h3>模型是自包含的</h3>
 * 一个模型条目自带协议、base_url 与 Key 密文（见 {@link ModelDef}）。
 * 平台模型（{@code category='system'}）与用户自建模型（{@code category='user'}）
 * 落在同一张表、走同一套读取逻辑，区别由 {@code category} 表达 ——
 * <b>不再用 {@code owner_id IS NULL} 判断平台模型</b>（平台模型的 owner 是管理员）。
 *
 * <h3>种子</h3>
 * 库是权威数据源：管理员可以在后台增删改查，代码里只提供一份初始种子，
 * 每次读目录时<b>只补缺、不覆盖</b>（{@link #seedMissing()}）——
 * 否则每次重启都会把管理员的修改冲掉。
 * 之所以不放在启动钩子里，是因为种子必须落在调用方的事务里（测试要靠它回滚），
 * 而且"目录被清空了"这种状态也要能被下一次读取自愈。
 *
 * <p>内置种子的 {@code owner_id} 是<b>当时库里最早的管理员</b>：平台模型必须有个归属人。
 * 库里还没有管理员时（例如单模块测试）它会留空，由
 * {@link #claimPlatformModels(String)} 在管理员就绪后补齐。
 *
 * <h3>持久层</h3>
 * 只有 {@link AgentDef} / {@link ModelDef} 两个实体 + {@link EngineMapper} /
 * {@link ModelMapper} 两个空接口，查询直接写在这里。
 */
@Service
public class CatalogService {

    private static final Logger log = LoggerFactory.getLogger(CatalogService.class);

    /**
     * 平台支持的协议。
     *
     * <p>唯一的定义在 {@link Protocols#IDS}：协议清单同时决定归一化规则与展示名，
     * 这里只做别名，避免两个常量各写一份后悄悄分叉。
     */
    public static final List<String> PROTOCOLS = Protocols.IDS;

    private final EngineMapper engines;
    private final ModelMapper models;
    private final UserService users;

    public CatalogService(EngineMapper engines, ModelMapper models, UserService users) {
        this.engines = engines;
        this.models = models;
        this.users = users;
    }

    // ------------------------------------------------------------ 查询

    /** 启用的引擎，按目录顺序 */
    public List<AgentDef> agents() {
        seedMissing();
        return engines.selectList(new LambdaQueryWrapper<AgentDef>()
                .eq(AgentDef::isEnabled, true)
                .orderByAsc(AgentDef::getSortOrder)
                .orderByAsc(AgentDef::getId));
    }

    /**
     * 全部<b>启用</b>的模型（平台 + 所有用户），按目录顺序。
     * <p>给后台/迁移用；面向某个用户的目录请用 {@link #visibleModels(String)}。
     */
    public List<ModelDef> models() {
        seedMissing();
        return selectEnabled(null, false);
    }

    /** 平台模型（{@code category='system'}，只看启用的）—— 未登录的公开目录用 */
    public List<ModelDef> platformModels() {
        seedMissing();
        return selectEnabled(null, true);
    }

    /**
     * 当前用户能用的模型：<b>平台模型 + 他自己建的模型</b>，都只列启用的。
     *
     * <p>可见性规则（就这一条）：
     * {@code category='system'} ∪ ({@code category='user'} ∧ {@code owner_id=自己})。
     */
    public List<ModelDef> visibleModels(String userId) {
        seedMissing();
        return selectEnabled(userId, false);
    }

    /** 某个用户自己建的模型（含停用的，他自己要能改回来） */
    public List<ModelDef> ownModels(String userId) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        seedMissing();
        return models.selectList(new LambdaQueryWrapper<ModelDef>()
                .eq(ModelDef::getCategory, ModelDef.CATEGORY_USER)
                .eq(ModelDef::getOwnerId, userId)
                .orderByAsc(ModelDef::getSortOrder)
                .orderByAsc(ModelDef::getId));
    }

    /** 全部引擎（含停用），管理端用 */
    public List<AgentDef> allAgents() {
        seedMissing();
        return engines.selectList(new LambdaQueryWrapper<AgentDef>()
                .orderByAsc(AgentDef::getSortOrder)
                .orderByAsc(AgentDef::getId));
    }

    /** 全部模型（含停用，含所有用户），管理端用 */
    public List<ModelDef> allModels() {
        seedMissing();
        return models.selectList(new LambdaQueryWrapper<ModelDef>()
                .orderByAsc(ModelDef::getSortOrder)
                .orderByAsc(ModelDef::getId));
    }

    /**
     * @param ownerId      非空时追加"平台模型或该用户的模型"的过滤
     * @param platformOnly 只看平台模型
     */
    private List<ModelDef> selectEnabled(String ownerId, boolean platformOnly) {
        LambdaQueryWrapper<ModelDef> query = new LambdaQueryWrapper<ModelDef>()
                .eq(ModelDef::isEnabled, true);
        if (platformOnly) {
            query.eq(ModelDef::getCategory, ModelDef.CATEGORY_SYSTEM);
        } else if (ownerId != null && !ownerId.isBlank()) {
            // 平台模型人人可见；用户模型只有主人可见
            query.and(w -> w
                    .eq(ModelDef::getCategory, ModelDef.CATEGORY_SYSTEM)
                    .or(own -> own
                            .eq(ModelDef::getCategory, ModelDef.CATEGORY_USER)
                            .eq(ModelDef::getOwnerId, ownerId)));
        }
        return models.selectList(query
                .orderByAsc(ModelDef::getSortOrder)
                .orderByAsc(ModelDef::getId));
    }

    /** 下一个可用的目录排序位（管理端新建时用，保证新条目排在内置项之后） */
    public int nextEngineSortOrder() {
        return nextSortOrder(allAgents().stream().mapToInt(AgentDef::getSortOrder).max().orElse(-1));
    }

    public int nextModelSortOrder() {
        return nextSortOrder(allModels().stream().mapToInt(ModelDef::getSortOrder).max().orElse(-1));
    }

    public AgentDef requireAgent(String agentId) {
        seedMissing();
        AgentDef agent = agentId == null ? null : engines.selectById(agentId);
        if (agent == null) {
            throw new BizException(ErrorCode.AGENT_UNKNOWN, "未知的引擎: " + agentId);
        }
        return agent;
    }

    /** 可用于运行的引擎：必须存在且已启用 */
    public AgentDef requireEnabledAgent(String agentId) {
        AgentDef agent = requireAgent(agentId);
        if (!agent.isEnabled()) {
            throw new BizException(ErrorCode.AGENT_UNKNOWN, "引擎「" + agent.getName() + "」已停用");
        }
        return agent;
    }

    public ModelDef requireModel(String modelId) {
        seedMissing();
        ModelDef model = modelId == null ? null : models.selectById(modelId);
        if (model == null) {
            throw new BizException(ErrorCode.MODEL_UNKNOWN,
                    "模型「" + modelId + "」已不在目录中，请在铸造台里换一个模型");
        }
        return model;
    }

    /** 可用于运行的模型：必须存在且已启用 */
    public ModelDef requireEnabledModel(String modelId) {
        ModelDef model = requireModel(modelId);
        if (!model.isEnabled()) {
            throw new BizException(ErrorCode.MODEL_UNKNOWN, "模型「" + model.getName() + "」已停用");
        }
        return model;
    }

    /**
     * 某个模型能不能被这个用户用：平台模型谁都能用，用户自建模型只有主人能用。
     *
     * @throws BizException {@link ErrorCode#MODEL_UNKNOWN} 当模型属于别人
     */
    public ModelDef requireUsableModel(String modelId, String ownerId) {
        ModelDef model = requireEnabledModel(modelId);
        if (!model.isPlatform() && !Objects.equals(model.getOwnerId(), ownerId)) {
            // 不暴露"存在但不是你的"，与"不存在"给同一个错误
            throw new BizException(ErrorCode.MODEL_UNKNOWN,
                    "模型「" + modelId + "」已不在目录中，请在铸造台里换一个模型");
        }
        return model;
    }

    /**
     * 引擎能否驱动这个模型：协议列表有交集即可。
     */
    public boolean compatible(AgentDef agent, ModelDef model) {
        return !sharedProtocols(agent, model).isEmpty();
    }

    /**
     * 真正发请求时用哪个协议：<b>引擎声明的协议顺序优先</b>，取交集的第一个。
     *
     * @return 协议 id（大写）；不兼容时返回 {@code null}
     */
    public String resolveProtocol(AgentDef agent, ModelDef model) {
        List<String> shared = sharedProtocols(agent, model);
        return shared.isEmpty() ? null : shared.get(0);
    }

    private static List<String> sharedProtocols(AgentDef agent, ModelDef model) {
        if (agent == null || model == null) {
            return List.of();
        }
        List<String> modelProtocols = normalizeAll(model.getProtocols());
        if (modelProtocols.isEmpty() || agent.getProtocols() == null) {
            return List.of();
        }
        List<String> shared = new ArrayList<>();
        for (String protocol : normalizeAll(agent.getProtocols())) {
            if (modelProtocols.contains(protocol)) {
                shared.add(protocol);
            }
        }
        return shared;
    }

    /** 某个引擎能驱动的所有启用模型 */
    public List<ModelDef> modelsFor(String agentId) {
        AgentDef agent = requireEnabledAgent(agentId);
        return models().stream().filter(model -> compatible(agent, model)).toList();
    }

    /** 某个模型能被哪些启用的引擎驱动 */
    public List<AgentDef> agentsFor(String modelId) {
        ModelDef model = requireEnabledModel(modelId);
        return agents().stream().filter(agent -> compatible(agent, model)).toList();
    }

    /**
     * 校验 "用户 + 引擎 + 模型" 组合能否成立。
     * <p>不成立的组合必须明确拒绝 —— 没有"假装能跑"的降级路径。
     * 停用的引擎或模型、以及别人的私有模型同样不允许使用。
     */
    public void validate(String agentId, String modelId, String ownerId) {
        AgentDef agent = requireEnabledAgent(agentId);
        ModelDef model = requireUsableModel(modelId, ownerId);
        if (!compatible(agent, model)) {
            throw new BizException(ErrorCode.MODEL_UNSUPPORTED,
                    agent.getName() + " 只支持 " + String.join(" / ", agent.getProtocols())
                            + " 协议，而「" + model.getName() + "」只支持 "
                            + String.join(" / ", model.getProtocols()));
        }
    }

    // ------------------------------------------------------------ 种子

    /**
     * 只补库里不存在的内置项，已存在的一律不动。
     *
     * <p>一次调用两次 {@code selectBatchIds}，没有缺项时不会产生任何写入。
     * <p>公开给管理端：管理员可能一上来就直接改一个"还没被任何读接口读到过"的内置项，
     * 那时种子里还没有它，改出来的结果会变成"凭空多出一条"。
     */
    public void seedMissing() {
        seedEngines(defaultEngines());
        seedModels(defaultModels());
    }

    private void seedEngines(List<AgentDef> seed) {
        Set<String> existing = engines.selectBatchIds(seed.stream().map(AgentDef::getId).toList())
                .stream()
                .map(AgentDef::getId)
                .collect(Collectors.toSet());
        for (AgentDef def : seed) {
            if (!existing.contains(def.getId())) {
                engines.insert(def);
                log.info("[agent] 补入内置引擎 {}", def.getId());
            }
        }
    }

    private void seedModels(List<ModelDef> seed) {
        Set<String> existing = models.selectBatchIds(seed.stream().map(ModelDef::getId).toList())
                .stream()
                .map(ModelDef::getId)
                .collect(Collectors.toSet());
        List<ModelDef> missing = seed.stream()
                .filter(def -> !existing.contains(def.getId()))
                .toList();
        if (missing.isEmpty()) {
            return;
        }
        // 平台模型必须有归属人：写入"当时库里最早的管理员"。一个管理员都没有时留空，
        // 由 claimPlatformModels 在管理员就绪后补齐（启动顺序不保证先建管理员）。
        String platformOwner = users.firstAdmin().map(User::getId).orElse(null);
        for (ModelDef def : missing) {
            if (def.isPlatform()) {
                def.setOwnerId(platformOwner);
            }
            models.insert(def);
            log.info("[agent] 补入内置模型 {}（category={}, owner={}）",
                    def.getId(), def.getCategory(), def.getOwnerId());
        }
    }

    /**
     * 把还没有归属人的平台模型挂到管理员名下。
     *
     * <p>两条路径会留下"无主"的平台模型：迁移前的旧数据（{@code owner_id IS NULL}）、
     * 以及"种子里还没有管理员"时写入的内置模型。这个方法是幂等的，
     * 由启动钩子在管理员就绪后调用一次。
     *
     * <p>逐行 {@code updateById} 而不是一条批量 UPDATE：这条路径一次只处理几十行以内，
     * 但需要走每个字段自己的 {@code FieldStrategy} —— 用包装器批量 set 会顺手把
     * {@code enabled} 之类的字段覆盖成默认值。
     *
     * @return 被修复的行数
     */
    public int claimPlatformModels(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) {
            return 0;
        }
        List<ModelDef> unowned = models.selectList(new LambdaQueryWrapper<ModelDef>()
                .eq(ModelDef::getCategory, ModelDef.CATEGORY_SYSTEM)
                .isNull(ModelDef::getOwnerId));
        int fixed = 0;
        for (ModelDef model : unowned) {
            model.setOwnerId(ownerId);
            model.setUpdatedAt(Timestamps.now());
            models.updateById(model);
            fixed++;
        }
        if (fixed > 0) {
            log.info("[agent] 已把 {} 个无主平台模型归属到管理员 {}", fixed, ownerId);
        }
        return fixed;
    }

    /**
     * 内置引擎：声明协议 + 声明<b>怎么执行</b>（{@code kind}）。
     *
     * <p>这里<b>只放真实存在的引擎</b>：
     * <ul>
     *   <li>{@code dsh} = DeepSeek Harness，{@code kind=cli}，起
     *       {@code dsh --profile headless {prompt}} 一次性执行。
     *       headless 的<b>任务只收位置参数</b>（{@code argument("[task...]")}，
     *       没有 stdin 通道，缺任务直接报 usage 错并退出 1），所以这里必须写 {@code {prompt}}。
     *       {@code dsh} 在 Windows 上是个 {@code .cmd} 外壳，而 {@code {prompt}} 进 {@code cmd.exe}
     *       就是命令注入（实测：提示词里一个 {@code "} 就能续上任意命令），
     *       所以 {@link HarnessCommand} 会先解析外壳里的真实目标（{@code node …\bin.js}）
     *       再直接启动，参数不经过任何 shell；</li>
     *   <li>{@code claude-code} = Claude Code，{@code kind=cli}，起
     *       {@code claude -p --output-format stream-json --verbose --tools "…" --permission-mode acceptEdits}。
     *       {@code -p/--print} 是非交互模式，{@code stream-json} 让适配器能解析出 tool 事件；
     *       <b>四个限制杠杆</b>（都实测过）：
     *       <ul>
     *         <li>{@code --tools} 白名单只留 {@code Read,Write,Edit,Glob,Grep}
     *             —— 没有 Bash，就没有 {@code whoami} / {@code rm}；</li>
     *         <li>{@code --permission-mode acceptEdits} 不弹窗、直接改：<b>站点目录（cwd）内放行，
     *             目录之外直接拒绝</b>。它<b>不是</b>「凡是需要授权的动作一律拒绝」—— 那是
     *             {@code dontAsk} 的行为，实测（claude-code 2.1.201）{@code dontAsk} 连站点目录里
     *             都写不进去，引擎必然报"没有改动任何文件"。所以这个位置只能是 {@code acceptEdits}，
     *             正反两个方向都实测过，见 {@link HarnessSandboxCommandMigration}；</li>
     *         <li>{@code --strict-mcp-config} 且不给 {@code --mcp-config}
     *             → 用户级 MCP 服务器一个都不加载（否则一个 filesystem MCP 就能绕开上面两条）；</li>
     *         <li>{@code --settings {settings}}：平台每轮生成受限权限 JSON，
     *             把 {@code Bash} / {@code WebFetch} / {@code WebSearch} / {@code Task} 等写进
     *             {@code permissions.deny}，作为白名单之外的第二把锁（见 {@code HarnessSandbox}）。</li>
     *       </ul>
     *       提示词走 stdin（不用 {@code {prompt}}）：提示词比命令行长得多，而且能顺带避开 cmd.exe；</li>
     *   <li>{@code api-direct} = <b>自研 Loop</b>，{@code kind=llm}。平台自己调模型 API，
     *       并带着一个自研工具循环（{@code list_files} / {@code read_file} / {@code write_file}
     *       三个文件工具，<b>没有</b>命令执行）。
     *       它<b>不需要</b>机器上装任何 harness —— 两个 CLI 引擎都不可用时，
     *       用户仍然能建站；这也是"引擎可以换"这件事的兜底路径。</li>
     * </ul>
     *
     * <p>前两个引擎的 {@code command} 都是<b>管理员可改</b>的普通列：
     * 机器上装的是哪个版本、装在哪，只有管理员知道。代码里的种子只提供一份能跑的默认值。
     * <b>改小它很容易，改大它要想清楚</b>：把 {@code --tools} 清单扩到 {@code default}、
     * 删掉 {@code --strict-mcp-config}、或换成 {@code --dangerously-skip-permissions}，
     * 才是"把站外写入也放行"的那类改动。
     *
     * <p><b>方向别搞反</b>：{@code acceptEdits} 是<b>收紧后</b>的值（写入限制在工作目录内），
     * 不是"更宽松的开关"；历史上的 {@code dontAsk} 也不是"更严"，它把站点目录内的写入一起拒了
     * —— 那两版的默认值（以及最初那版没有白名单的 {@code acceptEdits}）都由
     * {@link HarnessSandboxCommandMigration} 逐字识别并升级成这里的值。
     */
    static List<AgentDef> defaultEngines() {
        return List.of(
                cliEngine(0, "dsh", "DSH", "DeepSeek Harness", "1.0",
                        "DeepSeek Harness 的一次性执行模式（headless profile）。"
                                + "自带工具调用，直接在工作目录里读写站点文件。",
                        "#C9F06B",
                        List.of("OPENAI"),
                        List.of("long_task", "tools", "vision"),
                        "dsh --profile headless {prompt}"),
                cliEngine(1, "claude-code", "Claude Code", "Anthropic", "1.0",
                        "Claude Code 的非交互模式（stream-json 输出），只给文件工具、"
                                + "不弹窗即拒绝站外写入。",
                        "#E8B27D",
                        List.of("ANTHROPIC"),
                        List.of("long_task", "tools"),
                        "claude -p --output-format stream-json --verbose "
                                + "--effort medium "
                                + "--tools \"Read,Write,Edit,Glob,Grep\" --permission-mode acceptEdits "
                                + "--strict-mcp-config --settings {settings}"),
                llmEngine(2, "api-direct", "自研 Loop", "Loom", "1.0",
                        "平台自己拼提示词、直接调用模型 HTTP API，并跑一个自研工具循环："
                                + "只有 list_files / read_file / write_file 三个文件工具，"
                                + "没有命令执行，写入不出站点目录。不需要安装任何 harness。",
                        "#8FB8FF",
                        List.of("OPENAI", "ANTHROPIC"),
                        List.of("long_task", "tools"))
        );
    }

    /** 内置模型：DeepSeek 官方 API 的根地址 */
    static final String DEEPSEEK_BASE_URL = "https://api.deepseek.com";

    /**
     * 内置平台模型的单次输出上限。
     *
     * <p>与 {@code app_settings} 的 {@code model.max-output-tokens}（65536）一致，
     * 但<b>直接写进模型行里</b>：模型表自带这一列，模型就是自包含的配置单元，
     * 读的时候也不需要"再回头查一次全局设置"。
     *
     * <p>调 {@code LlmAgentAdapter} 时的优先级是"模型自己的值 &gt; 全局设置"，
     * 所以哪个上游的硬上限更低，管理员把那一行的值改小就行，不用动全平台默认值。
     */
    static final int DEFAULT_MAX_OUTPUT_TOKENS = 65536;

    /**
     * 内置平台模型（{@code category='system'}；{@code owner_id} 由 {@link #seedModels} 填管理员）。
     *
     * <p>只放<b>能确认的</b>数据：模型 id 必须是上游 API 认的名字
     * （写错会被 400 拒绝），上下文窗口等属性拿不准就不填，留给管理员按官方文档补。
     * 唯一填进去的数值是单次输出上限（{@link #DEFAULT_MAX_OUTPUT_TOKENS}）：
     * 那是<b>我们自己定的预算</b>，不是上游的属性。
     *
     * <p>DeepSeek 同时支持 OpenAI 与 Anthropic 两种协议，所以两个模型的
     * {@code protocols} 都是 {@code ["OPENAI","ANTHROPIC"]}：同一个模型既能被
     * {@code dsh}（OpenAI）驱动，也能被 {@code claude-code}（Anthropic）驱动。
     *
     * <h3>{@code supportsVision} 的依据（逐条对过官方文档，不是猜的）</h3>
     * <ul>
     *   <li>{@code deepseek-flash} → <b>true</b>。官方《图像理解》指南第一句就是
     *       "「deepseek-flash」模型支持在文本之外输入图片"；《模型 &amp; 价格》表里
     *       「图像理解」这一行它也是<b>支持</b>。</li>
     *   <li>{@code deepseek-v4-pro} → <b>false</b>。同一张《模型 &amp; 价格》表里，
     *       「图像理解」这一行它明确写着<b>不支持</b>（只有 Flash 那一列是"支持"）。
     *       这一条<b>不能</b>顺手改成 true：标错了用户就会上传图片、模型看不到内容却照样
     *       编出一段话，而平台上没有任何地方会报错 —— 那是比"功能缺失"更糟的假成功。
     *       等官方把 Pro 也开放了再改这一行（改完 {@code ModelVisionFlagMigration}
     *       会负责把老库升级上来，见那个类的注释）。</li>
     * </ul>
     *
     * <p><b>Key 不在这里写</b>：{@code api_key_cipher} 留空，由管理员在后台填。
     * 没填之前运行会明确报 {@code KEY_NOT_CONFIGURED}，不做任何假的兜底。
     */
    static List<ModelDef> defaultModels() {
        return List.of(
                // DeepSeek 当前 API 认的模型名就是这两个（写错会被上游 400 拒绝）
                model(0, "deepseek-flash", "DeepSeek Flash", "DEEPSEEK",
                        List.of("OPENAI", "ANTHROPIC"), true, "响应快，适合日常改版，支持识图"),
                model(1, "deepseek-v4-pro", "DeepSeek V4 Pro", "DEEPSEEK",
                        List.of("OPENAI", "ANTHROPIC"), false, "推理更强，适合复杂改版（官方未开放识图）")
        );
    }

    private static AgentDef engine(
            int sortOrder, String id, String name, String vendor, String version, String description,
            String accent, List<String> protocols, List<String> capabilities
    ) {
        return engine(sortOrder, id, name, vendor, version, description, accent,
                protocols, capabilities, AgentDef.KIND_LLM, null);
    }

    /** Harness 引擎（{@code kind=cli}）：起一个外部进程，命令由管理员维护 */
    private static AgentDef cliEngine(
            int sortOrder, String id, String name, String vendor, String version, String description,
            String accent, List<String> protocols, List<String> capabilities, String command
    ) {
        return engine(sortOrder, id, name, vendor, version, description, accent,
                protocols, capabilities, AgentDef.KIND_CLI, command);
    }

    /** 平台直接调模型 API（自研工具循环） */
    private static AgentDef llmEngine(
            int sortOrder, String id, String name, String vendor, String version, String description,
            String accent, List<String> protocols, List<String> capabilities
    ) {
        return engine(sortOrder, id, name, vendor, version, description, accent,
                protocols, capabilities, AgentDef.KIND_LLM, null);
    }

    private static AgentDef engine(
            int sortOrder, String id, String name, String vendor, String version, String description,
            String accent, List<String> protocols, List<String> capabilities,
            String kind, String command
    ) {
        AgentDef def = new AgentDef();
        def.setId(id);
        def.setName(name);
        def.setVendor(vendor);
        def.setVersion(version);
        def.setDescription(description);
        def.setAccent(accent);
        def.setProtocols(new ArrayList<>(protocols));
        def.setCapabilities(new ArrayList<>(capabilities));
        def.setKind(kind);
        def.setCommand(command);
        def.setEnabled(true);
        def.setSortOrder(sortOrder);
        return def;
    }

    private static ModelDef model(
            int sortOrder, String id, String name, String provider,
            List<String> protocols, boolean vision, String note
    ) {
        ModelDef def = new ModelDef();
        def.setId(id);
        def.setName(name);
        // 内置平台模型的 id 本身就是上游认得的模型名，所以上游模型名显式写成同一个值：
        // 新库不必依赖"为空则回退 id"的兜底路径，表现与老库迁移后的结果一致
        def.setUpstreamModel(id);
        // owner 由 seedModels 在写入时填成"当时最早的管理员"；category 才是平台标记
        def.setOwnerId(null);
        def.setCategory(ModelDef.CATEGORY_SYSTEM);
        def.setProvider(provider);
        def.setProtocols(new ArrayList<>(protocols));
        def.setBaseUrl(DEEPSEEK_BASE_URL);
        def.setApiKeyCipher(null);
        def.setContextWindow(null);
        // 单次输出上限写进模型行（见 DEFAULT_MAX_OUTPUT_TOKENS 的说明）
        def.setMaxOutputTokens(DEFAULT_MAX_OUTPUT_TOKENS);
        def.setSupportsVision(vision);
        def.setNote(note);
        def.setEnabled(true);
        def.setSortOrder(sortOrder);
        return def;
    }

    private static int nextSortOrder(int currentMax) {
        return currentMax + 1;
    }

    /** 统一大写去空白；空列表/空串得到空列表 */
    private static List<String> normalizeAll(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            normalized.add(item.trim().toUpperCase(Locale.ROOT));
        }
        return normalized;
    }
}
