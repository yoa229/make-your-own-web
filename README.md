# 织站 / Loom

> 把一个念头，织成一个网址。

**当前状态：可运行的 MVP 已落地。** 设计 v1.0 在 [00 最终设计方案](docs/00-final-design.md)。

![工作台](docs/assets/dashboard.png)

> 铸造台与网站中心：[studio.png](docs/assets/studio.png) · [center.png](docs/assets/center.png) · [移动端](docs/assets/mobile.png)

---

## 1. 现在能做什么

- 邮箱密码登录、邮箱魔法链接（开发环境返回链接，不发邮件）、演示账号一键进入。
- 工作台：2 个站点位置、最近站点、公开精选、快速造站。
- 网站中心：6 个种子站点、分类筛选、搜索、排序、公开/私有状态。
- 铸造台：会话流、工具调用卡片、SSE 流式输出、右侧实时预览、Git 时间线。
- 造站全流程：新建站点 → DSH 本地模拟运行器 → 生成站点 → 自动 Git 提交 → 预览 → 发布/取消公开。
- 站点详情：公开/私有、网址复制、预览、发布、Git 回滚、安全检查、删除确认。
- 管理后台：用户/站点/会话/风险概览、强制下线、暂停用户、强制下线站点。
- 6 个独立静态站点模板：花房、电台、咖啡、空间、星空馆、书店。
- 每个站点独立的 Git 仓库、工作区、预览目录；2 站限额服务端校验。

## 2. 当前实现边界（重要）

这是一个 **本地可运行的 MVP**，不是最终生产版：

| 能力 | 当前状态 |
| --- | --- |
| Agent | DSH / Claude Code 的本地 **模拟运行器**，真实 CLI 适配器下一阶段接入 |
| 模型 | 目录、协议、额度 UI 已就绪；真实 Model Gateway 调用下一阶段接入 |
| 私有站点预览 | 通过 `/api/sites/{id}/preview/` + 登录鉴权；最终 Host 路由（sslip.io）未接 Nginx |
| 公开站点 | 本地 `/s/{slug}/`；最终 `http://slug.<IP>.sslip.io/` 由 Nginx 路由 |
| 数据库 | 开发默认 H2 文件库；已提供 `mysql` profile，MySQL 未启动 |
| Docker | 未使用；用户要求先不下载 Docker，后续 WSL2 再接 Compose |
| 图片识图 / 上下文压缩 | UI 与设计已预留，尚未实现上传/压缩 |
| BYOK | UI 已展示；Key 加密与 Model Gateway 接入下一阶段 |

> 当前站点生成不是真实模型输出，而是本地 `AgentRunService` 的演示运行器。它真实地写文件、做预览、提交 Git、发布站点；替换成 DSH/Claude Code 适配器时，上层 API 和 UI 不需要改。

## 3. 运行

### 已安装的本地工具

- JDK 21：`D:\dev\language\jdk-21`
- Git（完整便携版，含 Git Bash / Git GUI）：`D:\dev\git`
- Node.js / npm：系统已具备

### 启动已打包版本（推荐）

```powershell
cd D:\dev\project\java\make-your-own-web
powershell -ExecutionPolicy Bypass -File .\scripts\run.ps1
```

打开：**http://127.0.0.1:8088**

演示账号：

```text
lin@loom.local
loom1234
```

或直接点登录页的「用演示账号进入」。

### 开发模式

```powershell
# 终端 1：后端
$env:JAVA_HOME="D:\dev\language\jdk-21"
$env:Path="$env:JAVA_HOME\bin;D:\dev\git\cmd;"+$env:Path
$env:LOOM_GIT_EXE="D:\dev\git\cmd\git.exe"
mvn spring-boot:run

# 终端 2：前端
cd frontend
npm install
npm run dev
```

前端：**http://127.0.0.1:5173**（代理 `/api`、`/s/` 到 8088）。

### 重新构建

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build.ps1
```

它会先 `frontend/npm run build`，再把产物打进 `target/loom-0.1.0.jar`。

### Docker Compose（WSL2 后续，未在本机验证）

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build.ps1
docker compose -f deploy\compose.yaml up -d --build
```

详见 [deploy/README.md](deploy/README.md)。

### 切换到 MySQL（本地进程版）

```powershell
$env:SPRING_PROFILES_ACTIVE="mysql"
$env:LOOM_DB_URL="jdbc:mysql://127.0.0.1:3306/loom?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false"
$env:LOOM_DB_USER="loom"
$env:LOOM_DB_PASSWORD="loom"
java -jar target\loom-0.1.0.jar
```

## 4. 技术栈

- 前端：Vue 3.5 + TypeScript + Vite 4 + Vue Router；自定义 CSS 设计系统；Lucide 图标。
- 后端：Java 21 + Spring Boot 3.5 + Spring Security + Spring Data JPA。
- 开发库：H2 文件库（`./data/loom`）；生产 profile：MySQL 8。
- Git：JGit 未用，直接调用 `D:\dev\git\cmd\git.exe`（可用 `LOOM_GIT_EXE` 覆盖）。
- 密码：BCrypt；会话：HttpOnly Cookie + CSRF；魔法链接：一次性 15 分钟。
- Agent：SSE 流式事件；本地模拟工具调用、文件生成、Git 提交、预览刷新。
- 站点：每个站点独立 `public/` 与 Git 仓库；公开/私有均先走预览。

## 5. 目录

```text
src/main/java/com/loom
├── config/       安全、种子数据、属性
├── domain/       UserAccount / Site / ChatSession / ChatMessage
├── repo/         Spring Data JPA
├── service/      站点、会话、Agent 运行、Git、预览、模板
└── web/          Auth / Site / Session / Public / Admin / Bootstrap

src/main/resources/site
├── template.html 生成站点 HTML 模板
└── template.css  生成站点 CSS 模板

frontend/src
├── views/        Home / Center / Studio / Sites / SiteDetail / Agents / Settings / Admin / Login
├── components/   Sidebar / Topbar / SiteCard / CreateSiteModal / Toast
├── stores/       app
├── lib/          api + SSE
└── styles/       base.css（设计系统）
```

## 6. 设计文档

- **[00 最终设计方案](docs/00-final-design.md)**
- [03 系统架构](docs/03-system-architecture.md)
- [04 安全与隔离](docs/04-security-and-isolation.md)
- [ADR-0010 单端口 Host 路由](docs/adr/0010-host-routing.md)
- 其余需求/可行性/UX/工程规范在 `docs/`

## 7. 下一阶段

1. 把 `AgentRunService` 的模拟实现替换为 DSH / Claude Code Docker 适配器（保留同一 SSE 协议）。
2. Model Gateway：OpenAI / Anthropic 协议、平台 Key、BYOK 加密、额度账本。
3. Nginx Host 路由 + `sslip.io`：公开站点 `slug.<IP>.sslip.io`，私有预览签名 Host。
4. MySQL + Docker Compose + WSL2。
5. 图片识图、上下文压缩、真实内容扫描。
