# 03 · 系统架构（v0.2）

> **v1.0 最终路由**：本文中的 `IP:端口` / `:8090` 预览方案已废弃。最终采用 `sslip.io` + Host 单端口路由，见 [00 最终设计方案](00-final-design.md) 与 [ADR-0010](adr/0010-host-routing.md)。

- 文档版本：v0.2
- 日期：2026-12-03
- 状态：设计基线，待 Phase 0 技术验证
- 关联：[需求](01-requirements.md) · [可行性](02-feasibility.md) · [安全](04-security-and-isolation.md) · [v0.2 变更](08-v0.2-revisions.md) · [工程规范](06-engineering-standards.md)
- 本文与 [08](08-v0.2-revisions.md) 冲突时，以 08 的决策为准；本文负责展开实现结构。

---

## 1. 架构目标

1. **静态优先**：V1 只运行静态站点；不执行用户服务端代码。
2. **私有可控**：私有站点不暴露公网端口，只有所有者登录后可预览。
3. **无域名可用**：只有 IP 也能交付：控制面 `:8080`、预览 `:8090`、公开站点 `:30000–30999`。
4. **Agent 不可信**：Agent 只写工作区，不接触 Docker、数据库、其他租户与公网。
5. **发布可复现**：每次运行结束自动 Git 提交；发布版本绑定 commit；可回滚。
6. **低耦合高内聚**：站点、会话、运行、检查点、预览、发布、计费、管理分模块；通过端口/事件协作。
7. **单节点可交付**：Docker Compose 一键部署；保留未来多节点/域名演进路径。

### 1.1 质量属性优先级

| 优先级 | 属性 | 设计响应 |
| --- | --- | --- |
| 1 | 隔离与安全 | 精确挂载、无特权、无 socket、无公网、私有预览网关 |
| 2 | 数据一致性 | MySQL 事务、唯一约束、状态机、幂等、outbox |
| 3 | 可恢复性 | Git 检查点、版本回滚、任务重试、孤儿清理 |
| 4 | 可维护性 | 模块化单体、端口/适配器、契约测试 |
| 5 | 性能 | SSE、异步任务、索引、预览防抖 |
| 6 | 演进性 | 端口/域名可替换；`SiteRuntime` 预留 |

---

## 2. 系统上下文

```mermaid
flowchart LR
    U[创作者] -->|造站 / 管理| L[织站 Loom]
    V[公开访客] -->|浏览网站中心| L
    V -->|访问 IP:端口| S[公开站点]
    A[管理员] -->|审核 / 下架 / 封禁| L
    L -->|调用 CLI| AG[DSH / Claude Code]
    L -->|OpenAI / Anthropic 协议| M[模型供应商]
    L -->|Docker Compose| D[站点容器]
    D --> S
    O[所有者] -->|8090 预览| P[私有预览网关]
    P --> L
```

外部依赖：

- DSH、Claude Code 的可固定版本镜像/二进制。
- 模型供应商（管理员配置 Base URL + Key）。
- SMTP 邮件服务（注册验证、魔法链接）。
- Docker Engine + Compose（Linux）。
- 备份存储（本地卷/远端对象存储，P1）。

---

## 3. 容器视图

```mermaid
flowchart TB
    subgraph Browser[浏览器]
        PUB[公开访客]
        USER[创作者]
        ADM[管理员]
    end

    subgraph Edge[边缘端口]
        NGX[Nginx 控制面 :8080]
        PGV[Preview Gateway :8090]
        S1[公开站点 Nginx :30001]
        S2[公开站点 Nginx :30002]
    end

    subgraph Control[控制面 · Compose]
        WEB[Vue 静态资源]
        API[Spring Boot API]
        WK[Agent Worker]
        PV[Provisioner]
        MG[Model Gateway]
        DB[(MySQL 8)]
    end

    subgraph Storage[本地卷 /var/lib/loom]
        WS[工作区]
        GIT[Git 裸仓库]
        PRE[预览产物]
        ATT[图片附件]
        ART[发布产物]
    end

    subgraph Sandbox[不可信执行]
        AR[DSH / Claude Code Runner]
        BLD[Preview Builder]
    end

    PUB --> NGX
    USER --> NGX
    ADM --> NGX
    NGX --> WEB
    NGX --> API
    PUB --> S1
    PUB --> S2
    USER --> PGV

    API --> DB
    API --> WK
    API --> MG
    WK --> PV
    PV --> S1
    PV --> S2
    PV --> AR
    WK --> BLD
    AR --> WS
    AR --> ATT
    BLD --> WS
    BLD --> PRE
    BLD --> ART
    WK --> GIT
    API --> GIT
    PGV --> PRE
    MG --> EXT[OpenAI / Anthropic 供应商]
```

