# 06 · 工程规范

> **v0.2 修订提示**：工程原则、测试、CI/CD、Git 协作仍有效。技术栈相关章节（React/PostgreSQL/Redis/MinIO）已被 [08 · v0.2 设计变更](08-v0.2-revisions.md) 覆盖：Vue 3 + Spring Boot + MySQL 8 + Docker Compose；本地文件卷替代 MinIO；Caffeine/MySQL 替代 Redis；新增 JGit 检查点、BYOK 加密、预览网关。实现前以 08 为准。

- 文档版本：v0.1（v0.2 局部覆盖）
- 日期：2026-12-03
- 适用范围：控制面后端、前端、Worker、Provisioner、Agent 适配器、部署脚本与测试。
- 原则：**约束靠工具，不靠自觉；安全靠边界，不靠注释。**

---

## 1. 工程原则

1. **先领域，后框架**：业务规则在 domain/application 层，不散落在 Controller、Vue 组件或 SQL 中。
2. **显式优于隐式**：状态机、权限、幂等、错误码必须显式建模。
3. **不可信输入**：所有用户输入、Agent 输出、第三方响应都校验。
4. **小步提交，可回滚**：每个 PR 可独立部署，数据库迁移向后兼容。
5. **可观测是一等公民**：新增关键路径必须带日志、指标、追踪。
6. **不重复造轮子**：Agent、认证、对象存储使用成熟组件；只自研产品差异。
7. **不为未来过度设计**：V1 单节点，不提前引入 Kafka、Service Mesh、微服务。

---

## 2. 仓库结构

```text
loom/
├── README.md
├── docs/                          # 本设计文档与 ADR
├── backend/
│   ├── settings.gradle.kts
│   ├── build.gradle.kts
│   ├── loom-api/                  # Spring Boot API 入口
│   ├── loom-worker/               # Agent/预览/发布任务
│   ├── loom-provisioner/          # 唯一 Docker/Compose 适配器
│   ├── loom-preview-gateway/      # 私有预览网关（:8090）
│   ├── loom-core/
│   │   └── src/main/java/com/loom/
│   │       ├── identity/
│   │       ├── provider/          # OpenAI/Anthropic、平台 Key、BYOK
│   │       ├── quota/
│   │       ├── site/
│   │       ├── session/
│   │       ├── agent/
│   │       ├── checkpoint/        # JGit 检查点与回滚
│   │       ├── preview/
│   │       ├── publish/
│   │       ├── moderation/
│   │       ├── admin/
│   │       └── platform/
│   └── loom-test-support/         # Fake Agent/Model、测试夹具
├── frontend/
│   ├── src/
│   │   ├── shells/                # public / workspace / admin 三个壳
│   │   ├── features/              # auth、center、sites、studio、checkpoints、providers、admin
│   │   ├── components/ui/         # 无业务语义的基础组件
│   │   ├── lib/                   # API client、格式化、composables
│   │   ├── styles/                # tokens、全局样式
│   │   └── main.ts
│   ├── e2e/
│   └── public/
├── agent-images/                  # DSH / Claude Code Runner 镜像
├── deploy/
│   ├── compose.yaml               # 控制面 :8080 / 预览 :8090
│   ├── compose.dev.yaml
│   ├── site.compose.tpl.yaml      # 公开站点模板（端口映射）
│   ├── nginx/
│   └── scripts/
├── contracts/                     # OpenAPI、SSE schema、Agent 事件 schema
└── .github/workflows/
```

规则：

- 根目录不放业务代码；构建产物不入库。
- `docs/` 与代码同仓，ADR 编号递增。
- 生成物（OpenAPI client、数据库 schema 文档）由 CI 生成，不手改。
- 每个模块有自己的 `package-info.java` 说明职责与允许依赖。

---

## 3. 后端规范（Java / Spring Boot）

### 3.1 版本与工具

- Java 21 LTS；Spring Boot 3.x；Gradle Kotlin DSL。
- 格式化：Spotless + google-java-format。
- 静态分析：Error Prone、SpotBugs、ArchUnit、OWASP Dependency-Check。
- API 文档：springdoc-openapi，契约先行。
- 测试：JUnit 5、AssertJ、Mockito（仅边界）、Testcontainers、WireMock。

### 3.2 包结构

每个业务模块采用分层：

```text
com.loom.site
├── api/              # Controller、DTO、错误映射
├── application/      # 用例服务、事务边界、命令/查询
├── domain/           # 聚合、值对象、领域服务、领域事件
└── infrastructure/   # JPA/JDBC、外部适配器
```

