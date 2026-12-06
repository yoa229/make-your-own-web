-- ===========================================================================
--  织站 / Loom —— MySQL 表结构（库名 loom，utf8mb4）
--
--  设计说明：
--   1. 全部用 CREATE TABLE IF NOT EXISTS，可重复执行（Spring 每次启动跑一遍）
--   2. 主键统一 VARCHAR，沿用业务 id 前缀（u_ / site_ / ses_ / ...），便于排查
--   3. 不使用外键约束：删除/下线是业务状态机的事，外键会挡住中间态；
--      引用完整性由服务层保证
--   4. 时间统一 DATETIME(3)，与 Java 侧 Instant 通过 UTC 存储
--   5. messages.events 存 JSON 字符串（TEXT），不用 MySQL 的 JSON 类型，
--      这样 H2 跑测试时 schema 可以完全复用
--
--  增量变更（CREATE TABLE IF NOT EXISTS 不会改已有表，老库需手工执行一次）：
--    v0.8 识图（会话附件）：
--      新增 attachments 表 —— 本文件后面就有 CREATE TABLE IF NOT EXISTS，
--      老库启动时会自动建好，<b>无需手工执行</b>。
--      另外 models.supports_vision 里两个平台模型的旧种子值写错了 0，
--      <b>无需手工执行</b>：启动时的 ModelVisionFlagMigration 会把
--      "id 与显示名都与种子逐字相同、且仍是 0"的行改成 1（条件极窄，手改过的不碰）。
--    v0.7 额度可覆盖（管理员能给单个用户开小灶，不必动全平台默认值）：
--      ALTER TABLE users ADD COLUMN quota_limit BIGINT NULL
--        COMMENT '该用户在单个平台模型上的 token 额度；NULL = 用全局默认（app_settings.free-token-quota）';
--      <b>无需手工执行</b>：启动时的 UserQuotaLimitMigration 会自动补列（查 information_schema
--      → 缺列才 ALTER → 幂等），与下面 v0.6 那条是同一套做法。
--      ★ 语义：这是「每个平台模型」的额度，与 model_usage 按 (user, model) 记账的口径一致；
--        model_usage.tokens_used 仍然只存「累计已用」，「剩余 = 额度 - 已用」永远推得出来。
--    v0.6 模型拆出「上游模型名」（显示名自动生成的 id 不能再当上游 model 用）：
--      ALTER TABLE models ADD COLUMN upstream_model VARCHAR(120) NULL
--        COMMENT '上游模型名（发给模型厂商的 model 参数），如 deepseek-chat；为空时回退到 id';
--      <b>无需手工执行</b>：启动时的 ModelsUpstreamModelMigration 会自动补列，
--      并只在"刚补上这一列"的那一次把 upstream_model 回填成 id（幂等，不覆盖已有值）。
--    v0.5 可调业务参数入库（额度 / 超时 / 上限，不再放 application.yml）：
--      新增 app_settings 表 —— 本文件后面就有 CREATE TABLE IF NOT EXISTS，
--      老库启动时会自动建好，<b>无需手工执行</b>；缺的默认值由启动时的
--      SettingsService.seedMissing() 补齐（只补缺、不覆盖）。
--    v0.4 下线原因 + 重新上线申请：
--      ALTER TABLE sites
--        ADD COLUMN offline_reason        VARCHAR(255) NULL COMMENT '被管理员下线时填写的原因',
--        ADD COLUMN offline_at            DATETIME(3)  NULL COMMENT '被下线的时间',
--        ADD COLUMN republish_requested_at DATETIME(3) NULL COMMENT '申请重新上线的时间；非 NULL 表示待审核',
--        ADD COLUMN republish_note        VARCHAR(255) NULL COMMENT '申请时的说明',
--        ADD KEY idx_sites_republish (republish_requested_at);
-- ===========================================================================