### 3.1 组件职责

| 组件 | 职责 | 明确不做 |
| --- | --- | --- |
| Nginx 控制面 :8080 | 提供 Vue、反代 `/api`、安全响应头、基础限流 | 不跑用户站点、不碰 Docker |
| Vue Web | 网站中心、工作台、管理后台三个壳 | 不直连数据库/Docker |
| Spring Boot API | 账号、站点、会话、配额、BYOK、管理、审计 | 不执行 Agent、不直接起容器 |
| Agent Worker | 运行编排、SSE、取消、检查点、预览构建、发布任务 | 不暴露公网 |
| Provisioner | 唯一接触 Docker/Compose 的组件；起停站点、端口映射 | 不解析用户内容 |
| Preview Gateway :8090 | 校验预览 Cookie，提供私有站点预览 | 无 DB、无 Docker、只读 |
| Model Gateway | OpenAI/Anthropic 协议代理、平台 Key/BYOK、额度、usage | 不把 Key 暴露给 Agent |
| MySQL 8 | 事实源、任务队列、额度、Git 元数据、审计 | 不存大文件/密钥明文 |
| 本地卷 | 工作区、Git、预览、附件、产物、备份 | 不直接被公开访问 |
| Agent Runner | 一次性容器，运行 DSH/Claude Code | 不部署、无公网、无 socket |
| Preview Builder | 无网容器，从 `public/` 生成预览/产物 | 不执行用户构建脚本 |

### 3.2 为什么这样拆

- **Agent 与部署分离**：Agent 被提示词注入也不能直接控制 Docker。
- **预览与公开分离**：私有站点没有公网端口；预览网关单独鉴权。
- **控制面与站点分离**：不同端口、不同容器、不同网络；站点 XSS 不影响控制面。
- **检查点在 Agent 外**：Git 历史不可被 Agent 篡改。
- **模型 Key 收口**：只有 Model Gateway 解密，Agent 只拿运行令牌。

---

## 4. 模块划分（低耦合高内聚）

### 4.1 后端模块

```text
com.loom
├── identity       注册、密码、魔法链接、会话、强制下线
├── provider       供应商目录、平台 Key、BYOK、协议适配
├── quota          免费额度、usage、额度切换
├── site           站点、端口、可见性、状态机
├── session        会话、消息、图片、摘要
├── agent          运行编排、DSH/Claude Code 适配器
├── checkpoint     Git 检查点、diff、回滚
├── preview        预览构建、预览 Cookie、网关协作
├── publish        产物校验、发布、下架、健康检查
├── moderation     举报、风险标记
├── admin          用户/会话/站点/供应商/审计
└── platform       错误、幂等、任务、outbox、可观测
```

### 4.2 依赖规则

| 规则 | 说明 |
| --- | --- |
| `site` 不依赖 `agent`/`publish`/Docker | 站点聚合只表达状态与规则 |
| `session` 不依赖具体 Repository | 通过端口访问消息/摘要 |
| `agent` 依赖 `site`/`session` 的应用接口 | 不直接改表 |
| `checkpoint` 只接受 `siteId/runId` | 不依赖 Agent 实现 |
| `preview` 只读产物/站点公开接口 | 不反向修改 |
| `publish` 通过 `SiteRuntimePort` 调用 Provisioner | 不直接 docker |
| `admin` 通过各模块应用服务操作 | 不直接读表 |
| 跨模块事件用 outbox | 禁止直接读对方表 |

### 4.3 前端三个壳

```text
src/shells/
├── public/       产品介绍 + 网站中心（可匿名）
├── workspace/    工作台、我的站点、铸造台、设置（登录）
└── admin/        管理后台（管理员，懒加载，noindex）
```

- 三个壳共享设计系统与 API client，不共享业务 store。
- 管理后台不打包进匿名首屏；路由级代码分割。
- 前端守卫只做体验，权限以 API 为准。

---

## 5. 数据模型（MySQL 8）

### 5.1 核心表

