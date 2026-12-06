# 织站 / Loom —— 代码导读（huawei-README）

> 本文是给**开发者**看的交接文档，回答这几个问题：
> 这个网站长什么样？数据存哪？Agent 到底怎么跑的？后端每个接口在干什么？前后端怎么配合？
>
> 所有结论都来自**实际读代码**，不是复述 `docs/`。凡是「文档写了但代码没实现」或「代码改了但文档没跟上」的地方
> 都会明确标出来（见 §14）。
> 原 `README.md` 是产品视角的简介，本文是**实现视角**的补充。

**配套的正式文档（与本文同源，均以实际代码为准）：**

| 文档 | 内容 |
|---|---|
| [01 需求分析](docs/01-需求分析.md) | 定位、角色、功能需求、非功能需求、业务规则 |
| [02 可行性分析](docs/02-可行性分析.md) | 从**目标 / 范围 / 资源 / 成本**四个维度评估 |
| [03 系统设计](docs/03-系统设计.md) | 按模块组织：公共 / 用户 / 网站 / Agent / 部署 / 前端 |

> ✅ **两套文档现在描述的是同一份代码（v2.3）。**
> 历史上 `docs/` 曾描述"目标架构"而代码是另一套 v1.0 骨架（H2 + JPA + 单模块 + 模板生成器），
> 那一版已经被整体重写：现在是 **前后端分离 + Maven 多模块 + MySQL/MyBatis-Plus + 真实模型调用**。
> 本文侧重"现在怎么跑的"，`docs/03` 侧重"为什么这么设计"，两者不冲突。

---

## 目录

