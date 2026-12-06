# 织站 / Loom

> 把一个念头，织成一个网址。

对 AI 说一句话，它会写出一个完整的静态网站；点发布，站点就部署出去，拿到一个能访问的网址。

![工作台](docs/assets/dashboard.png)

| 文档 | 内容 |
|---|---|
| [01 需求分析](docs/01-需求分析.md) | 要做什么（58 条需求 + 业务规则） |
| [02 可行性分析](docs/02-可行性分析.md) | 目标 / 范围 / 资源 / 成本 |
| [03 系统设计](docs/03-系统设计.md) | 按模块展开的实现设计（含接口总览） |
| **本 README** | 系统怎么跑起来：模块边界、四条主链路、两种引擎执行方式、11 张表为什么这么设计、已知缺陷、部署容量 |

**怎么读这份文档**（按目的跳读，不用从头读到尾）：

| 你想知道 | 看哪一节 | 大约 |
|---|---|---|
| 2 核 4G 装不装得下、能跑几个并发 | [部署与容量](#部署与容量2-核-4g-够不够) | 5 分钟 |
| 这系统是干嘛的、为什么这么设计 | [一、这个项目是什么](#一这个项目是什么) | 5 分钟 |
| 某个模块负责什么、边界在哪、依赖谁 | [二、模块讲解](#二模块讲解) | 15 分钟 |
| 登录怎么生效 / 发布怎么原子 / AI 与 harness 怎么跑起来 | [三、系统运行逻辑](#三系统运行逻辑) | 25 分钟 |
| 每张表为什么长这样、谁在读谁在写 | [四、数据库表讲解](#四数据库表讲解) | 20 分钟 |
| **容器能挡住什么、挡不住什么**（多用户必读） | [四.5 安全边界](#四五-安全边界容器挡住什么挡不住什么) | 5 分钟 |
| 现在有哪些坑、能不能上生产 | [五、当前还能改进的地方](#五当前还能改进的地方) | 10 分钟 |
| 配置项 / 安全约束 / 错误码 / 测试 / 备份 | [六、附录](#六附配置项安全约束测试与备份) | 5 分钟 |

---

## 快速开始

```powershell
# 0. 先起 MySQL 8（默认 localhost:3306，账号密码用 LOOM_DB_USER / LOOM_DB_PASSWORD，库 loom 会自动建）

# 1. 构建（后端 jar + 前端 dist）
pwsh -File scripts\build.ps1

# 2. 起 Nginx（首次要在 .nginx 下建 temp/logs）
D:\develop\nginx\nginx.exe -p .\.nginx -c .\deploy\nginx\nginx.conf

# 3. 起后端
pwsh -File scripts\run.ps1
```

打开 **http://127.0.0.1:8090**

演示账号：`lin@loom.local` / `loom1234`（首次启动自动创建，管理员）

**首次启动要干的活**（都是幂等的，重启不会重复做坏事）：

| 顺序 | 谁 | 干什么 |
|---|---|---|
| 1 | `schema.sql`（Spring `sql.init`） | 建 11 张表，全是 `CREATE TABLE IF NOT EXISTS`，可重复执行 |
| 2 | `DataDirectoryLock` | 抢占 `<data-dir>/.lock` 文件锁；拿不到就**拒绝启动**（同一份文件不能被两个进程写） |
| 3（并列，`@Order(HIGHEST_PRECEDENCE)`） | `SettingsInitializer` | 把 `app_settings` 的缺项补齐（11 项，只补缺不覆盖） |
| 3（并列，同上） | `EnginesKindCommandMigration` | 老库补上 `engines.kind` / `engines.command` 两列，并把 `dsh` / `claude-code` 回填成 `kind='cli'` + 各自的命令（**只在刚加列的那一次**，见 4.4） |
| 4（三者之间**没有**先后保证） | `DemoDataInitializer` | 用户表为空时建演示管理员，并把无主平台模型归属到管理员 |
| 4（同上） | `HarnessSandboxCommandMigration` | 把仍是**旧默认值**的 harness 命令升级成收紧后的版本（逐字相等才动，管理员改过一个字符就不碰）。历史上发布过的两版 `--permission-mode dontAsk` 默认值也在升级清单里 —— 那个模式连站点目录都写不进去（见 3.4） |
| 4（同上） | `SessionCatalogMigration` | 扫一遍会话：引用的引擎/模型已失效或不兼容时，切到第一个可用组合（一条会话都没有时直接返回，连目录都不读） |

只有 `SettingsInitializer` 与 `EnginesKindCommandMigration` 标了 `@Order(HIGHEST_PRECEDENCE)` —— 这两件必须在任何"读目录"的动作之前就绪（演示管理员要用 `default-site-limit` 决定站点上限；`SessionCatalogMigration` 要读 `engines.kind` 两列）。其余三个是普通 `ApplicationRunner`，**彼此顺序没有保证**，所以它们之间不能互相依赖 —— 现在也确实没有。

> 引擎 / 模型 / 分类的种子**不在启动钩子里**，而是在"第一次读目录"时补（`CatalogService.seedMissing`、`CategoryService.seedMissing`），语义同样是只补缺、不覆盖 —— 这样"表被清空了"能被下一次读取自愈。

## 端口与磁盘：三个端口各管什么

```
Nginx :8090
 ├── /            前端 dist（Vue 打包产物，SPA，找不到的路径回退 index.html）
 ├── /api/        反向代理 → Spring Boot :8080（proxy_buffering off，SSE 才能逐条下发）
 └── /s/{slug}/   已发布站点，Nginx 直接读磁盘，不经过后端
                  └ 首页请求顺手 mirror 一份给 POST /api/public/visit（访问量）

Spring Boot :8080   业务后端（只服务 /api/ 与私有预览，从不经手 /s/ 的静态文件）
MySQL :3306         库 loom，所有记录类数据（用户、站点、会话、模型、部署、审计、用量、可调设置）
```

发布 / 下线一个站点只是 `deploy/s/` 下增减目录，**不需要改配置、不需要 reload**。

访问量只统计站点首页（`/s/<slug>/`、`/s/<slug>/index.html`）的请求，一条原子 `UPDATE` 自增；站点主人自己刷新不计，管理员和匿名访问照常计。

**磁盘上只剩文件**（根目录 `LOOM_DATA_DIR`，默认 `./loom-data`）：

```
loom-data/
├── .lock                       单实例文件锁（StoreLock 持有，进程退出才释放）
├── .secret-key                 API Key 加密主密钥（未配置 LOOM_SECRET_KEY 时自动生成）
├── workspaces/{siteId}/        站点工作区：源码 + .git 历史
│   └── public/                 ← AI 唯一被允许写的目录，也是发布源
└── deploy/
    ├── s/{slug}/               已发布产物（Nginx 的 root）
    └── .staging/               发布中转（与目标同卷，保证 rename 原子）
```

备份 = `mysqldump loom` + 打包这个目录，**两者都要**（库里有引用，磁盘上有内容和历史）。

---

## 部署与容量：2 核 4G 够不够

**本节讲什么**：一台 2 核 4G 的机器能装下多少 —— 按实测的工作集、磁盘占用和"要同时起几个 harness 进程"算清楚，给出可直接照抄的启动参数，以及三条跟内存无关、但会先咬人的限制。

### 先看数字（实测 + 按厂商默认值估算）

| 组件 | 实测 / 估算 | 来源 |
|---|---|---|
| Java 后端（空闲，虚拟线程池） | 工作集 **228–251 MB** | 实测（`java -jar loom.jar` 空闲 240 MB） |
| Nginx（2 个 worker） | 约 **19 MB**（两个进程各 9–10 MB） | 实测 |
| MySQL 8（`innodb_buffer_pool_size=128M` 默认） | 约 **350–450 MB** | 估算（含连接/临时表/元数据） |
| JVM 默认最大堆 | 物理内存的 **1/4**（2G→512M，4G→1G） | JVM 默认值（`MaxHeapSize` = 1/4 物理内存，容器内按限额算） |
| **一次 `claude` harness 子进程** | **约 400–420 MB**（峰值 417 MB） | 实测 |
| 磁盘：`loom.jar` | **34.5 MB** | 实测 |
| 磁盘：`frontend/dist` | **0.34 MB**（33 个文件） | 实测 |
| 磁盘：单个站点 | 约 **10 KB**（纯文本站点；三文件的实例 5–15 KB） | 实测 |

两条要先记住的事实：

1. **JVM 默认堆 = 物理内存的 1/4**。4G 机器不设 `-Xmx` 就只有 1G 上限，2G 机器只有 512M。而 `scripts/run.ps1` 现在起的是**裸 `java -jar`**，一个内存参数都没带 —— 换句话说：换一台更小的机器，堆会**自动变小**，不会报错，只会在并发上来之后 OOM。所以这个值**必须显式写**，别赌默认值。
2. **外部 harness 的内存不在 JVM 里**。`kind='cli'` 的引擎每跑一次就起一个 Node 进程，那块内存由操作系统单独计，`-Xmx` 管不着它。这正是下面三种场景差别巨大的原因。

### 三种场景的结论

**① 基线：只用 `api-direct`（`kind='llm'`）**

2 核 4G **很宽裕**。实际占用约 **0.8–1.0 GB**（后端 250 MB + MySQL 400 MB + Nginx 20 MB + 系统与页缓存），剩下 3 GB 都是余量。这个配置下真正的瓶颈是**模型 API 的响应时间**，不是本机资源 —— 平台只发 HTTP 请求、解析文本、写文件。

**② 用 `claude-code` 这类外部 harness（`kind='cli'`）**

每次运行额外拉起一个 ~420 MB 的 Node 进程：

| 同时运行的 harness | 总占用（估算） | 4G 上够不够 |
|---|---|---|
| 1 | 约 **1.3 GB** | 4G 完全够 |
| 2 | 约 **1.8 GB** | 仍然安全 |
| 3 个以上 | 约 **2.2 GB 起** | 内存开始吃紧，**但 2 核会先成为瓶颈** |

第三行要点明：harness 是 **CPU 密集**的 —— 等模型响应时它在等网络，但读写文件、跑工具、逐行解析 `stream-json` 都在烧 CPU。2 核上第 3 个并发进来，三个进程开始抢那两个核，**单次运行的墙钟时间线性变差**。用户看到的是"越用越慢"，而内存统计看起来还有富余。

**③ 放进容器之后**

按"每个 harness 一个容器"隔离（**唯一能真正关住它的办法**：容器能限制它能跑的命令、看到哪些文件，见 §五 A9），每个容器要额外付：

| 项 | 每个容器 |
|---|---|
| Docker daemon（宿主机常驻一次） | 约 **100–200 MB** |
| 容器内 Node 运行时 | 约 **100 MB** |
| claude 本身 | 约 **400 MB** |
| **单容器合计** | **约 600–700 MB** |

所以 4G 上**跑 2 个并发容器是舒服的上限**，3 个就要盯着了（OOM killer 会先杀掉最大的那个，也就是正在跑的那次运行，表现是"运行突然失败、日志里没有 Java 异常"）。**2 核 CPU 依然是最先顶不住的地方** —— 容器本身不省 CPU，它只省"内存的隔离"。

**另外一件事：装进镜像之后长什么样（本仓库自带的 Dockerfile）**

| 项 | 值 |
|---|---|
| 运行镜像基线 | `eclipse-temurin:21-jre-noble`（Ubuntu 24.04，glibc 2.39） |
| Node 从哪来 | 从 `node:22-bookworm-slim` **COPY** `/usr/local/bin/node` + `/usr/local/lib/node_modules`（npm 的 prefix 布局才对得上；apt 的 Node 18 不够用） |
| 两个 harness | 全局装 `@anthropic-ai/claude-code@2.1.201` 与 `@deepseek-ai/dsh@0.1.2-rc.1`，**构建期 `claude --version && dsh --version` 自验**（跑不起来就让构建失败，而不是等用户点发送才发现） |
| 镜像体积 | 因此**多出 0.55–0.6 GB**（claude 带一个约 235 MB 的 linux-x64 原生包、dsh 约 222 MB / 24945 个文件） |
| 一次 harness 运行峰值 | **400–420 MB**（它是 JVM 的子进程、和 JVM 共用一个 cgroup） |
| 相应的 `memory` limit | `docker-compose.yml` 里 loom 从 1500m 提到 **2200m**；JVM 参数（`-Xmx768m` 那套）**没有动** |

必读的一点：镜像里**一个 Key 都不许有** —— harness 的凭据在容器启动时用环境变量注入（`ANTHROPIC_*` / `DEEPSEEK_*`）。

### 建议配置（照抄即可）

```bash
java -Xmx768m -Xms384m -XX:MaxMetaspaceSize=192m -jar loom.jar
```

| 参数 | 为什么是这个值 |
|---|---|
| `-Xmx768m` | 2–4G 机器上给后端的上限。空闲只用 240 MB，768M 足够撑几十个并发请求 + SSE 长连接；剩下的留给 MySQL 与 harness |
| `-Xms384m` | 与 `-Xmx` 差一半：启动快，又不会一上来就吃掉整块堆（小机器上"先占住"没好处） |
| `-XX:MaxMetaspaceSize=192m` | 元空间默认**无上限**，钉一个上限防止类加载泄漏悄悄吃光内存。192m 对 Spring + MyBatis 的类元数据是宽松值（调太小会 `OutOfMemoryError: Metaspace`） |

另外两处**不在 java 命令行里**的调小动作：

```yaml
# application.yml
spring:
  datasource:
    hikari:
      maximum-pool-size: 5    # 默认 10；2 核机器上第 6 条连接只是在排队，不是并发
```

```sql
-- MySQL 配置
innodb_buffer_pool_size = 128M   -- 默认值。库很小的时候别再调大：那是在跟 harness 抢内存
```

### 与内存无关、但会先咬人的三条

| 限制 | 现状 | 意味着什么 |
|---|---|---|
| **`StoreLock` 文件锁 = 只能单实例** | `<data-dir>/.lock` 被第二个进程抢到就**拒绝启动** | **不能靠加机器横向扩展。** 想扩容只能垂直加内存/核数，或者按 `data-dir` 分片跑多套 —— 那已经是多个独立平台，不是集群 |
| **站点工作区删除后不回收磁盘** | 软删除只释放配额，`workspaces/{siteId}/` 与 `.git` 历史都留着（§五 B5） | 纯文本站点一个才 10 KB，但 Git 历史会累积；长期跑要定期看 `loom-data` 的体积 |
| **一次 harness 运行 86 秒起** | 实测 medium effort **86.6 秒**（默认 effort 302 秒，见 3.4） | 并发数上去后 2 核会**排队**。这个数字决定了"同时几个人在用"比"多少内存"更早成为体验瓶颈 |

一句话总结：**不用外部 harness，2 核 4G 很舒服；用 `claude-code`，同时 2 个是安全线；放进容器，2 个容器是上限。真正先到顶的永远是 CPU，不是内存。**

---

## 一、这个项目是什么

**本节讲什么**：一句话定位、一张主流程图，以及三条决定了整个架构的取舍。

**一句话定位**：一个"说话 → 出站 → 发布 → 有网址"的静态站点生成器。没有模板、没有拖拽编辑器、没有可视化搭建 —— 唯一的内容来源是大模型写文件。

```
用户说一句话                →  AI 写出静态站点  →  点发布  →  Nginx 直接托管  →  拿到网址
CreateSiteModal + StudioView   public/ 下产生文件    deploy     deploy/s/{slug}/    /s/{slug}/
     ↓                             ↓                  ↓              ↓                 ↓
 sites 一行 + 一个会话         Git 提交 v1        deployments 一行   目录原子替换      visits 自增
```

三条不可妥协的设计（后面每一节都在解释它们）：

| 取舍 | 具体做法 | 为什么 |
|---|---|---|
| **不预置任何页面** | 建站时 `public/` 是空的，`tagline` 留空 | 预置模板会让用户以为"这就是 AI 做的"；系统不做离线模拟，没 Key 就是 60001 报错 |
| **产物不进数据库** | 文件留在磁盘 + Git，库里只存"状态和指针" | Nginx 直接读磁盘 = 后端零参与、发布不重启；库不进大对象，dump/恢复都快 |
| **状态机是唯一权威** | `sites.status` 决定能不能发、能不能访问、进不进网站中心 | 否则"目录没了但库里还是 PUBLISHED"这类不一致无处裁决 |

模块化单体：一个进程、一个 jar，7 个 Maven 模块，边界靠**依赖方向**而不是网络调用维持。

```
loom-boot     启动装配、安全装配、启动钩子、跨模块只读接口（meta / quota / usage）
loom-admin    平台概览、封禁/强制下线、站点下线与重新上线审批、目录管理、可调设置、审计
loom-site     站点 CRUD、状态机、配额、私有预览、Git 版本与回滚、网站中心、访问量
loom-agent    Agent/模型目录、会话与消息、SSE 运行编排、两种适配器（llm / cli）、协议客户端、token 额度
loom-deploy   产物校验、原子部署、部署记录（刻意不认识站点）
loom-user     注册登录、魔法链接、会话版本（封禁/强制下线）、API Key 加密
loom-common   统一响应/错误码、分页、可调设置项、工作区沙箱、工具类、SiteRunHook 端口
```

> **"AI 是谁跑的"是最新的分水岭**：引擎现在分两种执行方式 —— `kind='llm'`（平台自己拼提示词、直接调模型 HTTP API，**平台写文件**）与 `kind='cli'`（起一个外部 harness 进程，**它自己读写站点目录**，平台只负责发提示词和事后**核查**写了什么）。前者不依赖本机装任何东西，后者能借用 Claude Code / DSH 这类成熟 harness 的工具能力，代价是"模型说它写了"不再等于"文件真的变了"。见 [2.3](#23-loom-agent--目录会话sse-运行) 与 [3.4](#34-一次-harness-运行kindcli)。

---

## 二、模块讲解

**本节讲什么**：7 个模块逐个给同一套结构（职责 / 不做什么 / 关键类 / 对外接口 / 依赖关系），最后一张依赖方向图，以及两个"为什么这么切"的解释。

每个模块都按这个模板读：

- **职责** —— 一句话，它对这个系统负责的那件事
- **它不做什么** —— 边界，防职责蔓延
- **关键类** —— 3~6 个，一句话说清角色
- **对外接口** —— 方法 / 路径 / 权限
- **依赖谁 / 被谁依赖** —— 编译期依赖，不是运行时

### 2.1 `loom-common` —— 公共底座

**职责**：所有模块都会用到、且**不含业务归属**的东西 —— 统一响应信封、错误码、分页、可调设置项、数据目录沙箱、通用工具，以及那个打破循环依赖的 `SiteRunHook` 端口。

**它不做什么**：

- 不认识"用户 / 站点 / 模型 / 会话"任何一个业务概念（`SiteRunHook` 只用 `String siteId, String sessionId, int tokenDelta`，返回 `Object`）
- 不装配 Spring 配置类（`SecurityConfig` 在 boot）、不注册任何 HTTP 端点（这里没有 controller）
- 不提供"通用文件统计"之类容易被误用的工具（`FileOps` 注释里明确写了为什么不做）

**关键类**：

| 类 | 角色 |
|---|---|
| `ApiResponse` / `ErrorCode` / `BizException` / `GlobalExceptionHandler` | 统一信封 `{code,message,data,traceId}`；错误码分六段 1xxxx 通用 / 2xxxx 用户 / 3xxxx 站点 / 4xxxx Agent / 5xxxx 部署 / 6xxxx 密钥额度 |
| `PageQuery` / `PageResult` | 分页的唯一归一化入口：对外 `page` 0 基、`size` 默认 20 上限 100；`pages=ceil(total/size)` 由这里算，各业务不许自己算 |
| `SettingsService` + `AppSetting` | 可调业务参数的**唯一**读写口：键名/类型/默认值只写在 `AppSetting` 枚举里，值落 `app_settings` 表，全表缓存在内存、改完立刻失效 |
| `WorkspaceStore` | 数据目录的唯一入口：`publicDir(siteId)`、`deploySiteDir(slug)`、`resolve(base, relative)` 全部做归一化 + 越界检查，所有模块都不许自己拼路径 |
| `SiteRunHook` | **反向依赖端口**：agent 跑完要通知 site，但 site 已经依赖 agent，所以抽象成接口由 site 实现（见 2.8）；另带一条**只读旁路** `siteBrief(siteId)` → `{name, category}`，让 harness 知道自己在给谁干活 |
| `IdGen` / `Timestamps` / `SlugUtil` / `FileOps` / `ContentTypes` / `StoreLock` | 带前缀的 id、严格递增时钟、slug 生成、目录原子置换、后缀白名单、单实例文件锁 |

**对外接口**：没有 HTTP 接口。它对外暴露的是 Java 类型（上面那张表），供其它模块编译期使用。

**依赖谁 / 被谁依赖**：不依赖任何 loom 模块；被全部 6 个模块依赖。

### 2.2 `loom-user` —— 账号与凭据

**职责**：账号本身（注册/登录/资料/角色/封禁）+ 会话失效机制（`sessionVersion`）+ API Key 的对称加密（`KeyCipher`）。

**它不做什么**：

- 不判断站点配额（只**存** `users.site_limit`，判断在 `loom-site` 里做）
- 不知道 Key 的用途（`KeyCipher` 只负责 AES-256-GCM 加解密，Key 属于哪个模型是 agent 的事）
- 不发邮件、不做 OAuth：魔法链接把 token 存在内存里直接返回给前端（开发态便利），重启即失效

**关键类**：

| 类 | 角色 |
|---|---|
| `AuthService` | 注册/登录/登出/当前用户；登录后**必须显式** `saveContext`（`requireExplicitSave(true)`），并往 session 写一份 `loom.sessionVersion` |
| `UserService` | 用户表读写：邮箱统一小写、密码 BCrypt(cost=12)、`firstAdmin()`、`setSuspended()` / `bumpSessionVersion()` |
| `SessionVersionFilter` | 每个 `/api/**` 与 `/s/**` 请求比对 `session` 里的版本号与库里的 `users.session_version`，不一致就清上下文 + invalidate + 返回 `20004` |
| `KeyCipher` | AES-256-GCM，密文格式 `base64(iv).base64(cipher+tag)`；主密钥来自 `LOOM_SECRET_KEY` 或 `.secret-key`（都没有就自动生成一次并 WARN） |
| `UserDetailsServiceImpl` | 给 Spring Security 提供账号；被封禁的账号 `enabled=false` → 认证阶段直接 `DisabledException` |

**对外接口**：

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/auth/csrf` | 公开 | 取 CSRF token（写进 `XSRF-TOKEN` cookie 并回显一份） |
| GET | `/api/auth/me` | 公开（未登录 401） | 当前用户；前端据此判断要不要跳登录页 |
| POST | `/api/auth/register` | 公开（受开关控制） | 注册并自动登录，站点上限取设置项 `default-site-limit`。设置项 `registration.enabled` 关闭时（**默认**）→ `40014` + **403**「自助注册已关闭（管理员可以在平台设置里打开）。需要账号请联系管理员创建。」；接口**不删**，打开开关即恢复 |
| POST | `/api/auth/login` | 公开 | 邮箱密码登录 |
| POST | `/api/auth/logout` | 公开 | 清上下文 + invalidate session |
| POST | `/api/auth/magic-link` | 公开 | 签发一次性登录链接（15 分钟，内存态） |
| POST | `/api/auth/magic-link/consume` | 公开 | 消费链接并登录 |
| POST | `/api/auth/password` | 登录 | 改自己的密码（`{currentPassword, newPassword}`）：当前密码填错 → `20006`（**400**，不是 401 —— 403/401 会把人莫名其妙踢回登录页）；新旧相同 → `10001`；改完 `session_version+1` 踢掉**其它**会话，当前会话续上新版本号 |
| GET | `/api/users/me` | 登录 | 读自己资料（含 `createdAt`，设置页「个人资料」用它） |
| PATCH | `/api/users/me` | 登录 | **只接受 `nickname`（1–40 字）**。`email` / `role` / `siteLimit` / `quotaLimit` / `suspended` 在类型层面就不存在，多传的键被 Jackson **静默忽略**（不改、也不 400）—— 那些都是管理员接口的事 |

**依赖谁 / 被谁依赖**：依赖 `loom-common`；被 `loom-agent`、`loom-site`、`loom-admin`、`loom-boot` 依赖（`AuthService.requireCurrent()` 是全网最常被调的方法）。

### 2.3 `loom-agent` —— 目录、会话、SSE 运行

**职责**：把"用户的一句话"变成"模型返回的文件"，并把过程实时推给浏览器。具体包括：引擎/模型目录、会话与消息、运行编排（SSE）、适配器与两个协议客户端、token 额度记账。

**它不做什么**：

- 不知道站点状态怎么变（`DRAFT → READY`、自动发布都通过 `SiteRunHook` 交回 site 模块）
- 不做 HTTP 鉴权（controller 里统一 `authService.requireCurrent()`）
- 不负责"页面好不好看"（那是前端的事），也不做流式 UI
- 没有"离线模拟"兜底：模型没配 Key 就 `60001`，绝不假装生成了一个站；`kind='cli'` 的 harness 没装就 `40012`，**绝不回退成直接调模型** —— 那只是另一种"假装"

**关键类**：

| 类 | 角色 |
|---|---|
| `RunService` | 运行编排：同步段 `beginRun` → 虚拟线程里 `ensureQuota` → `adapter.run` → `finishRun` → `SiteRunHook` → 推 `done`；`finally` 里无条件记账 |
| `LlmAgentAdapter` | `kind='llm'` 的适配器：拼提示词、解析 `<<<FILE x>>>…<<<END>>>` 块、白名单校验后**平台自己落盘**、推工具卡与说明文字 |
| `CliAgentAdapter` | `kind='cli'` 的适配器：起外部 harness 进程（`cwd=public/`），提示词走 stdin 或 `{prompt}`，逐行读 `stream-json` 转 SSE 事件，跑完用**快照差集**确认它真的改了文件 |
| `AgentAdapterRegistry` | 选适配器：**先按 `kind` 派发**（`cli` 但命令解析不到 → 直接 `40012`，**绝不回退到 LLM 适配器**）→ 再按 `agentId` 找专门实现 → 再 `LlmAgentAdapter`（模型有 Key）→ 否则 `60001` |
| `HarnessCommand` / `HarnessSandbox` / `EngineSandbox` | 命令 → `ProcessBuilder`（两个占位符 `{prompt}` / `{settings}`，都不写则提示词走 stdin；绕过 `cmd.exe`、禁止 `{prompt}` 进解释器）；每轮生成本轮受限 settings JSON；`sandboxed` + `sandboxNote` 三态结论 |
| `HarnessOutputParser` / `WorkspaceDiff` / `ProcessTree` | 逐行解析 harness 输出（每条 assistant 各报一次 usage）；**三路并集**判改动（文件快照 / git 脏状态 / 新提交）；超时或取消时杀**整棵进程树** |
| `HarnessEnvironment` / `HarnessHints` | 子进程环境：`DSH_HOME` 没显式设置就注入 `{数据目录}/.dsh`；把 `EPERM` / `EACCES` / `.dsh` / `.claude` 这类上游原文翻译成"该检查哪两个目录"的排查建议 |
| `RunRegistry` / `RecordingEventSink` | 运行快照：阶段 / 正文 / 思考 / 工具事件（上限 50）/ 上下文，由装饰器**先记录、再转发 SSE**，供 `GET /api/sessions/{id}/run` 与"停止"使用 |
| `OutsideChangeGuard` | 跑前跑后比对项目根快照，harness 改了站外文件就让本次运行失败（`40013`）—— 事后核查，不是阻止 |
| `CatalogService` | 引擎/模型目录：**兼容性 = 两边 `protocols` 求交集**；种子只补缺；`resolveProtocol` 取"引擎声明顺序 ∩ 模型协议"的第一个 |
| `SessionService` | 会话与消息：`status` 兼任运行互斥凭据；`(session_id, seq)` 保证消息顺序；`finishRun` 收尾落库 |
| `ModelUsageService` | 额度：`ensureQuota`（执行前拦）+ `addTokens`（执行后原子累加）；只拦 `category='system'` 且不属于调用者的模型 |
| `KeyRouter` / `ModelClientFactory` / `AnthropicMessagesClient` / `OpenAiChatClient` | 解密 Key → 按协议挑客户端 → 流式读 SSE 并把正文/思考分开回调 |

**对外接口**：

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/public/agents` | 公开 | 启用中的引擎展示信息（不含模型清单、不含 Key 状态） |
| GET | `/api/agents` | 登录 | 引擎目录，`models` 字段是**按协议推导**出来的兼容模型 id |
| GET | `/api/agents/{id}/models` | 登录 | 某引擎能驱动的模型（当前用户可见的那些） |
| GET | `/api/models` | 登录 | 平台模型 + 我自己的模型（只含启用的） |
| GET/POST | `/api/users/me/models` | 登录 | 我的模型：列表 / 新增（Key 只进不出） |
| PATCH/DELETE | `/api/users/me/models/{id}` | 所有者 | 修改 / 删除（被会话引用时 409，`?force=true` 强删） |
| GET | `/api/sessions` | 登录 | 我的会话列表 |
| GET | `/api/sessions/{id}` | 所有者 | 会话 + 全部历史消息（含工具事件） |
| PATCH | `/api/sessions/{id}` | 所有者 | 换引擎/模型/系统提示词（运行中禁止） |
| POST | `/api/sessions/{id}/messages` | 所有者 | **SSE**：发一句话并接收 7 种事件 |
| GET | `/api/sessions/{id}/run` | 所有者 | **运行快照**（`running` / `elapsedSeconds` / `phase` / `text` / `thinking` / `tools` / `error` / `contextUsed`）。没有在跑也没有结束快照时返回 200 + `running=false`，**不是 404** |
| POST | `/api/sessions/{id}/run/cancel` | 所有者 | 停止正在跑的那一轮；没有在跑 → `40015`（409）。返回 200 只代表"请求已送出"，真正停下要几秒 |
| POST | `/api/sessions/{id}/cancel` | 所有者 | 旧口径保留：返回 `{cancelled:false}` 表示当时没在跑，不报错（新前端一律走 `run/cancel`） |

**依赖谁 / 被谁依赖**：依赖 `loom-common`、`loom-user`；被 `loom-site`、`loom-admin`、`loom-boot` 依赖。

#### 引擎的两种执行方式：`kind` 决定"谁来写文件"

**这一小节讲什么**：`engines.kind` 这一列的取值、三个内置引擎各是什么，以及派发时为什么宁可报错也不回退。

| id | `kind` | 命令（种子里的默认值，管理员可改） | 沙箱（`sandboxed` / `sandboxNote`） |
|---|---|---|---|
| `claude-code` | `cli` | `claude -p --output-format stream-json --verbose --effort medium --tools "Read,Write,Edit,Glob,Grep" --permission-mode acceptEdits --strict-mcp-config --settings {settings}` | `true` · 「受限 · 只给文件工具、不能执行命令」 |
| `dsh` | `cli` | `dsh --profile headless {prompt}` | `true` · 「受限 · 只能改站点目录，但可以执行命令」 |
| `api-direct` | `llm` | ——（平台自己发 HTTP 请求，没有子进程） | `false` + `sandboxNote=null` = **不涉及**，界面不显示 |

`command` 是**管理员可改的普通列**：机器上装的是哪个版本、装在哪，只有管理员知道，代码里的种子只提供一份能跑的默认值。

| 决策 | 为什么 |
|---|---|
| **一列 `kind` 区分，而不是拆 `llm_engines` / `cli_engines` 两张表** | 两种引擎其余字段完全同构（`name`/`protocols`/`capabilities`/`enabled`/`sort_order`），差别只有"命令怎么起"。拆表后选引擎要 `UNION` 两份一样的行，`sessions.agent_id` 也要指两处，每一处读取都得先判断从哪张表查 —— 和 `models` 用 `category` 区分平台/用户是同一个理由（见 4.5） |
| **`{prompt}` 能不能用，由程序判定而不是由管理员自觉** | 提示词进 `cmd.exe` = 进 shell 解析（实测能注入，见 §6.3）。`HarnessCommand.supportsPromptArgument` 只允许"能被 `CreateProcess` 直接启动的程序"，`.cmd` 外壳必须先解析出真实目标（`node …\bin.js`）才算数 |
| **`sandboxed` 是推导出来的，不落库，语义也已收窄** | 判据收在 `EngineSandbox.of`：`kind='llm'` → 不涉及（`false` + `null`）；命令里有工具白名单 / `--permission-mode` / `--sandbox` / `{settings}` → 受限（只给文件工具）；命令跑的是自带 workspace 文件沙箱的 harness（`dsh`，按可执行文件名或内置引擎 id 认）→ 受限（能执行命令，但写不出站点目录）；认不出来的 `cli` → 未限制。**三态必须一起看 `sandboxNote`**，只看 `sandboxed=false` 会把 `dsh` 误报成"能访问整台机器的文件"（这正是修掉的那个线上误报） |
| **`kind='cli'` 但命令解析不到 → 直接 `40012`，绝不回退 `LlmAgentAdapter`** | 回退等于"harness 没装"伪装成"跑成功了"：它真的会用一把 Key 调模型、真的会写出文件、真的会显示成功 —— 用户只会以为是 harness 干的。宁可当场失败，也要让"没装"这件事被看见 |

`dsh` 为什么受限还要留着：headless 模式只收位置参数（没有 stdin 通道），平台没法给它加限制参数 —— 但它**自带文件写入沙箱**（`workspace-write`），写站点目录之外会得到 `[sandbox: file access denied under workspace-write mode]`，同时**照样能执行命令**（这与 `claude-code` 的"没有 Bash"是两回事）。所以它是"能跑长任务、能动手"的那个选项；界面上的说明文案由后端下发（`sandboxNote`），前端不自己编（风险清单见 §五 A9）。

### 2.4 `loom-site` —— 站点生命周期

**职责**：站点这个聚合根的**全部业务规则** —— 配额、状态机、发布/撤下的决策、私有预览、Git 版本与回滚、网站中心、访问计数。

**它不做什么**：

- 不做文件搬运动作（`deploy.deploy()` 一行调用解决，产物怎么复制、怎么换目录不在这里）
- 不生成任何页面内容（那是 agent 的事，建站时 `public/` 是空的）
- 不自己鉴权（`authService.requireCurrent()` 拿到用户，再 `owned(ownerId, siteId)` 做对象级归属校验）
- 不读 `categories` 表来渲染网站中心的分类筛选条（那是"可选清单"；筛选条要的是"点了就一定有结果"的 `DISTINCT sites.category`）

**关键类**：

| 类 | 角色 |
|---|---|
| `SiteService` | 站点的全部业务规则（本模块最大的一个类）：`create`（事务内占配额）、`doPublish`、`unpublish`、`forceOffline`、`requestRepublish`/`withdraw`/`approve`/`reject`、`center`、`registerVisitBySlug` |
| `SiteRunHookImpl` | `SiteRunHook` 的实现：运行成功 → Git 检查点 → `DRAFT→READY` → 按 `auto_publish` 自动发布 |
| `SiteVersionService` | 直接用 Git 当版本库：`git init -b main`、`add -A` + `commit`、`read-tree -u --reset` 回滚（**不动历史**，回滚本身也是一次新提交） |
| `SitePreviewService` | 私有预览的文件下发：从 `workspaces/{id}/public/` 读，带 CSP / nosniff / `noindex`，符号链接一律不认 |
| `CategoryService` | 分类的读取与归一化（未知分类回落"个人作品"）+ 7 个内置分类种子 |

**对外接口**：

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET / POST | `/api/sites` | 登录 | 我的站点列表 / 新建（占配额、建工作区、建主会话） |
| GET / PATCH / DELETE | `/api/sites/{id}` | 所有者 | 详情 / 改名改简介分类 / **软删除**（立刻释放配额） |
| POST | `/api/sites/{id}/publish` | 所有者 | 发布（`BLOCKED` → `30005` 并带上管理员填的原因） |
| POST | `/api/sites/{id}/unpublish` | 所有者 | 取消公开：撤产物 + 回 `READY`，URL 立即失效 |
| POST / DELETE | `/api/sites/{id}/request-republish` | 所有者 | 申请 / 撤回重新上线（不改状态，只是进/出审核队列） |
| GET | `/api/sites/{id}/versions` | 所有者 | Git 时间线（最多 30 条，含增删行数） |
| POST | `/api/sites/{id}/rollback` | 所有者 | 回滚到某个 sha（生成新提交） |
| GET | `/api/sites/{id}/preview` `/preview/**` | 所有者 | 私有预览，直接发文件不走信封 |
| GET | `/api/public/center` | 公开 | 网站中心：分页 + `category` 过滤 + `sort=latest\|visits`，外挂全站统计 |
| GET | `/api/public/categories` | 公开 | 筛选条用的分类（只含确实有已公开站点的） |
| POST | `/api/public/visit` | 公开 | 访问计数，只给 Nginx `mirror` 用；**永远 200** |

**依赖谁 / 被谁依赖**：依赖 `loom-common`、`loom-user`、`loom-agent`（建站要建主会话）、`loom-deploy`（发布）；被 `loom-admin`、`loom-boot` 依赖。

### 2.5 `loom-deploy` —— 产物校验与原子发布

**职责**：把 `workspaces/{siteId}/public` 变成 Nginx 能直接下发的 `deploy/s/{slug}`，并把每次尝试记成一行部署记录。

**它不做什么**：

- **不认识站点**：入参只有 `siteId` / `slug` / `version`，不读 `sites` 表、不改站点状态、不校验"这个站点该不该发布"（那是 `SiteService` 的判断）
- 不生成内容、不跑 Git、不对外暴露任何 HTTP 接口
- 不做"先发上去再说"的宽容处理：`ArtifactVerifier` 坚持 **fail closed**

**关键类**：

| 类 | 角色 |
|---|---|
| `DeployService` | `deploy`（落 `DEPLOYING` → **按排除清单过滤复制到 staging** → 校验 → 原子换目录 → 改 `LIVE`）、`undeploy`（删目录 + 落 `REMOVED`）、`history`、`summarize`、`pageSiteIdsByLastDeploy` |
| `PublishExclusions` | **发布排除清单只在这里出现一次**：目录段 `.git` / `node_modules` / `.npm-cache` / `.cache` / `.next` / `dist` / `__pycache__`，文件名 `.gitignore` / `package*.json` / 各种 lock / `.DS_Store` / `Thumbs.db`，后缀 `.log`。按**任意层级的路径段**匹配，同一份清单也被 `SiteContent` 用来判断"有没有可发布内容" |
| `ArtifactVerifier` | 8 条硬校验：目录存在、必须有 `index.html`、无符号链接、只能普通文件、无隐藏文件、后缀在白名单、文件数 `<= max-site-files`、体积 `<= max-site-size-mb`。无状态、无配置，可脱离 Spring 单测。**校验的是 staging（过滤之后的那份）**：实测把 2000 个文件塞进 `.npm-cache` 仍能发布成功 |
| `DeploymentMapper` | `deployments` 表的读写；聚合查询用 `MAX(CASE WHEN status='REMOVED' THEN NULL ELSE created_at END)` 表达"最近一次**真实**上线" |

**对外契约（不是 HTTP）**：

| 方法 | 谁调用 | 说明 |
|---|---|---|
| `deploy(siteId, slug, version)` | `SiteService.doPublish` | 幂等：重复调用结果都是"目标目录 = 最新源目录" |
| `undeploy(siteId, slug)` | 取消公开 / 删除 / 管理员下线 | 幂等：目录本来不存在也算成功 |
| `isLive(slug)` / `urlOf(slug)` | 站点视图 | 是否已有在线产物 / `/s/{slug}/` |
| `summarize(siteIds)` / `pageSiteIdsByLastDeploy(...)` / `countSites(...)` | `loom-admin` | 把"记录"聚合为"站点维度"，见 3.2 末尾 |

**为什么没有 HTTP 接口**：发布是**状态机的一步**，只能由站点模块（或管理模块代管理员）触发。如果 `loom-deploy` 自己开一个 `POST /api/deploy`，等于给"任意目录搬家"开后门，而且必须再引入"谁能发什么"的判断 —— 那正是 `loom-site` 的职责。

**依赖谁 / 被谁依赖**：只依赖 `loom-common`；被 `loom-site`、`loom-admin`、`loom-boot` 依赖。**不依赖 `loom-site`**，这是刻意的（见 2.8）。

### 2.6 `loom-admin` —— 管理动作与审计

**职责**：所有"影响他人账号/站点"的动作 —— 平台概览、管理员开户、封禁/解封、强制下线、站点强制下线、重新上线审批、目录（引擎/模型）管理、可调设置项、操作审计。

**它不做什么**：

- 不复制下层规则：封禁调 `UserService.setSuspended`，下线站点调 `SiteService.forceOffline`，发布调 `SiteService.approveRepublish`
- 不把"管理端要读什么"塞进下层接口：`aliveSites()` 直接用 `SiteMapper`、用户列表直接用 `UserMapper`（注释写明：这是"管理端要什么"的读法，不该长进用户/站点模块的对外接口）
- 不放行"没有审计的写操作"：每个写操作都 `@Transactional`，"改状态 + 记审计"要么都成、要么都不成

**关键类**：

| 类 | 角色 |
|---|---|
| `AdminService` | 概览数字、用户分页、**新建用户**、改站点上限 / token 额度、**加额度**、重置密码、封禁/强制下线、用户详情（他的站点 / 会话 / 对话内容）、站点下线、审批通过/驳回、部署记录聚合、审计查询；每个写动作都 `record(...)` 一条审计 |
| `AdminCatalogService` | 引擎/模型增删改查：改协议允许保存（拦下来只会让管理员没法修数据），受影响的会话交给启动时的 `SessionCatalogMigration` 自愈 |
| `AdminSettingsService` | 可调设置项的读与改：未知键 404、类型不符 400、写入前校验、落审计 `UPDATE_SETTING`（含"从多少改到多少"） |
| `AuditLogMapper` | 只追加：全平台没有"改审计 / 删审计"的入口 |

**对外接口**（全部 `ADMIN`，即 `SecurityConfig` 里的 `/api/admin/**` → `hasRole("ADMIN")`）：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/admin/overview` | 只有数字：用户/站点/会话/公开站点/24h 活跃用户/有部署的站点数 |
| GET | `/api/admin/users` | 分页：用户列表 + 每人的站点数与会话数 |
| POST | `/api/admin/users` | **新建用户**（`{email, nickname, password, siteLimit?, admin?}`）。自助注册关闭时的唯一开户入口：`siteLimit` 不传用 `default-site-limit`，`admin` 不传是普通用户，密码 **10-100 位**（与自助注册同一条规则），落库前 BCrypt，**返回体不含密码**（类型层面就没有这个字段）；邮箱重复 → 409。审计记 `CREATE_USER`，`reason` 只写"角色 + 站点上限"，不写密码 |
| PATCH | `/api/admin/users/{id}` | 改账号参数 `{siteLimit?, nickname?, quotaLimit?}`：**不传就不改**，三个都不传 → 400。`siteLimit` 0–1000 且不能低于他已用的站点数；`quotaLimit` 三态（不传 = 不改 / `null` = 恢复全局默认 / 数字 = 设值，0–1e8 且不能低于已用量）。审计 `UPDATE_USER`，`reason` 写成「站点上限 2 → 5」「额度 全局默认(500000) → 2,000,000」 |
| POST | `/api/admin/users/{id}/quota/grant` | **加**额度 `{tokens, reason?}`：在**当前有效额度**上叠加（有专属额度就从专属值加，没有就从全局默认加），结果写回 `users.quota_limit`。审计 `GRANT_QUOTA`，`reason` 形如 `+500,000（原 2,000,000 → 2,500,000）` |
| GET | `/api/admin/users/{id}/sites` | 该用户**名下全部站点（含软删除，`deleted=true`）**，按创建时间倒序，不分页 |
| GET | `/api/admin/users/{id}/sessions` | 该用户的会话列表，最近更新倒序，**服务层硬上限 200 条**，不分页 |
| GET | `/api/admin/sessions/{id}/messages` | 某个会话的全部消息，按 `seq` 升序。**不检查会话属于谁** —— 管理员有权看清他在聊什么，路径本身在 `/api/admin/**` 下 |
| POST | `/api/admin/users/{id}/suspend` | 封禁/解封（封禁同时 `session_version+1`） |
| POST | `/api/admin/users/{id}/password` | 管理员重置**别人**的密码：`{newPassword}`，`session_version+1` 让他的所有会话立刻失效；**不能重置自己**（400），审计 `RESET_PASSWORD`（原因固定，永不含密码） |
| POST | `/api/admin/users/{id}/force-logout` | 强制下线（只递增版本号，不动封禁状态） |
| POST | `/api/admin/sites/{id}/offline` | 撤产物 + `BLOCKED` + 写下线原因 |
| GET | `/api/admin/sites/pending-republish` | 分页：待审核申请，先申请先处理 |
| POST | `/api/admin/sites/{id}/approve-republish` | 同意：重新发布，成功后清空下线/申请字段 |
| POST | `/api/admin/sites/{id}/reject-republish` | 驳回：理由必填，站点仍 `BLOCKED` |
| GET | `/api/admin/deployments` | 分页：**一个站点一行**，排除 `REMOVED` 与已删除站点 |
| GET | `/api/admin/audit` | 分页：审计记录，最新在前 |
| GET | `/api/admin/settings` · PATCH `/{key}` | 11 个可调设置项 / 改一项（管理台「平台管理 → 平台设置」已把它们全部列出，可编辑的只有「开放自助注册」那一个开关） |
| GET | `/api/admin/catalog` · POST/PATCH/DELETE `engines\|models[/{id}]` | 目录管理（含平台模型的 Key，写入即加密） |

**依赖谁 / 被谁依赖**：依赖 `loom-common`、`loom-user`、`loom-agent`、`loom-site`、`loom-deploy`；只被 `loom-boot` 依赖。

### 2.7 `loom-boot` —— 启动装配与跨模块接口

**职责**：把七个模块拼成一个能跑的应用，并承载那些"必须同时知道两边"的接口。

**它不做什么**：

- 不放业务规则（唯一的"逻辑"是把别人的计数拼起来）
- 不做数据持久化（没有自己的表）

**关键类**：

| 类 | 角色 |
|---|---|
| `LoomApplication` | `@SpringBootApplication` + `@ConfigurationPropertiesScan` + `@EnableScheduling`（魔法链接过期清理要用） |
| `SecurityConfig` | 认证/授权/CSRF/异常处理/`SessionVersionFilter` 的唯一装配点 |
| `DataDirectoryLock` | `@PostConstruct` 抢 `<data-dir>/.lock`，`@PreDestroy` 释放 |
| `SettingsInitializer` / `DemoDataInitializer` | 两个启动钩子（顺序：设置项 → 演示账号 / 平台模型归属） |
| `MybatisPlusConfig` | 分页插件（`PaginationInnerInterceptor`，方言 `MYSQL`）—— 没有它 `selectPage` 会静默忽略分页参数 |
| `MetaController` / `PublicMetaController` / `PublicConfigController` / `QuotaController` / `UsageController` | 五个只读接口，全部是"把两边的数据拼成一张视图"，或者"读一个谁都能看的开关" |

**对外接口**：

| 方法 | 路径 | 权限 | 为什么必须在这一层 |
|---|---|---|---|
| GET | `/api/public/meta` | 公开 | 协议/状态/分类的取值全集（分类只含公共的） |
| GET | `/api/public/demo` | 公开 | 演示账号；`demo-seed=false` 时返回 `null` |
| GET | `/api/public/config` | 公开 | 平台开关的公开快照 `{"registrationEnabled": false}`。登录页据此决定"显示注册入口"还是"请联系管理员"。**不塞进 `/api/public/meta`**：那边是**静态**元数据（一个会话内不会变、可以一直缓存），这是**可变的运行时开关**（管理员一改就该变），缓存口径不同 |
| GET | `/api/meta` | 登录 | 同上，但分类是"公共 + 我自己的" |
| GET | `/api/users/me/quota` | 登录 | 站点位置要查 `SiteService.countByOwner`，会话数要查 `SessionService.countByOwner` |
| GET | `/api/users/me/usage` | 登录 | 额度要同时知道"用户是谁"(user) 和"他有哪些模型、各用了多少"(agent) |

**依赖谁 / 被谁依赖**：依赖全部 6 个模块；不被任何模块依赖（它是叶子，也是唯一有 `main` 的模块）。

### 2.8 依赖方向图：为什么不许反向

**本节讲什么**：编译期依赖的全貌，以及两个刻意设计（`deploy` 不认识 `site`、`admin` 必须在最上层）。

```
箭头方向 = 依赖方向（上 → 下）。每一行只写它**直接**依赖的模块：

  loom-boot    → common · user · agent · site · deploy · admin
  loom-admin   → common · user · agent · site · deploy
  loom-site    → common · user · agent · deploy
  loom-agent   → common · user
  loom-deploy  → common                       ← 刻意不认识 site
  loom-user    → common
  loom-common  → （不依赖任何 loom 模块）

  两条边不存在，且永远不该出现：
    deploy → site   （会成环：site → deploy）
    site/user/agent → admin （管理读法不许渗进业务模块）
```

用表格更直观（行 = 依赖方，列 = 被依赖方，`✔` = 编译期依赖）：

| ↓依赖 / 被依赖→ | common | user | agent | site | deploy | admin | boot |
|---|:--:|:--:|:--:|:--:|:--:|:--:|:--:|
| `loom-common` | — | | | | | | |
| `loom-user` | ✔ | — | | | | | |
| `loom-agent` | ✔ | ✔ | — | | | | |
| `loom-deploy` | ✔ | | | | — | | |
| `loom-site` | ✔ | ✔ | ✔ | — | ✔ | | |
| `loom-admin` | ✔ | ✔ | ✔ | ✔ | ✔ | — | |
| `loom-boot` | ✔ | ✔ | ✔ | ✔ | ✔ | ✔ | — |

**为什么 `loom-deploy` 刻意不认识 `loom-site`**

- 如果 `deploy` 依赖 `site`：`site` 要调 `deploy.deploy()` → 环。Maven 编不过，只能靠反射/事件解耦，比端口更隐晦。
- 所以 `deploy` 的输入压到最小：`siteId` / `slug` / `version`（外加源目录由 `WorkspaceStore` 推出来）。它**不判断该不该发**，只回答"能不能把这份产物安全地放上去"。
- 好处是能力可以复用：管理员批量下线、自动发布、将来的"一键回滚到某版本再发布"，走的都是同一个 `deploy()`。

**反向的那条边用什么解决**：`SiteRunHook`（`loom-common/port`）。

```
agent 模块                          common                site 模块
──────────                          ──────                ─────────
RunService
  │ ObjectProvider<SiteRunHook>
  │ （拿不到就跳过 —— 站点模块没装配时 agent 也能单测）
  └──────────────►  SiteRunHook  ◄──────────────  SiteRunHookImpl
                    onRunSucceeded(siteId,        DRAFT→READY
                                    sessionId,    Git 检查点
                                    tokenDelta)   按 auto_publish 自动发布
                    onRunFailed(siteId, reason)   只打日志
                    siteBrief(siteId)             只读旁路，给 harness
                      → SiteBrief(name, category) 拼提示词用（不写任何东西）
```

要点：接口放在 `common`（谁都能依赖），实现放在 `site`（它本来就依赖 agent），agent 侧只用 `ObjectProvider` 拿可选实现 —— 编译期单向，运行期回环。返回类型是 `Object`（站点视图）而不是 `SiteView`，正是为了不让 `common` 认识站点类型。

`siteBrief` 是这条边上唯一**只读**的方法，也是唯一有默认实现的方法（返回 `null`）：`kind='cli'` 的适配器要靠它把"站名 / 分类"写进 harness 的提示词，否则 harness 只知道一个目录路径、不知道自己在给谁做站；`LlmAgentAdapter` 用自己的文件块协议，不需要它。站点模块没装配时返回 `null`，适配器就退化成只用 `siteId` —— 不会因为少一个可选信息就跑不起来。

**为什么 `loom-admin` 在最上层**

1. **它只做组合**：概览要数站点+会话+部署、审批要既改站点状态又落审计 —— 天然需要"同时看见所有模块"。
2. **它的读法只属于它**：`aliveSites()`（全部未删除站点）、用户分页列表，这些读法放进 `SiteService` / `UserService` 会把"管理端要什么"漏进站点/用户模型。依赖只能从上往下，所以这些读法写在 `admin` 里、直接用下层 Mapper。
3. **它不能被任何业务模块依赖**：一旦 `site` 需要"管理员才能做的事"，就会有人想调 `AdminService` —— 那就是第二个环。所以 admin 的位置是叶子（除了 boot）。

---

## 三、系统运行逻辑

**本节讲什么**：四条真正会跑的链路 —— 登录鉴权、从建站到发布、一次 AI 运行（`kind='llm'`）、一次外部 harness 运行（`kind='cli'`）。每条都给出编号步骤、写到哪张表、磁盘上发生了什么。

### 3.1 登录与鉴权：session、CSRF、`sessionVersion`

**这一小节讲什么**：一次登录如何变成"后续每个请求都认识你"，以及封禁为什么能在**下一个请求**就生效。

#### ① 会话怎么建立

1. 前端 `GET /api/auth/csrf` → `CookieCsrfTokenRepository.withHttpOnlyFalse()` 把 token 写进 `XSRF-TOKEN` cookie（HttpOnly=false，因为 JS 要读出来放进请求头）。
2. `POST /api/auth/login {email, password}` → `AuthService.login`：
   - 邮箱先小写归一化（`UserService.normalize`，登录永远只认 email，不认 `username`）
   - `AuthenticationManager.authenticate(...)` → `UserDetailsServiceImpl` 按邮箱查库 → `BCryptPasswordEncoder(12)` 比对
   - 失败 → `20002 BAD_CREDENTIALS`；被封禁的账号 `enabled=false` → `DisabledException` → `20003 ACCOUNT_SUSPENDED`
3. `saveContext(authentication, http, response)`：
   - `SecurityContextRepository.saveContext(...)` —— 因为配了 `requireExplicitSave(true)`，**不显式保存就不会进 session**
   - 同时往 session 写 `loom.sessionVersion = user.sessionVersion`
4. 浏览器拿到 `JSESSIONID`（`http-only: true`、`same-site: lax`、`timeout: 7d`）。

#### ② 后续每个请求怎么被认出来

```
请求 → SecurityContextHolderFilter（从 HttpSession 恢复 SecurityContext）
     → SessionVersionFilter（只拦 /api/** 与 /s/**）
          ├─ 未登录 / 匿名 → 放过（公开接口照常可用）
          └─ 已登录 → 比对 session.loom.sessionVersion 与 users.session_version
                ├─ 一致 → 继续
                └─ 不一致 / 用户不存在 / suspended → clearContext + invalidate + 20004
     → authorizeHttpRequests（/api/admin/** 要 ADMIN，/api/** 要登录，其余放行）
     → controller
```

#### ③ CSRF 怎么防

| 项 | 取值 | 为什么 |
|---|---|---|
| 存储 | `CookieCsrfTokenRepository.withHttpOnlyFalse()` | 前端要读 cookie 放进 `X-XSRF-TOKEN` 头 |
| 头名 | `X-XSRF-TOKEN` | `api.ts` 里每个写请求都带 |
| 豁免 | `/api/auth/**`、`/api/public/**` | 登录前拿不到 token；公开接口没有会话可被借用 |
| 不豁免 | 其它所有 `/api/**` 写请求 | 包括所有站点/会话/模型/管理接口 |

#### ④ `sessionVersion` 为什么能做到"下一个请求就失效"

- 封禁：`UserService.setSuspended` → `suspended=true` **且** `session_version + 1`
- 强制下线：`UserService.bumpSessionVersion` → 只 `session_version + 1`
- 用户那个已经存在的 `HttpSession` 里存的还是旧版本号 → 下一个请求进 `SessionVersionFilter` 必然比对失败

对比其它做法为什么不用：

| 方案 | 代价 |
|---|---|
| 广播 / 消息队列通知所有节点 | 需要中间件；单实例应用完全不值 |
| Redis 存 session | 多一个依赖，为了一个单机应用 |
| 存"失效时间戳" | 精度只能到秒，且仍要每请求查一次库 |
| **版本号（本方案）** | 每请求一次 `users.byEmail` 查询；换来的是"改一次库，下一个请求立刻生效"，且封禁/强制下线/改权限共用一套 |

代价是诚实的：**每个 `/api` 请求多一次用户查询**。这在单实例、低并发的产品阶段是合理交换（想优化可以加 Caffeine 缓存 + 版本号做 key）。

#### ⑤ 顺带说清三个容易误解的点

1. `/api/auth/me` 是**公开**的：未登录返回 401 而不是 403，前端据此判断"要不要跳登录页"，不依赖异常。
2. `/api/public/**` 虽然 `permitAll`，但**能看到会话** —— Spring Security 对每条请求都会从 session 恢复上下文。`POST /api/public/visit` 正是靠这一点认出"访客是不是站点主人"（Nginx mirror 把 `Cookie` 转发了过来）。
3. `formLogin` / `httpBasic` / `logout` 全部 `disable()`：登录入口只有一个 `POST /api/auth/login`，避免多一套默认行为。

### 3.2 从建站到发布（最核心）

**这一小节讲什么**：一次"建站 → 生成 → 发布 → 能访问"的完整链路，每一步谁做了什么、写了哪张表、磁盘上多了什么。

```
①  建站（占配额）        ②  首版由 AI 生成          ③  每次运行 Git 提交
POST /api/sites             POST .../messages           SiteRunHookImpl
sites 一行 + sessions 一行   public/ 下出现文件          .git 多一个 commit
     ↓                          ↓                            ↓
④  发布（校验 → staging → 原子 rename）              ⑤  Nginx 直接读 deploy/s/{slug}/
   deployments 一行 DEPLOYING→LIVE                     visits 经 mirror 回写
   sites.status=PUBLISHED, deploy_version+1
```

#### ① 建站：`POST /api/sites`

入参：`{name, idea, category, agentId, modelId, visibility}`（`visibility=PUBLIC` 表示首轮跑完自动发布）

1. `catalog.validate(agentId, modelId, ownerId)` —— 引擎必须存在且启用、模型必须可用（平台模型或自己的）、**两边协议要有交集**。组合不合法直接拒绝，不留半成品。
2. `categories.normalize(category)` —— 未知分类回落"个人作品"，不让脏值进库。
3. **事务内**（`TransactionTemplate`）：
   - `countByOwner(ownerId) >= owner.siteLimit` → `30002 SITE_QUOTA_EXCEEDED`
   - 插入 `sites` 一行：`id=site_xxx`、`slug`（见下）、`status=DRAFT`、`auto_publish`、`tagline=NULL`、`description=idea`
   - 只有"数配额 + 插入"这一小段在事务里 —— 建工作区、Git init、建会话都是耗时动作，放事务里会长时间占着数据库连接
4. 事务外：
   - `versions.ensureRepository(siteId)`：`workspaces/{siteId}/` + `git init -b main` + `.gitignore`（**刻意不做首次提交** —— 空目录提交会多出一条用户没做过的检查点）
   - `workspaces/{siteId}/public/` 建出来，**一个文件都不预置**
   - `sessions.create(...)` 建主会话（标题 `<站点名> · 第一版`），回写 `sites.main_session_id`
5. 任何一步失败：`sites.deleteById(siteId)` 把配额还回去，不让用户被一条空站点占住名额。

**slug 是怎么生成的**

```
站点名 "My Café!" 
  → 小写        my café!
  → 非字母数字转 - my-caf-
  → 去首尾 -     my-caf
  → 太短(<3)     用兜底 "site"
  → 截断 24 字符
  → 冲突        追加 -2、-3、-4…
```

三条约束值得记住：

| 约束 | 位置 | 为什么 |
|---|---|---|
| 冲突检查**包含已软删除**的站点 | `SiteService.slugTaken` 不带 `deleted_at` 条件 | 已经分享出去的链接不能被后来的站点复用 |
| 数据库唯一键 `uk_sites_slug` 是最后一道闸 | `schema.sql` | 应用层检查有并发窗口，唯一键兜底 |
| 产物目录名直接用 slug | `WorkspaceStore.deploySiteDir` 校验 `[a-z0-9][a-z0-9-]{0,62}` | URL 路径 = 磁盘目录名，天然不会路径穿越 |

#### ② 首版由 AI 生成（不是模板）

- 用户在工作台说出第一句话 → `POST /api/sessions/{id}/messages`（详见 3.3）
- `LlmAgentAdapter` 读 `public/`（此时是空的）→ 拼提示词 → 模型返回 `<<<FILE index.html>>>…<<<END>>>` → 白名单校验后写盘
- 磁盘效果：`workspaces/{siteId}/public/index.html`、`styles.css`、`app.js`…
- **系统不铺任何静态骨架，也不编副标题**：`sites.tagline` 保持 `NULL` 直到用户或模型填写

#### ③ 每次运行结束 → Git 提交

`SiteRunHookImpl.onRunSucceeded(siteId, sessionId, tokenDelta)`：

1. `versions.commitAll(siteId, "Agent run · " + sessionId 后 8 位)` —— `git add -A` + `commit`，返回短 SHA；**没有变化返回 null，不产生空提交**
2. `SiteContent.publishable(publicDir)` —— **真的产出了可发布的页面才算"能发布"**：`public/` 下至少一个**非空 `.html`**（且不在发布排除清单里）。命中且当前是 `DRAFT` → `READY`；没命中就**什么都不做**，只记一条 INFO。**状态只升不降** —— 已经是 `READY` / `PUBLISHED` 的站点，这一轮哪怕只动了 `.gitignore` 也不会被改回去
3. 刷新 `sites.updated_at`
4. 如果 `auto_publish = true` 且状态是 `READY` → 自动 `doPublish(site)`；**自动发布失败只打 WARN**，不把已经成功的运行变成失败
5. 返回最新站点视图，塞进 SSE 的 `done` 事件

> 为什么不再用"这一轮有没有文件变化"当判据：线上真实事故 —— harness 只写了一个 12 字节的 `public/.gitignore`（外加 `npm install` 留下的 `.npm-cache/`），站点就被判成"做好了"，`DRAFT` 跳到 `READY`，界面里冒出一个空白站点。判据改成看**内容**（`SiteContent` 与发布用的排除清单是同一份 `PublishExclusions`，不会出现"hook 说能做、发布说没内容"）。

> Git 就是版本库，`resources/` 下没有 `site_versions` 表。回滚用 `git read-tree -u --reset <sha>` 再提交一次"rollback to xxx"，**不改写历史**，所以时间线永远可追溯。

#### ④ 发布：`POST /api/sites/{id}/publish`

`SiteService.doPublish(site)`：

1. 状态闸门：`BLOCKED` → `30005 SITE_BLOCKED`（错误信息里带管理员填的 `offline_reason`）；不在 `canPublish()` 的状态 → `30003 SITE_NOT_READY`
2. `nextVersion = deploy_version + 1`
3. `deploy.deploy(siteId, slug, nextVersion)`：
   - 先插 `deployments` 一行 `DEPLOYING`（`entry_path = s/{slug}/index.html`、`url = /s/{slug}/`）—— 无论成败，"发起过一次发布"都要留痕
   - `ArtifactVerifier.verify(source, max-site-files, max-site-size-mb)`：**fail closed**，任何一条不通过就抛 `50002 ARTIFACT_INVALID`
   - `FileOps.copyTree(public → deploy/.staging/{slug}-{nano})`（与目标同卷，rename 才是原子的）
   - `FileOps.swapDirectory(staging → deploy/s/{slug})`：老的先 `ATOMIC_MOVE` 到 `{slug}.old-{nano}`，再把 staging `ATOMIC_MOVE` 成目标，最后删掉旧目录；中途失败会把旧目录搬回去
   - 成功：记录改 `LIVE` + `files` / `bytes` / `finished_at`
4. 只有 `deploy` 成功返回后，才更新 `sites`：`status=PUBLISHED`、`deploy_version=nextVersion`、`published_at=now`

**为什么发布失败旧版本还在线**（三层保险）：

| 层 | 机制 |
|---|---|
| 文件层 | 目标目录在被 `ATOMIC_MOVE` 替换前一直是旧目录；`swapDirectory` 在 2 个 rename 之间不存在"半新半旧"状态，失败还会回滚 |
| 记录层 | 失败时只多一条 `FAILED` 部署记录（带 `message`），磁盘上的 `deploy/s/{slug}` 一个字节都没动 |
| 数据层 | `sites` 的更新排在 `deploy` 之后：`deploy` 抛异常时这条路径上 `sites` 一个字段都没动（管理端审批路径还额外包在 `@Transactional` 里），站点仍是 `READY`/`BLOCKED`，URL 继续指向旧产物 |

`approveRepublish` 用了同一套顺序：先在内存里把 `BLOCKED` 临时当 `READY` 放行状态机，发布成功才落库；失败则库里毫无变化，站点继续挂着下线原因。

#### ⑤ 发布后：Nginx 直接托管 + 访问量回写

```
浏览器 GET /s/real-ai/
   │
   ├─ Nginx: root <data-dir>/deploy → 命中 deploy/s/real-ai/index.html
   │     · 加 CSP / nosniff / Referrer-Policy / Cache-Control: no-cache
   │     · 只读，不需要后端参与
   │
   └─ 嵌套 location ~ ^/s/[^/]+/index\.html$ → mirror /_loom_visit
         │（mirror 是后台子请求：主请求不等它、也不看它的返回码）
         ▼
      POST http://127.0.0.1:8080/api/public/visit
        X-Visit-Path: /s/real-ai/index.html
        Cookie: ...（透传，用来认出"是不是主人"）
         │
         ▼
      PublicSiteController.visit
        · 只认 /s/<slug>/ 与 /s/<slug>/index.html 两种形态
        · UPDATE sites SET visits = visits + 1
          WHERE slug=? AND status='PUBLISHED' AND deleted_at IS NULL
            AND owner_id <> 访客（未登录不带这个条件）
        · 任何异常只 WARN，永远返回 200
```

`mirror` 为什么不直接挂在 `location /s/` 上（Nginx 配置里踩过的两个坑，值得记住）：

1. 内部重定向会把 `location /s/` 的 precontent 阶段再跑一遍 → mirror 触发两次，3 次访问记成 6 次。所以它挂在"重定向之后才会命中"的嵌套 location 上，一个请求只命中一次。
2. mirror 子请求里的 `$uri` 是镜像端点自己（`/_loom_visit`）。必须在父请求的 rewrite 阶段 `set $loom_visit_path $uri`，子请求再引用它。

副作用（可接受）：css/js/图片不再产生统计请求 —— 后端契约本来也会过滤掉它们。**子页面不计数**是当前实现的真实边界，见 §五 A4。

#### ⑥ 撤下 / 删除 / 被下线：三条路径，一个动作

| 触发 | 谁调 | 产物 | `sites.status` | `deployments` |
|---|---|---|---|---|
| 作者取消公开 | `unpublish` | `undeploy` 删目录 | `READY` | 新增一行 `REMOVED` |
| 作者删除站点 | `delete`（软删除） | 若已发布则 `undeploy` | `DELETED` + `deleted_at=now` | 新增一行 `REMOVED` |
| 管理员强制下线 | `forceOffline` | `undeploy` | `BLOCKED` + `offline_reason`/`offline_at` | 新增一行 `REMOVED` |

三个细节：

- 软删除**立刻释放配额**（`countByOwner` 只数 `deleted_at IS NULL`），但工作区、Git 历史、产物目录都留着 —— 可追溯、也方便将来做"回收站"
- `forceOffline` 用**一条 `UPDATE`** 完成，不读实体再整行写回：整行写回会把并发下的 `visits` 自增覆盖掉
- 清空 `republish_requested_at` 这类列必须走 `setSql`：MyBatis-Plus 默认 `update-strategy: NOT_NULL`，把实体字段置 null 根本不会生成 `SET x = NULL`

#### ⑦ 部署记录为什么"一个站点一行"

`deployments` 表里一个站点有多行（每次发布一行 + 每次撤除一行）。管理端列表要的是"这个站点最近一次上线成没成"，所以分两步：

1. `pageSiteIdsByLastDeploy`：SQL 里 `GROUP BY site_id` 分页，一页 `size` 行 = `size` 个站点，分页插件把分组查询包成子查询 → `total` 天然是**站点数**
2. 只对**这一页的 id** 调 `summarize` 取版本/状态/次数 → 聚合成本与页大小同阶

如果直接对 `deployments` 行级分页，`LIMIT 20` 可能拿到"同一个站点的 20 次上线"，一页只显示 1~2 个站点、翻页还会重复。

### 3.3 一次 AI 运行（SSE 全链路）

**这一小节讲什么**：从"用户按下发送"到"站点变成 READY"，7 种 SSE 事件是怎么产生的，以及两个刻意取舍（思考只展示、正文后置推送）。

```
前端 streamChat()                     RunService                         LlmAgentAdapter → 模型客户端
─────────────────                     ──────────                         ────────────────────────────
POST /api/sessions/{id}/messages
  X-XSRF-TOKEN, Accept: sse
        │
        │                         ┌─ 同步段（请求线程）──────────────┐
        │                         │ sessions.beginRun               │
        │                         │  · 归属校验                      │
        │                         │  · status==RUNNING → 40004       │
        │                         │  · catalog.validate              │
        │                         │  · insert messages(role=user)    │
        │                         │  · status=RUNNING                │
        │                         └─────────────────────────────────┘
        │                               │ SseEmitter(timeout=run-timeout-seconds)
        │                               │ RunRegistry.register(sessionId)
        │                               ▼
        │                         ┌─ 异步段（虚拟线程）──────────────┐
        │      event: status  ◄───┤ ① ensureQuota 不过 → 60004       │
        │      event: thinking ◄──┤ ② adapters.resolve → 无 Key 60001│
        │      event: tool    ◄───┤ ③ adapter.run(context, sink)     │──► KeyRouter 解密
        │      event: delta   ◄───┤ ④ 解析 + 落盘                     │──► 协议客户端流式读
        │                         │ ⑤ finishRun（assistant 消息）    │
        │                         │ ⑥ SiteRunHook（Git + 状态 + 自动发）│
        │      event: done    ◄───┤ ⑦ done {site, sessionId}         │
        │                         └─────────────────────────────────┘
```

#### 编号步骤（每一步谁做什么）

1. **前端发请求**：`api.ts` 的 `streamChat` 用 `fetch` + `ReadableStream` 自己解析 SSE。
   **为什么不用 `EventSource`**：它只支持 GET，带不了 body 和 `X-XSRF-TOKEN` 头。
2. **`SessionController.send`**：`authService.requireCurrent()` 拿到用户 → `runService.run(user, id, content)`。
3. **同步段 `SessionService.beginRun`（`@Transactional`）**：归属校验 → `status == RUNNING` 就 `40004`（`status` 就是运行互斥凭据）→ `catalog.validate` → 插入一条 `messages(role=user, seq=next)` → `status=RUNNING`。三步同一个事务，两个并发请求不会都通过互斥检查。
4. **准备上下文**：`catalog.requireAgent/requireModel`、`sessions.history()`（把刚才那条 user 消息从历史里剔掉）、`workspace.publicDir(siteId)`。
5. **建 SSE 通道**：`new SseEmitter(timeoutMs)`（`timeoutMs` 来自设置项 `run-timeout-seconds`，默认 900s）；`RunRegistry.register(sessionId)` → 一个 `ActiveRun`（给"停止"与"运行快照"共用），并把初始阶段置成「正在准备这一轮」（否则快照上的 `phase` 会空几百毫秒到几秒）；`emitter.onTimeout` → 打取消标记。
6. **异步段（Java 21 虚拟线程）**：
   1. `usage.ensureQuota(ownerId, model, 估算 tokens)` —— **在可能花 token、可能写文件之前**判断。超了直接 `60004 FREE_QUOTA_EXHAUSTED`，适配器根本不会被调用，**一个文件都不会写**。
   2. `adapters.resolve(agent, model, ownerId)`：**先按 `kind` 派发**（`cli` 而命令解析不到 → 直接 `40012`，**绝不回退**）→ 有专门适配器用它 → 模型有 Key 用 `LlmAgentAdapter` → 都没有 `60001 KEY_NOT_CONFIGURED`。
   3. `adapter.run(RunContext, sink)`，`RunContext` 里带 `publicDir`（AI 唯一的可写目录）与 `isCancelled` 回调。`sink` 外面套了一层 `RecordingEventSink`：**先写运行快照、再推 SSE**（页面切走流会断，快照不断）。
7. **`LlmAgentAdapter.run`**：
   1. `KeyRouter.resolve(model)` 解密 Key（明文只在发请求前短暂存在）
   2. `catalog.resolveProtocol(agent, model)` —— **引擎协议顺序 ∩ 模型协议** 的第一个；与"兼容性判断"用同一套交集规则，否则会出现"校验通过但发不出去"
   3. `properties.resolveBaseUrl(model.baseUrl, model.provider)` —— 模型自己填了就用它的，没填才按供应商兜底
   4. `readExisting(publicDir)` → 推一条 `tool(kind=read)` 卡片（"读取当前站点 · N 个文件"）
   5. 拼提示词：硬性约束（只出静态资源、入口必须 `index.html`、相对路径、360px 响应式）+ 现有文件内容（单文件截断 12000 字符）+ 最近 12 条历史 + 这次的要求
   6. **思考强度取自设置项 `model.reasoning-effort`**（默认 `low`）：OpenAI 侧发 `reasoning_effort`，Anthropic 侧发 `output_config.effort`，值为空就不发（见下面的实测）
   7. `clients.forProtocol(protocol).chat(request, apiKey, listener)` → 流式读，两种协议各取各的字段（见下表）
   8. **先记账**：`sink.usage(reply.totalTokens())` 发生在"可能失败的解析与落盘"之前 —— token 已经花掉了
   9. `parse(内容)`：正则抓 `<<<FILE x>>>…<<<END>>>` 块；同时识别"被 `max_tokens` 截断的尾巴"（只有 `<<<FILE x>>>` 没有 `<<<END>>>`）→ 这些**绝对不能写盘**，但要在报错里点名
   10. **一个文件块都没有时重试一次**（只有这一种情况会重试）：思考强度降到 `minimal` + 提示词前加【重试】强指令；第 2 次仍无文件块才报错
   11. 逐个文件 `safeTarget` 校验（不含 `..`、不以 `/` 开头、不含 `:`、后缀在白名单、`startsWith(publicDir)`）→ 写盘 → 每个文件推一条 `tool(kind=write)`；单次最多写 20 个文件
   12. 把块外的文字当"说明" → `streamText` 按句切（`。！？\n`）每段 `delta` + 35ms 间隔，做出打字机效果
8. **收尾 `SessionService.finishRun`**：追加 `messages(role=assistant, content=说明文字, events=工具事件 JSON)`、`status=DONE`、`sessions.tokens += 真实 usage`；`context_used` 由 `recordContextUsed` **单独写**成"最近一次模型调用的输入+输出 token 数"（见下）。
9. **`SiteRunHookImpl.onRunSucceeded`**：Git 检查点 → `SiteContent.publishable` 判定后 `DRAFT→READY` → 按需自动发布（见 3.2 ③）。
10. **`done` 事件**：`{site: 最新站点视图, sessionId}` → `emitter.complete()`。前端直接覆盖本地站点状态。**落库排在 `done` 之前**：浏览器收到 `done` 会立刻重拉会话，晚一步写就会出现"刚跑完、上下文还是上一轮的旧数字"。
11. **`finally`**：`usage.addTokens(真实 usage)` + `registry.remove(sessionId)`（后者留一份结束快照）。成功、失败、取消**都记账** —— "模型返回了但后面落盘失败"同样消耗了额度。

**上下文占用（`context_used`）与平台额度是两个量，别混**：

| 量 | 是什么 | 谁写 |
|---|---|---|
| `sessions.context_used` | **最近一次模型调用**的 `输入+输出` token 数（一次调用覆盖前一次） | `RunService` 的 `usage` 回调 → 终态（成功 / 失败 / 取消）都落库 |
| `sessions.tokens` / `model_usage.tokens_used` | 这一轮 / 历史累计**花了多少**（同一个值累加） | `TokenTally` 累加 → `addTokens` 原子自增 |

前端拿 `context_used` 除以模型的 `models.context_window` 显示「上下文 28,965 / 1,000,000」+ 真实百分比条；模型没填窗口时只显示绝对值、**不画进度条**。

三种异常分支：

| 异常 | 处理 | 推给前端 |
|---|---|---|
| `RunCancelledException` | `markIdle` | `error {code: 40008}` |
| `BizException` | `markError` + `onRunFailed` | `error {code: 原错误码, message: 原消息}`（**不能**被兜底 catch 洗成"运行失败"） |
| 其它 `Exception` | `markError` + `onRunFailed` | `error {code: 40009}` |

#### 7 种 SSE 事件（前端就靠这 7 个消费）

| 事件名 | 载荷 | 谁发 | 前端怎么处理 |
|---|---|---|---|
| `status` | `{message, agent, model}` | `RunService` | 顶部"正在生成"的阶段文案 |
| `tool` | `{id, kind, title, detail, status, duration}` | 适配器 | 工具卡片；`kind` ∈ `read`/`write`/`run`/`check` |
| `delta` | `{delta}` | 适配器（正文） | 打字机追加到气泡 |
| `thinking` | `{text}` | 模型客户端 → 适配器 | 默认折叠的一行"思考过程"，点开看全文 |
| `usage` | `{tokens}` | `RunService`（适配器 `sink.usage` 触发） | **这一次调用**的 token 数：刷新上下文指示，不累加 |
| `done` | `{site, sessionId}` | `RunService` | 覆盖本地站点状态，复位输入框 |
| `error` | `{code, message}` | `RunService` | `message` 直接展示（后端已经写成可执行文案） |

协议字段对照（两个客户端各自取什么）：

| 语义 | Anthropic Messages | OpenAI Chat Completions |
|---|---|---|
| 正文增量 | `content_block_delta.delta.text` | `choices[0].delta.content` |
| 思考增量 | `content_block_delta.delta.thinking` | `choices[0].delta.reasoning_content` |
| 输入 token | `message_start.message.usage.input_tokens` | `usage.prompt_tokens` |
| 输出 token | `message_delta.usage.output_tokens` | `usage.completion_tokens` |
| 停止原因 | `message_delta.delta.stop_reason`（`max_tokens` / `end_turn`） | `choices[0].finish_reason`（`length` / `stop`） |
| 端点 | `{base}/messages`，404 时再试 `{base}/anthropic/messages`（成功后进程内缓存） | `{base}/chat/completions` |
| 鉴权头 | `x-api-key` + `anthropic-version: 2023-06-01` | `Authorization: Bearer …` |

#### 为什么思考内容只展示、不落盘

1. **它不是站点代码**。混进 `messages.content` 会让历史里塞几十 KB 无用推理，而 `LlmAgentAdapter.buildMessages` 下一轮会把历史（最近 12 条）当上下文发回去 —— 直接变成**白花 token** 并稀释提示词。
2. **它的价值只对"当前这次流"成立**：用户看到"它在想"就知道没卡住。刷新页面后要不要回放，是产品取舍而非必需（当前选择"不回放"，见 §五 A7）。
3. **上游会间歇性只回思考**。DeepSeek 的 Anthropic 兼容端点会改回"思考块"作答：`content_block_start` 的块类型是 `thinking`，后面只有 `delta.thinking` 没有 `delta.text`。如果思考也落盘，用户刷新后会看到"有回答"，但站点里一个文件都没变 —— 那是最难查的一类不一致。
4. **它是"进度"，不是"结果"**。所以它走 `EventSink.thinking` → SSE `thinking`，与 `delta`（正文）分开两条通道，前端渲染位置和生命周期都不同。

#### 为什么正文要"一次性落盘后再分批推"

这是整个系统最反直觉的一处，值得说清：

| 做法 | 会发生什么 |
|---|---|
| 模型侧边收边推原文到气泡 | 气泡里会滚出半截 HTML/CSS/JS，对话区彻底没法读；用户还会以为"AI 在跟我说话" |
| 收到 `<<<FILE>>>` 就开始写盘 | 会写出**半截文件**（输出撞上 `max_tokens` 时最典型），站点直接坏掉 |
| **先收完整条流 → 解析 → 校验 → 落盘 → 再推"说明文字"** | 对话区干净、文件都是完整的；代价是首个字节的延迟 = 整次生成时间 |

取舍是真的：`LlmAgentAdapter` 里 `StreamListener.text` 是**空实现**（注释写明了原因），正文最后靠 `streamText` 按句推。所以：

```
模型侧：真流式（少占连接、早发现上游错误、能实时看到 thinking）
浏览器侧：伪流式（流式的是"说明文字"，不是站点代码）
```

改进方向见 §五 A2（可以做到"块外文字真流式、块内缓冲直到 `<<<END>>>`"）。

#### 额度与记账的三个易错点

| 点 | 事实 |
|---|---|
| 校验只针对平台模型 | `ensureQuota` 先 `if (!model.isPlatform()) return;` —— 用户自建模型自己出 Key，不限额 |
| 平台模型的所有者不限额 | 平台模型的 `owner_id` 是**出这把 Key 的管理员**，他调用等于花自己的钱 |
| 估算只用于"够不够跑一次" | `estimateTokens` 按字符数 × 0.7（最少 200）；真正记账用上游 `usage`，拿不到才退回估算 |

#### 为什么 api-direct 要"降思考"，以及真正的解药是零文件重试

`api-direct` 是**一次性调用**：平台把提示词发出去，模型必须一口气把整站代码写回来，没有工具循环让它"边写边改"。思考在这个形态下没有收益，只会吃掉写文件的输出预算。所以设置项 `model.reasoning-effort`（`minimal|low|medium|high|max`，默认 `low`）被送进请求体：OpenAI 走 `reasoning_effort`，Anthropic 走顶层 `output_config.effort`，**值为空就不发这个字段**。

实测结论（写在这里，省得下次再去试一遍）：

| 尝试 | 结果 |
|---|---|
| 只调 `reasoning_effort`（`minimal`/`low`/`medium`） | 上游**全部 200 接受**，但对 `deepseek-flash` **并不真的减少思考量**（波动约 ±15%）—— 它是个"建议"，不是开关 |
| 关思考的真正开关 | `thinking:{"type":"disabled"}`（Anthropic 兼容端点）；OpenAI 兼容端点没有等价字段 |
| **零文件块时重试一次**（降到 `minimal` + 提示词前加【重试】强指令） | **有效**：实测第 1 次思考 44,221 字、零产出；第 2 次思考 0 字、写出 3 个文件 |

重试只对这一种情况生效：**解析结果既没有文件块、也没有被截断的块**。网络错误 / 401 / 超时在 `call()` 里就已经抛出去了，重试也没用；被 `max_tokens` 截断说明模型已经在写文件了，该做的是把需求拆小。第 2 次尝试花掉的 token **同样计入用量**（`sink.usage` 报两次，`tally` 累加）。

### 3.4 一次 harness 运行（`kind='cli'`）

**这一小节讲什么**：适配器换成"起一个外部进程"之后，一次运行多了哪些步骤 —— 命令怎么变成进程、提示词怎么进去、输出怎么变回 SSE，以及**跑完之后平台凭什么相信这件事真的发生了**。

```
① 准备（请求线程 + 虚拟线程）        ② 起进程                        ③ 收输出
ensureQuota                          ProcessBuilder(cwd=public/)     逐行读 stream-json
registry.resolve(kind=cli)             · 直接起真实目标               thinking → thinking
   └ 命令解析不到 → 40012              · argv 里没有用户输入          text     → delta
HarnessSandbox.writeSettings           · stderr 合并进 stdout         tool_use → tool
HarnessEnvironment（DSH_HOME）         stdin ← 提示词（或 {prompt}）   message.usage → usage
快照 A：站点目录 + 项目根                     │                        非 JSON 行 → 原样当正文
       │                                看门狗 200ms 轮询
       │                                  超时 / 取消 → 杀整棵进程树
       │                                     ▼
       └────────────────────────►  ④ 收尾：快照 B，B − A = 这一轮真改的文件
                                     ├ 零改动 + 说了话 → 对话轮，正常结束
                                     ├ 零改动 + 没说话 → 报错（附输出尾部）
                                     ├ 站点目录之外被改 → 40013
                                     └ 有改动 → 每个文件推一条 tool 卡 → finishRun → SiteRunHook
```

#### 编号步骤

1. **`ensureQuota` 仍然在起进程之前**：额度不够就直接 `60004`，进程根本不会被启动 —— 这条与 3.3 一致，顺序刻意不变。
2. **`AgentAdapterRegistry.resolve(agent, model, ownerId)`**：先看 `agent.kind`。`cli` 就先问 `HarnessCommand.available(agent.getCommand())`（第一个 token 能否在 PATH 上解析到真实文件）；解析不到 → `40012 HARNESS_NOT_INSTALLED`，**到此结束，不做任何降级**。
3. **生成受限 settings**（命令里写了 `{settings}` 时）：`HarnessSandbox.writeSettings()` 在**系统临时目录**写一份 JSON（不能落 `public/`，否则会被发布出去），传的是**路径**而不是 JSON 本身 —— 实测 `claude --settings '{"…"}'` 只要经过一手 shell 就会变成 `Invalid JSON provided to --settings`。
4. **拍快照 A**：`WorkspaceDiff.capture(siteRoot, publicDir, gitExe)` 一次拍三样 —— `files`（`public/` 下 `相对路径 → 大小:mtime`，**无条件做**）、`dirty`（`git status --porcelain` 的脏文件）、`head`（`git rev-parse HEAD`）。没有 `.git` 时后两样为空。
5. **起进程**（`HarnessCommand.processBuilder`）：按空白切 token（引号内保留空白）、**不做变量展开/通配/转义**；`cwd` = 站点 `public/`；`redirectErrorStream(true)` 把 stderr 并进 stdout（harness 的报错往往写在 stderr，而失败时用户最需要看的恰恰是它）；环境里加 `CI=1` / `NO_COLOR=1` / `TERM=dumb`，不让它等一个永远不会来的 TTY；**`DSH_HOME` 没被显式设置时注入 `{数据目录}/.dsh`**（`HarnessEnvironment`）—— 原来它回落到 `$HOME/.dsh`，而 `$HOME` 不可写时 dsh 第一轮就 `EPERM` 退出，用户只看到"退出码 1、没有改动文件"。
6. **提示词进 stdin**（默认）**或作为单个 argv**（命令里显式写了 `{prompt}`）。stdin 写入放在一条虚拟线程里：提示词可能比管道缓冲区大，而 harness 也可能在读完 stdin 之前先往 stdout 写 —— 同一个线程先写完再读有互相等死的可能。
7. **看门狗 200ms 轮询**：同时盯"超时"（`run-timeout-seconds`）和"用户取消"。任一命中就 `ProcessTree.kill` —— **不是 `destroy()`**：`claude.cmd` 是 `cmd.exe` 的壳，真正的 node 是它的子进程，只杀壳会让 node 变成孤儿继续改写站点文件。所以先 `descendants()` 收集整棵树（先子后父），再 `destroyForcibly`，最后等 5 秒确认真的没了。
8. **逐行解析**（`HarnessOutputParser`）：`type=assistant` 的 `content` 数组按块分流成 `thinking` / `text` / `tool_use`，并且**每条 assistant 消息各报一次 `usage`**（claude 一轮下来大约 10 次，这就是"上下文现在多大"的实时来源）；`type=result` 的整轮累计用量**只在一次逐轮 usage 都没拿到时才采纳**（dsh 这类没有逐轮 usage 的 harness 靠它兜底）；**认不出的 JSON 丢弃**，**压根不是 JSON 的行原样当正文推给前端**（"让它自己说话"，否则用户只看到一条沉默的进度条）。`system` / `thinking_tokens` 这类心跳一律丢：claude 一次运行能刷几千行，全推给浏览器会把 SSE 打满。
9. **收尾四条判定**（见下表），然后 `finishRun` → `SiteRunHookImpl`（Git 检查点 → `SiteContent` 判定后 `DRAFT→READY` → 按需自动发布），与 3.3 的第 8~11 步完全一样 —— 换的只是"文件是谁写的"，后面那半条链路没有分叉。
10. **`usage` 记账**：逐轮 `assistant.message.usage`（含 `cache_creation_input_tokens` / `cache_read_input_tokens`，否则带缓存的 prompt 会低估一个数量级）或 `result` 的整轮累计；harness 一个都没吐时退回估算（和 3.3 的 `finally` 无条件记账是同一条规则）。

#### 改动检测：三路并集，而不是只看 `git status`

快照 B 与 A 的比对（`WorkspaceDiff.detect`）是三条信息取并集：

| 路 | 信息 | 作用 |
|---|---|---|
| ① `files` | `public/` 下 `相对路径 → 大小:mtime`，**无条件做**（原来只在没有 git 时才做） | 主力：不依赖 git 任何状态，harness 提交与否都看得见 |
| ② `dirty` | `git status --porcelain` 的脏文件 | 补"内容改了、但大小和 mtime 恰好都一样"的极端情况 |
| ③ `head` | `git rev-parse HEAD`；**变了就把新提交里的文件也补进来**（`git diff --name-only <before> <after> -- public`） | 专治"harness 自己 `git add` + `commit`" |

为什么必须有第三路：真 harness（`dsh` 这类不受限的）会自己提交，提交之后**工作区是干净的** —— 只看 `git status` 会把整轮改动判成零改动，用户跑完看到一长串工作总结，平台却说"没有改动任何文件"。**线上真实事故**更说明检测假设错了：一个 49KB 页面被判零改动丢弃，隔一轮只建了个 12 字节的 `.gitignore` 反而"救活"了站点。tool 事件文案也会标明依据：「N 个文件（harness 自己提交了 git，改动来自新提交）」。

#### 收尾的四条判定（顺序不能换）

| # | 判定 | 结果 | 为什么排在这个位置 |
|---|---|---|---|
| 1 | 超时 | `40005 RUN_TIMEOUT` + 输出尾部 | 最先判：进程可能还在跑，必须先在步骤 7 被杀干净 |
| 2 | 用户取消 | `40008 RUN_CANCELLED` | 同理，取消优先于"看看它改了什么" |
| 3 | 站点目录之外被改动 | `40013 HARNESS_OUTSIDE_WRITE` | 越界是安全事故，不能混进"运行失败"里（用错码管理员就不会去查是哪个引擎） |
| 4 | **站点目录一个文件都没动** | 看它有没有说话：`exit==0` **且**解析出了正文 → **对话轮，正常结束**（推一张"本轮没有改动文件"的卡）；否则报错 + 输出尾部（`40009`） | 最重要的一条：否则用户看到"成功了"却什么都没变，然后去怀疑模型；但反过来，"只说了句话、没改文件"是**合法结果**（寒暄、提问、澄清需求本来就不该改文件） |

退出码**不参与成败判定**，这一点反直觉但必要：

- 退出码 0 + 零改动 + 一句话都没说 → **算失败**（"跑完了但什么也没做"不是成功）；
- 退出码 0 + 零改动 + 说了话 → **算成功**（对话轮）；
- 退出码非 0 + 有改动 → **改动保留**，只在正文末尾补一句"退出码是 N，但确实改动了文件，输出尾部供排查"。因为非零往往是收尾步骤失败，而不是什么都没做成。

#### 为什么不能只信模型的自我报告

`LlmAgentAdapter` 那套里，"模型说它写了 `index.html`"和"磁盘上真的有 `index.html`"是同一件事 —— 文件是平台按解析结果写的。换成 harness 之后这件事断了：**文件是它写的，平台没看见过程**。它可能说自己改好了，实际一个字节没写；也可能写了十个文件，只提了三个；还可能写到一半被超时杀掉。

| 做法 | 会发生什么 |
|---|---|
| 信 harness 的收尾文字（"已完成 ✅"） | 模型的一句话就能让平台报成功 —— 这是最坏的一种"看起来能用" |
| 只看退出码 | 退出码 0 只说明进程正常退出，不说明它动了文件 |
| 只看有没有新文件 | 覆盖已有文件（最常见的一次改版）完全看不到 |
| 只看 `git status` | harness 自己 `git commit` 之后工作区是干净的 —— 整轮改动被判成零改动 |
| **跑前跑后各拍一次快照，三路取并集** | 改动 / 新增 / 删除都逃不掉；不需要读文件内容，也不怕它自己提交 |

所以"这一轮改了什么"只有一个答案来源：**B − A**。这也是 `WorkspaceDiff` 存在的全部理由 —— 它不是为了好看，而是为了让"模型说它写了"重新变成"文件真的变了"。

#### 沙箱：四根杠杆、两层防线，以及没成的那一层

`claude-code` 的种子命令里四根杠杆（`CatalogService.defaultEngines` 里逐字可查）：

| 杠杆 | 效果 |
|---|---|
| `--tools "Read,Write,Edit,Glob,Grep"` | 内置工具白名单，**没有 Bash** —— 没有 `whoami` / `rm` / `curl` |
| `--permission-mode acceptEdits` | 不弹窗、直接改：**站点目录内放行，目录之外直接拒绝**（工作目录即边界） |
| `--strict-mcp-config`（且不给 `--mcp-config`） | 用户级 MCP 服务器一个都不加载 —— 否则一个 filesystem MCP 就绕开上面两条 |
| `--settings {settings}` | 平台每轮生成的受限权限 JSON（`permissions.defaultMode: acceptEdits` + `permissions.deny` = `Bash`/`BashOutput`/`KillShell`/`WebFetch`/`WebSearch`/`Task`/`NotebookEdit`），白名单之外的第二把锁 |

**为什么是 `acceptEdits` 而不是 `dontAsk`**（这一条是实测纠正的，写清楚免得下次又改回去）：

| 模式 | 站点目录内写 | 站点目录外写 | 结论 |
|---|---|---|---|
| `dontAsk` | ❌ 拒绝 | ❌ 拒绝 | **不能用**：连自己的站点都写不了，一轮下来必然"没有改动任何文件" |
| `dontAsk` + `--allowedTools` | ✅ | ⚠️ **也写了** | 不能用：把"站外写入被拒"这条防线拆了 |
| `acceptEdits` | ✅ | ❌ 拒绝 | 要的就是这个 |

**必须如实说清的两件事**：

1. **`permissions.deny` 里的路径规则一条都没生效**。`Write(//**)`、`Write(**)`、绝对路径写法在 claude-code 2.1.201 上逐个试过：工作目录里该写的照样写成，站外该拒的照样拒 —— 那是 `acceptEdits` 的"工作目录即边界"在工作，**不是规则在工作**。`--settings` 里的 `deny` **只对工具名有效**。路径规则一个都没写进那份 JSON，就是为了不制造"看起来有防护、其实没有"的错觉（见 `HarnessSandbox` 注释）。
2. **它是"harness 自己在遵守规则"，不是平台的隔离**。版本升级、配置漂移、用户级 `~/.claude/settings.json` 里的 `hooks`（那是外部命令，且和登录凭据写在同一份文件里，平台无法在不破坏登录的前提下屏蔽）、MCP 服务器，任何一种都可能把口子重新打开。真正拦站外写入的是**两层**：`acceptEdits` 的 workspace 边界（事前，由 harness 执行）+ `OutsideChangeGuard` 的事后核查。`dsh` 则靠它自己的 `workspace-write` 文件沙箱 —— 它**写不出站点目录，但能执行命令**。

所以才有 `OutsideChangeGuard`：跑前跑后比对项目根（有 `.git` 就 `git status --porcelain -uall`，没有就对 `loom-*/src` / `frontend/src` / `docs` / `deploy` / `scripts` 取 `大小+mtime`），不一致就让本次运行失败并记录是哪些文件。要点是：**它是事后核查，不是阻止** —— 进程已经跑完了。开关 `harness.outside-check`（默认 `true`）关掉之后它什么也不做，`snapshot()` 返回 `null`，上报路径自然也不会报错。开发时会同时改站点和后端源码，不关就会被自己绊到；生产环境没有理由关它。

代价也诚实：这个核查会跑一次 `git status`（一次全树 stat），在几万文件的项目里是几百毫秒级的固定开销；扫不到 `.git` 也没有那几个源码目录时（例如服务的工作目录被改成了 `/`），它会打 WARN 明说"这一轮只有 harness 自己的权限在拦"，而不是假装防线还在。

**残余风险与"不是硬隔离"这件事，见 §五 A9 与 §6.3。**

#### 运行环境类失败的"怎么办"：`HarnessHints`

harness 权限不足时只吐原生 Node 报错（`EPERM` / `EACCES` / 软链失败），用户看不出是环境问题。`HarnessHints` 在**退出码非零 且 输出里出现权限特征（`EPERM` / `EACCES` / `permission denied` / `operation not permitted`）或 harness 主目录特征（路径里有 `.dsh` / `.claude`）** 时，在这条错误消息**末尾**追加四条排查步骤（数据目录可写 / harness 主目录可写 / Windows 建软链要开发者模式 / 也可以换 api-direct 引擎），**不替换上游原文**。`HTTP 401`、`invalid api key` 这类鉴权错误一个特征都不沾，所以什么也不追加 —— 否则"换 api-direct"这种建议会把用户带偏。


#### 一个实测出来的性能差：`--effort medium`

`claude-code` 的种子命令里有 `--effort medium`。这不是拍脑袋：**同一个建站需求，默认 effort 跑 302 秒（思考 23 万字），换 `medium` 只用 86.6 秒**，产物质量没有肉眼可见的下降。

| 配置 | 耗时 | 思考量 | 判断 |
|---|---|---|---|
| 默认 effort | **302 秒** | 约 23 万字 | 一次运行 5 分钟，用户会以为卡死；`run-timeout-seconds`（900）都能被它吃掉三分之一 |
| `--effort medium` | **86.6 秒** | 明显更少 | 默认值。3.5 倍的速度换几乎为零的质量损失 |

`HarnessSandboxCommandMigration` 存在的理由就是这个：目录的种子是"只补缺、不覆盖"，已经部署过的环境不会因为改了 `defaultEngines()` 就换上新命令。所以启动时做一次**极窄**的升级 —— 只有当前命令**逐字等于当年的旧默认值**才替换，管理员动过一个字符（换了路径、加了参数）就一个字节都不碰。

#### 上面这些链路在界面上长什么样

| 行为 | 位置 | 一句话 |
|---|---|---|
| **停止按钮** | 铸造台 composer | 运行中那颗按钮**在原地变成「停止」**（同位置同形态），点了调 `POST /run/cancel`；运行卡上另有一个入口 |
| **切页面回来还能接上** | 铸造台 | 本页发起的那轮走 SSE；进页面发现已在跑 → 拉一次快照 + **每 1.5s 轮询** `GET /run`，直到 `running=false` |
| **正文是 Markdown** | `lib/markdown.ts` + `RunBlocks` | 自己实现的零依赖渲染器（**先转义再替换**，链接只放行 `http`/`https`/`mailto`）；块的顺序恒为「思考 → 工具 → 正文」 |
| **工具步骤折起来** | `ToolGroupRow` | N 条 tool 合成 1 行「工具调用 · N 步」；**失败 / 进行中的步骤不折叠**，永远摊在外面 |
| **流式不抢滚动** | 铸造台 | 距底 ≤80px 才自动跟随；用户上翻后不再打扰，改为浮出「↓ 有新内容」 |
| **侧栏可收起** | `App.vue` + `AppSidebar` | 展开 248px / 收起 64px（只留图标），两个键在同一位置，偏好存 `localStorage['loom.sidebar.collapsed']`；≤860px 仍是老抽屉 |
| **建完站直接进铸造台** | `CreateSiteModal` | 建站成功后 `router.push('/studio/{sessionId}')`，并靠 `sessionStorage` 的隐形契约自动发第一句话（见 3.2） |

---

## 四、数据库表讲解

**本节讲什么**：11 张表逐张讲 —— 用途、有设计含义的列、为什么这么设计、谁读谁写；然后是一张设计决策总表、一张关系图。

### 4.0 全局约定（先看这四条，否则后面每条都要重复解释）

| 约定 | 做法 | 为什么 |
|---|---|---|
| **主键统一 `VARCHAR(32)` 业务 id，带前缀** | `u_` 用户、`site_` 站点、`ses_` 会话、`m_` 消息、`dep_` 部署、`audit_` 审计、`usage_` 用量（内置分类用固定的 `cat_xxx`） | ① 分库/换库/数据迁移不丢关联（自增会重排）；② id 本身可读，日志里一眼看出是哪类对象；③ 主键由业务生成（`IdGen` + `MyBatis-Plus id-type: input`），插入前就知道 id，不需要回读 |
| **不用外键约束** | 引用完整性由服务层保证 | 删除/下线是**业务状态机**的事，外键会挡住中间态（如先删产物再改状态）；跨模块迁移也省事 |
| **时间统一 `DATETIME(3)`，Java 侧 `Instant`** | 通过 `InstantTypeHandler` 存 UTC | 毫秒精度够排序；统一 UTC 存储避免时区错乱（`Timestamps` 保证同进程内严格递增） |
| **建表全部 `CREATE TABLE IF NOT EXISTS`** | 随应用启动执行（`sql.init.mode: always`），可重复跑 | 开发期不用手动执行；增量变更写在该文件头部注释里 |

### 4.1 `users` —— 用户

**一句话**：一个账号一行，带配额、角色、封禁状态与"会话失效开关"。

**关键列**：

| 列 | 类型 | 设计含义 |
|---|---|---|
| `id` | `VARCHAR(32)` | `u_` + 12 位十六进制 |
| `email` | `VARCHAR(160)` UNIQUE | **登录唯一凭据**，统一小写归一化后存储 |
| `password_hash` | `VARCHAR(100)` | BCrypt（cost 12），明文永不落库 |
| `nickname` / `username` | `VARCHAR(60)` | 两个"名字"职责分开：`nickname` = 显示名（可改、不唯一）；`username` = 账号标识（**不是唯一键**，仅供展示，登录永远不认它） |
| `initial` | `VARCHAR(4)` | 头像首字，注册时由昵称算出，改昵称时同步更新 |
| `role` | `VARCHAR(16)` | `USER` / `ADMIN` |
| `site_limit` | `INT DEFAULT 2` | **每账号**的站点上限（不是全局配置） |
| `quota_limit` | `BIGINT NULL` | ★ 该用户在**每个平台模型**上的 token 额度覆盖值。`NULL` = 用全平台默认（`app_settings.free-token-quota`，默认 50 万）；非空 = 管理员给他开的小灶。它覆盖的只是**额度取自哪里**，不是"还剩多少" —— 已用量永远从 `model_usage.tokens_used` 推。老库由 `UserQuotaLimitMigration` 自动补列（幂等、**不回填**：`NULL` 正是升级前的行为） |
| `suspended` | `TINYINT(1)` | 封禁状态 |
| `session_version` | `INT DEFAULT 0` | ★ 会话版本，+1 即让该用户所有已登录会话在下一个请求失效 |
| `created_at` | `DATETIME(3)` | 只有创建时间，没有 `updated_at`：用户资料变更不参与任何排序/审计判断，而"注册先后"要用它（管理端列表升序、`firstAdmin()` 取最早的管理员） |

**为什么这么设计**：

- `site_limit` 落在用户行而不是全部塞进 `app_settings`：新用户默认值来自设置项 `default-site-limit`，但**已有用户以本列为准** —— 这样给某个账号单独加额度不用改全局。
- `session_version` 是"封禁/强制下线"的实现（见 3.1 ④），比引入 Redis/广播便宜得多。
- `email` 唯一键既做业务查重，也是并发注册的最后一道闸（`@Transactional` 里先查重、再靠唯一键兜底）。

**谁读谁写**：`loom-user` 读写；`loom-site`/`loom-boot` 读 `site_limit`；`loom-agent` 读 `quota_limit`（`ModelUsageService.quotaOf`）；`loom-admin` 读列表、写 `suspended`/`session_version`/`site_limit`/`quota_limit`；`SessionVersionFilter` 每个 `/api` 请求读一次。

### 4.2 `categories` —— 站点分类

**一句话**：可选的"气质分类"清单，平台内置 7 个，用户将来自建。

**关键列**：`label`（展示名）、`sort_order`、`builtin`、`owner_id`（`NULL` = 公共分类，非空 = 该用户私有）；唯一键 `uk_categories_owner_label (owner_id, label)`。

**为什么这么设计**：

| 决策 | 理由 |
|---|---|
| **用表而不是 Java 枚举** | 用户要能自建分类。枚举改一次要发版；表加一行就行。原来的 `SiteCategory` enum 已经变成实体 |
| `owner_id` 表达归属而不是 `builtin` | `builtin` 只是展示用的标记；真正决定可见性的是 `owner_id`（`NULL` 公共 / 非空私有） |
| 同名校验写在 `CategoryService.seedMissing` | MySQL 里 `NULL <> NULL`，`uk(owner_id,label)` 在 `owner_id IS NULL` 时**不生效**，公共分类的同名只能靠服务层判 |
| `sites.category` 存 **label 而不是 id** | 分类是给人看的自由文本，站点卡片直接展示、不需要 join；代价是分类改名后旧站点仍挂旧名（见 §五 C5） |

**谁读谁写**：`loom-site`（`CategoryService` 读写，目前只补种 + 读）；`loom-boot` 通过 `/api/meta` 读展示名。

### 4.3 `sites` —— 站点

**一句话**：站点**当前状态**的一行快照 —— 状态机、指针、计数，不含任何内容。

**关键列**：

| 列 | 设计含义 |
|---|---|
| `slug` UNIQUE | 公开网址 `/s/{slug}/`，也是磁盘产物目录名 |
| `status` | `DRAFT` / `READY` / `PUBLISHED` / `BLOCKED` / `DELETED` —— **唯一权威** |
| `owner_id` | 归属；所有对象级鉴权都从这里判（别人的站点一律 404，不泄漏存在性） |
| `main_session_id` | 指向主会话（站点详情的 agent/model 从这里读，而不是再存两列） |
| `deploy_version` | 已成功发布的版本号，发布时 `+1` 并写进 `deployments.version` |
| `visits` | 访问量，只由一条 `UPDATE ... visits = visits + 1` 改 |
| `auto_publish` | 建站时选了"直接公开"，首轮跑完自动发布一次 |
| `tagline` / `description` | `tagline` 建站时留空（系统不编文案）；`description` 存用户当初那句话 |
| `deleted_at` | ★ 软删除标记，非 `NULL` 即**立刻释放配额** |
| `offline_reason` / `offline_at` | 管理员下线原因与时间 —— 作者在详情页要能直接看到 |
| `republish_requested_at` / `republish_note` | ★ 作者申请重新上线的时间与说明；`非 NULL` 本身就表示"在审核队列里" |

**为什么这么设计**（这是全库信息密度最高的一张表）：

| 决策 | 为什么 |
|---|---|
| **`deleted_at` 软删除** | 删站点要"立刻释放配额"（否则用户被一条自己看不见的站点占着名额），但工作区、Git 历史、产物目录都值得留着可追溯；硬删除会把这些一起带走 |
| **软删除但 slug 不复用** | `slugTaken` 不带 `deleted_at` 条件，`uk_sites_slug` 也是全表唯一 —— 已分享出去的链接不能被新站占用（否则旧链接会指向别人的站） |
| **申请状态不用单独表/枚举** | `republish_requested_at` 非空 + `status='BLOCKED'` 就是"待审核"；审核完清空两列即可。省一张表，也不会出现"站点状态和申请表不一致" |
| **下线原因落在站点上，而不只进审计** | 审计是给管理员查的；作者打开详情页看到的必须是同一句话。所以 `forceOffline` 同时写 `offline_reason` 和 `audit_logs` |
| **`visits` 只做原子自增** | 计数是典型的"写多读少"，`UPDATE ... + 1` 不查实体、不丢计数；也没有为它建单独的访问日志表（当前不需要 PV/UV 分析） |
| **状态机的合法性写在枚举里** | `canPublish()` = `READY or PUBLISHED`（`BLOCKED` 不在内，只能走管理员审批）；`canRequestRepublish()` 只有 `BLOCKED` —— 规则集中，避免散落在 service 里的 if |

**谁读谁写**：`loom-site` 读写（唯一改状态的地方）；`loom-admin` 读全部 + 调 `forceOffline`；`loom-boot` 读计数；Nginx → `POST /api/public/visit` 只加 `visits`。

### 4.4 `engines` —— 引擎目录

**一句话**：能驱动模型的"Agent"，只声明**协议**，外加一列**怎么执行**（`kind`）；不维护模型白名单。

**关键列**：

| 列 | 设计含义 |
|---|---|
| `id` | `dsh` / `claude-code` / `api-direct`（也是 `sessions.agent_id` 的指向） |
| `kind` | ★ `llm` = 平台自己拼提示词、直接调模型 HTTP API（`LlmAgentAdapter`）；`cli` = 起一个外部 harness 进程，让它自己读写站点目录（`CliAgentAdapter`）。`DEFAULT 'llm'` |
| `command` | ★ harness 启动命令，**仅 `kind=cli`** 有意义。含 `{prompt}` 时提示词作为**单个参数**传入，否则走 **stdin**；含 `{settings}` 时平台每轮生成受限配置文件并把路径传进去 |
| `protocols` | 逗号分隔，如 `OPENAI` 或 `OPENAI,ANTHROPIC` |
| `capabilities` | 逗号分隔，如 `long_task,tools,vision`（纯展示） |
| `name` / `vendor` / `version` / `description` / `accent` / `enabled` / `sort_order` | 展示与开关 |

**为什么这么设计**：

- **只声明协议**：引擎说"我懂 OPENAI"，模型说"我支持 OPENAI"，交集非空就能搭配。新增一个 OpenAI 兼容模型，所有 OpenAI 引擎自动可用，**零配置**。
- **用一列 `kind` 区分两种执行方式，而不是拆 `llm_engines` / `cli_engines` 两张表**：两种引擎其余字段完全同构（名字、协议、能力、启用、排序），差别只有"命令怎么起"这一个字段。拆表后选引擎要 `UNION` 两份一样的行，`sessions.agent_id` 要指两处，每一处读取都得先判断从哪张表查。这和 `models` 用 `category` 区分平台/用户是同一个取舍（见 4.5）。
- **`command` 是数据而不是代码**：机器上装的是哪个版本、装在哪，只有管理员知道；种子只给一份能跑的默认值。改小它（把 `--tools` 换成 `default`、去掉 `--permission-mode acceptEdits`、去掉 `--strict-mcp-config`）很容易，改大它要想清楚。
- `protocols` 用逗号列表而不是关联表：取值集合只有两个（`OPENAI` / `ANTHROPIC`），建 `engine_protocols` 关联表是为将来可能出现的第 20 个协议付出的复杂度，现在用不上。
- `capabilities` 是纯展示标签（前端画小徽章），不参与任何判断 —— 所以也塞进逗号列，不做结构化。

**老库怎么升上来**：`schema.sql` 全是 `CREATE TABLE IF NOT EXISTS`，**新库带上新列、旧库一个字节都不改**，而 MyBatis-Plus 会把两列写进每条 `SELECT` —— 于是升级后第一次查询就是 `Unknown column 'kind'`。MySQL 8 又没有 `ADD COLUMN IF NOT EXISTS`（那是 MariaDB 语法），而 `spring.sql.init` 是 `continue-on-error: false`（脚本重复执行直接启动失败）。所以这一处升级写在代码里：`EnginesKindCommandMigration`（`@Order(HIGHEST_PRECEDENCE)`，保证早于读目录的 `SessionCatalogMigration`）先查 `information_schema.COLUMNS`、缺哪列补哪列，**只在刚加列的那一次**把 `dsh` / `claude-code` 回填成 `kind='cli'` + 各自的命令；之后谁把某个引擎改回 `llm`，重启都不会被改回来。

**谁读谁写**：`loom-agent` 的 `CatalogService` 读写（种子只补缺、**不覆盖已有的 `command`**；历史默认值由 `HarnessSandboxCommandMigration` 极窄地升级，见 3.4）；`loom-admin` 可增删改（`kind=cli` 必填 `command`，且不能带 shell 元字符）。

### 4.5 `models` —— 模型（平台 + 用户自建）

**一句话**：一个模型条目就是一个**自包含的配置单元** —— 名字 + 协议 + base_url + Key 密文 + 属性。

**关键列**：

| 列 | 设计含义 |
|---|---|
| `id` | ★ **必须是上游 API 认的模型名**（如 `deepseek-flash`），发请求时直接当 `model` 参数用 |
| `category` | ★ `system` = 平台模型（所有人可见、平台出 Key、**只有管理员能改**）/ `user` = 用户自建 |
| `owner_id` | ★ 平台模型 = **创建它/出这把 Key 的管理员 id**（不再是 NULL）；用户模型 = 该用户 id |
| `protocols` | 逗号列表，可多个（DeepSeek 同时支持 OpenAI 与 Anthropic） |
| `base_url` | API 根地址；为空时按 `provider` 取内置兜底 |
| `api_key_cipher` | ★ AES-256-GCM 密文；`NULL` = 未配置。**任何对外 DTO 都不得包含它**，只暴露 `hasApiKey` |
| `context_window` / `max_output_tokens` | 前者给人看（`200K`/`1M`），后者参与请求；`NULL` = 未填写，不猜 |
| `supports_vision` / `note` / `enabled` / `sort_order` | 展示与开关 |

**为什么一张表装两种模型**：

| 决策 | 为什么 |
|---|---|
| **`category` + `owner_id` 区分，而不是拆两张表** | 两者结构**完全同构**（都是 `base_url + api_key + 协议 + 属性`）。拆表后"选模型"要 `UNION` 两份结构一样的行，会话外键也要指两处，每一处读取都要先判断从哪张表查 —— 而区别其实只有一个字段 |
| **判断"是不是平台模型"只看 `category`，不看 `owner_id IS NULL`** | 平台模型必须有归属人（出 Key 的管理员），`owner_id` 从来不为空。用 `owner_id IS NULL` 判断是老语义，会把所有平台模型误判成用户模型 |
| **Key 跟着模型走**（`api_key_cipher` 一列） | 早期设计是"按供应商配一把 Key"（`api_keys` 表，`k_` 前缀就是那时期留下的）；但同一个供应商可以被多个模型/多把 Key 使用，Key 的粒度本来就在模型上。合并后，"这个模型能不能跑"只看一件事：**这一行有没有能解出来的 Key** |
| **加密而不是明文/哈希** | Key 要能还原出来发给上游，所以只能用可逆加密（AES-256-GCM，随机 IV，密文格式 `base64(iv).base64(ct+tag)`）。哈希不可逆用不了；明文落库一旦拖库就全泄 |
| **`id` 即上游模型名** | 省掉"内部 id → 上游名"的映射列，也省掉一次查表。代价是跨用户同名会冲突（见 §五 C2） |

**谁读谁写**：`loom-agent`（`CatalogService` / `UserModelService` / `KeyRouter`）；`loom-admin` 增删改（写入前 `KeyCipher.encrypt`）；`loom-site` 建站时只要 `validate` 通过即可。

### 4.6 `model_usage` —— 用量账本

**一句话**：一行 = 一个用户在一个模型上累计消耗的 token。

**关键列**：`user_id` + `model_id`（**联合唯一键** `uk_model_usage_user_model`）、`tokens_used`（`BIGINT`）、`last_used_at`。

**为什么必须独立成表**：

- 额度是**"用户 × 模型"的二维量**：放 `users` 只能记"用户总用量"，放 `models` 只能记"模型总用量"，两者都回答不了"这个人在这个模型上还剩多少"。
- 记账只有一条 `UPDATE ... SET tokens_used = tokens_used + ?`（并发不丢计数）；行不存在时插入，并发插入撞唯一键就**退回再更新一次**（这一行已经被别人建好了）。
- **`tokens_used` 存"累计已用"是设计，不是缺陷**：只追加、原子自增、保留消耗历史，剩余额度随时可推导（`额度 - 已用`）。把"剩余"也存一列就要在同一次写入里改两个数，并发下迟早对不上；而"加额度"只改 `users.quota_limit` 这一个上限，两件事互不干扰。
- 只对 `category='system'` 的模型做**校验**，但对所有模型都**记账** —— 账本既是平台免费额度的消耗记录，也是用户自己的用量展示。

**谁读谁写**：`loom-agent` 的 `ModelUsageService` 读写；`loom-boot` 的 `/api/users/me/usage` 读。

### 4.7 `sessions` —— 会话

**一句话**：一次对话的元信息 + 运行状态（也是运行互斥凭据）。

**关键列**：`site_id`、`owner_id`、`agent_id`、`model_id`、`system_prompt`、`status`（`IDLE`/`RUNNING`/`DONE`/`ERROR`）、`tokens`、`context_used`。

**为什么这么设计**：

| 决策 | 为什么 |
|---|---|
| **`status` 兼任互斥凭据** | `beginRun` 在事务里"检查 status + 写 user 消息 + 置 RUNNING" → 两个并发请求不会同时通过。比在内存里放一个 Set 更可靠（重启后状态还在） |
| **与 `messages` 分表** | 会话元信息**增长慢**（一个站点几个会话）且被频繁读（列表、鉴权、`updated_at` 排序）；消息**增长快、单条大**（LONGTEXT）。混在一起会让"打开会话列表"变成"扫全表的大字段" |
| `agent_id` / `model_id` 存**引用**而不是快照 | 目录是管理员可改的数据。引用失效由启动时的 `SessionCatalogMigration` 自愈：引擎没了切到第一个可用引擎，模型不兼容切到兼容的第一个 |
| `tokens` 累加真实 usage | 与 `model_usage` 的口径一致（都取上游 `usage`）；`context_used` 是**最近一次模型调用的输入+输出 token 数**（`recordContextUsed` 写，成功/失败/取消都写），与累计额度是两个量（见 3.3）。旧版的"每轮 +7、上限 96"已删除 —— 那是假的进度条 |

**谁读谁写**：`loom-agent` 的 `SessionService` 读写；`loom-site` 读主会话拿 agent/model 展示；`loom-admin` 统计。

### 4.8 `messages` —— 会话消息

**一句话**：会话里的每一条消息（用户一句话 / 助手一段回复 + 工具事件）。

**关键列**：

| 列 | 设计含义 |
|---|---|
| `session_id` + `seq` | ★ **联合唯一键** `uk_messages_session_seq`；`seq` 从 1 开始 |
| `role` | `user` / `assistant` |
| `content` | `LONGTEXT`（整站代码不会进这里，只有说明文字/用户输入） |
| `events` | `TEXT`，存 `List<ToolEvent>` 的 JSON 数组 |

**为什么这么设计**：

- **`(session_id, seq)` 唯一键**：既保证顺序（`ORDER BY seq` 稳定），又天然去重。`nextSeq` 是"读当前最大 seq + 1"，并发时两个请求可能读到同一个号 → 唯一键让其中一个**失败**。这是有意的：**消息顺序错了比写失败更难查**。
- **`events` 用 `TEXT` + `JacksonTypeHandler`，不用 MySQL 的 `JSON` 类型**：`schema.sql` 头部注释写明理由 —— 这样 H2 跑测试时 schema 可以完全复用。前提是实体上 `@TableName(autoResultMap = true)`，否则 handler 只作用于写入、读回来是裸字符串。
- **思考内容不进这张表**：`content` 里只有给用户看的说明文字，`events` 里只有工具卡（见 3.3 的取舍）。
- **不建 `message_events` 子表**：工具事件永远跟着一条消息一起读，拆表只会多一次 join，换不来任何查询能力。

**谁读谁写**：只有 `loom-agent`（`SessionService.appendMessage` / `history`）；前端通过 `GET /api/sessions/{id}` 读。

### 4.9 `deployments` —— 部署记录

**一句话**：一次上线尝试一行 —— 只回答"哪次成功/失败"，不存内容。

**关键列**：`site_id`、`slug`、`version`、`entry_path`（`s/{slug}/index.html`）、`url`（`/s/{slug}/`）、`status`（`DEPLOYING`/`LIVE`/`FAILED`/`REMOVED`）、`files`、`bytes`、`message`、`created_at`、`finished_at`。

**为什么这么设计**：

| 决策 | 为什么 |
|---|---|
| **与 `sites` 分离** | 站点是"现在的状态"（一行），部署是"上线过几次"（多行流水）。合成一张表要么站点信息随部署记录重复，要么查询要 `MAX()` 聚合 |
| **`REMOVED` 是撤除标记，不算一次上线** | 取消公开/删除也会落一行，但它不是"发布"。所以"最近一次真实上线"用 `MAX(CASE WHEN status='REMOVED' THEN NULL ELSE created_at END)` 表达，`deployCount` 也只数非 `REMOVED` |
| **只存摘要，不存产物清单** | 版本内容归 Git（`site_versions` 这类表一张都没有）。这里存 `files`/`bytes` 是为了回答"这次发了多大"、以及给管理端聚合用 |
| **`DEPLOYING` 先落库** | "发起过一次发布"必须留痕。即使进程在中途挂掉，也能从这条 `DEPLOYING` 看出发生了一次未完成的发布 |
| **只剩 `REMOVED` 的站点仍返回一行** | 否则"发布过又取消公开"的站点会在管理端列表里凭空消失 |

**谁读谁写**：`loom-deploy` 读写；`loom-admin` 只读（聚合成"一个站点一行"）。

### 4.10 `audit_logs` —— 管理员操作审计

**一句话**：每一个影响他人的管理动作一行，只追加。

**关键列**：`actor_id` / `actor_name`、`action`（`SUSPEND_USER` / `UNSUSPEND_USER` / `FORCE_LOGOUT` / **`CREATE_USER`** / **`UPDATE_USER`** / **`GRANT_QUOTA`** / **`RESET_PASSWORD`** / `OFFLINE_SITE` / `APPROVE_REPUBLISH` / `REJECT_REPUBLISH` / `CREATE_ENGINE` / `UPDATE_ENGINE` / `DELETE_ENGINE` / `CREATE_MODEL` / `UPDATE_MODEL` / `DELETE_MODEL` / `UPDATE_SETTING`）、`target_type`（`USER`/`SITE`/`ENGINE`/`MODEL`/`SETTING`）、`target_id`、`target_label`、`reason`、`created_at`。

**为什么这么设计**：

- **只追加，全平台没有"改审计/删审计"的入口**：管理动作必须可追查，可改的审计等于没有审计。
- **`actor_name` / `target_label` 冗余存一份**：用户改昵称、站点改名、甚至被删号之后，审计记录仍然读得懂 —— 不依赖 join 到一张可能已经不存在的行。
- **改设置项也审计**：`reason` 里直接写"值从 500000 改为 200000"。这些值是全平台生效的，改错一次影响所有人。
- **写动作与状态变更同事务**：只落状态不落审计，等于管理动作没有留痕，比不做还糟。

**谁读谁写**：`loom-admin` 写（`AdminService` / `AdminCatalogService` / `AdminSettingsService`）+ 读（分页）。

### 4.11 `app_settings` —— 可调业务参数

**一句话**：额度/超时/上限这类**业务参数**的键值表，管理员改完立刻生效。

**关键列**：`setting_key`（主键）、`setting_value`（一律字符串）、`value_type`（`INT`/`LONG`/`BOOLEAN`/`STRING`）、`description`、`updated_at`。

**为什么是键值表而不是加列**：

| 决策 | 为什么 |
|---|---|
| **键值表** | 可调参数会持续增加（现在 11 项）。加列意味着每次加参数都要 `ALTER TABLE` + 发版；键值表加一行就行 |
| **键名与默认值的唯一来源是 `AppSetting` 枚举** | 否则"代码里读的键名"和"库里存的键名"会悄悄分叉 |
| **启动只补缺、不覆盖** | 管理员改过的值不能在下次重启被冲回默认值（与引擎/模型/分类种子同一套语义） |
| **未知键拒绝写入** | 键必须已登记在 `AppSetting` 里，否则这张表会退化成通用键值存储，谁都能往里塞东西 |
| **读宽容、写严格** | 库里被手工写坏（`max-site-files="五十"`）时读路径回落默认值 + WARN（一次误改不该让服务不可用）；写路径严格校验、非法值当场 400 |
| **进程内缓存 + 写完立即失效** | 这张表个位数行、值都是小字符串，缓存几乎无成本，却让"每次发模型请求都查一次库"变成不可能 |

11 个设置项：`model.max-output-tokens`(65536)、`model.timeout-seconds`(300)、`model.connect-timeout-seconds`(15)、`model.reasoning-effort`(low)、`free-token-quota`(500000)、`run-timeout-seconds`(900)、`harness.outside-check`(true)、`max-site-files`(1000)、`max-site-size-mb`(50)、`default-site-limit`(2)、`registration.enabled`(false) —— 见 [AppSetting](loom-common/src/main/java/com/loom/common/settings/AppSetting.java)。前 9 项是"跑起来要用的数"，后 2 项（`harness.outside-check` / `registration.enabled`）是**安全开关**，默认值都在保守的那一侧。

**谁读谁写**：`loom-common` 的 `SettingsService`（全模块读）；`loom-admin` 的 `AdminSettingsService` 写（落审计）。

### 4.12 设计决策总表（一页看完"为什么"）

| 设计 | 为什么 |
|---|---|
| 全部用 `VARCHAR(32)` 业务主键（`u_` / `site_` / `ses_` …），不用自增 | 换库/分库/迁移不丢关联；id 本身可读；插入前就知道 id，不需回读 |
| `sites.deleted_at` 软删除 | 释放配额但保留可追溯；工作区与 Git 历史留着（slug 也不复用） |
| `sites` 与 `deployments` 分离 | 站点是"现在的状态"，部署是"上线过几次"；版本内容归 Git，部署记录只回答"哪次成功/失败" |
| `models` 一张表用 `category` + `owner_id` 区分平台/用户 | 两者结构完全同构（都是 base_url + key + 协议），拆两张表会让"选模型"要 union，且每处读取都要先判断表 |
| `engines` 用一列 `kind` 区分 `llm` / `cli`，不拆两张表 | 同上：两者结构同构，差别只有"命令怎么起"；拆表会让"选引擎"要 union，`sessions.agent_id` 也要指两处 |
| `engines.command` 落库、可被管理员改，而不是写死在代码里 | 机器上装的是哪个版本、装在哪，只有管理员知道；代码里的种子只提供一份能跑的默认值 |
| `models.protocols` / `engines.protocols` 是逗号列表且求交集 | 兼容性靠推导而不是白名单，新增模型零配置；真正发请求时取「引擎协议顺序 ∩ 模型协议」的第一个 |
| `sessions` 与 `messages` 分表 | 会话是元信息（增长慢、读得多），消息是内容（增长快、单条大），分开读写 |
| `messages` 用 `(session_id, seq)` 唯一键 | 保证顺序且天然去重；并发撞号宁可失败也不接受乱序 |
| `model_usage` 独立成表且 `UNIQUE(user_id, model_id)` | 额度是"用户×模型"的二维量，放不进任何一张已有表 |
| `app_settings` 键值表而不是加列 | 可调参数会持续增加，加列要改表结构 + 发版；键值表加一行就行 |
| `categories` 表而不是枚举 | 用户可自建；加一行就是新分类，不用发版 |
| `audit_logs` 只追加 | 管理动作必须可追查，不留修改/删除入口 |
| `api_keys` 表已删除 | Key 跟模型走，变成 `models.api_key_cipher` 一列（`k_` 前缀是那个时期留下的历史痕迹） |
| 敏感字段加密（`api_key_cipher` AES-256-GCM） | 明文不落库、不回显（只回 `hasApiKey`）、不进日志；随机 IV 使同一明文两次加密结果不同 |
| `messages.events` 用 `TEXT` 而非 MySQL `JSON` | H2 跑测试时 schema 可以完全复用 |
| 不用外键约束 | 删除/下线是状态机的事，外键会挡住中间态；完整性由服务层保证 |

### 4.13 表与表的关系图

```
        ┌──────────────────────────┐
        │          users           │  site_limit / session_version / suspended
        └───┬────────┬─────────┬───┘
            │        │         │
   owner_id │        │ owner_id│ actor_id
            ▼        │         ▼
   ┌──────────────┐  │    ┌──────────────┐
   │    sites     │  │    │  audit_logs  │   target_type + target_id
   │ status       │  │    │  （只追加）   │   （USER / SITE / ENGINE / MODEL / SETTING）
   │ visits       │  │    └──────────────┘
   │ deleted_at   │  │
   └──┬────┬───┬──┘  │
      │    │   │     │
      │    │   │     └──────────────► sessions.owner_id
      │    │   │
      │    │   └── site_id ─────────► ┌────────────────────┐
      │    │                          │     sessions       │  agent_id ───► engines.id
      │    └── site_id ─────────────► │ status（运行互斥） │  model_id ───► models.id
      │                               └─────────┬──────────┘
      └── category ──► categories.label         │ session_id  1 : N
                                                ▼
                                      ┌────────────────────┐
                                      │      messages      │
                                      │ (session_id, seq)  │
                                      │ events: JSON 文本  │
                                      └────────────────────┘

   ┌────────────────┐        ┌────────────────┐        ┌────────────────────┐
   │  deployments   │        │     models     │        │    model_usage     │
   │ site_id ───────┼──►sites│ category       │◄───────┤ model_id           │
   │ status/version │        │ owner_id       │        │ user_id ──► users  │
   └────────────────┘        │ api_key_cipher │        │ UNIQUE(user,model) │
                             └────────────────┘        └────────────────────┘

   ┌────────────────┐
   │  app_settings  │   独立：键值表，不与任何表关联（谁需要谁读）
   └────────────────┘
```

一句话读法：**`users` 是根**（站点、会话、用量、审计都挂在它下面）；**`sites` 是聚合根**（部署与访问量挂在它下面）；**`categories` / `engines` / `models` 是目录**（被引用，不反向依赖）；**`messages` 是唯一高频且无上限增长的表**；**`app_settings` 与 `audit_logs` 是两个孤岛**（一个配置、一个流水）。

---

## 四.5 安全边界：容器挡住什么、挡不住什么

**结论先行：容器挡住的是"打到宿主机"，没挡住"站点之间互相看见"。**

所有站点的工作区是同一块数据卷（`loom-data`）上的**兄弟目录** `{LOOM_DATA_DIR}/workspaces/<siteId>/public`，harness 子进程以**同一个用户**跑（容器里是 uid 1001；直接在仓库根起后端时就是你自己的账号），`ProcessBuilder.directory(public/)` 只是"从哪个目录开始"，**不是沙箱**。所以理论上——实际上也是——**一个用户让 AI 干活时，那个 AI 能看到、也能改动另一个用户的站点代码**。`dsh` 有命令执行能力，`cat ../<另一个siteId>/public/index.html` 完全可行。平台能依靠的只有两层：**CLI 自己遵守的约定**，和**跑完之后的事后核查**；没有任何一层是内核强制的。

> 这一节写的是现状，不是承诺。要把它变成"挡住"，得做本文最后一小节里那些**还没实现**的事。

### 能挡住什么

| 边界 | 现状 | 靠什么 |
|---|---|---|
| 宿主机的文件系统 | **挡住** | 容器只挂了 `loom-data` 一个卷，宿主机的路径在容器里根本不存在 |
| 宿主机的系统服务、其他容器、宿主机的 Docker | **挡住** | 没有 `privileged`、没有 `docker.sock`、没有 `pid: host` / `network_mode: host`、没有 `cap_add`，还有 `no-new-privileges:true` |
| 产品源码（Loom 自己的代码） | **容器里挡住；开发机上不挡，靠事后核查** | 镜像里只有编译好的 jar，没有源码树。但在仓库根直接跑后端时，源码就在 harness 的旁边 —— 这一条由 `OutsideChangeGuard` 事后比对（**会**让那一轮运行失败，`40013`） |

### 挡不住什么（每条都写清为什么）

| 缺口 | 为什么挡不住 |
|---|---|
| **一个站点的 AI 读写别的站点的代码** | 同一个卷 + 同一个 uid + `cwd` 不是沙箱。`dsh` 有 shell，一句 `cat ../<siteId>/public/index.html` 就跨站，写也一样；`claude-code` 的 Read/Write 确实被 CLI 限制在自己的 workspace，**但那同样是 CLI 的约定，不是内核的限制** —— 版本升级、配置漂移、用户级 `settings.json` 里的 `hooks`、MCP 服务器，任何一种都可能把这个约定打开 |
| **跨站点篡改以前连检测都没有**（本次已补上告警） | `OutsideChangeGuard` 只盯**产品源码**：`loom-*/src`、`frontend/src`、`docs`、`deploy`、`scripts`。站点工作区**故意不在**它的范围里（它本来就不算"站外"），所以跨站点改文件以前**一条日志都不会留**。现在加了第二路核查：运行前后给**别的站点**的工作区拍一次 `大小+mtime`（不读内容），差集非空就记 ERROR + 推一条 `failed` 的 `check` 事件，文案点名**是哪个站点的哪些文件**。**只报警，不让这一轮失败**（理由见下） |
| **模型凭据会进 harness 进程** | `kind='cli'` 的模型调用由 harness 子进程**自己**发出，平台不代理 —— `ANTHROPIC_*` / `DEEPSEEK_*` 必须待在它的环境里，删不掉。`dsh` 能执行命令，一句 `env` 就全拿到；`claude-code` 没有 Bash，但它有 Read，读 `/proc/self/environ` 是同一份数据 |
| **数据库密码、加密主密钥、平台 Key、管理员密码 — 曾经也在里面** | 旧写法拿到 `ProcessBuilder.environment()`（父环境的一份**副本**）后只 `put` 了 `CI` / `NO_COLOR` / `TERM`，**从没清空**，于是 `MYSQL_ROOT_PASSWORD`、`LOOM_SECRET_KEY`、`LOOM_PLATFORM_API_KEY`、`LOOM_DEMO_PASSWORD` 原样跟着进了 harness 进程。**已在本次改动里修掉**：子进程环境改成白名单（`HarnessEnv`），先清空、再只放回系统变量（`PATH` / `HOME` / `TMPDIR` …）+ `DSH_HOME` + 调模型必需的那几个键；`SPRING_*` / `LOOM_*` / `MYSQL_*` / `JAVA_*` / `MAVEN_*` 一律不传。**但模型 Key 仍然是必须给的（见上一条）** |

**为什么跨站点告警"只报警、不判失败"、也不做成设置项**：站点锁只保证"同一个站点不并发"，**不同站点可以同时跑** —— 另一个站点的一轮运行完全可能恰好在这期间结束或开始（平台替它提交 git、它自己写 `public/`），那种竞态无法和真实篡改区分。一个可能误报的信号不该有"废掉用户一整轮成果"的权限。也**刻意不做成开关**：它不花任何人的运行，关掉它只会让盲区重新变回黑洞（会判失败的那一路才有开关的必要，即 `harness.outside-check`，而**那个开关管不到跨站点告警**）。

### 现有缓解措施（如实列，不夸大）

- 容器里以 **uid 1001 非 root** 运行（`USER loom`），宿主机的文件与系统服务在容器里不可见；
- `no-new-privileges:true`，没有额外 capabilities、没有宿主机敏感挂载；
- **站点级运行锁**：同一个站点同一时刻只有一次运行（不同站点可以并行，这正是上面那条竞态的来源）；
- **CLI 的 workspace 边界**：`claude-code` 用 `--tools` 白名单（没有 Bash）+ `--permission-mode acceptEdits`，`dsh` 用自带的 `workspace-write` 文件沙箱 —— 这是**约定层**，防"手滑"和不听话的模型有效，防"恶意代码"无效；
- **`OutsideChangeGuard` 的事后核查**：产品源码被动过 → ERROR + 这一轮失败（`40013`）；别的站点被动过 → ERROR + `failed` 事件（不失败）；
- **数据卷可备份**：`loom-data` 里是 `.secret-key` / `workspaces/` / `deploy/` 全部内容，出事可以回滚到某个时间点（备份命令见 §6.6 与 `deploy/DEPLOY.md` §8.3）。

### 要真隔离得怎么做（**全部尚未实现**）

| 做法 | 代价 |
|---|---|
| 每次运行套一层 mount namespace（`bwrap` / `nsjail`），只挂当前站点的 `public/` | 需要容器有相应权限：bwrap 在 Docker 里通常要 `--cap-add SYS_ADMIN` 或 `seccomp=unconfined` —— **等于把容器本身的隔离削弱**，得重新评估整体风险；还要处理 Node / 原生二进制的兼容性 |
| 每个站点一个**不同的 uid** + per-site ACL | 无需额外 capabilities，但要改工作区属主、要在运行前后 chown/切用户（`setuid` 起进程要 root 或 `su-exec`），容器里得保留一个能切用户的小工具；备份/恢复也要处理属主 |
| 每次运行起一个**一次性容器**，只挂当前站点目录 | 隔离最强，但每次运行多一次容器启动（秒级）+ 镜像/卷生命周期、孤儿容器清理、日志与 pid 归属全要平台自己管；`dsh` / `claude` 的凭据与 `DSH_HOME` 也得按运行注入 |

三条路的共同代价：**平台要开始管"进程怎么起"**，现在这一块只交给 `ProcessBuilder` 和一个 `cwd`。

### 给使用者的实际建议

- **多人共用一台、彼此不完全信任**：先回答一个问题 —— **"我能不能接受 A 的 AI 看到 B 的站点源码？"** 读比写更值得警惕：写有事后告警，**读是完全静默的**。答"不能"就上真隔离，别指望现有措施。
- **单人自用，或所有用户都是可信同事**：现有的容器隔离 + 事后核查**够用**，不必为了这一点单租户场景上 namespace/多容器那套。
- **对外提供服务（注册对外开放、陌生用户能进来）**：必须上真隔离。在那之前，至少只启用 `claude-code`（没有 Bash；它的 Read/Write 实测也被 CLI 卡在 workspace 里，是三个引擎里最紧的一条）、保持自助注册关闭（默认就是关的）—— 但**别把它当成隔离**：那仍然是约定层（`hooks` / MCP / 版本升级都能把它打开），而且 `dsh` 这一路连"读"都是完全静默的。
- **事后怎么查**：跨站点告警和站外告警都带 `★`，`grep '★' 后端日志` 一次捞出来；告警里点名了站点与文件，配合 `workspaces/<siteId>/.git` 的历史（平台每轮会提交）能定位到具体哪一轮。

---

## 五、当前还能改进的地方

**本节讲什么**：诚实、具体、可执行。分三档 —— A 会在真实使用中咬人的缺陷、B 功能缺口、C 架构取舍（值得知道，但不一定是问题）。每条都按 **现状 → 影响 → 建议做法** 写。

### A. 已知缺陷（会在真实使用中咬人）

#### A1. 思考内容会吃满 `max_tokens`，导致正文为空或截断

- **现状**：两个模型的思考内容都照收照推，但它与正文**共享同一个输出预算**。当思考把 `max_tokens` 花光时，`text.isBlank() && thinking 非空` 命中，`AnthropicMessagesClient` / `OpenAiChatClient` 都直接抛"思考把输出预算吃光了"。DeepSeek 的 Anthropic 兼容端点尤其明显（会间歇性改回 `thinking` 块作答）。设置项 `model.max-output-tokens` 已提到 65536 缓解，内置模型行也写死了 65536，但仍可能发生；输出被截断时 `parse` 会识别"未闭合的文件块"并拒绝落盘。
- **影响**：一次运行白烧一个满额输出预算，站点一个文件都没变。用户看到的是"它想了很多，但什么都没写"。
- **建议做法**：
  1. Anthropic 侧：请求体里显式限制思考预算（兼容端点支持 `thinking` 配置时传 `budget_tokens`），把正文预算留出下限。
  2. 让"协议选择"可配：`resolveProtocol` 目前严格按引擎声明顺序取交集第一个，`claude-code` 只能走 ANTHROPIC。可以给模型加一列 `preferred_protocol`，或允许引擎声明多协议时的优先级由管理员调。
  3. 前端把这个错误做成**可执行按钮**："换用 OpenAI 协议的引擎（dsh）重试"（错误文案里已经这么建议了）。

#### A2. 正文不是真流式：模型侧流式，浏览器侧"一次性落盘后分批推"

- **现状**：`LlmAgentAdapter` 的 `StreamListener.text` 是空实现；正文靠 `streamText` 按句 `split` 后每段 `sleep(35)` 推送。模型侧的流式只用来少占连接、早发现错误、实时推 `thinking`。
- **影响**：首个正文字节出现的时间 = **整次生成时间**（大站可能几十秒到几分钟）。用户在没有 thinking 的模型上会觉得"卡住了"（只有一行 `status`）。
- **建议做法**：把解析改成**增量状态机** —— 收 delta 的同时扫描：块外文字**立即**推 `delta`（真流式），块内（`<<<FILE>>>` 到 `<<<END>>>` 之间）缓冲不推，遇到 `<<<END>>>` 才落盘 + 推工具卡。这样代码永远不进气泡，说明文字又是真流的。工作量集中在 `parse` 一个方法里，其余不动。

#### A3. `messages.next_seq` 是"读最大 seq + 1"，并发追加同一会话会撞唯一键

- **现状**：`SessionService.nextSeq` 先 `SELECT ... ORDER BY seq DESC LIMIT 1`，再 `+1` 插入；并发时撞 `uk_messages_session_seq`，`DuplicateKeyException` 直接冒到上层。
- **影响**：同一会话的并发写（多标签页同时发、脚本重放、将来做多端同步）会失败。这是**有意选择**：消息顺序错比写失败更难查，所以选了 fail-fast。但失败本身对用户不友好（一次有效请求变成 500）。
- **建议做法**：三选一 ——
  1. 一条语句搞定：`INSERT INTO messages(..., seq) SELECT ..., COALESCE(MAX(seq),0)+1 FROM messages WHERE session_id=?`；
  2. 给 `sessions` 加 `last_seq` 列，用 `UPDATE sessions SET last_seq = last_seq + 1` 先取号（行锁天然串行）；
  3. 保持现状，但在 `appendMessage` 上加重试（3 次，指数退避）—— 改动最小。

#### A4. `sites.visits` 只统计首页

- **现状**：Nginx 的 mirror 挂在 `location ~ ^/s/[^/]+/index\.html$`；后端 `slugsFromVisitPath` 只认 `/s/<slug>/` 与 `/s/<slug>/index.html`。css/js/图片不计（这是对的），但**子页面**（`/s/<slug>/about.html`）也不计。
- **影响**：多页站点的访问量被低估；纯前端路由（pushState）的站内导航完全不计。数字会"看起来对但偏小"。
- **建议做法**：如果要 PV，把 mirror 上移到 `location /s/`，用 `$uri` 后缀白名单排除静态资源（`.css/.js/.png/...`）并配合"一个请求只 mirror 一次"的守卫（现在的嵌套 location 就是为解决重复触发而存在的，改回来要重新处理这个坑）；或者改成前端 `navigator.sendBeacon`，由页面自己上报。

#### A5. 上下文占用已经是真实值，但还没有"按窗口裁剪历史 / 压缩"

- **现状**：`sessions.context_used` = **最近一次模型调用的输入+输出 token 数**（`RunService` 的 `usage` 回调 → 终态落库），前端除以 `models.context_window` 得到真实百分比条。**但"带多少历史"仍是硬编码**：`LlmAgentAdapter` 固定取最近 12 条消息、单文件截断 12000 字符，`CliAgentAdapter` 固定取最近 6 条、单条截断 400 字符 —— 都不看 `context_window`，也不做摘要压缩。
- **影响**：小窗口模型（或超长对话）会一直往上涨，直到撞上游的上下文上限；界面上的百分比是真的，但平台不会为它做任何事。
- **建议做法**：按 `models.context_window` 反推可带的字符预算（预留输出预算），超了就丢最旧的消息 + 用模型自己生成一段摘要；`context_window` 为空时退回现在的固定条数（不猜窗口）。

#### A6. 单实例限制：`StoreLock` 与 `Timestamps` 都只在单进程内成立

- **现状**：`StoreLock`（`<data-dir>/.lock`）挡住第二个实例写同一份文件；`Timestamps` 的单调递增、`SettingsService` 的进程内缓存、`RunRegistry`（取消表）、魔法链接 token 都只在**本进程**有效。
- **影响**：水平扩容前必须先改这几处。当前双实例启动会被锁挡住（这是保护，不是 bug），但一旦把 `data-dir` 拆开给两个实例，就会出现"时间排序失效、设置项改了另一边看不到、取消请求打到另一个节点无效"。
- **建议做法**：迁移顺序 ——
  1. 排序改用数据库列兜底（`created_at` + `id`，已经不依赖 `Timestamps` 的唯一性）；
  2. `SettingsService` 加轮询/版本号（或换 Redis 广播）；
  3. 取消改为库里的标志位（`sessions.cancel_requested`）+ 各节点轮询；
  4. 文件目录按 siteId 分片到固定节点（或换对象存储）。

#### A7. 思考内容不持久化（刷新页面后折叠行消失）

- **现状**：只有 `tool` 事件进 `messages.events`；`thinking` 从不落库。
- **影响**：刷新后看不到"它当时想了什么"，事后也没法复盘某次失败是不是思考吃满预算导致的。
- **建议做法**：加 `messages.thinking TEXT NULL`，在 `finishRun` 时把累计的思考写进去（注意：**绝不能**让它进 `buildMessages` 的历史，否则下一轮白烧 token）；前端只读展示。或者只保留最后 N 千字符。

#### A8. 平台设置里只有 1 项可编辑，其余 10 项只能看

- **现状**：后端有 `GET /api/admin/settings` 与 `PATCH /api/admin/settings/{key}`（落审计 `UPDATE_SETTING`），**11 项都在里面**。管理台「平台管理 → 平台设置」现在把 11 项**全部列出**了（键 / 当前值 / 说明 / 默认值 / 更新时间），但只有 `registration.enabled` 那一个开关是**可编辑**的；其余 10 项是只读展示。
- **影响**：改免费额度、单站点文件数上限、`model.reasoning-effort` 这类运维参数，还是得自己发 HTTP 请求。这是当前"运维必须会 curl"的唯一一处。
- **建议做法**：把 `otherSettings` 那几行按 `valueType` 换成数字/布尔/词表输入（`model.reasoning-effort` 有 `choices`，直接渲染成下拉），保存复用现成的 `PATCH`；后端接口、校验与审计已经完全够用，纯前端工作量。

> 注意：**平台模型的 Key 是有页面的** —— 管理端"目录 → 模型"里可以填 `apiKey`（`AdminView.vue` 的 `modelForm.apiKey` → `POST/PATCH /api/admin/catalog/models` → `AdminCatalogService` 加密后写 `api_key_cipher`）。缺页面的是 `app_settings` 那一组，两件事不要混。

#### A9. 外部 harness 的沙箱不是硬隔离：`acceptEdits` 在守边界，路径规则没生效

- **现状**：`kind='cli'` 的引擎以**服务进程的身份**运行，`ProcessBuilder.directory(public/)` 只是"从哪个目录开始"，**不是沙箱**。真正拦住站外写入的是**两层**：`claude-code` 侧靠三条命令杠杆（`--tools` 白名单里没有 Bash / `--permission-mode acceptEdits` 的"站点目录内放行、目录外拒绝" / `--strict-mcp-config` 堵 MCP 旁路），`dsh` 侧靠它自己的 `workspace-write` 文件沙箱；跑完再由 `OutsideChangeGuard` 事后比对项目根。而 `--settings` 里那份 `permissions.deny`：**工具名有效，路径规则一条都没生效** —— `Write(//**)`、`Write(**)`、绝对路径写法在 claude-code 2.1.201 上逐个试过，工作目录里该写的照样写成、站外该拒的照样拒（那是 `acceptEdits` 在工作，不是规则在工作）。所以路径规则干脆没写进那份 JSON，免得"看起来有防护、其实没有"。
- **影响**（三条，按严重程度）：
  1. **`dsh` 能执行任意命令**：它有文件写入沙箱（写不出站点目录），但**没有工具白名单**，Bash 照常可用。风险从"能改整台机器的文件"变成"能在服务器上跑命令" —— 后者一样是生产事故的入口，所以生产环境仍建议放进容器。
  2. **用户级 `~/.claude/settings.json` 里的 `hooks` 仍会加载**，而 hook 是外部命令。凭据也写在同一份文件里，平台无法在不破坏登录的前提下屏蔽它 —— 这是管理员自己机器上的配置。
  3. **`OutsideChangeGuard` 是事后核查，不是阻止**：进程已经跑完了，它只能发现并让这次运行失败（`40013`）。版本升级、配置漂移、MCP 都可能把口子重新打开，而平台只会在事后知道。
- **补充（跨站点）**：上面这些还漏了一大块 —— **别的站点**的工作区（同一个卷上的兄弟目录）从来不在核查范围里。现在补了第二路核查（只报警、不失败），完整的边界与"挡不住什么"见 [四.5 安全边界](#四五-安全边界容器挡住什么挡不住什么)。
- **建议做法**：**硬隔离只有容器**。把 `kind='cli'` 的运行放进一次性容器（只挂 `public/` 一个目录、`--network=none`、非 root、只读根文件系统），平台侧保留"跑前跑后核查"作为第二道防线而不是唯一一道。在那之前，生产环境用 `dsh` 要有"它能跑命令"的自觉；即便用 `claude-code`，也要接受"这是进程级约束，不是内核级隔离"这个前提。

### B. 功能缺口

| # | 缺口 | 现状 | 影响 | 建议做法 |
|---|---|---|---|---|
| B1 | 用户自建分类只有数据层 | `categories` 表有 `owner_id`、`CategoryService` 有可见性过滤，但**没有"新建分类"的接口和 UI**（`CategoryService` 只有读 + 补种） | "用户可自建分类"这个设计意图目前兑现不了 | 加 `POST /api/categories`（校验 `uk_categories_owner_label`，`owner_id=当前用户`），建站弹窗里加"新建"入口 |
| B2 | 图片/二进制资源上传缺失 | 全仓库没有 `MultipartFile`/上传端点；AI 只能产出**文本类**静态资源（HTML/CSS/JS/SVG），后缀白名单里虽然有 png/jpg/webp/ico，但没有任何写入路径 | 用户无法用自己的照片/logo；站点只能靠 CSS 渐变和 SVG 撑颜值 | 加 `POST /api/sites/{id}/assets`（大小/类型/数量受限，写 `public/`），`ArtifactVerifier` 的规则可直接复用 |
| B3 | 没有速率限制 | 一个登录用户可以无限次触发运行（唯一的闸是**平台模型的免费额度**；用户自建模型不限额）。`sessions.status` 只是**每个会话**的互斥，同一个人开 10 个会话就能同时跑 10 次。自助注册现在默认关闭，把"谁能拿到账号"这道前置门收紧了，但那**不是**速率限制。`kind='cli'` 的运行还会真的起一个 400+ MB 的进程 | 平台模型的额度配成负数（不限）时等于没有闸；自建模型的用户能无限烧自己的钱（还好），但能无限压服务器的 CPU 与内存 | ①按"用户 + 分钟/小时"计数（内存或库表），超限 429，与 `FREE_QUOTA_EXHAUSTED` 用不同错误码；②给**同一用户**的并发 harness 数设上限（当前没有） |
| B4 | 邮箱验证 / 密码强度 / 找回密码 | 密码规则只有长度 `@Size(min=10, max=100)`（`RegisterRequest` 与管理员开户的 `CreateUserRequest` **故意用同一条**），**没有**复杂度/弱密码检查、没有邮箱验证、没有找回密码；魔法链接只能登录已有账号。自助注册默认关闭之后，"谁能有账号"收到管理员手上，但密码本身仍然是"够 10 位就行" | 弱口令照样能建；忘了密码只能找管理员；管理员开户时也没有"重置密码"入口（只能改库或重建账号） | 先加复杂度规则（大小写/数字/符号 + 常见弱密码黑名单，或换 zxcvbn 评分）；找回密码复用魔法链接那套 token 机制 + 真实发信。既然开户已经默认由管理员做，先补一个"管理员重置密码"是更小也更急的一步 |
| B5 | 站点删除后工作区仍占磁盘 | `delete` 是软删除：`workspaces/{siteId}/` 与 `.git` 历史都留着（`deploy/s/{slug}` 在删除时已被 `undeploy` 移除），**没有回收策略** | 磁盘只增不减；长期跑会堆垃圾 | 加定时任务：`deleted_at` 超过 N 天的站点 → 删工作区 + 保留一行墓碑记录（或只删 `public/`，留 Git） |
| B6 | 管理端 `/api/admin/settings` 只有一项可编辑 | 接口与审计都齐（11 项），页面把 11 项都列了出来，但只有 `registration.enabled` 一个开关能点 —— 因为"账号从哪来"是唯一一件管理员会天天动的设置（见 A8） | 其余 10 项仍然只能调接口改 | 见 A8 |

### C. 架构层面的取舍（值得知道，但不一定是问题）

#### C1. JSON → MySQL 的迁移是"记录进库、产物留磁盘"

- **取舍**：早期版本把所有东西（用户、站点、消息）写在 JSON 文件里，靠 `StoreLock` + 内存缓存保证一致。迁到 MySQL 时**只把"记录"搬进库**，文件（工作区、Git、产物）继续留在磁盘。
- **为什么这是对的**：产物是文件树（目录结构 + 二进制 + 数量不定），塞进关系库要么 blob 要么一张路径表，读写都要转码，还失去"Nginx 直接读"这个最大的性能优势。
- **代价（要记住）**：**备份必须两份**（`mysqldump` + 打包 data-dir），且两者的时间点会有偏差 —— 恢复后可能出现"库里有站点、磁盘上没产物"（表现为 `ARTIFACT_INVALID`，可修）。

#### C2. 模型 id 即上游模型名，跨用户同名会冲突

- **取舍**：`models.id` 是主键，同时就是发给上游的 `model` 参数值。
- **好处**：省掉映射列、省一次查表、日志里直接可读。
- **必然结果**：两个用户都想加 `gpt-4o` 时，第二个人拿到 `409 CATALOG_ID_TAKEN`（`UserModelService.requireAvailableId`），只能自己改个名字（例如 `my-gpt-4o`）—— 而这个名字会被原样发给上游，可能被 400 拒绝。这是"共表主键"的必然代价。
- **如果要解**：主键改成 `id`（内部）+ `upstream_model`（上游名）两列，代价是所有 `sessions.model_id` 的语义随之改变。

#### C3. `Timestamps` 单调时钟在多实例下失效

- **取舍**：`DATETIME(3)` 只到毫秒，而 JVM 挂钟在 Windows 上连续一万次 `Instant.now()` 可能都落在同一毫秒 → "最新在前"的排序退化成随机。所以 `Timestamps.now()` 记住上次发出的毫秒值，新值至少 +1ms。
- **收益**：同进程内严格递增，审计/部署/Key 列表的时间线可信。偏差有限（只领先真实时间几毫秒）。
- **失效条件**：多实例各算各的。那时要靠数据库列兜底（自增 / `时间 + 主键`）—— 类注释里写明了这一点，不试图解决。

#### C4. 前端全量手写 CSS 设计系统，没有组件库

- **取舍**：`frontend/src` 下没有 Element Plus / Ant Design，只有 `styles`（手写设计 token）+ 自研组件（`SiteCard`、`PagerBar`、`ThinkingRow`、`ToastStack`…）。
- **好处**：完全可控、体积极小、设计语言一致（不需要跟组件库的默认样式打架）。
- **代价**：每个新交互都要自己写（分页、Toast、弹窗、表单校验），开发成本高；也没有现成的无障碍/键盘导航能力。
- **判断**：当前页面数量（10 个 view）下这个取舍成立；如果页面数翻倍，值得重新评估。

#### C5. `sites.category` 以展示名（label）引用分类，而不是 id

- **取舍**：`sites.category` 存的是 `categories.label`（如"生活方式"），不存 `categories.id`，也没有外键。
- **好处**：站点卡片、网站中心筛选、`DISTINCT category` 都可以直接读这一列，不需要 join；分类是一个"人给站点贴的标签"，语义上就是文本。
- **代价**：分类改名后，历史站点仍挂着旧 label（`publicCategories()` 用的是 `SELECT DISTINCT sites.category`，所以筛选条会同时出现"旧名"和"新名"）。
- **如果要解**：改成存 `category_id` + 展示时 join，或在 `CategoryService` 改名时批量更新 `sites.category`。

---

## 六、附：配置项、安全约束、测试与备份

**本节讲什么**：剩下的参考信息 —— 哪些配置在库里、哪些在 yml、安全上有哪些硬约束、几个新错误码什么意思、怎么跑测试、怎么备份。

### 6.1 可调业务参数（在数据库 `app_settings`，管理员改完立刻生效）

键名与默认值的唯一来源是 [AppSetting](loom-common/src/main/java/com/loom/common/settings/AppSetting.java)，启动时只补缺、不覆盖。**共 11 项**：

| 设置项（`app_settings.setting_key`） | 类型 | 默认 | 说明 |
|---|---|---|---|
| `model.max-output-tokens` | INT | `65536` | 单次输出上限；模型行里填了 `max_output_tokens` 时以模型为准 |
| `model.timeout-seconds` | INT | `300` | 单次模型请求超时（秒） |
| `model.connect-timeout-seconds` | INT | `15` | 模型建连超时（秒） |
| `model.reasoning-effort` | STRING | **`low`** | `api-direct` 单次调用的思考强度，词表 `minimal` / `low` / `medium` / `high` / `max`（大小写不敏感，存小写）。OpenAI 侧发 `reasoning_effort`、Anthropic 侧发 `output_config.effort`，为空不发。**实测不真的降思考量**，真正的解药是"零文件块时降级重试"（见 3.3） |
| `free-token-quota` | LONG | `500000` | 平台免费额度（按 用户 + 模型 累计），负数 = 不限；被 `users.quota_limit` 覆盖时以用户专属值为准 |
| `run-timeout-seconds` | INT | `900` | Agent 单次运行超时（秒）。`kind='cli'` 时它也是 harness 进程的**硬超时**（到点杀整棵进程树） |
| `harness.outside-check` | BOOLEAN | `true` | 外部 harness 跑完要不要核查"站点目录之外有没有被改动"，有改动就让本次运行失败（`40013`）。开发时同时改站点和后端源码会误报，可以关；生产没有理由关（见 §五 A9） |
| `max-site-files` | INT | `1000` | 单站点产物文件数上限 |
| `max-site-size-mb` | INT | `50` | 单站点产物体积上限（MB） |
| `default-site-limit` | INT | `2` | 新用户默认站点上限（自助注册与管理员开户都取它）；已存在用户以 `users.site_limit` 为准 |
| `registration.enabled` | BOOLEAN | **`false`** | 自助注册开关。关闭时 `POST /api/auth/register` → `40014` + 403，账号由管理员在后台建；接口**不删**，打开即恢复，不用重启 |

接口是 `GET /api/admin/settings` 与 `PATCH /api/admin/settings/{key}`（`ADMIN`，落审计 `UPDATE_SETTING`）。**页面把 11 项都列了出来，可编辑的只有 `registration.enabled`**（管理台「平台管理 → 平台设置」的开关），其余 10 项只读展示、要改仍需直接调接口（见 §五 A8）。

> `registration.enabled` 为什么默认关：这个平台会给登录用户起 Agent 进程，而 `kind='cli'` 的 harness 能执行命令（`dsh` 还能跑任意程序，见 §五 A9）。"谁都能自己注册"等于"谁都能拿到一个能在服务器上跑东西的账号"，所以默认不开放、需要时由管理员显式打开。

### 6.2 部署配置（在 `application.yml`，不该给管理员改）

| 环境变量 / 配置 | 默认 | 说明 |
|---|---|---|
| `LOOM_DB_USER` | `root` | MySQL 用户名 |
| `LOOM_DB_PASSWORD` | `1234` | MySQL 密码 |
| `spring.datasource.url` | `jdbc:mysql://localhost:3306/loom?...` | 库名 `loom`，`createDatabaseIfNotExist=true` |
| `LOOM_DATA_DIR` / `loom.data-dir` | `./loom-data` | 数据目录（只剩文件：工作区 / 产物 / 主密钥） |
| `LOOM_SECRET_KEY` / `loom.secret-key` | 自动生成到 `<data-dir>/.secret-key` | Key 加密主密钥（Base64 的 32 字节） |
| `LOOM_GIT_EXE` / `loom.git-exe` | `git` | git 可执行文件，用于站点版本历史 |
| `loom.model.base-urls` | 内置 4 个（OPENAI / DEEPSEEK / QWEN / ANTHROPIC） | 按供应商兜底的 Base URL；模型自己填了 `base_url` 时以模型为准 |
| `LOOM_DEMO_SEED` / `loom.demo-seed` | `true` | 用户表为空时创建演示管理员，**生产务必设 false** |
| `SERVER_PORT` | `8080`（yml 里写死，可用环境变量覆盖） | 后端端口 |
| `spring.datasource.hikari.maximum-pool-size` | `10` | 连接池上限。2 核机器上建议调到 5 —— 第 6 条连接只是在排队，不是并发 |
| JVM 堆参数（`-Xmx` 等） | **一个都没设**（`scripts\run.ps1` 起的是裸 `java -jar`） | 不是 yml 项，但部署时最要紧：不设就是"物理内存的 1/4"。给好的取值见 [部署与容量](#部署与容量2-核-4g-够不够) |

**为什么这样切**：`app_settings` 里的都是**业务参数**（额度/超时/上限），改了应该立刻生效、不该发版；yml 里的是**密钥与机器位置**（密钥、数据目录、git 路径、上游地址、数据源、演示账号），属于部署决策，给管理员改反而是风险。

### 6.3 安全上的硬约束

- AI 只能写 `<工作区>/public/`：`../`、绝对路径、含 `:` 的路径、非白名单后缀一律拒绝（`LlmAgentAdapter.safeTarget` + `WorkspaceStore.resolve` 双重校验）
- 产物部署前校验（fail closed）：入口 `index.html` 必须存在、文件数、总体积、扩展名、隐藏文件、符号链接
- 模型的 API Key 用 AES-256-GCM 加密，明文只在发起请求前短暂存在，**不落库、不回显、不打日志**；错误信息里的端点 URL 也会去掉 query 与 userinfo（`displayUrl`）
- 强制下线 / 封禁通过 `sessionVersion` 让目标用户的**下一个请求**立即失效（`20004`）
- 已发布站点由 Nginx 加 CSP / nosniff / Referrer-Policy，隐藏文件（`/.`）一律 403；私有预览额外加 `X-Robots-Tag: noindex`
- 对象级鉴权一律"不是我的 → 404"，不泄漏资源是否存在（`SiteService.owned`、`UserModelService.requireOwned`）

**外部 harness（`kind='cli'`）另有四条，约束的是"能不能把危险的东西交给进程"，而不是自己校验文件：**

1. **命令只来自 `engines.command`，提示词永远不经过 shell**：命令按空白切 token（引号内保留空白）后直接交给 `ProcessBuilder`，没有 `sh -c` / `cmd /c` 拼接；用户输入只有两个去处 —— `stdin`，或命令里显式写了 `{prompt}` 的位置。命令里出现 `;` `|` `&` `$` `>` `<` 这类 shell 元字符，保存引擎时就被拒绝。
2. **`.cmd` 外壳必须被绕过，因为 `cmd.exe` 会二次解析命令行**（实测记录见下）。平台改成解析 npm shim 里写明的真实目标，直接起 `node.exe <…>\bin.js`（或目标 `.exe`），参数交给 `CreateProcess`，任何 shell 解析都不存在。这就是 `{prompt}` **禁止配在解释器后面**的依据：只允许"能被 `CreateProcess` 直接启动的程序"，`.cmd` / `.bat` 只有在能解析出真实目标时才算数，`cmd` / `powershell` / `sh` / `wsl` 一律不行 —— 保存引擎时由 `HarnessCommand.validate` 拒绝，不靠管理员自觉。
3. **站外写入靠两层命令约束 + 一次事后核查**：`--tools` 白名单（没有 Bash）、`--permission-mode acceptEdits`（站点目录内放行、目录外拒绝）、`--strict-mcp-config`（堵 MCP 旁路）；`dsh` 则靠它自己的 `workspace-write` 文件沙箱。跑完由 `OutsideChangeGuard` 比对项目根快照，越界即 `40013 HARNESS_OUTSIDE_WRITE`。**这是进程级约束，不是内核级隔离** —— 硬隔离只有容器，残余风险见 §五 A9。
4. **受限设置文件不进产物目录**：`HarnessSandbox.writeSettings()` 写在**系统临时目录**，跑完立刻删除（异常路径靠 `deleteOnExit` 兜底）；路径里含 `&` `|` `<` `>` `^` `"` `%` `!` 时直接拒绝启动 —— 因为那条命令可能要经过 `.cmd` 外壳，赌不起。

第 2 条的实测记录（提示词由 `ProcessBuilder` 以"单个参数"交给 `cmd.exe /d /c`）：

| 提示词 | 实测结果 |
|---|---|
| `做一个首页 & 顺便 \| 加个 <导航> ^和 %PATH% 变量` | `&` `\|` `<` `>` 在双引号内确实是字面量，但 **`%PATH%` 被展开** |
| `把标题改成 "你好"，然后收工` | 参数被 `"` 切断 |
| `x" & > INJECTED.txt echo pwned & "` | **注入成功** —— `INJECTED.txt` 真的被创建，内容是 pwned |
| 多行提示词 | 命令行在第一个换行处断掉，shim 根本没跑起来 |

结论：**只要提示词经过 `cmd.exe`，就没有安全的转义方式**（`%` 在引号内也会展开，`"` 无法在引号内转义）。所以"仅对解释器类禁止、`.cmd` 放行"这条早期规则是错的 —— 现在的规则是：要么能解析出真实目标并绕过 `cmd.exe`，要么提示词只能走 stdin。

### 6.4 错误码速查：这一版新增的五条

五个都刻意**不复用**相邻的码 —— 错误码在这里不只是分类，它决定了用户下一步该做什么。**完整清单以 [ErrorCode](loom-common/src/main/java/com/loom/common/api/ErrorCode.java) 为准**（`docs/03` §2.3 按段列全表）。

| 码 | 名称 | HTTP | 什么时候出现 | 为什么单开一个 |
|---|---|---|---|---|
| `20006` | `CURRENT_PASSWORD_WRONG` | **400** | `POST /api/auth/password` 里"当前密码"填错 | 不用 401：401 在本项目里等于"没登录 / 会话已失效"，前端会清 CSRF 缓存并把人送回登录页 —— 而填错密码恰恰说明他**正登录着** |
| `40012` | `HARNESS_NOT_INSTALLED` | 400 | `kind='cli'` 但 `command` 的第一个 token 在 PATH 上解析不到；命令为空；或 `{prompt}` 配在了不能安全接收它的位置 | 和 `60001 KEY_NOT_CONFIGURED`（"没配 Key"）分开：用错码会让用户去设置页填 Key，而真正该做的是**装 harness** |
| `40013` | `HARNESS_OUTSIDE_WRITE` | **500** | harness 跑完，项目根快照与跑前不一致（改了站点目录之外的文件） | 和 `40009 RUN_FAILED` 分开：那是"harness 自己失败了"，这是"harness 越界了"。用 500 是因为**用户没做错任何事**，错在服务器上的外部进程 |
| `40014` | `REGISTRATION_CLOSED` | **403** | 设置项 `registration.enabled=false`（默认）时调 `POST /api/auth/register` | 不复用 `PARAM_INVALID` / `FORBIDDEN`：参数没错、也没越权，只是入口被平台关掉了。用 403 而不是 404：接口存在、只是不开放，用户该找的是管理员 |
| `40015` | `RUN_NOT_ACTIVE` | 409 | 请求 `POST /api/sessions/{id}/run/cancel`，但这一刻已经没有在跑的任务 | 和 `40004 RUN_ALREADY_ACTIVE` 互为镜像（"想开始却没空闲" vs "想停下却已结束"）。它**不是失败**：前端拿到它应当当作"已经停了"处理，而不是弹一个红色错误 |

### 6.5 测试

```powershell
pwsh -File scripts\build.ps1        # 构建并跑全部单测（默认不跳过）
pwsh -File scripts\build.ps1 -SkipTests
```

单测覆盖各模块服务层与工程约束，**当前 552 个用例：551 通过 / 1 跳过 / 0 失败**（`mvn -s maven-local-settings.xml test`，分模块：common 8 · user 34 · agent 256 · deploy 22 · site 86 · admin 131 · boot 15；`skipped` 的那条是 Windows 下的符号链接用例）。可从测试类名反查：

| 关注点 | 测试类 |
|---|---|
| 两种适配器与 harness 装配 | `LlmAgentAdapterTest`、`CliAgentAdapterTest`、`HarnessCommandTest`、`HarnessOutputParserTest`、`HarnessEnvironmentTest`、`HarnessHintsTest`、`EngineSandboxTest`、`WorkspaceDiffTest`、`OutsideChangeGuardTest` |
| 运行快照与停止 | `RunRegistryTest`、`RecordingEventSinkTest`、`SessionControllerRunTest`、`RunServiceUsageTest`（上下文 vs 额度两个量） |
| 产物校验与部署 | `ArtifactVerifierTest`、`DeployServiceTest`、`PublishExclusionsTest`、`SiteContentTest`、`SiteRunHookImplTest` |
| 用户 / 额度 / 资料 | `UserProfileTest`、`UserQuotaLimitMigrationTest`、`UserServiceTest`、`AdminQuotaTest`、`AdminUserDetailTest`、`UsageControllerTest`、`AdminUserControllerTest` |
| 分页口径 | `PageQueryTest`、`CenterPagingTest`、`AdminDeploymentsTest` |
| 注册开关 / 公开配置 / 改密码 | `AuthServiceRegisterTest`、`PublicConfigControllerTest`、`AuthServiceChangePasswordTest` |

Windows 上符号链接测试会跳过（普通用户无创建符号链接权限）。

### 6.6 备份

```
mysqldump -u root -p loom > loom.sql        # 记录类数据
# 再打包整个 <data-dir>                     # 产物 + 工作区 + Git 历史 + 主密钥
```

两者都要，且**必须一起恢复**：库里有站点/会话/部署的引用，磁盘上有它们指向的内容与历史。`LOOM_SECRET_KEY`（或 `.secret-key`）丢了，`api_key_cipher` 全部解不开（表现为 `60002 KEY_DECRYPT_FAILED`）。