| 表 | 关键字段 | 约束/索引 |
| --- | --- | --- |
| `users` | id, email, handle, password_hash, status, session_version, created_at | email/handle 唯一 |
| `identities` | user_id, provider, subject | 保留给未来 OAuth；V1 可空 |
| `login_tokens` | user_id, token_hash, purpose, expires_at, used_at | 一次性；索引 token_hash |
| `sessions_auth` | id, user_id, token_hash, expires_at, revoked_at | 登录会话 |
| `plans` | max_sites=2, monthly_free_tokens, run_minutes | 默认套餐 |
| `sites` | id, owner_id, name, slug, status, visibility, site_kind, current_version_id, deleted_at, created_at | 活跃 slug 唯一；owner 部分索引 |
| `site_ports` | site_id, port, is_exposed, allocated_at, released_at | port 唯一；公开时 exposed |
| `site_slugs` | slug, site_id, active, released_at | 防抢注，保留 30 天 |
| `site_versions` | id, site_id, seq, git_commit_sha, artifact_path, scan_status, status | `(site_id, seq)` 唯一 |
| `deployments` | id, site_id, version_id, compose_project, container_name, port, status, health, url | 同站点仅一个 ACTIVE |
| `public_listings` | site_id, title, summary, category, cover_path, moderation_status, published_at | 仅 PUBLIC+RUNNING |
| `sessions` | id, owner_id, site_id, agent_id, model_id, system_prompt, status, summary_id, tokens | 索引 `(owner_id, updated_at)` |
| `messages` | id, session_id, seq, role, content, metadata | `(session_id, seq)` 唯一 |
| `session_summaries` | session_id, up_to_seq, summary, token_count, created_at | 版本化 |
| `session_attachments` | id, session_id, message_id, kind, path, mime, size, width, height, sha256 | 私有图片 |
| `runs` | id, session_id, site_id, agent_id, model_id, status, workspace_key, started_at, ended_at, error_code, resource_usage | 状态索引 |
| `tool_calls` | id, run_id, name, args_redacted, result_summary, status, duration_ms | 审计 |
| `git_repositories` | site_id, path, head_sha, size_bytes | 每站一个 |
| `git_commits` | id, site_id, run_id, sha, parent_sha, message, stats_json, created_at | run 可空（回滚提交） |
| `model_providers` | id, name, protocol, base_url, status | 仅管理员维护 |
| `provider_models` | provider_id, upstream_model, display_name, context_window, supports_vision, supports_tools, pricing | 模型目录 |
| `platform_credentials` | provider_id, encrypted_key, key_last4, key_version, status | 平台 Key |
| `user_credentials` | user_id, provider_id, encrypted_key, key_last4, key_version, status, validated_at | BYOK |
| `quota_periods` | user_id, period_start, free_tokens, used_tokens | `(user_id, period)` 唯一 |
| `usage_ledger` | user_id, run_id, provider_id, model, input_tokens, output_tokens, funding_source, cost_estimate | 账本 |
| `risk_flags` | subject_type, subject_id, score, reasons_json, status, reviewed_by, reviewed_at | AI 信号 |
| `reports` | listing_id, reporter_id, reason, status | 举报去重 |
| `audit_logs` | actor, action, target, result, request_id, ip_hash, metadata, created_at | 只追加 |
| `admin_access_audits` | admin_id, action, target, reason, request_id, created_at | 查看会话等 |
| `jobs` | id, type, payload, status, attempts, available_at, locked_by, locked_until | `SKIP LOCKED` |
| `outbox_events` | id, aggregate, event_type, payload, published_at | 事务消息 |
| `idempotency_keys` | user_id, key, request_hash, response_snapshot, expires_at | 主键 `(user_id,key)` |

### 5.2 2 站限额

应用层：

```text
BEGIN
  SELECT id FROM users WHERE id = ? FOR UPDATE;
  SELECT COUNT(*) FROM sites WHERE owner_id = ? AND deleted_at IS NULL;
  IF count >= 2 THEN SITE_LIMIT_REACHED;
  INSERT site + site_port + initial session;
COMMIT
```

数据库层：

- `sites` 插入/恢复触发器再次计数，超限 `SIGNAL SQLSTATE '45000'`；
- `site_ports.port` 唯一；
- 活跃 slug 生成列 + 唯一索引；
- 删除站点时端口保留 30 天，防 URL 被抢注。

### 5.3 端口分配

```text
site_ports:
  site_id  CHAR(36) PK
  port     SMALLINT UNSIGNED UNIQUE
  is_exposed BOOLEAN
  allocated_at DATETIME(6)
  released_at  DATETIME(6) NULL
```

- 端口池 `30000–30999`；启动时校验已占用端口；
- 站点创建时分配，删除 30 天后回收；
- 公开时 `is_exposed=1` 并让 Provisioner 映射；私有 `is_exposed=0` 且停止公网容器。

---

## 6. 状态机

### 6.1 站点

```mermaid
stateDiagram-v2
    [*] --> DRAFT
    DRAFT --> BUILDING: 首次运行
    BUILDING --> READY: 构建/扫描通过（私有可预览）
    BUILDING --> FAILED: 失败/超时
    FAILED --> BUILDING: 重试
    READY --> RUNNING: 公开（端口映射）
    RUNNING --> READY: 取消公开（停止映射）
    RUNNING --> BUILDING: 继续修改
    READY --> BUILDING: 继续修改
    RUNNING --> FAILED: 部署故障
    DRAFT --> DELETED
    READY --> DELETED
    RUNNING --> DELETED
    FAILED --> DELETED
    RUNNING --> BLOCKED: 管理员强制下线
    READY --> BLOCKED: 管理员封禁
    BLOCKED --> READY: 管理员恢复
```