依赖方向：

```text
api → application → domain
infrastructure → domain/application（实现端口）
domain 不依赖 Spring/JPA/HTTP
```

- 禁止 `domain` 引入 `org.springframework.*`、`jakarta.persistence.*`、`com.fasterxml.jackson.*`。
- 跨模块只调用 `application` 的公开接口，不直接依赖对方 `infrastructure`。
- 不用 `common/utils` 垃圾桶；通用能力放 `platform`。

### 3.3 命名

| 类型 | 规范 | 示例 |
| --- | --- | --- |
| 聚合 | 单数名词 | `Site`、`Session` |
| 值对象 | 名词 | `Slug`、`SiteName`、`RunId` |
| 命令 | `Verb + Noun + Command` | `CreateSiteCommand` |
| 查询 | `Get + Noun + Query` | `GetSiteQuery` |
| 应用服务 | `Verb + Noun + Service` | `PublishSiteService` |
| 端口 | `Noun + Port` / `Noun + Gateway` | `AgentRunnerPort`、`ModelGateway` |
| 适配器 | `Vendor + Noun + Adapter` | `ClaudeCodeAgentAdapter` |
| 异常 | `Noun + Exception` | `SiteLimitReachedException` |
| 事件 | 过去式 | `SitePublished`、`RunFailed` |

### 3.4 对象与数据

- API DTO 使用 `record`；不与 JPA Entity 混用。
- Entity 不暴露到 Controller；通过 `Mapper` 转 DTO。
- 禁止返回 `null` 集合；使用 `List.of()`。
- 时间统一 `Instant`（UTC），MySQL 用 `DATETIME(6)`；前端本地化展示。
- 金额 `BigDecimal` + 币种；禁止 `double`。
- ID 使用 UUID（推荐 v7，按时间可排序）；对外不暴露自增 ID。
- 枚举入库用字符串，不用 ordinal；新增值需兼容旧数据。

### 3.5 事务与一致性

- 事务边界在 `application` 层，不在 Controller/Repository。
- 一个用例一个事务；跨服务/Agent 调用不在数据库事务内。
- 状态变更使用乐观锁 `version` 或 `SELECT ... FOR UPDATE`；冲突返回 `409`。
- 领域事件通过 outbox 发布；禁止“先提交数据库，再直接发消息”。
- 幂等键表 + 请求哈希，重复请求返回首次结果。
- 批量任务分页处理，避免长事务。

### 3.6 校验与错误

- Controller 入参 `@Valid`；DTO 上放格式校验，业务校验放 application/domain。
- 错误统一为 `ProblemDetail` 风格：

```json
{
  "type": "https://loom.site/errors/site-limit-reached",
  "title": "站点限额已满",
  "status": 409,
  "code": "SITE_LIMIT_REACHED",
  "detail": "每个账号最多拥有 2 个站点。",
  "requestId": "req_..."
}
```

- 领域异常 → 应用异常 → HTTP 映射，集中处理；不在 Controller 写 `try/catch`。
- 不把堆栈、SQL、内部路径返回给客户端；日志保留 `requestId`。
- 错误码常量大写蛇形，前后端共享枚举/契约。

### 3.7 日志

- SLF4J + 结构化 JSON；禁止 `System.out`。
- 参数化日志：`log.info("site published siteId={} version={}", ...)`。
- 必带：`requestId`、`userId`（哈希）、`siteId`、`runId`、`deploymentId`（适用时）。
- 不记录：密码、Cookie、Authorization、完整提示词、模型密钥、用户隐私。
- 异常记录 `errorCode` 与安全上下文；不记录不可信原文。
- Agent 原始输出单独收集、脱敏、限长。

### 3.8 并发与异步

- API 默认无状态；不在本地内存保存会话状态。
- SSE 连接使用虚拟线程或异步 Servlet，避免阻塞平台线程池。
- 长任务入队，不在 HTTP 请求内同步执行构建/部署。
- 外部调用设置连接/读取超时、重试（仅幂等）、熔断。
- 线程池/队列有界，拒绝策略明确并监控。
- 取消通过协作式中断 + 进程 kill 双保险。

### 3.9 持久化