- [0. 三十秒速览](#0-三十秒速览)
- [1. 这个网站到底长什么样](#1-这个网站到底长什么样)
- [2. 把本机跑起来](#2-把本机跑起来)
- [3. 代码地图](#3-代码地图)
- [4. 数据模型](#4-数据模型)
- [5. 内置种子：引擎、模型、分类、可调设置、演示账号](#5-内置种子引擎模型分类可调设置演示账号)
- [6. 「建一个站点」到底建了什么](#6-建一个站点到底建了什么)
- [7. Agent 在后端怎么执行（核心）](#7-agent-在后端怎么执行核心)
- [8. 后端接口全表与实现逻辑](#8-后端接口全表与实现逻辑)
- [9. 前后端怎么配合（完整时序）](#9-前后端怎么配合完整时序)
- [10. 前端结构](#10-前端结构)
- [11. 鉴权、CSRF 与会话](#11-鉴权csrf-与会话)
- [12. 真实链路 vs 已删除的假数据](#12-真实链路-vs-已删除的假数据)
- [13. 与 docs/03 的关系](#13-与-docs03-的关系)
- [14. 已知坑、待办与未接线代码](#14-已知坑待办与未接线代码)
- [15. 下一阶段该从哪里接手](#15-下一阶段该从哪里接手)

---

## 0. 三十秒速览

| 问题 | 一句话答案 |
|---|---|
| 是什么 | 一个「和 Agent 聊天 → 它生成一个静态网站 → 自动 Git 存档 → 一键发布成网址」的造站工坊。每用户最多 2 个站点。 |
| 技术栈 | 后端 Java 21 + Spring Boot 3.5.6 + Spring Security + **MySQL 8 + MyBatis-Plus 3.5.9**；前端 Vue 3.5 + TS + Vite 4 + Vue Router（图标用 `lucide-vue-next`）。**没有 Pinia、没有 Tailwind、没有 Axios、没有 JPA。** |
| 前后端关系 | **前后端分离**：前端 build 成 `frontend/dist/`，由 Nginx 托管；后端只提供 `/api`。开发入口 `http://127.0.0.1:8090`。 |
| 持久化 | 记录类数据全在 **MySQL 库 `loom`**（11 张表，DDL 在 [schema.sql](loom-boot/src/main/resources/schema.sql)）；磁盘上只剩站点工作区、Git 仓库、发布产物、加密主密钥、锁文件。 |
| Agent | **真的调大模型，或者真的起一个 harness 进程**。`LlmAgentAdapter` 把用户那句话交给模型，模型按 `<<<FILE name>>>…<<<END>>>` 约定返回整站代码，适配器解析后落盘；`CliAgentAdapter` 起 `claude` / `dsh`（`engines.kind='cli'`），**文件由 harness 自己写**，平台跑前跑后比对快照判断改了什么。没有任何"假装成 AI"的兜底。 |
| 没有 Key 怎么办 | 直接报 `60001`，**不生成任何文件**。`kind='cli'` 但 harness 没装 → `40012`，**绝不回退成直接调模型**。建站也不预置页面，`public/` 是空的。 |
| 额度 | 按「用户 + 模型」记账（`model_usage`）。平台模型对别人封顶（额度来源 = `users.quota_limit`（专属）> 设置项 `free-token-quota`（默认 50 万）），用户自建模型与自己出 Key 的平台模型不限额；管理员可给单个用户设 / 加额度。 |
| 可调参数 | 免费额度 / 超时 / 上限 / 思考强度都在数据库 `app_settings` 表（**11 项**），后台改完**下一个请求就生效**；`application.yml` 只剩密钥与机器位置。 |
| 代码量 | 7 个后端模块（`loom-common/user/agent/site/deploy/admin/boot`）+ 前端 10 个视图 / 10 个组件。 |

> ⚠️ **最容易误解的一点**：模型名必须是上游 API 认的名字（写错会被 400 拒绝），
> 目录（`engines` / `models` 两张表）是权威数据源，代码里的种子**只补缺、不覆盖**。
> 详见 [§5](#5-内置种子引擎模型分类可调设置演示账号)。

---

## 1. 这个网站到底长什么样

设计语言：`paper #F2EFE6` 米白底 + `moss #1E4D3A` 墨绿 + `lime #C9F06B` 荧光绿点缀 + 宋体大标题。
设计 token 全在 [frontend/src/styles/base.css](frontend/src/styles/base.css) 开头的 `:root`（手写 CSS，无框架）。

### 1.1 工作台（`/`）

![工作台](docs/assets/dashboard.png)

- 顶部问候 + 站点位置配额（`1 / 2`）
- 中间一整块「开始造站」的大输入框 —— **这是产品的主入口**（一句话想法 → 直接开站）
- 「最近在织的」两个卡位：真实站点缩略图（iframe 实时渲染）+ 空位占位
- 「别人织的」公开站点列表 + 「今天的工作台」小统计（`stats.runsToday` = 最近 24 小时有更新的站点数）
- **未登录时这里是落地页**（`landing` 分支）：分类/协议来自 `GET /api/public/meta`，公开站点来自 `/api/public/center`（分页），
  引擎名来自 **公开**目录 `GET /api/public/agents`（只含启用的引擎），前端不写死

### 1.2 网站中心（`/center`）

![网站中心](docs/assets/center.png)

- 分类筛选 chip：来自 `GET /api/public/categories` —— **只含确实有已发布站点的分类**（不是 `categories` 全表）
- 搜索框（匹配 name / tagline / description / ownerName / category）
- 排序切换：最新（按 `publishedAt`）/ 最多访问（按 `visits`）
- 卡片 = **真实 iframe 缩略图**，不是截图
- 只列 `status=PUBLISHED && deleted_at IS NULL` 的站点，由 `GET /api/public/center` 分页提供（`stats` 是全站口径）

### 1.3 铸造台（`/studio/:id`）

![铸造台](docs/assets/studio.png)

**这是产品的核心界面**（`:id` 是 **sessionId**，不是 siteId），三栏布局：

| 栏 | 内容 |
|---|---|
| 左：SESSIONS | 该站点的会话列表、WORKSPACE 状态（`public/` 有没有文件，**不列假文件名**）、当前 commit、上下文占用百分比 |
| 中：CONVERSATION | 消息流。用户消息右对齐气泡；Agent 消息 = **折叠的「思考过程」→ 折叠的「工具调用 · N 步」→ 正文（Markdown 渲染）** |
| 右：实时预览 / Git | 面板切换。预览支持桌面/手机两种宽度；Git 面板是提交时间线，每条可回滚 |

- SSE 流式输出：`status` → (`thinking` | `tool`) × N → `delta` × N → `usage` × N → `done`
- 思考过程默认折叠，标题是「思考过程 N 字」，点一下展开全文（`ThinkingRow.vue`）；工具事件由 `ToolGroupRow` 折成一行（**失败 / 进行中的步骤不折叠**）
- 正文走 `lib/markdown.ts`（零依赖、**先转义再替换**、链接只放行 http/https/mailto），唯一的 `v-html` 调用方是 `RunBlocks.vue`
- **运行中 composer 的发送键在原位变成「停止」**（同位置同形态）；进页面发现已在跑则拉 `GET /api/sessions/{id}/run` 快照 + 每 1.5s 轮询，回来还能看到现场
- 流式输出"粘底"：距底 ≤80px 才自动跟随，用户上翻后不打扰，浮出「↓ 有新内容」
- 发送按钮旁显示引擎名 + 模型名 + `Ctrl + Enter` 提示、引擎限制程度（后端 `sandboxNote`）、当前模型的剩余额度
- `status=PUBLISHED` 才显示「已公开」，否则显示「发布」按钮

### 1.4 站点详情（`/sites/:id`）

概览（预览 iframe + 状态/受众侧栏）、Git 时间线（可回滚）、右侧复制网址 / 打开 / 发布或取消公开。
底部 DANGER ZONE 删除（要求输入站点名确认，软删除并立刻释放配额）。

### 1.5 其他页面

| 路由 | 视图 | 说明 |
|---|---|---|
| `/sites` | [SitesView.vue](frontend/src/views/SitesView.vue) | 两个位置的卡片位 + 一张管理表格 |
| `/agents` | [AgentsView.vue](frontend/src/views/AgentsView.vue) | 引擎卡片（含「限制程度」文案，来自后端 `sandboxNote`）+ 模型能力表格，数据来自目录接口（`engines` / `models`） |
| `/settings` | [SettingsView.vue](frontend/src/views/SettingsView.vue) | **个人资料（昵称可改，其余只读）** / 站点配额 / **token 额度（`/api/users/me/usage`，专属与平台额度分开展示）** / **我的模型**（base_url + API Key） |
| `/admin` | [AdminView.vue](frontend/src/views/AdminView.vue) | 仅 `role=ADMIN`。**顶部 chip 分两个区块**（状态在 URL `?tab=users\|platform`）：<br>**用户管理**（默认）= 列表 + 新建 + 每行「管理」详情抽屉（站点上限/额度可改、他的站点含软删除、会话与对话内容）<br>**平台管理** = 概览 + 引擎/模型目录 + 重新上线申请 + 部署记录 + 审计 + 平台设置，除目录外全部按页拉取 |
| `/login` | [LoginView.vue](frontend/src/views/LoginView.vue) | 登录 / 注册 / 魔法链接三个 Tab + 「用演示账号进入」 |

### 1.6 移动端

![移动端](docs/assets/mobile.png)

响应式，侧边栏变抽屉。断点逻辑在 `base.css`。

> **宽屏侧栏可收起**：展开 248px（≤1080px 时 220px）/ 收起 64px（只留图标），两个键在同一位置，
> 偏好存 `localStorage['loom.sidebar.collapsed']`；**≤860px 仍是原来的抽屉**，收起态只在宽屏生效。

---

## 2. 把本机跑起来

### 2.1 前置条件

| 依赖 | 要求 |
|---|---|
| JDK | **21**（不是可选项：`pom.xml` 里 `release=21`，代码用了 record、虚拟线程） |
| Maven | 3.9+（脚本会自动探测 `MAVEN_HOME` → PATH → 常见安装路径） |
| MySQL | **8.x**，本地 3306。库名 `loom` 会自动创建（`createDatabaseIfNotExist=true`） |
| Git | 站点版本历史用外部 `git` 可执行文件（`LOOM_GIT_EXE`，找不到就用 PATH 上的 `git`） |

数据库连接默认 `root` / `1234`，用环境变量覆盖：

```powershell
$env:LOOM_DB_USER     = "root"
$env:LOOM_DB_PASSWORD = "你的密码"
```

表结构**不用手工建**：`spring.sql.init.mode=always` 会在每次启动时执行 [schema.sql](loom-boot/src/main/resources/schema.sql)，
里面全是 `CREATE TABLE IF NOT EXISTS`，可以重复跑。

### 2.2 启动（三步）

```powershell
# 1. 构建（后端 jar + 前端 dist）
pwsh -File scripts\build.ps1          # 产物：loom-boot\target\loom.jar + frontend\dist

# 2. 起 Nginx（首次要先建 .nginx\temp 和 .nginx\logs）
D:\develop\nginx\nginx.exe -p .\.nginx -c .\deploy\nginx\nginx.conf

# 3. 起后端
pwsh -File scripts\run.ps1            # 需要时加 -Build 先重打包，-DataDir 换数据目录
```

打开 **http://127.0.0.1:8090**，演示账号 `lin@loom.local` / `loom1234`（用户表为空时自动创建，管理员）。

### 2.3 端口与目录各管什么

```text
Nginx :8090
 ├── /            前端 dist（Vue 打包产物，SPA 回退）
 ├── /api/        反向代理 → Spring Boot :8080（SSE 已关缓冲）
 └── /s/{slug}/   已发布站点，Nginx 直接读 <data-dir>/deploy/s/{slug}/，不经过后端
                  └ 首页请求 mirror 给内部端点 /_loom_visit → POST /api/public/visit（访问量）

MySQL :3306       库 loom —— 用户 / 站点 / 引擎 / 模型 / 会话 / 消息 / 部署 / 审计 / 用量 / 可调设置（11 张表）

<data-dir>/       默认 ./loom-data，可用 LOOM_DATA_DIR 改
 ├── workspaces/{siteId}/        站点源码 + .git（AI 只能写 public/）
 ├── deploy/s/{slug}/            发布产物（Nginx 的 root）
 ├── .secret-key                 Key 加密主密钥（未配置 LOOM_SECRET_KEY 时自动生成）
 └── .lock                       单实例文件锁
```

> **`loom-data/` 已经不再是"全部数据"**：删掉它只会丢站点源码/产物和主密钥，用户、会话这些还在库里。
> 反过来只备份数据库也恢复不出站点 —— 两边都要备。

### 2.4 单实例锁是硬约束

启动时 `DataDirectoryLock` 会对 `<data-dir>/.lock` 取 `FileLock`，**拿不到就拒绝启动**：

```text
另一个 Loom 实例正在使用该数据目录，请先停止它: D:\...\loom-data
```

原因：库里的并发由数据库事务兜底，但**文件部分**（工作区、`.git`、`deploy/s/`）仍然是单进程假设，
两个实例同时跑会互相覆盖站点目录。所以这一版**不能水平扩多实例**。

### 2.5 开发模式（前端热更新）

```powershell
# 终端 1：后端
pwsh -File scripts\run.ps1
# 终端 2：前端（vite 把 /api 代理到 :8080）
cd frontend; npm run dev
```

前端产物输出到 `frontend/dist`（不再写进 jar 的 `static/`），所以改完前端要么重跑 `npm run build`、
要么直接用 `npm run dev` 的 5173 端口。

---

## 3. 代码地图

```text
make-your-own-web/
├── pom.xml                          聚合 pom（7 个模块，Spring Boot 3.5.6 / Java 21）
├── Dockerfile                       后端镜像（builder=temurin21+maven，runtime=temurin21-jre-noble + Node 22 + claude/dsh）
├── docker-compose.yml               mysql + loom + nginx（backend/nginx 两个镜像都从这里 build）
├── .env.example                     所有环境变量的样例（DB / 数据目录 / 两个 harness 的 Key / 镜像源与版本）
├── scripts/{build,run}.ps1          一键构建 / 启动（JDK、Maven、Git 自动探测）
├── deploy/
│   ├── nginx/nginx.conf             开发用 Nginx 配置（/、/api/、/s/ 三段）
│   ├── nginx/{Dockerfile,nginx.docker.conf}   容器里那份 Nginx（含 compose 的 upstream）
│   └── DEPLOY.md                    部署运维手册（镜像、镜像源、harness 自检、2 核 4G 的容量账）
├── docs/                            01 需求 / 02 可行性 / 03 系统设计 + assets 截图
├── frontend/                        Vue 3 前端（见 §10）
├── loom-common/                     统一响应/错误码/异常 · 类型处理器 · **可调设置项（settings/）** · 工作区沙箱 · 工具
│   └── com/loom/common/{api,config,port,repository,settings,workspace,util}
├── loom-user/                       用户 · 注册登录 · 魔法链接 · 改密码 · KeyCipher · 会话版本校验 · 额度列迁移
│   └── com/loom/user/{controller,service,crypto,security,repository,model,dto}
├── loom-agent/                      引擎/模型目录 · 协议配对 · 会话 · SSE 运行 · 运行快照 · 两种适配器（llm / cli）· 模型客户端 · token 额度
│   └── com/loom/agent/{controller,service,repository,model,adapter,client,dto}
├── loom-site/                       站点 · 分类 · 状态机 · 预览 · Git 版本 · 运行回调（README 判据看内容）· 重新上线申请 · 访问量
│   └── com/loom/site/{controller,service,repository,model,dto}
├── loom-deploy/                     产物校验 · 原子部署 · **发布排除清单** · 上下线 · 部署记录
│   └── com/loom/deploy/{service,repository,model}
├── loom-admin/                      概览 · 用户详情/额度 · 封禁/强制下线/重置密码 · 站点下线与重新上线审批 · 目录维护 · 可调设置项 · 审计
│   └── com/loom/admin/{controller,service,repository,model,dto}
├── loom-boot/                       启动类 · 安全装配 · /api/meta · /api/public/config · /api/users/me/{quota,usage} · schema.sql
│   ├── src/main/java/com/loom/{config,web}
│   └── src/main/resources/{application.yml,schema.sql}
└── loom-data/                       运行时文件目录（gitignore）
```

**分层规则（后端）**：`controller/` 只做鉴权 + 参数绑定 → `service/` 承担全部业务与事务，
**查询条件也写在这里**（`LambdaQueryWrapper`）→ `repository/` 只有 `XxxMapper extends BaseMapper<T>` 空接口。

| 层 | 是不是可省 | 说明 |
|---|---|---|
| `controller/` | 否 | REST 入口，薄到只有三行 |
| `service/` | 否 | 业务规则、事务边界、查询条件 |
| `repository/`（Mapper） | 只有一行 | 对应"一张表一个 Mapper"，**没有 Repository 层** |
| `model/` | 否 | 实体（`@TableName`）与枚举 |
| `dto/` | 否 | 请求/响应 record，一个模块一个 `XxxDtos` |

---

## 4. 数据模型

**11 张表**，主键全是业务 `VARCHAR`（`IdType.INPUT`，不用自增），**没有外键** —— 引用完整性由服务层保证。

```mermaid
erDiagram
    users      ||--o{ sites        : owns
    users      ||--o{ sessions     : owns
    users      ||--o{ model_usage  : "user_id"
    models     ||--o{ model_usage  : "model_id"
    categories ||--o{ sites        : "category(label)"
    sites      ||--o{ sessions     : "main_session_id"
    sites      ||--o{ deployments  : "site_id"
    sessions   ||--o{ messages     : "session_id"
    engines    ||--o{ sessions     : "agent_id"
    models     ||--o{ sessions     : "model_id"
    users      ||--o{ audit_logs   : "actor_id"
```

> `app_settings` 是独立的单行一设置项表，没有任何外键关系。

### `users` — [User.java](loom-user/src/main/java/com/loom/user/model/User.java)

| 列 | 说明 |
|---|---|
| `id` | `u_` + 12 位十六进制 |
| `email` | 唯一（`uk_users_email`），**小写存储**；登录只认 email |
| `password_hash` | BCrypt cost=12；魔法链接注册的用户可为 NULL |
| `nickname` / `username` / `initial` | 昵称（显示名，可改）/ 账号标识（**可空、不是唯一键**，仅供展示）/ 头像首字 |
| `role` | `USER` \| `ADMIN` |
| `site_limit` | **默认 2**（注册时取设置项 `default-site-limit`），服务端硬约束 |
| `quota_limit` | ★ **每个平台模型**上的 token 额度覆盖值（`BIGINT NULL`）：`NULL` = 跟随全平台默认（`free-token-quota`，默认 50 万），非空 = 管理员给他开的小灶。老库由 `UserQuotaLimitMigration` 自动补列（幂等、**不回填**） |
| `suspended` | 封禁标志 |
| `session_version` | **强制下线的核心**，见 §11.4 |
| `created_at` | |

### `sites` — [Site.java](loom-site/src/main/java/com/loom/site/model/Site.java)

| 列 | 说明 |
|---|---|
| `id` | `site_` + 12 位十六进制 |
| `owner_id` / `name` / `slug` | slug 全局唯一（`uk_sites_slug`），分配后不变 |
| `tagline` | 一句话简介，**建站时留 NULL**（用户或模型填） |
| `description` | 用户建站时填的那句话，站点唯一的内容来源 |
| `category` | 分类 **label**（对应 `categories.label`） |
| `status` | `DRAFT` `READY` `PUBLISHED` `BLOCKED` `DELETED` |
| `auto_publish` | 创建时"直接公开"的意图 |
| `main_session_id` | 主会话 id（普通字符串，不是外键） |
| `deploy_version` | 每次成功发布 +1 |
| `visits` | 访问量：Nginx mirror → `POST /api/public/visit` → 一条原子 `UPDATE`；**站点主人自己访问不计**（见 §8.5） |
| `offline_reason` / `offline_at` | 被管理员下线的原因与时间（站点详情给作者看） |
| `republish_requested_at` / `republish_note` | 作者申请重新上线的时间与说明；前者非 NULL 即「待管理员审核」 |
| `created_at` / `updated_at` / `published_at` / `deleted_at` | `deleted_at` 用于软删除并释放配额 |

> **`sites` 上没有 `template` / `accent` / `surface` / `visibility`**：
> 模板与配色那套假生成已删除；"公开"就是 `status = PUBLISHED` 的结果，不再单独存字段。

### `categories` — [SiteCategory.java](loom-site/src/main/java/com/loom/site/model/SiteCategory.java)

`id`（`cat_` 前缀）/ `label`（中文展示名）/ `sort_order` / `builtin` / `owner_id`（NULL = 公共）/ `created_at`。
**分类是数据不是枚举**，内置 7 个见 §5。

### `engines` — [AgentDef.java](loom-agent/src/main/java/com/loom/agent/model/AgentDef.java)

`id` / `name` / `vendor` / `version` / `description` / `accent` / **`protocols`（逗号分隔）** / `capabilities` /
**`kind`**（`llm` = 平台自己拼提示词、直接调模型 API；`cli` = 起外部 harness 进程，`VARCHAR(16) NOT NULL DEFAULT 'llm'`）/
**`command`**（`VARCHAR(500) NULL`，仅 `cli`：harness 启动命令，支持 `{prompt}` / `{settings}` 两个占位符，都不写则提示词走 stdin）/
`enabled` / `sort_order` / 时间戳。

> `kind` 不是协议的同义词：`protocols` 决定"能不能配某个模型"，`kind` 决定"怎么执行"。
> `command` 是**管理员可改的数据**（机器上装的是哪个版本、装在哪只有他知道），种子只给一份能跑的默认值；
> 老库的两列由 `EnginesKindCommandMigration` 补上，历史默认命令由 `HarnessSandboxCommandMigration` 极窄升级（逐字相等才动）。

### `models` — [ModelDef.java](loom-agent/src/main/java/com/loom/agent/model/ModelDef.java)

| 列 | 说明 |
|---|---|
| `id` | **必须是上游 API 认的名字**（写错会被 400 拒绝） |
| `category` | `system` = 平台模型（所有人可见、只有管理员能改）；`user` = 用户自建。**是不是平台模型只看这一列**，不看 `owner_id` |
| `owner_id` | 平台模型 = **创建它 / 出这把 Key 的管理员 id**；用户模型 = 该用户 id。两种都不为 NULL |
| `name` / `provider` | 展示名 / 供应商（`Provider` 枚举名，可空；只用于展示与 base_url 兜底） |
| `protocols` | 逗号分隔，与 `engines.protocols` 对称 |
| `base_url` | 为空时按 provider 取默认值 |
| `api_key_cipher` | Key 密文（AES-256-GCM），**平台模型与用户模型同一套** |
| `context_window` / `max_output_tokens` | 可空；后者为空时用设置项 `model.max-output-tokens`（65536），填了就以它为准 |
| `supports_vision` / `note` / `enabled` / `sort_order` / 时间戳 | |

`contextWindowLabel` 是派生字段（不是列），规则：`≥1M` 用 M（`1000000→1M`、`1500000→1.5M`、`1048576→1M`、`999999→1M`），
`≥1K` 用 K（`200000→200K`），否则原数字；四舍五入会成为 `1000K` 的值直接进位成 M，**永远不会输出 `1000K`**。

### `model_usage` — [ModelUsage.java](loom-agent/src/main/java/com/loom/agent/model/ModelUsage.java)

`id`(`usage_`) / `user_id` / `model_id` / `tokens_used`（累计 token）/ `last_used_at` / 时间戳。
唯一键 `uk_model_usage_user_model(user_id, model_id)`：**一行 = 一个用户在一个模型上的累计用量**。
`tokens_used` 只用 `UPDATE ... tokens_used + ?` 原子自增，行不存在才插入。

### `app_settings` — [Setting.java](loom-common/src/main/java/com/loom/common/settings/Setting.java)

`setting_key`(PK) / `setting_value` / `value_type`(INT·LONG·BOOLEAN·STRING) / `description` / `updated_at`。
**11 项**业务参数的唯一存放处，键名与默认值定义在 [AppSetting.java](loom-common/src/main/java/com/loom/common/settings/AppSetting.java)（见 §5.3）。

### `sessions` — [ChatSession.java](loom-agent/src/main/java/com/loom/agent/model/ChatSession.java)

`id`(`ses_`) / `site_id` / `owner_id` / `title` / `agent_id` / `model_id` / `system_prompt`(TEXT) /
`status`(`IDLE`\|`RUNNING`\|`DONE`\|`ERROR`) / `tokens` / `context_used` / 时间戳。
`status` 同时是**运行互斥凭据**：只有非 `RUNNING` 才允许开始新一轮。
`tokens` 累加上游真实 usage（拿不到才用估算）；**`context_used` 是"最近一次模型调用的输入 + 输出 token 数"**
（每次调用覆盖前一次，成功 / 失败 / 取消都会落库），前端拿它除以模型的 `context_window` 才是真实占用率。
它与 `tokens` 是**两个量**，别混；旧的"每轮 +7、上限 96"假进度条已删除。

### `messages` — [ChatMessage.java](loom-agent/src/main/java/com/loom/agent/model/ChatMessage.java)

`id`(`m_`) / `session_id` / `seq`（**唯一键 `(session_id, seq)`**）/ `role`(`user`\|`assistant`) /
`content`(LONGTEXT) / `events`(TEXT，工具卡片的 JSON 数组，走 `JacksonTypeHandler`) / `created_at`。

> 消息是唯一高频、无上限增长的集合，所以单独一张表 + `session_id` 索引。顺序靠 `seq` 而不是时间戳；
> 并发撞号时库上的唯一键会让其中一个失败 —— 这是有意的，顺序错了比写失败更难查。

### `deployments` — [Deployment.java](loom-deploy/src/main/java/com/loom/deploy/model/Deployment.java)

`id`(`dep_`) / `site_id` / `slug` / `version` / `entry_path` / `url` / `status`(`DEPLOYING`\|`LIVE`\|`FAILED`\|`REMOVED`) /
`files` / `bytes` / `message` / `created_at` / `finished_at`。只追加。

### `audit_logs` — [AdminAuditLog.java](loom-admin/src/main/java/com/loom/admin/model/AdminAuditLog.java)

`id`(`audit_`) / `actor_id` / `actor_name` / `action` / `target_type` / `target_id` / `target_label` /
`reason` / `created_at`。管理端每个写操作都插一条，只追加。

### 四个必须知道的映射细节

| 细节 | 做法 / 坑 |
|---|---|
| 时间列 | 字段标 `@TableField(typeHandler = InstantTypeHandler.class)`，**实体类还要 `@TableName(autoResultMap = true)`** —— 否则 handler 只作用于写，SELECT 回来的是数据库默认类型 |
| 逗号列表 | `List<String>` ⇄ `"OPENAI,ANTHROPIC"`（`CommaListTypeHandler`），同样需要 `autoResultMap = true` |
| JSON 列 | `messages.events` 用 MyBatis-Plus 的 `JacksonTypeHandler`，读回来是真正的 `List<ToolEvent>` |
| 清空列 | `updateById` 默认跳过 null 字段，所以"允许被清空"的列要显式 `@TableField(updateStrategy = FieldStrategy.ALWAYS)` |

---

## 5. 内置种子：引擎、模型、分类、可调设置、演示账号

**没有种子站点了。** 旧的 `SeedData`（6 个用户 + 6 个站点 + 模板生成的页面）随假数据一起删除。
现在启动时只可能补四类东西：

### 5.1 引擎与模型（`CatalogService.seedMissing()`）

| 类型 | 种子 |
|---|---|
| 引擎 | `dsh`：`kind=cli`、`command=dsh --profile headless {prompt}`、`protocols=["OPENAI"]`、vendor `DeepSeek Harness`、capabilities `long_task,tools,vision`、accent `#C9F06B`、sort 0<br>`claude-code`：`kind=cli`、`command=claude -p --output-format stream-json --verbose --effort medium --tools "Read,Write,Edit,Glob,Grep" --permission-mode acceptEdits --strict-mcp-config --settings {settings}`、`protocols=["ANTHROPIC"]`、vendor `Anthropic`、capabilities `long_task,tools`、accent `#E8B27D`、sort 1<br>`api-direct`：`kind=llm`、`protocols=["OPENAI","ANTHROPIC"]`、vendor `Loom`、capabilities `long_task`、accent `#8FB8FF`、sort 2 —— **两个 CLI 引擎都不可用时的兜底**（它不需要机器上装任何东西） |
| 平台模型 | `deepseek-flash` / `deepseek-v4-pro`：`category=system`、`owner_id` = **写入时库里最早的管理员**（没有管理员时先留空，由 `claimPlatformModels` 在管理员就绪后补齐）、provider=`DEEPSEEK`、`protocols=["OPENAI","ANTHROPIC"]`、base_url=`https://api.deepseek.com`、`max_output_tokens=65536`、sort 0 / 1 |

三个引擎各认不同协议 —— 同一个 DeepSeek 模型既能被 `dsh`（OpenAI 协议）驱动，也能被 `claude-code`
（Anthropic 协议）驱动，这正是"引擎声明协议、模型声明协议、交集即兼容"的活样例。
`kind` 决定的则是"谁来写文件"：`llm` 由平台解析文件块后落盘，`cli` 由 harness 自己写、平台事后核对。

> **`--permission-mode acceptEdits` 不是 `dontAsk`**：实测（claude-code 2.1.201）`dontAsk` 会拒掉**所有**写操作
> —— 连站点目录都写不进去，一轮下来必然"没有改动任何文件"；而 `dontAsk` + `--allowedTools` 又把站外写入一起放行。
> 只有 `acceptEdits` 是"站点目录内放行、目录外拒绝"。历史上发布过的两版 `dontAsk` 默认值，
> 由 `HarnessSandboxCommandMigration` 在启动时识别并升级。

**平台模型的 Key 不在种子里写**：`api_key_cipher` 留空，由管理员在 `/api/admin/catalog/models` 后台填
（填了 `hasApiKey=true`）。没填之前运行明确报 `60001`。

**只补缺、不覆盖**：管理员在后台改过、删过、停用过的东西，重启不会被冲掉。
种子放在**读取路径**里而不是启动钩子里 —— 一是要落在调用方事务里（测试靠它回滚），
二是"目录被清空了"这种状态能被下一次读取自愈。

> 平台只内置**真实存在**的引擎与模型。旧版本编出来的假引擎 `claude` / `codex`、
> 假模型 `claude-sonnet-4-5` 都已删除 —— 假条目会让用户以为"随时能切一个别的 Agent"。

### 5.2 分类（`CategoryService.seedMissing()`）

`生活方式` / `咖啡与食物` / `音乐文化` / `建筑空间` / `数字艺术` / `阅读出版` / `个人作品`（兜底）。
按 **label** 去重（因为 `uk_categories_owner_label` 里 `owner_id` 为 NULL 时 MySQL 认为彼此不相等）。

### 5.3 可调业务参数（`SettingsService.seedMissing()`）

**11 项**，键名 / 类型 / 默认值都定义在 [AppSetting.java](loom-common/src/main/java/com/loom/common/settings/AppSetting.java)，
存放在 `app_settings` 表：

| 键 | 默认 | 谁读它 |
|---|---|---|
| `model.max-output-tokens` | 65536 | `LlmAgentAdapter`（模型自己没填 `max_output_tokens` 时） |
| `model.timeout-seconds` | 300 | `LlmAgentAdapter` → `ChatRequest` → 客户端 |
| `model.connect-timeout-seconds` | 15 | 同上 |
| `model.reasoning-effort` | `low` | `LlmAgentAdapter`（词表 `minimal/low/medium/high/max`；OpenAI 发 `reasoning_effort`、Anthropic 发 `output_config.effort`） |
| `free-token-quota` | 500000 | `ModelUsageService`（负数 = 不限；被 `users.quota_limit` 覆盖时以专属值为准） |
| `run-timeout-seconds` | 900 | `RunService`（SseEmitter 超时）+ `CliAgentAdapter`（harness 进程硬超时） |
| `harness.outside-check` | true | `CliAgentAdapter`（跑完要不要核查站外改动） |
| `max-site-files` | 1000 | `DeployService` → `ArtifactVerifier` |
| `max-site-size-mb` | 50 | 同上 |
| `default-site-limit` | 2 | `AuthService` 注册、`AdminService.createUser`、`DemoDataInitializer` |
| `registration.enabled` | false | `AuthService.register`（关闭时 `40014`） |

- **只补缺不覆盖**：`SettingsInitializer` 在启动时补一次，读路径装载缓存时也会顺手补（表被清空能自愈）。
- **改完立即生效**：`SettingsService` 是进程内缓存（`ConcurrentHashMap`），`update` 后立刻失效。单实例够用，多实例要等下次失效。
- 读失败（值被手工写坏）退回默认值 + WARN；**写**入口严格校验（未知键 404、类型不对 / 不在词表 400）。
- 管理端接口：`GET /api/admin/settings`、`PATCH /api/admin/settings/{key}`（落审计 `UPDATE_SETTING`）。
  页面在「平台管理 → 平台设置」里把 11 项**全部列出**，但只有 `registration.enabled` 是可点的开关，其余只读。

### 5.4 演示管理员（`DemoDataInitializer`）

只在**用户表为空**时创建一次，读 `loom.demo-*` 配置：

```text
邮箱 lin@loom.local / 密码 loom1234 / 显示名 林知夏 / 角色 ADMIN / site_limit 取设置项 default-site-limit（2）
```

前端从 `GET /api/public/demo` 读同一份配置（`loom.demo-seed=false` 时 `data` 为 `null`，
登录页就不显示"用演示账号进入"）。**生产务必设 `LOOM_DEMO_SEED=false`**，否则等于内置一组默认凭据。

---

## 6. 「建一个站点」到底建了什么

**建站不产出任何页面。** 核心逻辑在 [SiteService.create](loom-site/src/main/java/com/loom/site/service/SiteService.java)：

```text
1. catalog.validate(agentId, modelId, ownerId) → 组合不成立直接 40003，不落一条建不完整的站点
2. categories.normalize(category)          → 未知分类回落「个人作品」
3. 事务内：count(owner, deleted_at IS NULL) >= site_limit → 30002
            insert site（status=DRAFT, tagline=NULL, auto_publish=(visibility=="PUBLIC")）
4. 事务外：workspaces/{siteId}/ + 空的 public/ + git init（★ 不做首次提交）
5. 事务外：创建主会话（title = "<站点名> · 第一版"），写回 main_session_id
6. 任一步失败 → 删掉占位记录，把配额还回去
```

**所以创建完的站点里是这样的：**

```text
<data-dir>/workspaces/site_xxxx/
├── .git/             ← 空仓库（没有任何提交）
├── .gitignore        ← node_modules/ .DS_Store *.log
└── public/           ← 空目录，一个文件都没有
```

| 为什么这么做 | 说明 |
|---|---|
| 不预置页面 | 拿模板糊一版会让用户以为那是 AI 做的。第一版必须由真实模型产出 |
| 不编 tagline | 列本来就可空，让用户填或让模型根据 `description` 生成 |
| 不做首次提交 | 空目录提交出来是一个 0 文件的"版本"，时间线会多一条用户没做过的检查点 |
| 事务边界 | "数配额 + 插入"进事务；建目录、`git init`、建会话这些耗时动作留在事务外，否则一次建站会长时间占着数据库连接 |

**接下来的第一轮运行靠前端的隐形契约**：`CreateSiteModal` 把用户那句话存进
`sessionStorage["loom.autostart.<sessionId>"]`，跳进铸造台后 `StudioView` 取出来自动发一次消息（见 §9.2）。

---

## 7. Agent 在后端怎么执行（核心）

### 7.1 一句话结论

**真的调大模型 —— 或者真的起一个 harness 进程。** 两条链：

```text
kind='llm'：SessionController → RunService → AgentAdapterRegistry → LlmAgentAdapter → ModelClient
            （OpenAI / Anthropic）→ 模型返回文件块 → 适配器写盘
kind='cli'：SessionController → RunService → AgentAdapterRegistry → CliAgentAdapter
            → HarnessCommand 起进程（cwd=public/）→ harness 自己读写文件
            → WorkspaceDiff 比对快照判断改了什么

两条链在 finishRun 之后汇合：
  SiteRunHook 打 Git 检查点 + SiteContent 判定 DRAFT→READY +（autoPublish 时）自动发布
  → done 事件带最新站点视图回前端
```

**没有的东西**（都删了）：`SimulationAdapter`（假装成 AI 的模板生成器）、`SiteGenerator`、
`SiteTemplate`、写死的回复文案、写死的工具卡片。

### 7.2 入口

[SessionController.send](loom-agent/src/main/java/com/loom/agent/controller/SessionController.java)：

```java
@PostMapping(value = "/{id}/messages", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public SseEmitter send(@PathVariable String id, @Valid @RequestBody AgentDtos.SendMessageRequest body) {
    User user = authService.requireCurrent();
    return runService.run(user, id, body.content());
}
```

**这是 POST + SSE，不是 EventSource**（EventSource 只支持 GET，也带不了 CSRF 头）。前端用 `fetch` + `ReadableStream` 手写解析。

### 7.3 `RunService.run()` 逐步拆解

```text
① 同步段（请求线程）
   sessions.beginRun(ownerId, sessionId, content)   ← @Transactional
     ├─ 校验会话属于 owner（否则 40006）
     ├─ status == RUNNING → 40004
     ├─ catalog.validate(agentId, modelId, ownerId) → 组合不成立 40003
     ├─ 插入 role=user 的消息（seq = 上一条 + 1）
     └─ session.status = RUNNING
   取 AgentDef / ModelDef、历史消息（剔除本轮这条）
   SseEmitter 超时 = 设置项 run-timeout-seconds（默认 900s），超时即请求取消
   registry.register(sessionId)                     ← 供 cancel 用
   executor.submit(...)  ← 虚拟线程
② 异步段
   usage.ensureQuota(ownerId, model, 预估)          ← 额度不够直接 60004，一个文件都不写
   AgentAdapterRegistry.resolve(agentId, model, ownerId)
       有以 agentId 注册的专门适配器 → 用它
       否则能解出模型 Key            → LlmAgentAdapter
       都没有                        → BizException(60001)
   adapter.run(new RunContext(...), sink)           ← 事件经 sink 转 SSE
③ 收尾
   sessions.finishRun(...)  → 追加 assistant 消息、status=DONE、累加 tokens/context
   SiteRunHook.onRunSucceeded(...) → Git 检查点 + DRAFT→READY + 按需自动发布
   推 done { site, sessionId } → emitter.complete()
④ finally
   usage.addTokens(ownerId, modelId, 上游真实 usage) ← 成功 / 失败 / 取消都记账
```

**失败路径**（三种，错误码原样带给前端，不会被洗成"运行失败"）：

| 异常 | 处理 |
|---|---|
| `RunCancelledException` | `status=IDLE`，推 `error {code:40008}` |
| `BizException`（最典型：没有 Key） | `status=ERROR`，推 `error {code: 原始业务码}`，并通知站点运行失败 |
| 其它 `Exception` | `status=ERROR`，推 `error {code:40009}` |

> 注意：user 消息在同步段就已经落库了，失败时不会有 assistant 回复，会话停在 `ERROR`。
> 下次再发消息不受影响（互斥只拦 `RUNNING`）。

### 7.4 `LlmAgentAdapter` 做了什么

| 步 | 动作 |
|---|---|
| 1 | `KeyRouter.resolve(model)`：有 `api_key_cipher` 就解密用它；没有直接 `60001`（**不做假的兜底**） |
| 2 | 读 `public/` 现有文件（跳过符号链接与非白名单后缀，单文件截断 12K），推一张 `read` 工具卡 |
| 3 | 拼提示词：硬性约束 + 已有文件 + 最近 12 条历史 + 本次要求 |
| 4 | 调 `ModelClient.chat`（内部流式）：正文增量**不往前端推**（输出里混着整站代码），但**思考增量立刻推 `thinking`** |
| 5 | 拿到上游 usage 立刻回调 `sink.usage(...)` —— token 已经花掉，后面解析 / 落盘失败也要记账 |
| 6 | 解析 `<<<FILE name>>> … <<<END>>>` 块，逐块写盘，每块推一个 `write` 工具卡（单次最多 20 个文件） |
| 7 | **一个文件块都没有时重试一次**：思考强度降到 `minimal` + 提示词前加【重试】强指令，第 2 次仍无文件块才报错 |
| 8 | 推一张 `check` 卡（路径与安全检查），然后把块外的**说明文字**按句切块推 `delta` |
| 9 | 输出撞上 `max_tokens` 时：未闭合的块**绝不写盘**，并在回复里给一句可执行的提示 |

单次输出上限：`models.max_output_tokens` 填了用它，否则用设置项 `model.max-output-tokens`（65536）。

**思考强度**：设置项 `model.reasoning-effort`（`minimal`/`low`/`medium`/`high`/`max`，默认 `low`）——
OpenAI 侧发 `reasoning_effort`、Anthropic 侧发 `output_config.effort`，值为空就不发。
**实测：这个参数上游全部 200 接受，但对 `deepseek-flash` 并不真的减少思考量（±15%）**，它只是建议；
`thinking:{"type":"disabled"}` 才是真开关。真正的解药是上面第 7 步的**零文件重试**：
实测第 1 次思考 44,221 字、零产出；第 2 次思考 0 字、写出 3 个文件。重试花掉的 token 同样计入用量，
网络错误 / 401 / 超时**不重试**（那在 `chat()` 里就已经抛出去了）。

**模型必须遵守的输出格式**（写在系统提示词里，不遵守就等于这次改动被丢弃）：

```text
一段给人看的中文说明（1-3 句）

<<<FILE index.html>>>
（完整文件内容，不是 diff）
<<<END>>>

<<<FILE styles.css>>>
...
<<<END>>>
```

**硬性约束**（同样在提示词里）：只能产出静态资源、入口必须是 `index.html`、相对路径引用、不许外部 CDN、
响应式到 360px、内容要与这次要求直接相关（**不要套模板敷衍**）。
写入前还有一道 `safeTarget()`：拒绝 `..`、绝对路径、含 `:`、非白名单后缀、越界路径。

### 7.5 SSE 协议（前后端契约）

```text
event:status
data:{"message":"正在让 DeepSeek Flash 生成","agent":"dsh","model":"deepseek-flash"}

event:tool
data:{"id":"e_1a2b3c4d","kind":"write","title":"写入文件","detail":"index.html · 4210 字符","status":"done","duration":200}

event:delta
data:{"delta":"把首屏换成了芍药。"}

event:thinking
data:{"text":"先看一下现有文件的布局……"}

event:usage
data:{"tokens":28965}

event:done
data:{"site":{...SiteView...},"sessionId":"ses_xxx"}

event:error
data:{"code":60004,"message":"平台免费额度已用完（500000 tokens），可以在设置页添加自己的模型"}
```

`kind` 枚举：`read` / `write` / `run` / `check`。

**`usage` 事件的语义是「这一次调用」**（payload `{"tokens": N}`），不是累计值：agent 每循环一次就刷新一次
上下文指示（前端据此显示「上下文 28,965 / 1,000,000」的比例条）。平台内部同时把它**累加**进额度账
（`sessions.tokens` / `model_usage`）、**覆盖**成上下文占用（`sessions.context_used`）。

**`thinking` 事件**：模型的思考内容（Anthropic 的 `content_block_delta.delta.thinking` / OpenAI 的
`choices[0].delta.reasoning_content`），**边收边推**。它只用于展示 —— 不进正文、不写进站点文件、
**不落库**（`messages.content` 里没有它），前端渲染成一行可折叠的「思考过程 N 字」。
所以刷新铸造台后思考就没了，这是有意的。

**只有思考没有正文**：整个输出预算被思考吃光时（`stop_reason=max_tokens` / `finish_reason=length`），
客户端**不重试**，直接把可执行的原因抛上来：「思考把输出预算（N tokens）吃光了，没有余量写正文」，
并附上游 output_tokens 与思考字数；Anthropic 侧还附端点、SSE 事件统计、内容块类型、原始帧样本。

**协议约束**：必须在最后发 `done` 或 `error` 之一，否则前端无法复位；`done` 必须带最新站点视图。
客户端断开后任务继续跑完（站点改动仍然有效），只是不再推送。

前端解析器在 [api.ts](frontend/src/lib/api.ts)：按 `\n\n` 切块 → 逐行取 `event:` / `data:` → `JSON.parse` → 分发到 7 个回调（`onStatus` / `onTool` / `onDelta` / `onThinking` / `onUsage` / `onDone` / `onError`）。

### 7.6 引擎、模型、Key 三者怎么对上

```text
兼容性：引擎.protocols ∩ 模型.protocols ≠ ∅   →  可搭配（纯推导，没有模型白名单）
发请求：取交集里的第一项决定走 OpenAI 还是 Anthropic 客户端
用哪把 Key：模型自带（models.api_key_cipher），平台模型和用户模型同一套逻辑
要不要拦：只看 category + owner_id（见 §7.8）
```

| 场景 | 结果 |
|---|---|
| 目录里加一个新模型，协议对得上 | 所有相应引擎**立刻**能用，零配置 |
| 用户自己在设置页加模型（base_url + Key） | `category=user`、`owner_id` = 自己；只有他本人看得到、用得上 |
| 模型没配 Key | `60001`，不生成任何文件，也不假装成功 |
| 平台额度用完 | `60004`，同样一个文件都不写；前端给「去设置页添加自己的模型」入口 |
| 引擎换了协议，历史会话不兼容 | 允许保存改动的数据，下次启动由 `SessionCatalogMigration` 自动改派到可用组合并打 WARN |

### 7.7 模型客户端：协议相同，端点挂载点可能不同

| 客户端 | 协议 | 打的地址 | 思考字段 |
|---|---|---|---|
| `OpenAiChatClient` | `OPENAI` | 固定 `{baseUrl}/chat/completions`（base 已经带这个路径就直接用） | `choices[0].delta.reasoning_content` |
| `AnthropicMessagesClient` | `ANTHROPIC` | 先 `{baseUrl}/messages`；**只有 404** 才改试 `{baseUrl}/anthropic/messages` | `content_block_delta.delta.thinking` |

**为什么要试两个挂载点**：Anthropic 官方把 Messages 挂在 `{base}/messages`（base 一般是
`https://api.anthropic.com/v1`），而 DeepSeek 这类厂商把 Anthropic 兼容端点挂在
`{base}/anthropic/messages` —— 而模型记录里**只有一个 `base_url`**。

规则是 fail-loud 的：**只有 404 才换挂载点**（401 / 400 / 5xx 说明地址是对的，换地址只会掩盖真正的问题），
换的时候会打一条 WARN，日志里能看到「返回 404，改试下一个 Anthropic 挂载点」。
base_url 里已经写了 `/messages` 或写了 `/anthropic` 时不会重复拼接。

> 实测：`https://api.deepseek.com` + Anthropic 协议 → `/messages` 404 → `/anthropic/messages` 200。

发给上游的请求一律 `stream: true`（为了少等、少占连接），增量文本由客户端内部消费并回调 `onDelta`；
但 `LlmAgentAdapter` **不把正文增量推给前端**（输出里混着整站代码），只在最后把说明文字切块推 `delta`（见 §7.4）。
**唯一实时转发的是思考内容**（`listener.thinking` → `sink.thinking` → `event:thinking`）。

> 读流**不提前中止**：用户要看思考内容，而且 `stop_reason` 与 usage 只在流尾才有 ——
> 提前退出会拿不到 token 数，也没法判断"是撞上限还是上游正常结束却没内容"。

### 7.8 免费额度：按「用户 + 模型」记账

```text
category='user'                        → 不限额
category='system' 且 owner_id == 调用者 → 不限额（管理员用自己出 Key 的平台模型）
category='system' 且 owner_id 是别人    → 有效额度封顶
有效额度 = users.quota_limit（专属，非空）> 设置项 free-token-quota（默认 500000）
额度配成负数                            → 运维开关：全平台不限（只可能来自全局默认）
```

| 环节 | 实现 |
|---|---|
| 账本 | `model_usage(user_id, model_id, tokens_used, last_used_at)`，`UNIQUE(user_id, model_id)` |
| 额度来源 | `ModelUsageService.quotaOf(user)`：`users.quota_limit` 非空就用它（`quotaSource=user`），否则用设置项（`quotaSource=global`）。取值链只有这一份实现 |
| 跑之前 | `RunService` 调 `ensureQuota`：`已用 + 预估 > 额度` → `60004`，适配器不执行 |
| 跑之后 | `addTokens`：上游真实 usage 原子 `UPDATE ... tokens_used + ?`，行不存在才插入 |
| 失败也记 | 记账在 `finally` 里 —— "模型返回了但解析/落盘/发布失败"同样花掉了 token |
| 展示 | `GET /api/users/me/usage` → 每个可见模型一条 `{modelId, modelName, category, hasApiKey, tokensUsed, quotaTokens, remainingTokens, unlimited, unlimitedReason, quotaSource}` |
| 改额度 | `PATCH /api/admin/users/{id}` 的 `quotaLimit` 三态（不传 / `null` = 恢复全局默认 / 数字），或 `POST /api/admin/users/{id}/quota/grant` 在当前有效额度上**加** |

> 预估值（字符数 × 0.7，最少 200）只用来判断"够不够跑这一次"；真实记账一律用上游 usage。
> **所有模型都记账**（用户自建也记，那是他自己的用量视图），区别只在"校不校验"。
> `tokens_used` 存**累计已用**是设计（只追加、原子自增、剩余可推导），所以"加额度"改的是上限列，不是这张表。

### 7.9 外部 harness（`kind='cli'`）

引擎表里 `kind='cli'` 的那一行不是"直接调 API"，而是**起一个真进程**。一次运行多出来的步骤：

| 步 | 动作 | 类 |
|---|---|---|
| 1 | 「装了没有」= 命令第一个 token 能否在 PATH 上解析到真实文件；解析不到 → `40012`，**不降级成直连模型** | `HarnessCommand.available` |
| 2 | 命令里写了 `{settings}` 就生成本轮受限权限 JSON（**系统临时目录**，传路径不传 JSON） | `HarnessSandbox` |
| 3 | 拍快照 A：`files`（`public/` 下 `相对路径 → 大小:mtime`）+ `dirty`（`git status`）+ `head`（`HEAD` sha） | `WorkspaceDiff.capture` |
| 4 | 起进程：按空白切 token、`cwd=public/`、stderr 并入 stdout、`CI/NO_COLOR/TERM=dumb`；`.cmd` 外壳先解析出真实目标绕过 `cmd.exe` | `HarnessCommand.processBuilder` |
| 5 | `DSH_HOME` 未显式设置时注入 `{数据目录}/.dsh`（不是 `$HOME/.dsh`：`$HOME` 不可写时 dsh 第一轮就 EPERM） | `HarnessEnvironment` |
| 6 | 提示词走 stdin（虚拟线程）或 `{prompt}` 单个 argv | — |
| 7 | 看门狗 200ms 轮询：超时 / 取消 → **杀整棵进程树** | `ProcessTree` |
| 8 | 逐行解析 stream-json → `thinking` / `delta` / `tool`；**每条 assistant 各报一次 usage** | `HarnessOutputParser` |
| 9 | 站外改动核查（`harness.outside-check`）→ 越界即 `40013` | `OutsideChangeGuard` |
| 9.5 | **跨站点核查**：别的站点的工作区这一轮有没有被动过 → ERROR + `failed` 事件，**不判失败** | `OutsideChangeGuard#otherSitesSnapshot` / `CliAgentAdapter#checkOtherSites` |
| 10 | 快照 B − A = 本轮改动（**三路并集**） | `WorkspaceDiff.detect` |

**三路并集为什么是必须的**：真 harness 会自己 `git add` + `commit`，提交之后工作区干净 —— 只信 `git status`
会把整轮改动判成零改动。线上真实事故：一个 49KB 页面被判零改动丢弃，隔一轮只建了个 12 字节的 `.gitignore`
反而"救活"了站点。所以 `files`（无条件）+ `dirty` + `head`（`HEAD` 变了就把新提交里的文件也补进来）取并集。

**零改动不等于失败**：`exit==0` **且**解析出了正文 → 这是对话轮（寒暄 / 提问 / 澄清需求），推一张
"本轮没有改动文件"的卡然后正常结束；只有"没说任何话"或者"退出码非零"才是失败。

**受限程度是两列，不是一个 boolean**（`EngineSandbox`）：`claude-code` → `sandboxed=true` +「受限 · 只给文件工具、不能执行命令」；
`dsh` → `sandboxed=true` +「受限 · 只能改站点目录，但可以执行命令」；`api-direct` → `false` + `null`（不涉及）；
认不出来的 `cli` → `false` + 未限制。**别看 `sandboxed=false` 就说"能访问整台机器的文件"** —— 那正是修掉的误报。

> 一句话：**`acceptEdits` 守边界、`OutsideChangeGuard` 事后兜**，而 `--settings` 里 `permissions.deny`
> 的**路径规则在 claude-code 2.1.201 上一条都不生效**（工具名有效），所以那份 JSON 里干脆不写路径规则。

#### 这两道防线各自到底覆盖什么（别把它们当内核隔离）

| 防线 | 执行者 | 覆盖范围 | 性质 |
|---|---|---|---|
| `--tools` / `--permission-mode acceptEdits` / `--strict-mcp-config` | `claude-code` 自己 | 它自己工具的出入口：`cwd` 之外读写被拒、没有 Bash | **约定层** —— 版本升级、配置漂移、用户级 `hooks`、MCP 都能绕 |
| `dsh` 的 `workspace-write` 文件沙箱 | `dsh` 自己 | 写不出 `cwd`，**但能执行命令** | **约定层**（同上） |
| `OutsideChangeGuard` 主路径 | **平台**（事后） | **产品源码**：`loom-*/src`、`frontend/src`、`docs`、`deploy`、`scripts`。命中 → ERROR + `40013` | 事后核查，绕不过但只能事后知道 |
| `OutsideChangeGuard` 跨站点路径（新增） | **平台**（事后） | **别的站点**的 `workspaces/<siteId>/`（`大小+mtime`，不读内容）。命中 → ERROR + `failed` 事件，**不失败** | 事后核查，**有噪声**（别的站点可能刚好在收尾） |
| 容器 | **内核** | 只挡"打到宿主机"（`loom-data` 一个卷、非 root、`no-new-privileges`、无 `privileged` / `docker.sock` / `*: host` / `cap_add`） | 唯一硬边界 |

**站点之间没有边界**：`{data-dir}/workspaces/<siteId>/public` 全是同一层下的兄弟目录，同一个 uid
（容器里 1001）、同一块卷。`cwd` 不是沙箱，所以 `dsh` 一条
`cat ../<别的siteId>/public/index.html` 就能读到别人的站点，写也一样；读甚至是**静默**的
（写至少有上面那条跨站点告警）。跨站点核查的三条排除规则：当前站点、`RunRegistry.runningSiteIds()`
里正在跑的站点、以及上一份快照排除过的站点（防止"中途开始跑"被当成文件凭空消失）。

**为什么不判失败、也不做成开关**：站点锁只保证"同一站点不并发"，不同站点可以并行，另一个站点
的一轮运行完全可能在这期间收尾或开始 —— 判据有噪声，就不该拥有"废掉一整轮成果"的权限；
而它不消耗任何人的运行，做成开关只会让盲区重新变回黑洞（会判失败的那一路才有开关的需求，
即 `harness.outside-check`，**它管不到跨站点告警**）。

> 要真隔离只有三条路（**都还没实现**）：每次运行套 mount namespace（`bwrap` / `nsjail`，只挂当前站点的
> `public/`）；每个站点一个 uid + per-site ACL；每次运行起一个一次性容器、只挂一个站点目录。
> 代价分别是"要给容器 `--cap-add SYS_ADMIN` 或 `seccomp=unconfined`（等于削弱容器本身）"、
> "要改属主 + 容器里得能切用户"、"平台要开始自己管容器生命周期"。见 README「四.5 安全边界」。

---

## 8. 后端接口全表与实现逻辑

统一前缀 `/api`。错误格式是信封 `{code, message, data, traceId, timestamp}`，由
[GlobalExceptionHandler](loom-common/src/main/java/com/loom/common/api/GlobalExceptionHandler.java) 兜底。

### 8.1 鉴权（`/api/auth`）— [AuthController.java](loom-user/src/main/java/com/loom/user/controller/AuthController.java)

| 方法 | 路径 | 实现逻辑 | 权限 |
|---|---|---|---|
| GET | `/csrf` | 返回 Spring 注入的 `CsrfToken.getToken()`，前端塞 `X-XSRF-TOKEN` | 公开 |
| GET | `/me` | 当前用户；未登录返回 **401 信封**（`code 10003`），前端据此判断登录态 | 公开 |
| POST | `/register` | **先用设置项 `registration.enabled` 把关**：关闭（默认）→ `40014 REGISTRATION_CLOSED` + **403**「自助注册已关闭（管理员可以在平台设置里打开）。需要账号请联系管理员创建。」；开放时：邮箱小写化 → 事务内查重（库上 `uk_users_email` 兜底）→ BCrypt → `username` 取邮箱前缀、`initial` 取昵称首字 → 自动登录 → `site_limit` 取设置项 `default-site-limit` | 公开，**CSRF 豁免** |
| POST | `/login` | `AuthenticationManager.authenticate` → `SecurityContextRepository.saveContext` → 把 `sessionVersion` 写进 session → 返回 `UserView` | 公开，CSRF 豁免 |
| POST | `/logout` | 清 context + 保存空 context + `session.invalidate()` | 登录 |
| POST | `/password` | 改**自己**的密码 `{currentPassword, newPassword}`：先验当前密码（错 → `20006`，400）、再拒新旧相同（`10001`）、最后重哈希 + `session_version+1`，并把**新版本号写回当前 session** —— 于是"别的设备掉线、自己不掉线"。不落审计（那不是管理员动作） | 登录 |
| POST | `/magic-link` | 校验邮箱存在 → `IdGen.randomHex(32)` 当 token → 存**内存 `ConcurrentHashMap`**，15 分钟过期 → 返回 `/magic?token=xxx`。**不发邮件** | 公开，CSRF 豁免 |
| POST | `/magic-link/consume` | `remove(token)`（一次性）→ 校验过期 → `loginAs()` | 公开，CSRF 豁免 |

> 魔法链接 token 只在内存里：**重启即失效、多实例不共享**（有 `@Scheduled` 定期清理过期 token）。

### 8.2 元数据与目录（`/api`）

| 方法 | 路径 | 实现逻辑 |
|---|---|---|
| GET | `/meta` | 静态元数据（登录）：`protocols` / `protocolDetails`（id + 展示名）/ `statuses`（id + label + tone）/ `categories`（公共分类 + 我自己的私有分类）。体积极小，启动时拉一次全局复用 |
| GET | `/public/meta` | 同上（免登录），`categories` **只有公共分类**（`owner_id IS NULL`）。**不含任何用户数据** |
| GET | `/public/demo` | 演示账号（`loom.demo-seed=false` 时 `data` 为 null）。登录页用它，**不**拉整份目录 |
| GET | `/agents` · `/models` · `/agents/{id}/models` | 登录后的目录：启用中的引擎与「平台模型 + 我的模型」；`AgentView.models` 是**推导**出来的兼容模型 id，不是配置项 |
| GET | `/public/agents` | **免登录**的引擎目录：只含启用中的引擎，只有展示字段（`PublicAgentView`：id / name / vendor / version / description / accent / protocols / capabilities）。**不含模型清单、不含 Key 状态、不含 `enabled`** |
| GET | `/public/categories` | **免登录**：网站中心筛选条用的分类 —— `SELECT DISTINCT category FROM sites WHERE status='PUBLISHED' ...`，只含**确实有已发布站点**的分类（不是 `categories` 表） |
| GET | `/public/center` | 网站中心（**分页**）：`?page&size&category&sort=latest\|visits`；返回 `{items,total,page,size,pages,stats}`，`stats` 是全站口径（`publicSites` / `runsToday`） |
| POST | `/public/visit` | 访问计数（Nginx mirror 专用）：只认 `/s/<slug>/` 与 `/s/<slug>/index.html`，站点主人自己访问不计数；**永远 200**，异常只打 WARN |

> 已删除的聚合接口：`/api/catalog`、`/api/public/catalog`（以及更早的 `/api/bootstrap`）——
> 它们把「静态元数据 + 目录 + 演示账号」拼在一起返回，导致只要一半数据的页面也得把另一半一起拉回来。
>
> **前端不硬编码任何业务数据**：协议、分类、状态文案来自 `/meta`，引擎 / 模型来自 `/agents` / `/models`，
> 演示账号来自 `/public/demo`。加一个分类 / 改一个状态文案，只需要动后端的数据或枚举，前端零改动。

`stats.runsToday` 的计算（`SiteService.countActiveSince`）：`updated_at` 晚于「24 小时前」的未删除站点数 ——
它回答的是"最近有多少站点在动"，不是真实的构建次数。

### 8.3 站点（`/api/sites`）— [SiteController.java](loom-site/src/main/java/com/loom/site/controller/SiteController.java)

| 方法 | 路径 | 实现逻辑 |
|---|---|---|
| GET | `/api/sites` | 我的站点，`deleted_at IS NULL`，`updated_at` 倒序 |
| POST | `/api/sites` | 见 §6 |
| GET | `/{id}` | `owned()` 校验（不是自己的站点一律 **404**，不泄漏存在性）→ `SiteView` |
| PATCH | `/{id}` | 局部更新 name / tagline / description / category（null 字段跳过） |
| DELETE | `/{id}` | **软删除**：`status=DELETED` + `deleted_at=now`；`PUBLISHED` 时先撤除产物（`/s/{slug}/` 立即 404），工作区与 Git 仓库保留；立刻释放配额 |
| POST | `/{id}/publish` | `status==BLOCKED` → **30005**（消息里带下线原因）；`status` 不在 `{READY, PUBLISHED}` → **30003**；否则委托 `DeployService.deploy`，成功后 `PUBLISHED` + `deploy_version+1` + `published_at=now` |
| POST | `/{id}/unpublish` | 撤除产物 → `status=READY` |
| POST | `/{id}/request-republish` | 作者申请重新上线：只有 `BLOCKED` 且当前无申请时允许（`30006` / `30007`），body 可省略（`{note}` 可选）。**不改状态**，只写 `republish_requested_at` / `republish_note` |
| DELETE | `/{id}/request-republish` | 撤回申请：清空两个申请列，**站点仍 BLOCKED**；没有待处理申请 → **30008** |
| GET | `/{id}/versions` | `git log --pretty=format:%H%x1f%h%x1f%aI%x1f%s -n 30`，每条再跑 `git show --numstat` 统计增删行 |
| POST | `/{id}/rollback` | body `{sha}` → `git clean -fd` → `git read-tree -u --reset <sha>` → 生成**新提交** `rollback to <short>`。sha 必须匹配 `[0-9a-f]{7,40}` |
| GET | `/{id}/preview`<br>`/{id}/preview/**` | `owned()` 校验 → 从 `workspaces/{id}/public/` 读文件下发，带 `noindex` / `no-cache` / CSP，拒绝符号链接 |

> 申请 / 撤回的鉴权与 `owned()` 不同：对非本人返回明确的 **403**，而不是像读接口那样 404。
> `SiteView` 里有 `offlineReason` / `offlineAt` / `republishRequestedAt` / `republishNote`，前端据此显示"为什么被下线"和"申请走没走"。

#### `publish` 到底做了什么

```text
1. 校验状态（BLOCKED → 30005；READY / PUBLISHED 才能发，其余 30003）
2. DeployService.deploy(siteId, slug, deployVersion+1)
     · 插一条 DEPLOYING 记录
     · ArtifactVerifier：必须有 index.html、禁符号链接/隐藏文件/非白名单后缀、
       文件数与体积上限取设置项 max-site-files / max-site-size-mb（默认 1000 / 50MB）
     · 复制 public/ → deploy/.staging/{slug}-{nanos}
     · swapDirectory：旧目录先 rename 成 .old-{nanos}，新目录 rename 成 {slug}，再删旧目录（全 ATOMIC_MOVE）
     · 记录改 LIVE（含 files/bytes）
3. Site：status=PUBLISHED、deploy_version+1、published_at=now
```

失败时：部署记录留 `FAILED` + 原因，**旧产物和 `Site.status` 都不动**（站点不会凭空消失）。
所以发布是幂等的：重复调用的结果是"目标目录等于最新源目录"。

#### slug 的坑还在

[SlugUtil](loom-common/src/main/java/com/loom/common/util/SlugUtil.java)：
`小写 → 非字母数字转 - → 去首尾 - → 不足 3 字符用 site 兜底 → 截断 24 → 冲突追加 -2/-3`。

**中文站名 → slug 一律变成 `site`、`site-2`、`site-3`……**「森野花房」不会变成 `senyehuafang`。
`slugTaken` 会把**已软删除**的 slug 也算占用，避免复用已经分享出去的链接。

### 8.4 会话（`/api/sessions`）— [SessionController.java](loom-agent/src/main/java/com/loom/agent/controller/SessionController.java)

| 方法 | 路径 | 实现逻辑 |
|---|---|---|
| GET | `/api/sessions` | 我的会话，`updated_at` 倒序 |
| GET | `/{id}` | `requireOwned` → `SessionView`（**含全部消息和每条的工具事件**） |
| PATCH | `/{id}` | 改 `agentId` / `modelId` / `systemPrompt`；`status==RUNNING` 时 **40004**（消息里带"已 N 秒，当前：阶段"）；改完 `catalog.validate(agent, model, ownerId)` |
| POST | `/{id}/messages` | **SSE**，见 §7 |
| GET | `/{id}/run` | **运行快照**：`running` / `elapsedSeconds` / `phase` / `text` / `thinking` / `tools`（上限 50）/ `error` / `contextUsed`。没在跑也没有结束快照时是 **200 + `running=false`**（不是 404） |
| POST | `/{id}/run/cancel` | 置取消标志 + 中断线程，返回 `{ok:true, message}`；**没有在跑 → `40015`（409）**。真正停下要几秒，前端接着轮询 `/run` |
| POST | `/{id}/cancel` | 旧口径：`RunRegistry.cancel`，返回 `{cancelled:true/false}`（新前端走 `run/cancel`） |

> 运行期间事件是先写进 `RunRegistry.ActiveRun`（`RecordingEventSink` 装饰器），再推 SSE ——
> 用户切走页面 SSE 会断，但快照不断；回来时靠 `GET /run` 补齐现场、并能点停止。

### 8.5 公开访问

| 方法 | 路径 | 实现 | 权限 |
|---|---|---|---|
| GET | `/api/public/center` | `sites.center()`：`PUBLISHED && deleted_at IS NULL`，**分页**（`?page&size&category&sort`），按 `COALESCE(published_at, created_at)` 倒序或按 `visits` 倒序；返回 `{items,total,page,size,pages,stats{publicSites,runsToday}}` | 公开 |
| GET | `/api/public/categories` | 筛选条用的分类：`SELECT DISTINCT category FROM sites WHERE status='PUBLISHED' AND deleted_at IS NULL`，按字典序，`string[]` | 公开 |
| POST | `/api/public/visit` | Nginx mirror 的计数入口：只认 `/s/<slug>/` 与 `/s/<slug>/index.html`，一条原子 `UPDATE sites SET visits = visits + 1`，**排除站点主人自己**（`owner_id <> 访客`，靠透传的 Cookie 认出身份）；永远 200 | 公开 |
| GET | `/s/{slug}/**` | **Nginx 直接读 `<data-dir>/deploy/s/{slug}/`，后端完全不参与** | 公开 |

> 后端**没有** `/s/{slug}` 路由（旧版用 `StaticFileService` 从 `workspaces/` 读，已经删掉）。
> 私有站点没有公开入口，只能走 `/api/sites/{id}/preview/**`。
>
> 访问计数的 mirror 挂在 `location ~ ^/s/[^/]+/index\.html$`（不是 `/s/`）：写在 `/s/` 上会被
> 内部重定向触发两次，3 次访问记成 6 次。`X-Visit-Path` 里的真实 URI 必须在父请求 `set` 进变量，
> 子请求里的 `$uri` 是镜像端点自己。

### 8.6 管理（`/api/admin/**`，需 `ROLE_ADMIN`）

**列表一律分页**（`?page=0&size=20`，`size` 上限 100，响应 `{items,total,page,size,pages}`）。
三个例外**刻意不分页**：`/catalog`（引擎 / 模型是配置，个位数）、`/users/{id}/sites`（一个人最多 1000 个位置，现实里个位数）、
`/users/{id}/sessions`（服务层硬上限 200 条）；`/sessions/{id}/messages` 是"一个会话的全部消息"，按 `seq` 升序一次给完。

| 方法 | 路径 | 实现 |
|---|---|---|
| GET | `/overview` | **只有统计数字**：用户数、站点数、会话数、公开站点数、最近 24h 活跃**用户**数（会话活动 ∪ 站点更新）、有部署记录的站点数。**不再带 `userList`** |
| GET | `/users` | 用户列表（分页，按注册时间正序），每行带站点数 / 会话数 / `quotaLimit` / `effectiveQuotaLimit` |
| POST | `/users` | **新建用户**（自助注册关闭时唯一开户入口）：`siteLimit` 不传取 `default-site-limit`，`admin` 不传是普通用户，密码 10-100 位 → BCrypt，**响应不含密码**；审计 `CREATE_USER` |
| PATCH | `/users/{id}` | 改 `{siteLimit?, nickname?, quotaLimit?}`，**不传就不改**（三个都不传 → 400）。上限不能低于他已用站点数；`quotaLimit` 三态（不传 / `null` = 恢复全局默认 / 数字，不能低于已用 token）；审计 `UPDATE_USER`（「站点上限 2 → 5」「额度 全局默认(500000) → 2,000,000」） |
| POST | `/users/{id}/quota/grant` | **加**额度 `{tokens, reason?}`：在**当前有效额度**上叠加并写回 `users.quota_limit`；审计 `GRANT_QUOTA`，reason 形如 `+500,000（原 2,000,000 → 2,500,000）` |
| GET | `/users/{id}/sites` | 该用户名下**全部站点（含软删除，`deleted=true`）**，按创建时间倒序，不分页 |
| GET | `/users/{id}/sessions` | 该用户的会话，最近更新倒序，服务层硬上限 **200 条** |
| GET | `/sessions/{id}/messages` | 任意会话的全部消息，按 `seq` 升序；**不校验归属**（管理员有权看清他在聊什么） |
| POST | `/users/{id}/suspend` | 切换 `suspended` + `session_version+1` + 审计 |
| POST | `/users/{id}/force-logout` | 只 `session_version+1` + 审计 |
| POST | `/users/{id}/password` | 重置别人的密码：`{newPassword}` → BCrypt + `session_version+1`（他的会话全失效）；**不能重置自己**（400）；审计 `RESET_PASSWORD`（理由固定，永不含密码） |
| POST | `/sites/{id}/offline` | 撤除产物 → `status=BLOCKED` + 写 `offline_reason` / `offline_at` + 清空上一轮申请 + 审计 |
| GET | `/sites/pending-republish` | 待审核的重新上线申请（分页，`republish_requested_at` 升序，先申请先处理） |
| POST | `/sites/{id}/approve-republish` | 重新发布成功后才回到 `PUBLISHED` 并清空下线/申请字段；发布失败则保持 `BLOCKED` |
| POST | `/sites/{id}/reject-republish` | 驳回理由必填，覆盖 `offline_reason`，清空申请，站点仍 `BLOCKED` |
| GET | `/deployments` | 部署记录（分页）：**一个站点一行**，取该站点最新一条非 REMOVED 记录，`deployCount` = 非 REMOVED 条数，排除已删站点 |
| GET | `/audit` | 审计记录（分页，最新在前） |
| GET | `/settings` · PATCH | `/settings/{key}` 可调设置项：全部 **11 项** / 改一项（`{"value":"..."}`，未知键 404、类型不对或不在词表 400，落审计 `UPDATE_SETTING`）。页面在「平台管理 → 平台设置」，只有 `registration.enabled` 可点、其余只读 |
| GET | `/catalog` | 全部引擎与模型（**含停用**）· 不分页 |
| POST/PATCH/DELETE | `/catalog/engines[/{id}]` | 增删改查；`kind=cli` 必填 `command` 且不能带 shell 元字符、`{prompt}` 不能配在解释器后面；删除被会话引用时 **40011**，`?force=true` 强删 |
| POST/PATCH/DELETE | `/catalog/models[/{id}]` | 同上；改协议/供应商只统计受影响的会话数并 WARN，**不拦保存**（拦下来只会让管理员没法修数据） |

> 管理台的 UI 是**两个区块**：`?tab=users`（默认：用户列表 + 新建 + 每行「管理」详情抽屉）与
> `?tab=platform`（总览 / 引擎 / 平台模型 / 待审核 / 部署 / 审计 / 平台设置）。区块状态在 URL 里，刷新不丢。

### 8.7 我的模型（`/api/users/me/models`）与额度

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/users/me/models` | 我自建的模型列表（`ModelView`，`hasApiKey` 是布尔值，**不含明文/密文**） |
| POST | `/api/users/me/models` | body `{name, protocols:[], baseUrl, apiKey, provider?, contextWindow?, maxOutputTokens?, supportsVision?, note?, id?}`；`name`/`protocols`/`baseUrl`/`apiKey` 必填，`id` 不传就按名字 slug 化 |
| PATCH | `/api/users/me/models/{id}` | 局部更新（还能 `enabled` 停用）；`apiKey` 不传或空串 = 不改，传新值 = 替换 |
| DELETE | `/api/users/me/models/{id}` | 被会话引用返回 40011，`?force=true` 强删，返回 `{ok:true}` |
| GET | `/api/users/me/usage` | 我在**每个可见模型**上的用量：`{modelId, modelName, category, hasApiKey, tokensUsed, quotaTokens, remainingTokens, unlimited, unlimitedReason, quotaSource}`；`quotaSource` = `user`（专属额度）/ `global`（平台默认）/ `null`（没有额度数字可显示，例如自建模型）；不限额时额度两项为 `null` |

> 这一组端点是"用户自带 Key"的唯一入口。旧的 `/api/users/me/keys` + `api_keys` 表已删除。
>
> `ModelView` 标了 `@JsonInclude(ALWAYS)`：**未填字段显式输出 `null` 而不是消失**
> （`"ownerId": null`、`"contextWindow": null`…），前端可以按固定字段读，不用到处判 `in`。
> Key 只以 `hasApiKey: true/false` 出现。
> 另外 `contextWindowLabel` 是后端算好的展示串（`200000 → "200K"`、`1000000 → "1M"`），前端不要自己除 1000。

---

## 9. 前后端怎么配合（完整时序）

### 9.1 应用启动

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant V as Vue App.vue
    participant S as store/app.ts
    participant API as Spring Boot

    B->>V: 加载 / (index.html + /assets/*.js)
    V->>S: onMounted → app.init()
    S->>API: GET /api/auth/me
    alt 已登录
        API-->>S: UserView 200
        S->>API: GET /api/meta
        API-->>S: {protocols, protocolDetails, statuses, categories}
        S->>V: state.user 有值 → 渲染 app-shell(侧边栏+顶栏)
        V->>S: 页面 onMounted → 只拉这一页要的数据
        Note over V,S: 例如 /sites: GET /api/sites + /api/users/me/quota（+ 启动时的 me/meta）<br/>/agents: GET /api/agents + /api/models<br/>/studio/:id: sessions + agents + models + usage
    else 未登录
        API-->>S: 401（信封 code 10003）
        S->>API: GET /api/public/meta
        API-->>S: {protocols, protocolDetails, statuses, categories(公共)}
        S->>API: GET /api/public/center（+ /api/public/agents、/api/public/categories）
        S->>V: state.user = null → 渲染 public-shell(落地页)
    end
```

路由守卫 [router.ts](frontend/src/router.ts)：`if (!app.state.initialized) await app.init()`，
然后按 `meta.auth` / `meta.admin` 决定放行、跳 `/login?next=...`、还是跳首页。

> **注意**：`init()` 有 `initPromise` 去重，`initialized` 一旦为 true 就不会再自动拉。
> 登录/登出后必须显式 `init(true)`（`login` / `register` / `consumeMagic` / `demoLogin` 里都做了 `clearCsrf()` + `init(true)`）。

### 9.2 造站全流程（最关键的一条链）

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户
    participant M as CreateSiteModal.vue
    participant API as POST /api/sites
    participant SS as SiteService
    participant W as WorkspaceStore
    participant Git as SiteVersionService
    participant AG as POST /api/sessions/{id}/messages

    U->>M: 填名字 + 一句想法 + 分类 + 可见性 + 引擎/模型
    M->>API: {name, idea, category, agentId, modelId, visibility}
    API->>SS: create(owner, request)
    SS->>SS: catalog.validate(agent, model, owner) / 配额检查（事务内）
    SS->>SS: status=DRAFT, slug=SlugUtil.allocate(), tagline=null
    SS->>W: 建 workspaces/{siteId}/ + 空的 public/
    SS->>Git: ensureRepository()（git init -b main，不提交）
    SS->>SS: 建 ChatSession(status=IDLE) → main_session_id
    API-->>M: {site: SiteView, sessionId: "ses_xxx"}
    M->>M: sessionStorage["loom.autostart.ses_xxx"] = idea
    M->>M: 跳 /studio/ses_xxx
```

**`sessionStorage` 那个 `loom.autostart.<sessionId>` 是前后端之间唯一的"隐形契约"**：
后端建站时**不启动 Agent**，前端把 idea 暂存，进铸造台后自动发一次消息：

```text
StudioView 挂载 → GET /api/sessions/{id} → 从 sessionStorage 取出 idea 并删除 → startRun(idea)
  → SSE: status → tool ×N → delta ×N → done{site}
  → SiteRunHook：git commit（"Agent run · <短 id>"）+ SiteContent 判定后 DRAFT→READY +（autoPublish 时）自动发布
  → 前端 reloadSession() + app.refresh() + previewKey=Date.now()（iframe 重载）
```

> 建站成功后 `CreateSiteModal` 直接 `router.push('/studio/' + sessionId)` —— 用户不用自己在列表里找。
> `DRAFT → READY` 的判据是**内容**（`public/` 下至少一个非空 `.html`），不是"这一轮有没有文件变化"；
> 只改 `public/.gitignore` 的一轮**什么都不做**（只记 INFO），而且状态**只升不降**。

> ⚠️ 如果用户直接刷新铸造台、或者 `sessionStorage` 丢了，那一轮就不会自动跑，站点停在 `DRAFT`，
> `publish` 会返回 **30003**。手动在输入框发一句话即可解锁 —— 这不算 bug，但确实是个体验坑。

### 9.3 预览是怎么"实时"刷新的

没有 WebSocket，没有 diff 推送。**换 iframe 的 query 参数**：

```ts
const previewSrc = computed(() => site.value ? `${site.value.previewUrl}?v=${previewKey.value}` : "");
previewKey.value = Date.now();     // 拿到 done 事件后 → query 变了 → iframe 重新请求
```

预览 URL 恒为 `/api/sites/{id}/preview/`（由 `SiteDtos.SiteView.previewUrl` 拼出来），**需要登录且是所有者**。

### 9.4 发布与访问

```mermaid
flowchart LR
    A["POST /api/sites/{id}/publish"] --> B["DeployService<br/>校验 + staging + 原子置换"]
    B --> C["status=PUBLISHED<br/>deploy_version+1"]
    C --> D["/api/public/center 里出现了"]
    D --> E["任何人访问 /s/{slug}/"]
    E --> F["Nginx 读 deploy/s/{slug}/<br/>（后端不参与）"]
```

**发布不再只是改字段**：产物真的被复制到 `deploy/s/{slug}/`，取消公开真的把目录删掉（URL 立即 404）。
反过来说，私有站点的文件一直在 `workspaces/{id}/public/` 里，只是没有公开入口，只有所有者能通过预览读到。

### 9.5 回滚

```mermaid
sequenceDiagram
    participant V as SiteDetailView / StudioView
    participant API as POST /api/sites/{id}/rollback
    participant Git as SiteVersionService
    V->>API: {sha: "abc1234"}
    API->>Git: rollback(siteId, sha)
    Git->>Git: 校验 sha 格式 [0-9a-f]{7,40}
    Git->>Git: git clean -fd（清掉未跟踪文件）
    Git->>Git: git read-tree -u --reset <sha>（工作区强制变成那个版本）
    Git->>Git: git status --porcelain（没变化就返回 null）
    Git->>Git: git commit -m "rollback to abc1234"（★ 新提交，不改历史）
    API-->>V: 新 git log
    V->>V: previewKey = Date.now()（iframe 重载）
```

用 `read-tree -u --reset` 而不是 `git reset --hard`：工作区被改成目标树，但 HEAD **往前推进一个提交**，
所以时间线不会丢，用户也不会丢失后续版本。

---

## 10. 前端结构

### 10.1 路由表 — [router.ts](frontend/src/router.ts)

| 路径 | name | 组件 | meta |
|---|---|---|---|
| `/` | home | HomeView | —（未登录 = 落地页） |
| `/center` | center | CenterView | — |
| `/login` | login | LoginView | `public` |
| `/magic` | magic | MagicView | `public` |
| `/sites` | sites | SitesView | `auth` |
| `/sites/:id` | site | SiteDetailView | `auth` |
| `/studio/:id` | studio | StudioView | `auth`（**`:id` 是 sessionId**） |
| `/agents` | agents | AgentsView | `auth` |
| `/settings` | settings | SettingsView | `auth` |
| `/admin` | admin | AdminView | `auth` + `admin` |

所有视图都是懒加载 `() => import(...)`。

### 10.2 两个"壳"

[App.vue](frontend/src/App.vue) 按 `showShell = !!user && !authPage` 二选一：

- **`app-shell`**：侧边栏（导航 + 配额卡 + 用户块）+ 顶栏 + `<RouterView>`。侧栏在宽屏可收起（248px → 64px，只留图标），
  状态由 `App.vue` 持有并写 `localStorage['loom.sidebar.collapsed']`；**≤860px 仍是抽屉**，收起只在宽屏生效
- **`public-shell`**：`PublicNav`（顶部细导航）+ `<RouterView>`

`ToastStack` 始终在。`app.notify(msg, kind)` 推一条，3.6 秒自动消失。

### 10.3 store —— 手写的，没有 Pinia

[stores/app.ts](frontend/src/stores/app.ts)，一个 `reactive({...})` + 一堆 `computed` + 方法。

```ts
const state = reactive({
  user, meta, agents, models, demoAccount,
  publicAgents, publicCategories,
  sites, sessions, quota, usage,
  publicSites, publicStats, loading, initialized, toasts
});

export const app = {
  state,
  sites / sessions / quota / siteLimit / stats,   // computed
  agents / models / meta / categories / protocols / protocolDetails / statuses / demoAccount,
  publicAgents / publicCategories / usage,
  async init(force) / loadMeta() / loadAgents() / loadModels() / loadDemo() / loadPublic(),
  async loadPublicAgents() / loadPublicCategories(),
  async loadSites() / loadSessions() / loadQuota() / loadUsage() / loadCenter(),
  ...login / register / demoLogin / magicLink / consumeMagic / logout,
  async refresh(), site(id), publicSite(id), session(id), notify(msg, kind)
}
```

**一个接口一份数据，页面各拉各的**：`init()` 只做两件事 —— 确认身份（`/api/auth/me`）
与拉一次静态元数据（`/api/meta`，未登录是 `/api/public/meta`）。
引擎 / 模型（`/api/agents`、`/api/models`）只有真的要用目录的页面才拉，
所以「我的站点」既能显示状态胶囊的中文文案与分类提示，又不会顺手带走引擎与模型。
公开引擎（`/api/public/agents`）与网站中心分类（`/api/public/categories`）各自单独缓存，
落地页与侧边栏在未登录时用它们兜底。

### 10.4 `api.ts` —— 所有网络请求都走它

[lib/api.ts](frontend/src/lib/api.ts)：

```ts
api<T>(path, options)      // JSON 请求；非 GET 自动加 X-XSRF-TOKEN；401 清 csrf 缓存；
                           // 统一拆信封：code===0 才返回 data，否则抛 ApiError(status, message, code, traceId)
streamChat(sessionId, content, handlers)   // POST + fetch + ReadableStream 手写 SSE 解析，7 个回调（含 onUsage）
ensureCsrf() / clearCsrf()                 // token 缓存在模块级变量里
```

### 10.5 类型定义

[types.ts](frontend/src/types.ts) 是**手写的、和后端 DTO 一一对应的 interface**。字段名完全一致（Jackson 默认按 record 组件名序列化）。
**没有代码生成，没有 OpenAPI。改 DTO 必须两边同时改。**

---

## 11. 鉴权、CSRF 与会话

### 11.1 认证方式

**HttpOnly Cookie + HttpSession**（不是 JWT）。

- 会话 cookie：`http-only=true`、`same-site=lax`、`timeout=7d`（[application.yml](loom-boot/src/main/resources/application.yml)）
- `SecurityContext` 存 HttpSession，`requireExplicitSave(true)` —— 登录时必须手动 `contextRepository.saveContext(...)`
- `SessionCreationPolicy.IF_REQUIRED`；`frameOptions.sameOrigin()`（预览要用 iframe 嵌在同源页面里）

### 11.2 授权规则 — [SecurityConfig.java](loom-boot/src/main/java/com/loom/config/SecurityConfig.java)

```java
.requestMatchers("/api/auth/**", "/api/public/**", "/error").permitAll()
.requestMatchers("/api/admin/**").hasRole("ADMIN")
.requestMatchers("/api/**").authenticated()
.anyRequest().permitAll()
```

**注意 `/api/auth/**` 整组放开**——包括 `/api/auth/me`（自己返回 401 信封）和 `/api/auth/logout`（未登录也无害）。
`/s/**` 不在安全过滤范围里：它由 Nginx 直接下发，根本不经过后端。

### 11.3 CSRF

- `CookieCsrfTokenRepository.withHttpOnlyFalse()` → 浏览器能读到 `XSRF-TOKEN` cookie
- 前端**不看 cookie**，而是 `GET /api/auth/csrf` 拿 token 存到模块变量，然后每个写请求带 `X-XSRF-TOKEN`
- 豁免：整个 `/api/auth/**`（登录前还没有 token）
- **登录/登出后 token 会变**，所以 `login` / `register` / `consumeMagic` 里都调了 `clearCsrf()`

### 11.4 `sessionVersion` —— 强制下线的实现

这是全项目**设计得最巧的一块**。

1. `users.session_version` 是个 int
2. 登录时 `AuthService.saveContext()` 把它写进 HttpSession 属性 `loom.sessionVersion`
3. [SessionVersionFilter](loom-user/src/main/java/com/loom/user/security/SessionVersionFilter.java) 挂在
   `SecurityContextHolderFilter` 之后，只拦 `/api/**` 与 `/s/**`：

```java
Object expected = session.getAttribute("loom.sessionVersion");
User user = users.byEmail(auth.getName()).orElse(null);
if (user == null || user.isSuspended()
        || !(expected instanceof Integer version)
        || version != user.getSessionVersion()) {
    SecurityContextHolder.clearContext();
    session.invalidate();
    response.setStatus(401);     // 信封 code 20004 SESSION_REVOKED
    return;
}
```

4. 管理员点「强制下线」或「封禁」→ `session_version += 1` → **下一个请求立刻 401**，不需要任何广播。

封禁是"改 `suspended` + 递增 `session_version`"两步，且都在 `AdminService` 的同一个事务里，
所以不会出现"封了但手上会话还能用"。强制下线只递增版本、不动封禁状态。

> 性能上，这个 Filter 对**每个** `/api/` 请求都查一次库。当前规模的单机应用可以接受。

---

## 12. 真实链路 vs 已删除的假数据

### ✅ 真的（可以拿给用户看的）

| 能力 | 证据 |
|---|---|
| 邮箱密码登录 / 注册 / BCrypt | `AuthService` + `SecurityConfig` 的 `BCryptPasswordEncoder(12)` |
| HttpOnly 会话 + CSRF | `SecurityConfig` |
| 强制下线 / 封禁（立即生效） | `SessionVersionFilter` |
| 站点配额（服务端强制，检查与占位同事务） | `SiteService.create` |
| 站点 CRUD / 软删除 / 释放配额 | `SiteService` |
| 站点下线 + 作者申请 + 管理员审批 | `SiteService.forceOffline` / `requestRepublish` / `approveRepublish` |
| **真实调用大模型**（OpenAI / Anthropic 两种协议） | `LlmAgentAdapter` + `OpenAiChatClient` / `AnthropicMessagesClient` |
| **真实起外部 harness 进程**（`kind='cli'`，`claude` / `dsh`） | `CliAgentAdapter` + `HarnessCommand` + `HarnessSandbox` + `HarnessEnvironment` |
| **真实判"这一轮改了什么"**（文件快照 / git 脏状态 / 新提交三路并集） | `WorkspaceDiff`；站外改动由 `OutsideChangeGuard` 事后核查（`40013`） |
| **真实运行快照与停止**（切页面回来还能看到进度、能点停止） | `RunRegistry` + `RecordingEventSink` + `GET /run` / `POST /run/cancel` |
| **真实思考内容**（边收边推，不落库） | `ModelClient.StreamListener.thinking` → `EventSink.thinking` → `event:thinking` |
| **真实写文件**到 `workspaces/{id}/public/` | `LlmAgentAdapter` + `WorkspaceStore` 沙箱（`cli` 引擎由 harness 自己写，平台核对） |
| **真实 git 仓库**，每次运行一个提交 | `SiteRunHookImpl` → `SiteVersionService.commitAll` |
| **真实 git 回滚**（生成新提交） | `SiteVersionService.rollback` |
| **真实部署**：原子目录置换 + 产物校验 | `DeployService` + `ArtifactVerifier` + `FileOps.swapDirectory` |
| **真实静态站访问** `/s/{slug}/` | Nginx 直接读 `deploy/s/{slug}/` |
| **真实访问量**（Nginx mirror + 一条原子 UPDATE，排除主人自己） | `deploy/nginx/nginx.conf` + `PublicSiteController.visit` + `SiteService.registerVisitBySlug` |
| **真实 token 额度**（执行前校验 + 执行后按上游 usage 记账） | `ModelUsageService` + `model_usage` 表 |
| **真实路径沙箱**（`normalize` + `startsWith` + 符号链接拒绝） | `WorkspaceStore.resolve` |
| Key 加密（AES-256-GCM，只回显有没有） | `KeyCipher` + `models.api_key_cipher` |
| 分类、引擎、模型、状态文案都由后端下发 | `/api/meta`（+ 未登录 `/api/public/meta`）、`/api/agents`、`/api/models`、`/api/public/agents`、`/api/public/categories`、`/api/public/demo` |
| 可调参数入库、改完立刻生效 | `app_settings` + `SettingsService` + `AdminSettingsController` |
| 魔法链接（内存版，15 分钟一次性） | `AuthService.issueMagicLink` |
| 管理动作全部落审计（含改设置项） | `AdminService` / `AdminCatalogService` / `AdminSettingsService` |

### ❌ 已删除（不要再去代码里找）

| 曾经有过 | 现在 |
|---|---|
| `AbstractJsonRepository` / `JsonRepository` / 各种 `*Repository` | 全部删除。只有 `XxxMapper extends BaseMapper<T>` + Service 直接查询 |
| `users.json` / `sites.json` / `sessions.json` / `catalogs/*.json` / `messages/{sid}.json` | 全部删除，改成 MySQL 表 |
| `SimulationAdapter`（假装成 AI 的模板生成器） | 删除。没有 Key 就报 60001，绝不假装生成 |
| `SiteGenerator` / `SiteTemplate` / `template.html` / `template.css`（7 套写死模板） | 全部删除。第一版由真实模型产出 |
| `SeedData`（6 个种子用户 + 6 个种子站点） | 删除。只剩演示管理员 + 目录/分类/设置项种子 |
| 假引擎 `claude` / `codex`、假模型 `claude-sonnet-4-5` | 删除 |
| `sites.template` / `accent` / `surface` / `visibility` | 删除。公开 = `status = PUBLISHED` |
| `models.protocol`（单值）/ `models.platformFree` | 改成 `models.protocols`（多值）；"谁付钱"改成"模型自带 Key" |
| `models.owner_id IS NULL` 表示平台模型 | 改成 `models.category`（`system` / `user`）；平台模型的 `owner_id` 是**出 Key 的管理员** |
| `api_keys` 表 + `/api/users/me/keys` + `ApiKeyService` | 删除。Key 跟模型走：`models.api_key_cipher` + `/api/users/me/models` |
| `loom.platform-keys` 配置 + `PlatformKeyProperties` | 删除。平台模型和用户模型同构，Key 都在 `models` 表里 |
| `loom.run-timeout-seconds` / `loom.max-site-*` / `loom.model.timeout-seconds` / `loom.max-run-tokens` / `loom.default-site-limit` | 全部删掉：额度 / 超时 / 上限搬进 `app_settings`（键名不带 `loom.` 前缀） |
| `StaticFileService` / `SpaController` / `PublicController` | 删除。已发布站点归 Nginx，SPA 回退也归 Nginx |
| `ErrorCode.AGENT_ADAPTER_MISSING`（40007）/ `AgentAdapterRegistry.hasRealAdapter()` | 删除。缺适配器统一报 `60001`，**40007 这个号现在是空的** |
| `/api/bootstrap`、`/api/catalog`、`/api/public/catalog` | 删除。拆成 `/api/meta` + `/api/agents` + `/api/public/agents` 等单职责接口 |
| 假的安全检查页 / 风险队列 / `estimatedCost = 12.84` | 删除 |

---

## 13. 与 docs/03 的关系

**现在两者描述同一份代码。** 一句话对照：

| 维度 | 代码 = [docs/03](docs/03-系统设计.md) |
|---|---|
| 部署形态 | 前后端分离：Nginx 托管 `dist/` + 反代 `/api` → 后端 `:8080` |
| 已发布站点由谁下发 | **Nginx** 直接读 `<data-dir>/deploy/s/{slug}/` |
| 持久化 | 实体 + Mapper + Service 查询；MySQL **11 张表**（DDL 在 `schema.sql`） |
| 可调参数 | `app_settings`（**11 项**）+ `SettingsService`；yml 只剩密钥 / 机器位置 / 演示账号 |
| 列表接口 | 可能无限增长的一律分页：`{items,total,page,size,pages}`，`?page=0&size=20`（上限 100）；只有 `/api/admin/catalog` 与"某个用户的站点/会话"不分页 |
| 工程结构 | Maven 多模块：`common/user/agent/site/deploy/admin/boot` |
| Agent 执行 | `AgentAdapter` 接口 + 两个实现：`LlmAgentAdapter`（平台直连模型）与 `CliAgentAdapter`（起外部 harness 进程） |
| 模型调用 | `ModelClient`（OpenAI / Anthropic）+ 模型自带 base_url + key；思考内容走 `thinking` 事件；`api-direct` 的思考强度由设置项 `model.reasoning-effort` 控制 |
| 额度 | `model_usage`（用户 × 模型）+ `users.quota_limit` 覆盖；平台模型对别人封顶 `free-token-quota` |
| 发布语义 | 复制产物到部署目录（**先按排除清单过滤**）+ 原子替换 + 写部署记录 |
| 站点下线 | `BLOCKED` + 下线原因 → 作者申请 → 管理员审批 / 驳回 |
| 版本控制 | Git，每次运行一个提交，可回滚 |
| 取消 / 超时 | `GET /sessions/{id}/run`（快照）+ `POST /sessions/{id}/run/cancel`（没有在跑 → `40015`）；SSE 超时 = 设置项 `run-timeout-seconds`（900s） |
| 内容治理 | 产物校验（后缀白名单、体积/文件数上限、禁符号链接与隐藏文件）+ **发布排除清单**（`.git` / `node_modules` / `.npm-cache` / lock / `*.log`…）+ Nginx CSP |

剩下不一致的地方都是**文档滞后**，见 §14。

---

## 14. 已知坑、待办与未接线代码

### 14.1 行为坑（会咬人的）

1. **新站建出来是 `DRAFT`，不能直接发布。**
   必须跑过一轮 Agent（`SiteRunHookImpl` 把 `DRAFT → READY`）才能 `publish()`。前端靠 `sessionStorage` 自动触发那一轮；
   一旦丢了（刷新 / 换标签页 / storage 被清）站点就卡在 `DRAFT`，`publish` 返回 30003。
2. **中文站名 slug 全是 `site`。** `SlugUtil` 把非 `[a-z0-9]` 全干掉。第二个中文站变 `site-2`。
3. **`BLOCKED` 只能由管理员解开。** 作者 `publish` 会拿到 `30005`（带下线原因），只能走
   「申请重新上线 → 管理员审批」。撤回申请不等于解封，站点仍是 `BLOCKED`。
4. **访问量只算首页，且不算主人自己。** 只认 `/s/<slug>/` 与 `/s/<slug>/index.html`；
   css/js/图片不计数；站点主人自己刷新不计（靠 mirror 透传的 Cookie 认人）。
   配置用了 `mirror` 指令（需要 `ngx_http_mirror_module`，官方包默认带）；换了不带该模块的 nginx 会启动报
   `unknown directive`，改用 `nginx.conf` 末尾注释里的 `auth_request` 备选写法。
5. **不能水平扩多实例。** 文件部分靠 `<data-dir>/.lock` 单实例锁，第二个实例直接启动失败（见 §2.4）；
   `SettingsService` 的缓存也是进程内的，另一个实例改值要等它自己失效。
6. **`context_used` 是"最近一次调用"的大小，不是累计、也不是百分比。** 它由 `RunService` 的 `usage` 回调写入
   （每次调用覆盖前一次），终态落库；前端除以模型的 `context_window` 才是占用率，模型没填窗口就只显示绝对值、**不画进度条**。
   `sessions.tokens` 与 `model_usage.tokens_used` 才是累计值（上游真实 usage，拿不到才退回估算）。
7. **`DELETE /api/sites/{id}` 是软删除**，文件和 Git 仓库都留着，slug 仍被视为占用（`slugTaken` 连软删除的一起算，
   避免复用已分享的链接），但站点列表和网站中心看不到它。
8. **`AppSidebar` / 站点卡片的状态文案必须走目录接口**（`app.statusLabel(id)`）。
   如果哪天又在组件里写死一份 `statusLabel` 映射，就会和后端状态机脱节。
9. **额度是"跑之前"判断的。** `ensureQuota` 用估算值，`addTokens` 用真实 usage ——
   所以一轮跑完可能略微超出额度，下一轮才会被拦住。这是"宁可少拦一次也不误杀"的取舍。
10. **`contextWindowLabel` 不要在前端自己算。** `1048576 → "1M"`、`999999 → "1M"`、永远不会出现 `1000K`。
11. **`kind='cli'` 的两条反直觉规则**（都来自实测，不要"修"回去）：
    ① **零改动 + 说了话 = 正常结束**（对话轮），不是失败；
    ② `--permission-mode` 必须是 `acceptEdits`：`dontAsk` 连站点目录都写不进去。
12. **`dsh` 能执行任意命令**（它有自己的文件写入沙箱，但没有工具白名单）。生产环境用 `dsh` 要有这个自觉，
    最好放进容器（见 `README.md` §五 A9）。

### 14.2 未接线 / 声明了没调用

| 位置 | 情况 |
|---|---|
| `GET/PATCH /api/admin/settings` | 11 项都在「平台管理 → 平台设置」里显示了，但**只有 `registration.enabled` 是可点的开关**，其余只读、要改仍需直接调接口 |
| `SessionCatalogMigration` | 只在启动时改派悬空引用，运行期删模型仍需先确认 40011 或 `?force=true` |

### 14.3 文档一致性

三份文档（`01` / `02` / `03`）与本文件都已按当前代码校正，没有已知滞后项。

> 唯一需要留意的是：**可调参数不再写在 yml 里**，而是 `app_settings` 表（11 项）。读文档时看到 `loom.xxx` 形式的键名，只在 `data-dir` / `secret-key` / `git-exe` / `model.base-urls` / `demo-*` 这几个里成立。

> 统一口径：**记录进 MySQL，文件（工作区 / 产物 / Git / 主密钥）留在 `<data-dir>`，可调参数在 `app_settings`。**
> `README.md` 与 `docs/03` 已经是这个口径。

---

## 15. 下一阶段该从哪里接手

按"收益 / 改动面"排序。

### 15.1 平台设置里的其余 10 项（最紧急）

后端 `GET/PATCH /api/admin/settings` 已就绪（含审计 `UPDATE_SETTING`），页面也把 11 项都列了出来，
但**只有自助注册开关可点**。要做的是：把只读那几行按 `valueType` 换成数字 / 布尔 / 词表输入
（`model.reasoning-effort` 有 `choices`，直接渲染成下拉），保存复用现成的 `PATCH`；改完刷新 `app` 里的缓值。

### 15.2 模型流式增量直接打给前端

现在 `LlmAgentAdapter` 把模型侧的**正文**增量丢了（因为里面混着整站代码），只在最后把说明文字切块推 `delta`；
思考内容已经实时推 `thinking`。更好的做法是让模型用"先说明、后文件块"的两段式输出，
在第一个 `<<<FILE` 出现前把增量直接转发，落盘只发生在文件块闭合时。

### 15.3 按窗口裁剪历史 / 上下文压缩

`context_used` 现在是真的（最近一次调用的输入+输出），额度记账也用上游真实 usage；
但"带多少历史"仍是硬编码（`LlmAgentAdapter` 最近 12 条、`CliAgentAdapter` 最近 6 条），
也没有按 `context_window` 做裁剪。下一步是按模型窗口反推字符预算，超了丢最旧的 + 用模型生成摘要。

### 15.4 多实例 / 对象存储

要做水平扩展，得先把"文件部分"从本地目录搬出去（对象存储或共享卷 + 分布式锁），
否则 `<data-dir>/.lock` 会一直把部署形态锁在单机；`RunRegistry`（运行快照 / 停止）也是进程内的，
`SettingsService` 的缓存同样要换成外部分发。

### 15.5 工具化（让 Agent 真正"动手"）

**`kind='cli'` 这条路上已经做到了**：`dsh` / `claude-code` 自己带工具循环，平台只发提示词、解析输出、核对改动。
还缺的是 `kind='llm'` 那条：现在仍是"模型一次性吐文件块、适配器写盘"，没有工具调用；它要的下一步是让适配器变成工具调用的执行器 —— `AgentAdapter` + `EventSink`（已含 `thinking` / `usage` 两个默认方法）
这套接口已经为此留好了形状，上层和前端都不用改。

---

## 附录 A：常用命令

```powershell
# 看某个站点的工作区
explorer loom-data\workspaces\site_xxxxxxxxxxxx

# 看某个站点的 git 历史
git -C loom-data\workspaces\site_xxxxxxxxxxxx log --oneline

# 看已发布的产物
explorer loom-data\deploy\s

# 查库（mysql 客户端）
mysql -uroot -p loom -e "select id,name,slug,status,visits from sites;"
mysql -uroot -p loom -e "select * from model_usage;"
mysql -uroot -p loom -e "select * from app_settings;"

# 重置数据
#   · 库：drop database loom;（重启会自动重建 11 张表 + 目录/分类/设置种子 + 演示管理员）
#   · 文件：Remove-Item -Recurse -Force loom-data\
```

## 附录 B：演示账号

| 邮箱 | 密码 | 角色 | 说明 |
|---|---|---|---|
| `lin@loom.local` | `loom1234` | ADMIN | 用户表为空时自动创建（`loom.demo-seed=false` 则不创建） |

登录页的邮箱/密码输入框已预填，也可以直接点「用演示账号进入」。
**没有别的种子用户，也没有种子站点** —— 网站中心的空列表是真实状态，说一句话就有了。

## 附录 C：关键文件速查

| 想搞清楚… | 看这个文件 |
|---|---|
| 表结构 / 索引 / 注释 | [schema.sql](loom-boot/src/main/resources/schema.sql) |
| 部署配置（数据源、`loom.data-dir` / `secret-key` / `git-exe` / `demo-*`） | [application.yml](loom-boot/src/main/resources/application.yml) |
| 可调参数的键名 / 默认值 / 类型 | [AppSetting.java](loom-common/src/main/java/com/loom/common/settings/AppSetting.java) |
| 可调参数怎么读、怎么改、缓存怎么失效 | [SettingsService.java](loom-common/src/main/java/com/loom/common/settings/SettingsService.java) |
| 管理端改参数 + 落审计 | [AdminSettingsController.java](loom-admin/src/main/java/com/loom/admin/controller/AdminSettingsController.java) |
| 分页参数与响应形状 | [PageQuery.java](loom-common/src/main/java/com/loom/common/api/PageQuery.java) + [PageResult.java](loom-common/src/main/java/com/loom/common/api/PageResult.java) |
| Agent 怎么跑一轮 | [RunService.java](loom-agent/src/main/java/com/loom/agent/service/RunService.java) |
| 额度怎么校验、怎么记账 | [ModelUsageService.java](loom-agent/src/main/java/com/loom/agent/service/ModelUsageService.java) |
| 模型怎么被调用、思考怎么取、文件怎么写 | [LlmAgentAdapter.java](loom-agent/src/main/java/com/loom/agent/adapter/LlmAgentAdapter.java) + [AnthropicMessagesClient.java](loom-agent/src/main/java/com/loom/agent/client/AnthropicMessagesClient.java) + [OpenAiChatClient.java](loom-agent/src/main/java/com/loom/agent/client/OpenAiChatClient.java) |
| 引擎/模型目录与协议配对 | [CatalogService.java](loom-agent/src/main/java/com/loom/agent/service/CatalogService.java) |
| 用哪把 Key | [KeyRouter.java](loom-agent/src/main/java/com/loom/agent/service/KeyRouter.java) + [KeyCipher.java](loom-user/src/main/java/com/loom/user/crypto/KeyCipher.java) |
| 建站的完整流程 | [SiteService.java](loom-site/src/main/java/com/loom/site/service/SiteService.java) |
| 下线 / 申请重新上线 / 访问计数 | 同上（`forceOffline` / `requestRepublish` / `approveRepublish` / `registerVisitBySlug`） |
| 运行结束站点怎么变 | [SiteRunHookImpl.java](loom-site/src/main/java/com/loom/site/service/SiteRunHookImpl.java) |
| 发布 / 撤除与原子置换 | [DeployService.java](loom-deploy/src/main/java/com/loom/deploy/service/DeployService.java) + [FileOps.java](loom-common/src/main/java/com/loom/common/util/FileOps.java) |
| 产物校验规则 | [ArtifactVerifier.java](loom-deploy/src/main/java/com/loom/deploy/service/ArtifactVerifier.java) |
| 访问量的 Nginx 那半边 | [deploy/nginx/nginx.conf](deploy/nginx/nginx.conf)（`mirror` + `/_loom_visit`） |
| 路径沙箱 | [WorkspaceStore.java](loom-common/src/main/java/com/loom/common/workspace/WorkspaceStore.java) |
| 错误码全表 | [ErrorCode.java](loom-common/src/main/java/com/loom/common/api/ErrorCode.java) |
| 权限规则 / CSRF | [SecurityConfig.java](loom-boot/src/main/java/com/loom/config/SecurityConfig.java) |
| 强制下线怎么生效 | [SessionVersionFilter.java](loom-user/src/main/java/com/loom/user/security/SessionVersionFilter.java) |
| 前端怎么调后端 | [frontend/src/lib/api.ts](frontend/src/lib/api.ts) |
| 前端全局状态 / 目录 | [frontend/src/stores/app.ts](frontend/src/stores/app.ts) |
| 铸造台（最复杂的界面） | [frontend/src/views/StudioView.vue](frontend/src/views/StudioView.vue) |
| 思考过程那一行 | [frontend/src/components/ThinkingRow.vue](frontend/src/components/ThinkingRow.vue) |
| 建站弹窗 + autostart 契约 | [frontend/src/components/CreateSiteModal.vue](frontend/src/components/CreateSiteModal.vue) |
| 设计 token 与全部样式 | [frontend/src/styles/base.css](frontend/src/styles/base.css) |