规则：

- `READY`：可私有预览，无公网端口。
- `RUNNING`：公开，端口映射，进入网站中心。
- `BLOCKED`：管理员强制下线；预览也失效。
- 删除软删除 7 天；立即停止容器/端口/索引，URL 410。
- 状态跃迁写审计 + outbox。

### 6.2 运行（Run）

```text
QUEUED → STARTING → RUNNING → SUCCEEDED
                        ├──→ FAILED
                        ├──→ TIMEOUT
                        └──→ CANCELLED
```

- 同一用户同时 1 个运行；同一站点串行。
- 运行终止后：检查点 → 预览重建。
- 超时：Agent 15 分钟；工具 60 秒；预览构建 5 分钟；发布 5 分钟。

### 6.3 部署

```text
PENDING → BUILDING → SCANNING → PROVISIONING → HEALTH_CHECK → ACTIVE
              │           │            │             │
              └───────────┴────────────┴─────────────┴──→ FAILED
FAILED → READY（私有）或 ROLLED_BACK（有上一版本）
```

- 公开发布成功才 `ACTIVE + RUNNING`。
- 私有预览不需要公网部署，只生成预览产物。
- 失败不切端口、不进中心；自动回滚。

---

## 7. 站点创建、预览、发布

### 7.1 创建

```mermaid
sequenceDiagram
    participant U as 用户
    participant API
    participant DB as MySQL
    participant W as Worker

    U->>API: POST /sites（名称/想法/Agent/模型）
    API->>DB: 事务：锁用户行、校验≤2、插入 site/port/session
    API-->>U: 201 {site, session, port}
    U->>API: POST /sessions/{id}/messages
    API->>W: enqueue RUN_AGENT
    API-->>U: SSE
```

### 7.2 实时预览

```text
Agent 文件变更 / 工具调用完成
  → Worker 防抖 2s
  → 复制 public/ 到临时目录
  → Builder 无网校验（类型/大小/路径/扫描）
  → 写入 previews/{siteId}/current
  → API 设置 loom_preview Cookie
  → 浏览器 iframe http://IP:8090/
```

- 预览构建失败只在预览面板显示错误，不终止会话。
- 预览只代表“当前工作区”，不代表已发布。
- 私有站点整个生命周期都可预览；公开站点编辑态也用预览。

### 7.3 公开

```text
发布请求
  → 站点无活动运行
  → 若有未提交变更：先 Git checkpoint
  → 从当前 commit 生成 artifact
  → 扫描（类型/外链/脚本/密钥/内容）
  → Provisioner 启动 site compose，映射 site_port
  → health check（HTTP 200 + 标题/关键标记）
  → 更新 deployment=ACTIVE、site=RUNNING、visibility=PUBLIC
  → 写 public_listings
```

### 7.4 取消公开

```text
→ 停止公开容器/端口映射
→ 删除 public_listings
→ site=READY、visibility=PRIVATE
→ 端口号保留 30 天，URL 不变
→ 所有者仍可通过 8090 预览
```

---

## 8. Agent 运行时

### 8.1 隔离规格

| 维度 | Agent Runner | Preview Builder |
| --- | --- | --- |
| 镜像 | 固定 digest | 固定 digest |
| 用户 | 10001 非 root | 10001 非 root |
| 根文件系统 | 只读 + tmpfs | 只读 + tmpfs |
| 工作区 | `/workspace` 读写 | `/workspace` 只读、`/output` 写 |
| 附件 | `/attachments` 只读 | 不挂载 |
| 网络 | 仅工具/模型网关 | `none` |
| capabilities | drop ALL | drop ALL |
| 特权/socket | 禁止 | 禁止 |
| 资源 | 1 CPU / 1GB / 256 pids / 15min | 0.5 CPU / 512MB / 5min |
| 输出 | 工作区 + 事件 | 预览/产物 |

### 8.2 运行序列

```mermaid
sequenceDiagram
    participant API
    participant W as Worker
    participant P as Provisioner
    participant A as Agent Runner
    participant T as Tool Gateway
    participant M as Model Gateway
    participant G as Checkpoint

    API->>W: RUN_AGENT
    W->>P: create workspace + start container
    P->>A: docker run（workspace + attachments）
    A->>M: 模型请求（运行令牌）
    A->>T: 工具调用（运行令牌）
    T-->>A: 受限结果
    A-->>W: 标准事件流
    W->>P: stop container
    W->>G: auto commit
    W->>W: rebuild preview
    W->>API: update run/site
```

### 8.3 工作区