- Flyway 管理 schema；迁移文件不可修改已发布版本。
- 迁移必须向后兼容：先加列/表，再发代码，再删旧列。
- 所有外键、唯一约束、检查约束显式命名。
- 查询必须走索引；新增查询附 `EXPLAIN` 证据。
- 禁止 `SELECT *` 到实体；列表查询用投影。
- 大字段/产物不进数据库；放本地文件卷（`ArtifactStore` 端口，未来可换 S3/MinIO）。
- 软删除用 `deleted_at`，所有查询显式过滤。

### 3.10 安全编码

- 禁止字符串拼接 shell/命令；使用参数数组 + 白名单。
- 禁止把用户输入拼进路径；使用 `PathSafety` 组件。
- 禁止把用户输入拼进 SQL/JPQL；参数化。
- 禁止 `ObjectMapper` 反序列化未知类型；禁用多态默认类型。
- 禁止在日志/异常中输出密钥。
- 文件上传必须类型嗅探 + 重编码 + 去 EXIF + 大小/尺寸限制 + 随机名。
- 服务端请求必须禁内网/元数据，使用独立出口；BYOK 供应商 Base URL 只能由管理员配置。
- 管理接口单独鉴权，不能只靠“URL 不公开”。
- BYOK/平台 Key 使用 AES-256-GCM 加密；master key 从环境/Secret 注入；禁止明文落库/落日志。
- 预览 Cookie 必须 HttpOnly、短时、HMAC 签名；预览网关校验站点所有权。
- Git 操作只允许可信服务使用 JGit；禁用 hooks、remote、凭据；禁止把用户输入拼进 git 参数。
- 管理后台查看会话必须要求 `reason`、写审计、脱敏；不得批量导出无审计。
- 强制下线必须递增 `session_version`，使会话与预览失效。

### 3.11 代码示例（规范示意）

```java
// 应用服务：事务边界清晰，限额与插入同事务
@Transactional
public SiteView createSite(CreateSiteCommand command, UserId ownerId) {
    quotaService.assertCanCreateSite(ownerId); // 锁用户行 + 计数
    Site site = Site.create(ownerId, command.name(), slugService.allocate(command.name()));
    siteRepository.save(site);
    eventPublisher.publish(new SiteCreated(site.id(), ownerId));
    return siteMapper.toView(site);
}
```

```java
// 禁止：字符串拼接命令
ProcessBuilder pb = new ProcessBuilder("sh", "-c", "docker compose -f " + path + " up");
```

```java
// 正确：固定参数、强类型、无 shell
ProcessBuilder pb = new ProcessBuilder("docker", "compose", "-p", project, "-f", composeFile, "up", "-d", "--wait");
```

---

## 4. 前端规范

### 4.1 技术栈

- Vue 3.5 + TypeScript strict + Vite。
- Vue Router（路由）+ Pinia（纯 UI 状态）+ TanStack Query for Vue（服务端状态）。
- Tailwind CSS + CSS 变量 + Reka UI（无头可访问组件）。
- Zod 校验 API 响应/表单；OpenAPI 生成类型。
- Lucide 图标。
- 测试：Vitest + Vue Testing Library + Playwright。

### 4.2 目录与边界

```text
src/
├── shells/
│   ├── public/        # 产品介绍 + 网站中心
│   ├── workspace/     # 工作台、站点、铸造台、设置
│   └── admin/         # 管理后台（懒加载、noindex）
├── features/studio/
│   ├── api/           # query/mutation composables，只在此处 fetch
│   ├── components/    # 业务组件
│   ├── composables/   # 业务逻辑
│   ├── views/         # 页面级组件
│   ├── schemas/       # Zod
│   └── types.ts
├── components/ui/     # 无业务语义的基础组件
├── lib/               # API client、格式化、composables
└── styles/            # tokens、全局样式
```

规则：

- 组件不直接 `fetch`；统一走 `lib/api/client` 或 feature `api`。
- 服务端状态放 TanStack Query，不用 Pinia 复制；Pinia 仅放纯 UI 状态（面板开合/草稿）。
- 页面组件只做组合；复杂逻辑抽 composable。
- `<script setup lang="ts">` 优先；禁止巨型组件（>300 行拆分为 composable/子组件）。
- Props/emits 使用类型声明；禁止 `defineProps<any>()`。
- 基础 UI 组件不包含业务文案/业务字段。
- 禁止跨 feature 深层引用；共享能力上移 `components/ui` 或 `lib`。
- 三个壳共享设计系统，不共享业务 store；管理后台路由独立懒加载。

### 4.3 TypeScript