-- ---------------------------------------------------------------- 用户
-- 两个"名字"的职责严格分开：
--   nickname = 昵称 / 显示名（给人看的，可改，不唯一）
--   username = 账号标识（展示用，可空，<b>不是</b>唯一键；登录只认 email）
CREATE TABLE IF NOT EXISTS users (
    id              VARCHAR(32)  NOT NULL COMMENT '用户 id',
    email           VARCHAR(160) NOT NULL COMMENT '登录邮箱（小写归一化），唯一键',
    password_hash   VARCHAR(100) NOT NULL COMMENT 'BCrypt hash',
    nickname        VARCHAR(60)  NOT NULL COMMENT '昵称 / 显示名',
    username        VARCHAR(60)  NULL COMMENT '账号标识（可空，不是唯一键，仅供展示）',
    initial         VARCHAR(4)   NULL COMMENT '头像首字',
    role            VARCHAR(16)  NOT NULL DEFAULT 'USER' COMMENT 'USER / ADMIN',
    site_limit      INT          NOT NULL DEFAULT 2 COMMENT '★ 站点数量上限（数据库存储值）',
    -- ★ 额度只覆盖「取值」，不改「扣减口径」：这里存的是上限，不是余额。
    --   NULL = 用 app_settings.free-token-quota（全平台默认，默认 50 万）；
    --   非 NULL = 这个用户在每个平台模型上的专属额度。
    --   已用量永远从 model_usage.tokens_used 推（累计值，只追加），
    --   所以「加额度」= 改这一列，「查历史消耗」= 查 model_usage，两件事互不干扰。
    quota_limit     BIGINT       NULL COMMENT '该用户在单个平台模型上的 token 额度；NULL = 用全局默认（app_settings.free-token-quota）',
    suspended       TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否被封禁',
    session_version INT          NOT NULL DEFAULT 0 COMMENT '会话版本，递增即强制下线',
    created_at      DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_email (email)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '用户';

-- ---------------------------------------------------------------- 气质分类
-- 分类是数据而不是枚举：平台内置若干（owner_id 为 NULL），用户也可以自己建（owner_id 非空）
CREATE TABLE IF NOT EXISTS categories (
    id         VARCHAR(32)  NOT NULL,
    label      VARCHAR(40)  NOT NULL COMMENT '展示名，例如「生活方式」',
    sort_order INT          NOT NULL DEFAULT 0 COMMENT '排序，小的在前',
    builtin    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否平台内置',
    owner_id   VARCHAR(32)  NULL COMMENT 'NULL = 公共分类；非空 = 该用户私有',
    created_at DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_categories_owner (owner_id),
    UNIQUE KEY uk_categories_owner_label (owner_id, label)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '站点气质分类';

-- ---------------------------------------------------------------- 站点
CREATE TABLE IF NOT EXISTS sites (
    id              VARCHAR(32)  NOT NULL,
    owner_id        VARCHAR(32)  NOT NULL,
    name            VARCHAR(80)  NOT NULL,
    slug            VARCHAR(80)  NOT NULL COMMENT '公开网址路径 /s/{slug}/',
    tagline         VARCHAR(160) NULL COMMENT '一句话简介：建站时留空，由用户或真实模型填写',
    description     VARCHAR(500) NULL COMMENT '用户建站时填的那句话',
    category        VARCHAR(40)  NULL COMMENT '分类 label，对应 categories.label',
    status          VARCHAR(16)  NOT NULL COMMENT 'DRAFT/READY/PUBLISHED/BLOCKED/DELETED',
    auto_publish    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '首轮运行完成后是否自动发布',
    main_session_id VARCHAR(32)  NULL,
    deploy_version  INT          NOT NULL DEFAULT 0,
    visits          BIGINT       NOT NULL DEFAULT 0,
    created_at      DATETIME(3)  NOT NULL,
    updated_at      DATETIME(3)  NOT NULL,
    published_at    DATETIME(3)  NULL,
    deleted_at      DATETIME(3)  NULL COMMENT '软删除标记；非 NULL 即释放配额',
    offline_reason  VARCHAR(255) NULL COMMENT '被管理员下线时填写的原因（站点详情里展示给作者）',
    offline_at      DATETIME(3)  NULL COMMENT '被下线的时间',
    republish_requested_at DATETIME(3) NULL COMMENT '作者申请重新上线的时间；非 NULL 表示待管理员审核',
    republish_note  VARCHAR(255) NULL COMMENT '作者申请重新上线时的说明',
    PRIMARY KEY (id),
    UNIQUE KEY uk_sites_slug (slug),
    KEY idx_sites_owner (owner_id),
    KEY idx_sites_status (status),
    KEY idx_sites_republish (republish_requested_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '站点';

-- ---------------------------------------------------------------- 引擎（harness）
-- 引擎只声明它支持哪些协议，不再维护模型白名单
CREATE TABLE IF NOT EXISTS engines (
    id           VARCHAR(64)  NOT NULL,
    name         VARCHAR(80)  NOT NULL,
    vendor       VARCHAR(80)  NULL,
    version      VARCHAR(32)  NULL,
    description  VARCHAR(500) NULL,
    accent       VARCHAR(16)  NULL,
    protocols    VARCHAR(64)  NOT NULL COMMENT '逗号分隔：OPENAI,ANTHROPIC',
    capabilities VARCHAR(120) NULL COMMENT '逗号分隔：long_task,tools,vision',
    -- kind='llm'：平台自己拼提示词、直接调模型 HTTP API（LlmAgentAdapter）
    -- kind='cli'：起一个外部 harness 进程，让它自己读写站点目录（CliAgentAdapter）
    --   command 是<b>管理员配置</b>的启动命令，用户输入永远不会拼进命令行（见 CliAgentAdapter 注释）
    kind         VARCHAR(16)  NOT NULL DEFAULT 'llm' COMMENT 'llm=直接调模型 API; cli=启动外部 harness 进程',
    command      VARCHAR(500) NULL COMMENT 'harness 启动命令（仅 kind=cli）；含 {prompt} 时提示词作为单个参数传入，否则走 stdin',
    enabled      TINYINT(1)   NOT NULL DEFAULT 1,
    sort_order   INT          NOT NULL DEFAULT 0,
    created_at   DATETIME(3)  NOT NULL,
    updated_at   DATETIME(3)  NOT NULL,
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '引擎 / Agent 定义';

-- ---------------------------------------------------------------- 模型
-- ★ 一个模型条目 = 名字 + 协议 + base_url + api_key + 属性，自包含。
--   平台模型与用户自建模型完全同构，区别由 category 表达：
--     category='system' → 平台模型：所有人可见，只有管理员能改，平台出 Key；
--                         owner_id 记<b>创建它的管理员 id</b>（不再是 NULL）
--     category='user'   → 用户自建模型：只有 owner_id 本人可见可用，自己填 base_url + Key
--   ★ 判断"是不是平台模型"只看 category，不要再看 owner_id IS NULL。
--   Key 一律存在 api_key_cipher（AES-256-GCM），没有「按供应商配 Key」的第二张表。
-- ★ 两个"名字"的职责严格分开（v0.6 起）：
--     id              = 站内标识，新建用户模型时不填就按显示名 slug 化生成（如「我的 DeepSeek」→ my-deepseek）
--     upstream_model  = 发给模型厂商的 model 参数，必须和厂商文档一致（如 deepseek-chat）；
--                       为空时回退到 id（老数据的兼容路径）
--   把两者混成一个字段是线上真实故障的来源：显示名生成的 id 发给上游必然 400。
-- 协议可以多个（DeepSeek 同时支持 OpenAI 与 Anthropic），与引擎的 protocols 求交集即兼容；
-- 真正发请求时取「引擎协议顺序 ∩ 模型协议」的第一项。
CREATE TABLE IF NOT EXISTS models (
    id               VARCHAR(64)  NOT NULL COMMENT '模型 id：站内唯一标识（新建时不填则按显示名生成）',
    upstream_model   VARCHAR(120) NULL COMMENT '上游模型名（发给模型厂商的 model 参数），如 deepseek-chat；为空时回退到 id',
    owner_id         VARCHAR(32)  NULL COMMENT '平台模型=创建它的管理员 id；用户模型=该用户 id',
    category         VARCHAR(16)  NOT NULL DEFAULT 'system' COMMENT 'system=平台模型 / user=用户自建',
    name             VARCHAR(80)  NOT NULL COMMENT '展示名',
    provider         VARCHAR(24)  NULL COMMENT '供应商，仅用于展示与 base_url 兜底',
    protocols        VARCHAR(64)  NOT NULL COMMENT '逗号分隔：OPENAI,ANTHROPIC',
    base_url         VARCHAR(255) NULL COMMENT 'API 根地址；为空时按 provider 取默认值',
    api_key_cipher   VARCHAR(1024) NULL COMMENT 'API Key 的 AES-256-GCM 密文；NULL = 未配置',
    context_window   INT          NULL COMMENT '上下文窗口 token 数；NULL = 未填写',
    max_output_tokens INT         NULL,
    supports_vision  TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否支持识图（图片输入）；标准是官方文档，不是猜的',
    note             VARCHAR(255) NULL,
    enabled          TINYINT(1)   NOT NULL DEFAULT 1,
    sort_order       INT          NOT NULL DEFAULT 0,
    created_at       DATETIME(3)  NOT NULL,
    updated_at       DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_models_owner (owner_id),
    KEY idx_models_category (category)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '模型（平台 + 用户自建，自带 base_url 与 Key）';

-- ---------------------------------------------------------------- 用量 / 额度
-- ★ 额度与「用户 + 模型」绑定：一行 = 一个用户在一个模型上的累计 token 用量。
--   只有 category='system' 的平台模型消耗平台免费额度
--   （设置项 free-token-quota，在 app_settings 表里，默认 500000）；
--   用户自建模型自己出 Key，不受限。
--   ★★ 这张表<b>只存「用了多少」，不存「还剩多少」</b>：它是一本只追加的事实账本，
--   剩余额度永远由「额度 - 已用」推出来。存"余额"会同时丢掉三样东西：
--     (1) 消耗历史（想查"这个月谁用得最多"就查不出来了）；
--     (2) 并发安全（余额要读-改-写，下面这条原子自增就退化成两段 SQL）；
--     (3) 额度可调（上限一变，所有旧余额都得重算）。
--   所以「给某个用户加额度」改的是 users.quota_limit（额度来源），不是这张表。
--   tokens_used 只用 UPDATE ... SET tokens_used = tokens_used + ? 原子累加。
CREATE TABLE IF NOT EXISTS model_usage (
    id           VARCHAR(32) NOT NULL,
    user_id      VARCHAR(32) NOT NULL COMMENT '用户 id',
    model_id     VARCHAR(64) NOT NULL COMMENT '模型 id',
    tokens_used  BIGINT      NOT NULL DEFAULT 0 COMMENT '累计消耗 token',
    last_used_at DATETIME(3) NULL COMMENT '最近一次消耗时间',
    created_at   DATETIME(3) NOT NULL,
    updated_at   DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_model_usage_user_model (user_id, model_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '用户在某模型上的 token 用量（平台免费额度）';

-- ---------------------------------------------------------------- 会话
CREATE TABLE IF NOT EXISTS sessions (
    id            VARCHAR(32)  NOT NULL,
    site_id       VARCHAR(32)  NOT NULL,
    owner_id      VARCHAR(32)  NOT NULL,
    title         VARCHAR(120) NULL,
    agent_id      VARCHAR(64)  NOT NULL COMMENT '引擎 id',
    model_id      VARCHAR(64)  NOT NULL COMMENT '模型 id',
    system_prompt TEXT         NULL,
    status        VARCHAR(16)  NOT NULL COMMENT 'IDLE/RUNNING/DONE/ERROR',
    tokens        INT          NOT NULL DEFAULT 0,
    context_used  INT          NOT NULL DEFAULT 0,
    created_at    DATETIME(3)  NOT NULL,
    updated_at    DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_sessions_site (site_id),
    KEY idx_sessions_owner (owner_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '对话会话';

-- ---------------------------------------------------------------- 消息
CREATE TABLE IF NOT EXISTS messages (
    id         VARCHAR(32) NOT NULL,
    session_id VARCHAR(32) NOT NULL,
    seq        INT         NOT NULL COMMENT '会话内自增序号',
    role       VARCHAR(16) NOT NULL COMMENT 'user / assistant',
    content    LONGTEXT    NULL,
    events     TEXT        NULL COMMENT '工具事件 JSON 数组',
    created_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_messages_session_seq (session_id, seq),
    KEY idx_messages_session (session_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '会话消息';

-- ---------------------------------------------------------------- 会话附件（图片）
-- ★ 为什么单独一张表，而不是 messages.attachments 这个 JSON 列：
--   图片的生命周期比消息**长半步** —— 它是"先上传、后发送"两段式的：
--     1) POST /api/sessions/{id}/attachments 先把文件落盘、返回一个 id，
--        此刻**还没有 message 行**可以挂（message_id 为 NULL 就是表达这个中间态）；
--     2) 用户点发送时才把 message_id 补上。
--   一个 JSON 列只能表达"已经发出去的消息带了哪些图"，
--   表达不了"这个会话还攒着几张没发的图" —— 那"每条消息最多 4 张"就无处判断。
--   另一条理由：读图 GET /api/attachments/{id} 要按 id 定位并校验会话归属，
--   存 JSON 里就得把整张 messages 表扫一遍。
-- ★ path 存的是**相对 dataRoot 的路径**（uploads/{sessionId}/{uuid}.png），不是绝对路径 ——
--   换机器、改 data-dir 之后老记录还指得对。磁盘名是 uuid + 服务端判定的扩展名，
--   用户原始文件名只进 filename 做展示，**永不参与路径拼接**（那是路径穿越的经典入口）。
-- ★ mime 是**按文件头魔数判出来的**，不是客户端声明的 content-type：
--   JPEG / PNG / GIF / WebP 之外一律拒绝（见 ImageTypes）。
-- ★ uploads 目录**不是**静态资源目录：它既不是站点内容（不该被发布出去），
--   也不能绕过权限 —— 唯一的读法是走接口，那里每次校验会话归属。
CREATE TABLE IF NOT EXISTS attachments (
    id         VARCHAR(32)  NOT NULL,
    session_id VARCHAR(32)  NOT NULL COMMENT '会话 id（权限校验走 session -> owner）',
    message_id VARCHAR(32)  NULL COMMENT '挂在哪条消息上；NULL = 已上传但还没发出去',
    filename   VARCHAR(255) NOT NULL COMMENT '用户上传时的文件名，仅用于展示',
    mime       VARCHAR(64)  NOT NULL COMMENT '按文件头判出来的 MIME（image/png 等）',
    bytes      BIGINT       NOT NULL COMMENT '文件真实字节数',
    path       VARCHAR(512) NOT NULL COMMENT '相对 dataRoot 的路径：uploads/{sessionId}/{uuid}.{ext}',
    created_at DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_attachments_session (session_id),
    KEY idx_attachments_message (message_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '会话附件（用户上传的图片）';

-- ---------------------------------------------------------------- 部署记录
CREATE TABLE IF NOT EXISTS deployments (
    id          VARCHAR(32)  NOT NULL,
    site_id     VARCHAR(32)  NOT NULL,
    slug        VARCHAR(80)  NOT NULL,
    version     INT          NOT NULL,
    entry_path  VARCHAR(120) NULL,
    url         VARCHAR(160) NULL,
    status      VARCHAR(16)  NOT NULL COMMENT 'DEPLOYING / LIVE / FAILED / REMOVED',
    files       INT          NOT NULL DEFAULT 0,
    bytes       BIGINT       NOT NULL DEFAULT 0,
    message     VARCHAR(500) NULL,
    created_at  DATETIME(3)  NOT NULL,
    finished_at DATETIME(3)  NULL,
    PRIMARY KEY (id),
    KEY idx_deployments_site (site_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '部署记录';

-- ---------------------------------------------------------------- 可调业务参数
-- ★ 额度 / 超时 / 上限这类"业务参数"存在这里，不再放 application.yml：
--   管理员在后台改完立刻生效，不需要改配置文件 + 重启。
--   yml 只留密钥（secret-key）、机器位置（data-dir / git-exe）、
--   供应商兜底地址（loom.model.base-urls）、数据源与演示账号 —— 那些不是业务参数。
-- ★ 键名与默认值的唯一来源是 com.loom.common.settings.AppSetting；
--   启动时 SettingsService.seedMissing() 只补库里不存在的键，已存在的一律不动
--   （与 engines / models 的种子同一套语义），所以管理员改过的值不会被重启冲掉。
CREATE TABLE IF NOT EXISTS app_settings (
    setting_key   VARCHAR(64)  NOT NULL COMMENT '设置项键名，例如 model.max-output-tokens',
    setting_value VARCHAR(255) NOT NULL COMMENT '值（一律按字符串存，解析方式看 value_type）',
    value_type    VARCHAR(16)  NOT NULL COMMENT 'INT / LONG / BOOLEAN / STRING',
    description   VARCHAR(200) NULL COMMENT '给管理员看的说明',
    updated_at    DATETIME(3)  NOT NULL COMMENT '最近一次更新时间',
    PRIMARY KEY (setting_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '可调业务参数（不含密钥）';

-- ---------------------------------------------------------------- 审计
CREATE TABLE IF NOT EXISTS audit_logs (
    id           VARCHAR(32)  NOT NULL,
    actor_id     VARCHAR(32)  NOT NULL,
    actor_name   VARCHAR(60)  NULL,
    action       VARCHAR(40)  NOT NULL COMMENT 'SUSPEND_USER/CREATE_ENGINE/...',
    target_type  VARCHAR(16)  NOT NULL COMMENT 'USER/SITE/ENGINE/MODEL',
    target_id    VARCHAR(64)  NULL,
    target_label VARCHAR(80)  NULL,
    reason       VARCHAR(255) NULL,
    created_at   DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_audit_created (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '管理员操作审计（只追加）';