```text
/workspace/public/        # 唯一发布根，Agent 写这里
/attachments/{imageId}    # 只读图片
```

- 无工作区选择；站点创建时自动绑定。
- Agent 只能看到 `/workspace` 与 `/attachments`。
- `.git`、`.loom`、`node_modules` 不进入产物；Git 仓库在宿主机独立目录。
- 工作区 200MB；文件数 10,000；单文件 5MB。

### 8.4 系统提示词分层

```text
[1] 平台安全策略（代码常量，永不拼接用户输入）
[2] 适配器约束（workspace=/workspace, public/, 工具白名单）
[3] 用户系统提示词（可编辑，长度限制）
[4] 站点上下文（名称、分类、当前 commit、历史摘要）
[5] 本轮用户消息 + 图片
```

- 第 1 层不可被用户覆盖。
- 用户提示词只作为数据；不参与工具/网络/配额决策。
- 切换 Agent 用摘要 + 最近消息 + Git 清单重建，不承诺原生会话迁移。

### 8.5 图片

- 上传：PNG/JPEG/WebP；单张 5MB；每条 4 张。
- 重编码、去 EXIF、最长边 4096；私有存储。
- 只读挂载给 Agent；模型目录标记 `supports_vision`。
- Agent 若要在站点中使用，复制到 `public/assets` 并重新扫描。
- 图片会发给模型供应商；UI 提示。

### 8.6 上下文压缩

- 触发：> 模型窗口 70%。
- 保留安全层、用户偏好、最近 10–12 条、文件清单、最近 commit、TODO。
- 旧消息结构化摘要；工具输出截断；大文件只留路径/hash。
- 摘要存 `session_summaries`；UI 显示。
- 切换 Agent 用摘要；失败提示新会话。

---

## 9. Git 检查点

### 9.1 结构

```text
/var/lib/loom/git/{siteId}.git    # 裸仓库，Agent 不可见
/var/lib/loom/workspaces/{siteId} # Agent 工作区
```

- Agent 不执行 Git；只写文件。
- Worker 使用 JGit（或固定参数 git CLI）；禁用 hooks/remote/凭据。
- 每次运行终止自动提交；无变更跳过。
- 提交信息：`run {runId} {status} · {agent}/{model}`。
- 排除 `.git`、`node_modules`、`.env`、临时文件、符号链接、超大文件。
- 发布版本绑定 commit SHA。

### 9.2 回滚

```text
无活动运行
→ 将目标 commit 树导出到工作区
→ 创建新 commit "rollback to {sha}"
→ 重建预览
→ 公开站点需重新发布
```

- 不改写历史；保留审计。
- 回滚不执行提交中的任何脚本。
- 单次提交 ≤5,000 文件；仓库 ≤500MB。

---

## 10. 模型网关与额度

### 10.1 协议适配

```text
Agent CLI
  → Model Gateway（运行令牌）
  → 选择供应商/协议
  → OpenAI Chat Completions 或 Anthropic Messages
  → 上游模型
```

- 只支持两种协议；不做 Gemini 原生、Cohere 等。
- 协议适配负责：
  - 请求/响应转换（如需要）；
  - 流式 SSE 解析；
  - usage 提取；
  - 错误映射（限流/超时/鉴权/上下文超限）。
- 供应商 Base URL 仅管理员配置；用户不能填任意 URL。

### 10.2 Key 选择

```text
if 用户本次选择 BYOK and 用户有该 provider key:
    use user key; funding=BYOK
else if 本月免费额度未耗尽 and 模型在平台白名单:
    use platform key; funding=PLATFORM
else:
    reject BYOK_REQUIRED / QUOTA_EXHAUSTED
```

- 平台 Key 只存在 Model Gateway；Agent 拿不到。
- BYOK AES-256-GCM 加密，只显示末四位。
- 每次运行预算 + 用户月度额度；超限终止。
- 记录 `usage_ledger`；平台/BYOK 分开。

### 10.3 免费额度

- 默认建议 500,000 tokens/月，管理员可配置。
- 自然月重置；输入+输出计费；图片按视觉 token 估算。
- 平台额度只适用于低成本模型白名单。
- 额度用尽无 BYOK → 阻止新运行，已有运行不中断（或优雅结束，按配置）。

---

## 11. 私有预览网关

```text
浏览器 → http://IP:8090/
  → Preview Gateway
  → 校验 loom_preview（HMAC/过期/siteId/userId）
  → 内部 API 校验 session/user/site 状态
  → 从 previews/{siteId}/current 流式返回
```