- `strict: true`；禁止 `any`（确需用 `unknown` + 收窄）。
- API 类型由 OpenAPI 生成；不手写重复类型。
- 使用 discriminated union 建模状态；禁止 `string` 魔法值。
- 表单用 Zod schema 推导类型；错误信息中文。
- 日期/时区用 `Intl` 或 date-fns；统一从 UTC 转本地。
- 禁止 `v-html` 渲染用户/Agent 内容；确需时用 DOMPurify + 白名单，且预览必须走独立预览网关。

### 4.4 样式

- 只使用设计 Token；禁止组件里写十六进制颜色（站点主题除外）。
- Tailwind 类按布局→间距→颜色→状态排序；复杂样式抽 `cn()`。
- 响应式 mobile-first；断点统一。
- 不使用 `!important`；不覆盖第三方组件内部结构。
- 动画遵循 `prefers-reduced-motion`。
- 图标 + 文字表达状态，不只靠颜色。

### 4.5 数据获取与 SSE

- Query key 统一：`['sites', userId]`、`['site', id]`。
- Mutation 成功后精确失效相关 query，不整页刷新。
- SSE 用 `fetch` + `ReadableStream`，解析事件；断线指数退避。
- 流式文本批量合并（每 50–100ms 刷新），避免每字触发响应式更新。
- 重连携带 `Last-Event-ID`；消息按 `seq` 去重。
- 预览 iframe 指向 `:8090` 预览网关，加 `sandbox` 与 `title`；不把控制面 token 写入 iframe URL。

### 4.6 可访问性

- 语义化 HTML；按钮用 `<button>`，链接用 `<a>`。
- 表单 label 关联；错误 `aria-describedby`；焦点管理。
- Dialog/Drawer 焦点陷阱与 Esc 关闭。
- 所有图标按钮有 `aria-label`。
- 键盘可达；焦点可见。
- 颜色对比达标；支持 200% 缩放。
- 流式区域 `aria-live="polite"`，按段落播报。

### 4.7 性能

- 路由级代码分割；重组件懒加载（编辑器、图表、二维码）。
- 图片 `width/height` 或 `aspect-ratio` 占位；懒加载 + 压缩格式。
- 首屏不加载大字体全量；字体子集 + `font-display: swap`。
- 列表虚拟化仅在超过 100 项时引入。
- 监控 Web Vitals；LCP < 2.5s、CLS < 0.1、INP < 200ms。

---

## 5. API 契约规范

- OpenAPI 3.1 为事实源；先改契约，再改代码。
- 路径复数名词、kebab-case：`/sites/{id}/deployments`。
- 版本放路径：`/api/v1`；破坏性变更升 v2。
- 成功：`200/201/202/204`；创建返回 `Location`；异步返回 `202 + jobId`。
- 分页：`cursor` + `limit`；响应 `nextCursor`。
- 过滤：明确白名单，不接受任意字段。
- 幂等：`Idempotency-Key`；保存请求哈希与响应快照，24 小时。
- 乐观并发：`ETag/If-Match` 或 `version` 字段。
- 时间 ISO-8601 UTC，带 `Z`。
- 错误统一结构 + 稳定错误码。
- 不在 URL 放敏感信息；不在日志打印请求体全文。
- 破坏性/管理操作要求 `reason` 字段并审计。

---

## 6. 数据库规范

- MySQL 8.0+ / InnoDB / `utf8mb4`；表名复数蛇形，列名蛇形。
- 主键 `CHAR(36)` UUID；外键 `xxx_id`；时间 `DATETIME(6)` UTC。
- 所有表有 `created_at`；可变表有 `updated_at`；软删除表有 `deleted_at`。
- 唯一约束命名：`uq_sites_active_slug`；索引：`idx_sites_owner_active`。
- 金额/成本 `DECIMAL(12,6)`；禁止 `FLOAT/DOUBLE`。
- JSON 仅用于非关键/可变元数据；关键字段结构化。
- 活跃 slug 用生成列 + 唯一索引；端口用 `site_ports.port` 唯一。
- 2 站限额用事务锁 + 触发器 `SIGNAL` 兜底。
- 队列用 `SELECT ... FOR UPDATE SKIP LOCKED`，索引 `(status, available_at)`。
- 大对象不进库；存本地路径 + sha256（`ArtifactStore` 端口）。
- 迁移不可回滚依赖；必须提供向前修复脚本。
- 生产变更前在 staging 用接近生产数据量验证。

---

## 7. 测试策略

### 7.1 测试金字塔

| 层 | 范围 | 工具 | 目标 |
| --- | --- | --- | --- |
| 单元 | domain/application、纯函数、路径校验 | JUnit 5 + AssertJ | 快、覆盖核心规则 |
| 切片 | Controller、Repository、安全 | MockMvc + Testcontainers | 契约与 SQL |
| 集成 | API + MySQL + 本地文件卷 + Fake Agent/Model | Testcontainers MySQL + WireMock | 关键链路 |
| 契约 | Agent 事件、模型网关、OpenAPI | 录制 fixture / schema | 升级不破坏 |
| E2E | 造站 → 发布 → 访问 → 限额 → 删除 | Playwright + Fake Agent | 用户旅程 |
| 安全 | 路径/网络/权限/CSRF/扫描 | 专用测试套件 | 门禁 |
| 性能 | API、SSE、构建队列 | k6 | 达标 |
| 可访问性 | 关键页面 | axe + 人工 | WCAG AA |

### 7.2 必须覆盖的测试

- 2 站限额并发（100 并发，最多 2 成功）。
- 路径穿越 20+ 变体、符号链接、硬链接、编码绕过。
- 跨租户 IDOR（站点/会话/版本/部署）。
- SSE 断线重连、重复消息、乱序。
- 发布失败回滚、健康检查失败、重复发布幂等。
- 删除站点后容器/路由/索引清理。
- Agent 取消后进程与容器清理。
- 扫描阻断与 fail closed。
- 模型密钥/BYOK 不出现在响应/日志/产物；仅末四位可读。
- 私有站点无公网端口；未登录/他人访问预览 401/403。
- 平台额度耗尽后无 BYOK 阻止运行；有 BYOK 正常调用。
- Git 自动提交、无变更跳过、回滚生成新提交、Agent 不可见 `.git`。
- 图片重编码/去 EXIF/尺寸限制/模型视觉能力校验。
- 上下文压缩触发后保留安全层与最近消息。
- 预览网关 Cookie 过期/伪造/他人站点访问被拒绝。
- 前端关键页面的键盘与 axe。

### 7.3 测试数据

- 使用工厂构造，不共享可变 fixture。
- 时间注入 `Clock`，不依赖 `Instant.now()`。
- 外部服务用 Fake/WireMock；E2E 用 Fake Agent，不调用真实模型。
- 测试隔离：每个测试独立事务/独立库；Testcontainers 每套一次启动。
- 不把生产数据复制到测试。

### 7.4 覆盖率

- 核心域（site/quota/session/deployment/security）行覆盖 ≥ 80%，分支 ≥ 70%。
- 不追求全局数字；关键规则必须有测试。
- 覆盖率下降的 PR 需要说明。

---

## 8. CI/CD

### 8.1 流水线

```text
PR:
  1. 格式/静态检查（Spotless、ESLint、tsc）
  2. 单元测试 + ArchUnit
  3. 前端构建 + bundle 分析
  4. 集成测试（Testcontainers）
  5. OpenAPI 契约校验
  6. 依赖/镜像漏洞扫描（Trivy）
  7. E2E（Fake Agent，Chromium）
  8. 安全测试（路径/权限）
  9. 预览环境部署（可选）

main:
  1. 以上全部
  2. 构建镜像 + SBOM + 签名（Cosign）
  3. 推送镜像仓库
  4. 部署 staging
  5. 冒烟 + 合成探测
  6. 手动批准 → 生产
```

### 8.2 门禁

- 编译/格式/类型检查必须通过。
- 核心测试失败阻断。
- Critical/High 漏洞阻断；例外需安全负责人签字。
- 数据库迁移必须通过 staging 演练。
- 破坏性 API 变更必须版本升级 + 迁移说明。
- 未通过安全测试（T01–T30）不得发布公开 Beta。

### 8.3 环境

| 环境 | 用途 | Agent | 数据 |
| --- | --- | --- | --- |
| local | 开发 | Fake Agent/Mock Model | 本地种子 |
| staging | 集成/验收 | 真实 Agent + 测试模型 | 脱敏/合成 |
| production | 线上 | 真实 Agent + 生产模型 | 真实 |

- 每个环境独立密钥、数据库、文件卷；无域名阶段使用端口区分环境时必须避免冲突。
- 生产禁止直接 SSH 改配置；一切变更走流水线/迁移。
- Feature flag 控制：发布功能、公开中心、某 Agent/模型。