- 预览 Cookie：`userId + siteId + sessionVersion + exp + HMAC`，HttpOnly、SameSite=Lax、30 分钟；HTTPS 时 Secure。
- 网关校验签名/过期后，调用内部 `/internal/preview/authorize` 检查用户状态、`sessionVersion`、站点所有权、站点未删除。
- 无 Cookie/伪造/过期 → 401；非所有者 → 403。
- 网关只读、无 DB、无 Docker；只挂载预览卷。
- 同一浏览器一次预览一个站点；切换更新 Cookie。
- 预览网关与公开站点网络隔离。
- 预览内容设置 CSP、`X-Content-Type-Options`、`frame-ancestors`（仅控制面）。

---

## 12. 管理后台

### 12.1 权限

- `admin.users.read/manage`
- `admin.conversations.read`（高风险，需 reason）
- `admin.sites.manage`
- `admin.providers.manage`
- `admin.risk.review`
- `admin.audit.read`

### 12.2 能力

- 用户：查询、封禁、强制下线（`session_version++`）、额度调整。
- 会话：按用户/站点/会话检索；只读；消息/工具/风险；敏感字段脱敏；写审计。
- 站点：强制下线、取消公开、删除、查看部署/扫描/版本。
- 风险：自动评分 + 原因 + 证据；人工复核；误报标记；不自动封禁。
- 供应商：平台 Key 管理、模型上下架、健康检查。
- 审计：按 `requestId/runId/siteId/userId` 检索。

### 12.3 强制下线语义

```text
forceLogout(user):
  session_version += 1
  revoke auth sessions
  close SSE connections
  preview sessions invalid（API 校验失败）
  running runs: cancel（可选）
```

```text
forceOffline(site):
  stop public container / remove port mapping
  delete public listing
  site = BLOCKED
  preview denied
```

---

## 13. 网络与端口

### 13.1 暴露面

| 端口 | 用途 | 公网 | 认证 |
| --- | --- | --- | --- |
| 8080 | 控制面 | 建议仅 VPN/内网 | 登录/Cookie |
| 8090 | 私有预览 | 是（但需 Cookie） | 预览 Cookie + 会话 |
| 30000–30999 | 公开站点 | 是 | 无（公开） |
| 3306 | MySQL | 否 | 仅内部 |
| 其他内部 | API/Worker/Provisioner | 否 | 内部网络 |

### 13.2 Docker 网络

| 网络 | 成员 | 出网 | 说明 |
| --- | --- | --- | --- |
| `control` | API、Worker、Provisioner、MG、MySQL | 否 | 内部服务 |
| `sandbox` | Agent Runner、Tool Gateway、Model Gateway | 否 | `internal: true` |
| `model-egress` | Model Gateway | 是（白名单） | 唯一模型出口 |
| `site-edge` | 公开站点容器 | 否 | 仅端口映射，不接控制面 |
| `preview` | Preview Gateway | 否 | 只读预览卷 |

- 公开站点容器不加入 `control`/`sandbox`。
- Agent 不加入 `control`/`site-edge`。
- Provisioner 是唯一接触 Docker socket 的组件；socket 用专用 rootless daemon 或受限代理。
- Traefik 不需要；未来域名时再加边缘层。

### 13.3 HTTP 风险

- 无域名阶段没有 TLS；控制面登录 Cookie/密码可能被窃听。
- 建议控制面仅 VPN/内网；公开站点端口可公网。
- 若要公网登录，至少给控制面使用免费 DDNS + Let's Encrypt。
- Cookie 不按端口隔离；公开站点 Nginx 会收到控制面 Cookie（HttpOnly），必须不记录/不回显；API 写操作校验 CSRF/Origin。

---

## 14. API 设计

### 14.1 约定

- `/api/v1`；JSON；UTC ISO-8601；UUID。
- 会话 Cookie + CSRF；失败统一错误码。
- 幂等键：创建站点、发消息、发布、删除。
- 分页 cursor；管理端搜索 POST + reason。
- 异步返回 `202 + jobId`。