---

## 9. 可观测性规范

- 所有 HTTP 请求生成 `requestId`；响应头返回。
- 跨服务传递 `traceparent`；日志带 `traceId/spanId`。
- 关键业务动作打点：`site.created`、`run.finished`、`deployment.failed`。
- 指标命名：`loom_<domain>_<name>`；标签低基数（不要用 userId/siteId 做标签）。
- 日志级别：ERROR 需可行动；WARN 需有处理；INFO 不刷屏；DEBUG 默认关闭。
- 告警必须有 runbook 链接；禁止“告警无主”。
- 仪表盘：业务（造站/发布/失败）、系统（CPU/内存/磁盘）、安全（扫描/举报/异常）。
- 生产问题优先看 trace + requestId，不靠 grep 海量日志。

---

## 10. Git 与协作

### 10.1 分支

- `main` 保护；短生命周期 feature 分支：`feat/site-limit`、`fix/sse-reconnect`。
- 禁止直接 push main；至少 1 名评审；高风险变更 2 名。
- 发布用 tag：`v0.1.0`；热修复 `hotfix/...` 从 tag 拉出。

### 10.2 Commit

Conventional Commits：

```text
feat(site): enforce two-site limit with db trigger
fix(studio): dedupe streamed messages on reconnect
docs(security): document path traversal test matrix
chore(deps): bump spring boot to 3.x.y
```

- 一个 commit 一件事；不混格式化与业务改动。
- PR 描述包含：背景、方案、测试、风险、回滚、截图（UI）。
- 不提交密钥、`.env`、大文件、构建产物。

### 10.3 PR 评审清单

- [ ] 是否符合需求与验收标准？
- [ ] 是否有越权/路径/命令/网络风险？
- [ ] 是否处理并发、幂等、重试？
- [ ] 是否有测试（含失败路径）？
- [ ] 是否有日志/指标/追踪？
- [ ] 数据库迁移是否向后兼容？
- [ ] UI 是否覆盖空/加载/错误/移动端？
- [ ] 是否更新文档/ADR？
- [ ] 是否可独立回滚？

---

## 11. 配置与密钥

- 12-Factor：配置来自环境变量/Secret，不写死。
- 本地 `.env.example` 只放占位符；`.env` 不入库。
- 配置类用 `@ConfigurationProperties` + 校验；启动时 fail fast。
- 密钥通过 Docker secrets / Secret Manager；不通过前端构建注入。
- 前端只暴露 `VITE_*` 公开配置；绝不注入密钥。
- 配置变更需审计；生产配置变更走 PR/流水线。

---

## 12. 发布与迁移

- 语义化版本；API 版本独立于产品版本。
- 数据库迁移分阶段：expand → migrate → contract。
- 站点产物版本不可变；回滚只切换指针。
- 发布前检查清单：迁移、回滚脚本、监控、告警、值班。
- 每次发布保留 release notes 与镜像 digest。
- 热修复后补回归测试与复盘。

---

## 13. Definition of Done

一个需求完成必须满足：

- [ ] 验收标准全部通过，产品/设计确认。
- [ ] 单元 + 集成 + 必要 E2E 测试通过。
- [ ] 安全影响已评估；涉及边界的有专项测试。
- [ ] 错误/空/加载/断线/移动端状态完整。
- [ ] 可访问性检查通过。
- [ ] 日志、指标、追踪、审计已补齐。
- [ ] 文档（API/ADR/运维）更新。
- [ ] 可独立部署与回滚。
- [ ] 无新增 Critical/High 漏洞。
- [ ] 代码评审通过。

---

## 14. 禁止清单（Hard No）

- 把 Docker socket 挂进 API、Worker、Agent 或站点容器。
- 用 `sh -c` 拼接用户输入执行命令。
- 用字符串替换做路径安全校验。
- 在日志/异常/前端包中放模型密钥。
- 让用户站点与控制面共享 Cookie 域。
- 跳过扫描直接发布。
- 扫描失败默认放行。
- 用前端隐藏代替服务端鉴权。
- 在 HTTP 请求内同步跑完 Agent/构建/部署。
- 用 `latest` 镜像上生产。
- 直接改生产数据库 schema 而不走迁移。
- 把 2 站限额只写在前端。
- 用 `dangerouslySetInnerHTML` 渲染未清洗内容。
- 把用户输入拼进 SQL/JPQL。
- 未测试的容器逃逸防护直接宣称“绝对安全”。