### 14.2 主要端点

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/auth/register` | 邮箱密码注册 |
| POST | `/auth/login` | 密码登录 |
| POST | `/auth/magic-link` | 发送魔法链接 |
| POST | `/auth/magic-link/consume` | 消费 |
| POST | `/auth/logout` | 退出 |
| GET | `/me` | 用户/额度 |
| GET | `/me/quota` | 免费额度 |
| GET | `/me/credentials` | BYOK 列表（末四位） |
| POST | `/me/credentials/{providerId}` | 添加/替换 |
| DELETE | `/me/credentials/{providerId}` | 删除 |
| GET | `/catalog/agents` | DSH/Claude Code |
| GET | `/catalog/models` | 兼容模型 |
| GET/POST | `/sites` | 列表/创建（≤2） |
| GET/PATCH/DELETE | `/sites/{id}` | 详情/改名/删除 |
| POST | `/sites/{id}/publish` | 公开 |
| POST | `/sites/{id}/unpublish` | 取消公开 |
| POST | `/sites/{id}/preview-session` | 设置预览 Cookie |
| GET | `/sites/{id}/checkpoints` | Git 时间线 |
| GET | `/sites/{id}/checkpoints/{sha}/diff` | 变更 |
| POST | `/sites/{id}/rollback` | 回滚 |
| GET/POST | `/sessions` | 会话 |
| GET/PATCH | `/sessions/{id}` | 详情/配置 |
| POST | `/sessions/{id}/messages` | SSE |
| POST | `/sessions/{id}/attachments` | 图片 |
| POST | `/sessions/{id}/cancel` | 取消 |
| GET | `/center/sites` | 公开中心 |
| POST | `/admin/conversations/search` | 查看会话（reason） |
| POST | `/admin/users/{id}/force-logout` | 强制下线 |
| POST | `/admin/sites/{id}/offline` | 强制下线站点 |
| GET/POST | `/admin/risk-flags` | 风险 |
| GET/POST | `/admin/providers` | 供应商 |
| GET | `/admin/audit` | 审计 |
| POST | `/internal/preview/authorize` | 预览网关内部授权（非公网） |

### 14.3 SSE 事件

```text
run.started
message.delta
tool.started / tool.finished
preview.updated
checkpoint.created
deploy.updated
run.finished / run.error
```

- 每条事件有 `id`；`Last-Event-ID` 续传。
- 事件持久化，断线补发；心跳 15s。
- 前端不靠流式文本推断成功，以服务端最终状态为准。

### 14.4 错误码

`SITE_LIMIT_REACHED`、`SITE_NOT_READY`、`RUN_ALREADY_ACTIVE`、`AGENT_OFFLINE`、`MODEL_NOT_COMPATIBLE`、`QUOTA_EXHAUSTED`、`BYOK_REQUIRED`、`BYOK_INVALID`、`VISION_NOT_SUPPORTED`、`PREVIEW_UNAUTHORIZED`、`PREVIEW_EXPIRED`、`CHECKPOINT_BUSY`、`ROLLBACK_CONFLICT`、`PORT_EXHAUSTED`、`SCAN_BLOCKED`、`ADMIN_REASON_REQUIRED`。

---

## 15. 任务、幂等与一致性

- 任务表 `jobs` + `SELECT ... FOR UPDATE SKIP LOCKED`；`attempts/available_at/locked_until`。
- 业务唯一键去重：`PUBLISH:{siteId}:{versionId}`、`RUN:{sessionId}:{seq}`。
- 状态机 CAS 更新；重复任务幂等。
- 失败重试 3 次，指数退避；进入 `DEAD` 告警，可管理端重放。
- outbox 保证数据库变更与事件发布一致。
- 每 5 分钟对账：容器/端口/预览/运行/临时卷。
- 容器标签：`loom.siteId`、`loom.version`、`loom.runId`。

---

## 16. 部署拓扑

### 16.1 控制面 Compose

```yaml
services:
  nginx:        # :8080，Vue + /api
  web:          # Vue 静态资源
  api:          # Spring Boot
  worker:       # Agent/预览/发布
  provisioner:  # 唯一 Docker/Compose 客户端
  preview-gateway: # :8090
  mysql:        # MySQL 8
volumes:
  mysql-data:
  loom-data:
```

### 16.2 站点 Compose（Provisioner 生成）

```yaml
services:
  site:
    image: nginx:1.27-alpine@sha256:...
    read_only: true
    user: "101:101"
    cap_drop: [ALL]
    security_opt: [no-new-privileges:true]
    pids_limit: 64
    mem_limit: 64m
    cpus: 0.25
    volumes:
      - ./current:/usr/share/nginx/html:ro
      - ./nginx.conf:/etc/nginx/nginx.conf:ro
    ports:
      - "30001:8080"   # 仅公开站点
    networks: [site-edge]
    restart: unless-stopped
```

- 私有站点：不生成 `ports`，不启动公开容器（预览由网关提供）。
- 取消公开：停止该项目并移除 `ports`。
- 删除：停止 + 删除项目 + 移除端口 + 30 天后回收端口。
- 站点模板固定；用户不能改镜像/挂载/端口。

### 16.3 配置

- `DATABASE_*`、`SESSION_SECRET`、`PREVIEW_SECRET`、`MASTER_KEY`、`SMTP_*`、`AGENT_IMAGE_*`、`SITE_PORT_RANGE`。
- Secret 通过环境/文件注入；不写镜像/仓库。
- 生产与测试独立数据库/密钥/端口范围。

---

## 17. 可观测性

| 指标 | 说明 |
| --- | --- |
| `loom_http_requests` | API P95 |
| `loom_agent_runs_total{status}` | 成功率 |
| `loom_agent_run_duration` | 时长 |
| `loom_preview_build_total{status}` | 预览失败 |
| `loom_checkpoint_total{status}` | Git 提交 |
| `loom_site_health` | 公开站点 |
| `loom_model_tokens_total{funding}` | 平台/BYOK |
| `loom_quota_exhausted_total` | 额度触发 |
| `loom_preview_auth_failures` | 预览安全 |
| `loom_jobs_depth` | 队列 |

- 结构化日志；`requestId/runId/siteId/deploymentId`。
- 不记录 Cookie、Key、完整提示词、图片内容。
- 管理端敏感访问单独审计。
- 告警：构建失败率、站点 5xx、磁盘、MySQL 连接、额度异常、预览 401 暴增。

---

## 18. 扩展与演进

| 阶段 | 形态 | 触发 |
| --- | --- | --- |
| V1 | 单节点 Compose；端口 + 预览网关 | 个人项目 |
| V1.5 | 控制面多副本；Worker 独立；域名/TLS | 用户增长/需要 HTTPS |
| V2 | 多节点站点运行时；对象存储；Redis | 站点数/可用性 |
| V3 | 动态站点（独立阶段） | 明确需求 + 重新安全设计 |

**域名演进**：`IP:PORT` → `<slug>.sites.domain`；站点/版本/Git 不变；旧 URL 301。

**动态站点演进**：`SiteRuntimePort` 增加 `DYNAMIC` 实现；需独立数据库/网络/备份/沙箱，不在 V1 承诺。

---

## 19. 故障处理

| 故障 | 行为 |
| --- | --- |
| Agent OOM/超时 | 杀掉、标记失败、保留工作区、自动检查点、可重试 |
| 预览构建失败 | 预览显示错误；会话继续 |
| Git 提交失败 | 运行标记 `CHECKPOINT_FAILED`，阻止发布；可重试 |
| 端口冲突 | 重新分配并记录；启动失败告警 |
| 公开站点健康失败 | 不切端口；回滚上一版本 |
| MySQL 故障 | 控制面只读/不可用；公开站点继续 |
| 预览网关故障 | 私有站点无法预览；公开站点不受影响 |
| Model Gateway 故障 | 运行失败/排队；不影响已发布站点 |
| 强制下线 | 立即停端口/会话/预览；写审计 |
| 磁盘满 | 停止新运行/发布，告警；清理临时预览/旧产物 |

---

## 20. 技术栈

| 层 | 选型 |
| --- | --- |
| 前端 | Vue 3.5 + TypeScript + Vite + Vue Router + Pinia + @tanstack/vue-query |
| UI | Tailwind CSS + CSS 变量 + Reka UI + Lucide |
| 后端 | Java 21 + Spring Boot 3.x + Spring Security + JPA/JdbcClient |
| 数据库 | MySQL 8.0+ + Flyway |
| 队列 | MySQL `SKIP LOCKED` |
| 缓存 | Caffeine（单机） |
| 文件 | 本地卷 + `ArtifactStore` 端口 |
| Git | JGit |
| 边缘 | Nginx :8080；站点 Nginx |
| 部署 | Docker Compose + 每站 Compose |
| 测试 | JUnit 5、Testcontainers MySQL、Vitest、Playwright、k6 |

---

## 21. 未决架构问题

| # | 问题 | 时点 |
| --- | --- | --- |
| A1 | 免费额度具体值 | Phase 0 成本测试 |
| A2 | 控制面是否只允许 VPN | 部署前 |
| A3 | 是否使用免费 DDNS + TLS | 部署前 |
| A4 | 图片识图在 DSH/Claude Code 的实际支持 | Phase 0 |
| A5 | Claude Code 模型映射与鉴权 | Phase 0 |
| A6 | Agent 镜像维护者/digest | Phase 0 |
| A7 | 公开站点是否自动审核 | 上线前 |
| A8 | 管理后台会话查看的隐私告知 | 上线前 |
| A9 | 动态站点阶段的需求与预算 | 未来 |

---

## 22. 架构验收

- [ ] 私有站点无公网端口；未登录/他人访问预览 401/403。
- [ ] 公开站点 `IP:端口` 可访问；取消公开立即停映射并移除中心。
- [ ] 2 站限额并发不可突破。
- [ ] Agent 无 Docker socket/宿主目录/公网。
- [ ] Git 自动提交、回滚、发布绑定 commit。
- [ ] 实时预览 2 秒内更新；失败不阻塞会话。
- [ ] 免费额度/BYOK 双轨生效；Key 不泄漏。
- [ ] 管理后台会话查看需 reason + 审计。
- [ ] 强制下线使用户会话/预览失效。
- [ ] 控制面故障不影响已运行公开站点。
- [ ] Compose 一键部署可复现。
